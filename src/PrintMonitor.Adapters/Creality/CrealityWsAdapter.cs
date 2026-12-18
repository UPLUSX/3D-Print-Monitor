using System;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Creality;

/// <summary>
/// 创想三维 K2 Pro 本地 WebSocket 适配器（ws://host:9999，无需认证）。
/// 严格只读：只会发送心跳报文和对打印机心跳的纯文本 "ok"，都经过 <see cref="ReadOnlyGuard"/> 校验。
/// </summary>
public sealed class CrealityWsAdapter : PrinterAdapterBase
{
    private const int DefaultPort = 9999;
    private const int ReceiveBufferSize = 64 * 1024;

    /// <summary>每 10 秒发一次心跳。</summary>
    private static readonly TimeSpan HeartbeatInterval = TimeSpan.FromSeconds(10);

    /// <summary>20 秒没收到任何消息就重连。</summary>
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromSeconds(20);

    private readonly string _host;
    private readonly int _port;
    private readonly CrealityStateTracker _tracker = new();

    public CrealityWsAdapter(Device device)
        : base(device)
    {
        if (string.IsNullOrWhiteSpace(device.Host))
        {
            throw new ArgumentException("创想适配器需要 Host", nameof(device));
        }

        _host = device.Host!;
        _port = device.Port ?? DefaultPort;
    }

    protected override TimeSpan MinBackoff => TimeSpan.FromSeconds(5);

    protected override TimeSpan MaxBackoff => TimeSpan.FromMinutes(2);

    protected override void ResetSessionState() => _tracker.Reset();

    private Uri BuildUri() => new("ws://" + _host + ":" + _port);

    protected override async Task RunSessionAsync(CancellationToken ct)
    {
        using var ws = new ClientWebSocket();
        ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);

        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(10));

        try
        {
            await ws.ConnectAsync(BuildUri(), connectCts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new TimeoutException("WebSocket 连接超时（10 秒）");
        }
        catch (WebSocketException ex) when (ex.InnerException is SocketException socket)
        {
            throw socket;
        }

        IsConnected = true;

        using var sessionCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var heartbeat = Task.Run(() => HeartbeatLoopAsync(ws, sessionCts.Token), CancellationToken.None);

        try
        {
            await ReceiveLoopAsync(ws, sessionCts.Token).ConfigureAwait(false);
        }
        finally
        {
            sessionCts.Cancel();

            try
            {
                await heartbeat.ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 心跳任务随会话结束，异常无需处理
            }

            try
            {
                if (ws.State == WebSocketState.Open)
                {
                    await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "结束", CancellationToken.None)
                        .ConfigureAwait(false);
                }
            }
            catch (Exception)
            {
                // 关闭失败不影响重连
            }
        }
    }

    private async Task ReceiveLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[ReceiveBufferSize];
        var text = new StringBuilder();

        while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            using var idleCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            idleCts.CancelAfter(IdleTimeout);

            WebSocketReceiveResult result;
            try
            {
                result = await ws.ReceiveAsync(new ArraySegment<byte>(buffer), idleCts.Token)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                throw new TimeoutException("20 秒内没有收到任何消息，判定为断线");
            }

            if (result.MessageType == WebSocketMessageType.Close)
            {
                return;
            }

            text.Append(Encoding.UTF8.GetString(buffer, 0, result.Count));

            if (!result.EndOfMessage)
            {
                continue;
            }

            var payload = text.ToString();
            text.Clear();
            HandleMessage(ws, payload, ct);
        }
    }

    private void HandleMessage(ClientWebSocket ws, string payload, CancellationToken ct)
    {
        var trimmed = payload.Trim();
        if (trimmed.Length == 0)
        {
            return;
        }

        // 打印机主动发心跳时必须回纯文本 ok，否则它会断开连接。
        if (IsPrinterHeartbeat(trimmed))
        {
            _ = SendAsync(ws, ReadOnlyGuard.CrealityOk, ct);
            return;
        }

        if (_tracker.Apply(trimmed))
        {
            Publish(_tracker.Build(DeviceId));
        }
    }

    private static bool IsPrinterHeartbeat(string payload)
    {
        if (!payload.StartsWith('{'))
        {
            return false;
        }

        var obj = JsonTool.TryParseObject(payload);
        var mode = JsonTool.ReadString(obj?["ModeCode"]);
        return mode is not null &&
               (mode.Equals("heart_beat", StringComparison.OrdinalIgnoreCase) ||
                mode.Equals("heartbeat", StringComparison.OrdinalIgnoreCase));
    }

    private async Task HeartbeatLoopAsync(ClientWebSocket ws, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            try
            {
                await Task.Delay(HeartbeatInterval, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }

            if (ws.State != WebSocketState.Open)
            {
                return;
            }

            try
            {
                await SendAsync(ws, ReadOnlyGuard.CrealityHeartbeat(DateTimeOffset.Now), ct)
                    .ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 发送失败由接收循环的看门狗兜底
                return;
            }
        }
    }

    private static async Task SendAsync(ClientWebSocket ws, string payload, CancellationToken ct)
    {
        // 白名单闸门：心跳和 ok 之外的任何内容都会在这里被拦下。
        ReadOnlyGuard.EnsureCrealityPayload(payload);

        var bytes = Encoding.UTF8.GetBytes(payload);
        await ws.SendAsync(
            new ArraySegment<byte>(bytes),
            WebSocketMessageType.Text,
            endOfMessage: true,
            ct).ConfigureAwait(false);
    }

    protected override string DescribeError(Exception ex) => ex switch
    {
        WebSocketException web => "WebSocket 连接失败：" + web.Message,
        SocketException socket => socket.SocketErrorCode switch
        {
            SocketError.ConnectionRefused => "TCP 连接被拒绝（9999 端口无服务或机器不在线）",
            SocketError.TimedOut => "TCP 连接超时（主机不可达或被防火墙丢弃）",
            SocketError.HostUnreachable or SocketError.NetworkUnreachable => "网络不可达",
            SocketError.HostNotFound => "主机名无法解析：" + _host,
            _ => "网络错误：" + socket.SocketErrorCode,
        },
        TimeoutException timeout => timeout.Message,
        _ => base.DescribeError(ex),
    };
}
