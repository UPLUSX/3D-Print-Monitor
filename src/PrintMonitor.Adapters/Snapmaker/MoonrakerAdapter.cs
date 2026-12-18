using System;
using System.Net.Http;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Snapmaker;

/// <summary>
/// 快造 U1（Moonraker）适配器：优先 WebSocket（ws://host:7125/websocket），
/// 连不上时降级为 HTTP 轮询（GET /printer/objects/query，间隔 2 秒）。
/// 严格只读：只会发送一条订阅报文，经过 <see cref="ReadOnlyGuard"/> 校验。
/// </summary>
public sealed class MoonrakerAdapter : PrinterAdapterBase
{
    private const int DefaultPort = 7125;
    private const int ReceiveBufferSize = 256 * 1024;

    /// <summary>HTTP 轮询间隔。</summary>
    private static readonly TimeSpan PollInterval = TimeSpan.FromSeconds(2);

    /// <summary>WebSocket 多久没消息就重连。</summary>
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromSeconds(60);

    private const string QueryPath =
        "/printer/objects/query?print_stats&virtual_sdcard&heater_bed&extruder&extruder1&extruder2&extruder3&toolhead";

    private readonly string _host;
    private readonly int _port;
    private readonly MoonrakerStateTracker _tracker = new();
    private readonly HttpClient _http;

    public MoonrakerAdapter(Device device)
        : base(device)
    {
        if (string.IsNullOrWhiteSpace(device.Host))
        {
            throw new ArgumentException("快造适配器需要 Host", nameof(device));
        }

        _host = device.Host!;
        _port = device.Port ?? DefaultPort;
        _http = new HttpClient { Timeout = TimeSpan.FromSeconds(5) };
    }

    protected override TimeSpan MinBackoff => TimeSpan.FromSeconds(5);

    protected override TimeSpan MaxBackoff => TimeSpan.FromMinutes(2);

    protected override void ResetSessionState() => _tracker.Reset();

    private Uri WebSocketUri => new("ws://" + _host + ":" + _port + "/websocket");

    private string HttpBase => "http://" + _host + ":" + _port;

    protected override async Task RunSessionAsync(CancellationToken ct)
    {
        try
        {
            await RunWebSocketAsync(ct).ConfigureAwait(false);
            return;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception wsError)
        {
            ReportError("WebSocket 不可用，降级为 HTTP 轮询：" + DescribeError(wsError));
        }

        await RunHttpPollingAsync(ct).ConfigureAwait(false);
    }

    private async Task RunWebSocketAsync(CancellationToken ct)
    {
        using var ws = new ClientWebSocket();
        ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);

        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(10));

        try
        {
            await ws.ConnectAsync(WebSocketUri, connectCts.Token).ConfigureAwait(false);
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

        // 白名单闸门：只允许订阅这一种报文。
        ReadOnlyGuard.EnsureMoonrakerPayload(ReadOnlyGuard.MoonrakerSubscribe);
        await SendTextAsync(ws, ReadOnlyGuard.MoonrakerSubscribe, ct).ConfigureAwait(false);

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
                throw new TimeoutException("60 秒内没有收到任何消息，判定为断线");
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

            if (_tracker.Apply(payload))
            {
                Publish(_tracker.Build(DeviceId));
            }
        }
    }

    private async Task RunHttpPollingAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                using var response = await _http
                    .GetAsync(HttpBase + QueryPath, ct)
                    .ConfigureAwait(false);

                response.EnsureSuccessStatusCode();

                var body = await response.Content.ReadAsStringAsync(ct).ConfigureAwait(false);

                // 响应本身已经是 {"result":{"status":{...}}}，和订阅响应同形，直接喂给解析器。
                if (_tracker.Apply(body))
                {
                    IsConnected = true;
                    Publish(_tracker.Build(DeviceId));
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                ReportError("HTTP 轮询失败：" + DescribeError(ex));

                // 轮询失败就退出本次会话，让外层退避重连（并重新尝试 WebSocket）。
                throw;
            }

            try
            {
                await Task.Delay(PollInterval, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
        }
    }

    private static async Task SendTextAsync(ClientWebSocket ws, string payload, CancellationToken ct)
    {
        var bytes = Encoding.UTF8.GetBytes(payload);
        await ws.SendAsync(
            new ArraySegment<byte>(bytes),
            WebSocketMessageType.Text,
            endOfMessage: true,
            ct).ConfigureAwait(false);
    }

    protected override ValueTask DisposeCoreAsync()
    {
        _http.Dispose();
        return ValueTask.CompletedTask;
    }

    protected override string DescribeError(Exception ex) => ex switch
    {
        WebSocketException web => "WebSocket 连接失败：" + web.Message,
        HttpRequestException http => "HTTP 请求失败：" + http.Message,
        SocketException socket => socket.SocketErrorCode switch
        {
            SocketError.ConnectionRefused => "TCP 连接被拒绝（7125 端口无服务或机器不在线）",
            SocketError.TimedOut => "TCP 连接超时（主机不可达或被防火墙丢弃）",
            SocketError.HostUnreachable or SocketError.NetworkUnreachable => "网络不可达",
            SocketError.HostNotFound => "主机名无法解析：" + _host,
            _ => "网络错误：" + socket.SocketErrorCode,
        },
        TimeoutException timeout => timeout.Message,
        _ => base.DescribeError(ex),
    };
}
