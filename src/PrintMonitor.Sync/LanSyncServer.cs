using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Hosting.Server;
using Microsoft.AspNetCore.Hosting.Server.Features;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

namespace PrintMonitor.Sync;

/// <summary>
/// 协议 §1：HTTP/1.1 JSON + WebSocket 服务端（Kestrel）。
/// 选择 Kestrel 而不是 HttpListener：HttpListener 监听非 localhost 前缀（http://+:8765/）在普通用户进程下
/// 需要管理员权限或预先 netsh http add urlacl；而本程序以普通用户安装运行（安装器 PrivilegesRequired=lowest）。
/// Kestrel 直接绑定 socket，无需 URL ACL，并且原生支持 WebSocket、优雅停机与请求大小限制。
///
/// 安全边界：
///  - 只绑定本机私有网段 IPv4 地址（10/8、172.16/12、192.168/16），从监听层面就不暴露给公网；
///  - 每个请求再做一次来源网段校验，非私有来源一律 403 forbidden（§1 / §8）；
///  - 日志只写事件与异常类型，不写请求头、请求体、令牌、访问码；
///  - 响应 Cache-Control: no-store（/snapshot 含访问码）。
/// </summary>
public sealed class LanSyncServer : IAsyncDisposable
{
    private const int MaxBodyBytes = 64 * 1024;
    private const int MaxWsFrameBytes = 16 * 1024;

    private readonly LanSyncOptions _options;
    private readonly PairingService _pairing;
    private readonly AckService _acks;
    private readonly SnapshotBuilder _snapshots;
    private readonly SyncHub _hub;
    private readonly Action<string> _log;

    private readonly object _lifecycleGate = new();
    private WebApplication? _app;
    private bool _disposed;

    public LanSyncServer(
        LanSyncOptions options,
        PairingService pairing,
        AckService acks,
        SnapshotBuilder snapshots,
        SyncHub hub)
    {
        _options = options ?? throw new ArgumentNullException(nameof(options));
        _pairing = pairing ?? throw new ArgumentNullException(nameof(pairing));
        _acks = acks ?? throw new ArgumentNullException(nameof(acks));
        _snapshots = snapshots ?? throw new ArgumentNullException(nameof(snapshots));
        _hub = hub ?? throw new ArgumentNullException(nameof(hub));
        _log = options.Log ?? (_ => { });
    }

    public bool IsRunning
    {
        get
        {
            lock (_lifecycleGate)
            {
                return _app is not null;
            }
        }
    }

    /// <summary>实际监听端口（Port=0 时由系统分配）。</summary>
    public int ActualPort { get; private set; }

    /// <summary>实际监听地址，例如 http://192.168.1.20:8765 。</summary>
    public IReadOnlyList<string> ListenEndpoints { get; private set; } = Array.Empty<string>();

    public async Task StartAsync(CancellationToken ct = default)
    {
        lock (_lifecycleGate)
        {
            if (_disposed)
            {
                throw new ObjectDisposedException(nameof(LanSyncServer));
            }

            if (_app is not null)
            {
                return;
            }
        }

        var bindAddresses = _options.BindAddresses ?? PrivateNetwork.GetPrivateIPv4Addresses();
        if (bindAddresses.Count == 0)
        {
            throw new InvalidOperationException(
                "没有可用的私有网段 IPv4 地址（10/8、172.16/12、192.168/16），无法开启局域网同步。");
        }

        var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions
        {
            ApplicationName = "PrintMonitor.Sync",
            EnvironmentName = Environments.Production,
        });

        // 不让框架日志把请求路径/头写进任何输出；同步层的日志统一走 _log（已做脱敏约定）。
        builder.Logging.ClearProviders();

        builder.WebHost.ConfigureKestrel(kestrel =>
        {
            kestrel.AddServerHeader = false;
            kestrel.Limits.MaxRequestBodySize = MaxBodyBytes;
            kestrel.Limits.MaxRequestHeadersTotalSize = 16 * 1024;
            kestrel.Limits.KeepAliveTimeout = TimeSpan.FromMinutes(2);
            foreach (var address in bindAddresses)
            {
                kestrel.Listen(address, _options.Port);
            }
        });

        var app = builder.Build();
        app.UseWebSockets(new WebSocketOptions
        {
            // WebSocket 协议层 PING 与协议 §6 的 20 秒应用层 ping 对齐；应用层 pong 由下方 ping 帧处理。
            KeepAliveInterval = SyncProtocol.HeartbeatInterval,
        });
        app.Run(HandleRequestAsync);

        try
        {
            await app.StartAsync(ct).ConfigureAwait(false);
        }
        catch (Exception)
        {
            try
            {
                await app.DisposeAsync().ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 忽略清理异常，保留原始启动错误。
            }

            throw;
        }

        var endpoints = new List<string>();
        int actualPort = _options.Port;
        try
        {
            var server = app.Services.GetRequiredService<IServer>();
            var addresses = server.Features.Get<IServerAddressesFeature>()?.Addresses;
            if (addresses is not null)
            {
                foreach (var address in addresses)
                {
                    endpoints.Add(address);
                    if (actualPort == 0 && Uri.TryCreate(address, UriKind.Absolute, out var uri))
                    {
                        actualPort = uri.Port;
                    }
                }
            }
        }
        catch (Exception)
        {
            // 取地址只用于展示；失败不影响服务运行。
        }

        if (endpoints.Count == 0)
        {
            foreach (var address in bindAddresses)
            {
                endpoints.Add($"http://{address}:{(actualPort == 0 ? _options.Port : actualPort)}");
            }
        }

        lock (_lifecycleGate)
        {
            if (_disposed)
            {
                _ = app.DisposeAsync();
                throw new ObjectDisposedException(nameof(LanSyncServer));
            }

            _app = app;
            ActualPort = actualPort;
            ListenEndpoints = endpoints;
        }

        _log?.Invoke($"局域网同步服务已启动：监听 {string.Join("、", endpoints)}（仅私有网段）。");
    }

    public async Task StopAsync()
    {
        WebApplication? app;
        lock (_lifecycleGate)
        {
            app = _app;
            _app = null;
        }

        if (app is null)
        {
            return;
        }

        // §6：先广播 pc.shutdown 再关闭连接，最后停 Kestrel。
        try
        {
            await _hub.CloseAllAsync(notifyShutdown: true).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log?.Invoke($"关闭推送连接时出错（{ex.GetType().Name}）。");
        }

        try
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            await app.StopAsync(cts.Token).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log?.Invoke($"停止局域网同步服务时出错（{ex.GetType().Name}）。");
        }

        try
        {
            await app.DisposeAsync().ConfigureAwait(false);
        }
        catch (Exception)
        {
            // 忽略释放异常。
        }

        _log?.Invoke("局域网同步服务已停止。");
    }

    public async ValueTask DisposeAsync()
    {
        lock (_lifecycleGate)
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
        }

        await StopAsync().ConfigureAwait(false);
    }

    // ———————————————————————— 请求路由 ————————————————————————

    private async Task HandleRequestAsync(HttpContext ctx)
    {
        // §1 / §8：只接受私有网段来源；即使监听地址被改错，这里也兜底拒绝公网/回环（测试模式除外）。
        var remote = ctx.Connection.RemoteIpAddress;
        if (!PrivateNetwork.IsAllowedSource(remote, _options.AllowLoopback))
        {
            await WriteErrorAsync(ctx, StatusCodes.Status403Forbidden, "forbidden").ConfigureAwait(false);
            return;
        }

        try
        {
            var path = ctx.Request.Path.Value ?? "/";
            var method = ctx.Request.Method;

            if (string.Equals(path, SyncProtocol.WebSocketPath, StringComparison.Ordinal))
            {
                if (!HttpMethods.IsGet(method) || !ctx.WebSockets.IsWebSocketRequest)
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status400BadRequest, "bad_request").ConfigureAwait(false);
                    return;
                }

                await HandleWebSocketAsync(ctx).ConfigureAwait(false);
                return;
            }

            if (string.Equals(path, SyncProtocol.PairPath, StringComparison.Ordinal))
            {
                if (!HttpMethods.IsPost(method))
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status405MethodNotAllowed, "method_not_allowed").ConfigureAwait(false);
                    return;
                }

                await HandlePairAsync(ctx).ConfigureAwait(false);
                return;
            }

            if (string.Equals(path, SyncProtocol.SnapshotPath, StringComparison.Ordinal))
            {
                if (!HttpMethods.IsGet(method))
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status405MethodNotAllowed, "method_not_allowed").ConfigureAwait(false);
                    return;
                }

                await HandleSnapshotAsync(ctx).ConfigureAwait(false);
                return;
            }

            if (string.Equals(path, SyncProtocol.AlertsSyncPath, StringComparison.Ordinal))
            {
                if (!HttpMethods.IsPost(method))
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status405MethodNotAllowed, "method_not_allowed").ConfigureAwait(false);
                    return;
                }

                await HandleAlertsSyncAsync(ctx).ConfigureAwait(false);
                return;
            }

            if (TryMatchAckPath(path, out var alertId))
            {
                if (!HttpMethods.IsPost(method))
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status405MethodNotAllowed, "method_not_allowed").ConfigureAwait(false);
                    return;
                }

                await HandleAckAsync(ctx, alertId).ConfigureAwait(false);
                return;
            }

            await WriteErrorAsync(ctx, StatusCodes.Status404NotFound, "not_found").ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // 客户端中途断开：不写日志、不写响应。
        }
        catch (Exception ex)
        {
            // 不记录请求路径/头/体（可能被塞入令牌或访问码），也不把异常消息回给客户端。
            _log?.Invoke($"处理同步请求时出错（{ex.GetType().Name}）。");
            try
            {
                if (!ctx.Response.HasStarted)
                {
                    await WriteErrorAsync(ctx, StatusCodes.Status500InternalServerError, "internal_error").ConfigureAwait(false);
                }
            }
            catch (Exception)
            {
                // 连接已经断了，忽略。
            }
        }
    }

    // ———————————————————————— §2 配对 ————————————————————————

    private async Task HandlePairAsync(HttpContext ctx)
    {
        var body = await ReadJsonAsync<PairRequestDto>(ctx).ConfigureAwait(false);
        if (body is null)
        {
            await WriteErrorAsync(ctx, StatusCodes.Status400BadRequest, "bad_request").ConfigureAwait(false);
            return;
        }

        var remoteIp = PrivateNetwork.Describe(ctx.Connection.RemoteIpAddress);
        var outcome = await _pairing.PairAsync(
            new PairingRequest(
                body.DeviceName ?? string.Empty,
                body.DeviceId ?? string.Empty,
                body.AppVersion,
                remoteIp,
                DateTimeOffset.UtcNow),
            ctx.RequestAborted).ConfigureAwait(false);

        switch (outcome.Status)
        {
            case PairingStatus.Allowed:
                await WriteJsonAsync(ctx, StatusCodes.Status200OK, new PairResponseDto
                {
                    Token = outcome.Token!,
                    PcName = outcome.PcName,
                    ProtocolVersion = outcome.ProtocolVersion,
                }).ConfigureAwait(false);
                break;

            case PairingStatus.Rejected:
                await WriteErrorAsync(ctx, StatusCodes.Status403Forbidden, "rejected").ConfigureAwait(false);
                break;

            case PairingStatus.Timeout:
                await WriteErrorAsync(ctx, StatusCodes.Status408RequestTimeout, "timeout").ConfigureAwait(false);
                break;

            case PairingStatus.InvalidRequest:
                await WriteErrorAsync(ctx, StatusCodes.Status400BadRequest, "bad_request").ConfigureAwait(false);
                break;

            default:
                await WriteErrorAsync(ctx, StatusCodes.Status500InternalServerError, "internal_error").ConfigureAwait(false);
                break;
        }
    }

    // ———————————————————————— §3 快照 ————————————————————————

    private async Task HandleSnapshotAsync(HttpContext ctx)
    {
        if (await AuthenticateAsync(ctx).ConfigureAwait(false) is null)
        {
            await WriteErrorAsync(ctx, StatusCodes.Status401Unauthorized, "unauthorized").ConfigureAwait(false);
            return;
        }

        SnapshotDto snapshot;
        try
        {
            snapshot = await _snapshots.BuildAsync(ctx.RequestAborted).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            // 快照里可能含访问码：异常只记类型，绝不把异常消息（或局部数据）写日志。
            _log?.Invoke($"构建快照失败（{ex.GetType().Name}）。");
            await WriteErrorAsync(ctx, StatusCodes.Status500InternalServerError, "internal_error").ConfigureAwait(false);
            return;
        }

        await WriteJsonAsync(ctx, StatusCodes.Status200OK, snapshot).ConfigureAwait(false);
    }

    // ———————————————————————— §4 单条已读 ————————————————————————

    private async Task HandleAckAsync(HttpContext ctx, string alertId)
    {
        if (await AuthenticateAsync(ctx).ConfigureAwait(false) is null)
        {
            await WriteErrorAsync(ctx, StatusCodes.Status401Unauthorized, "unauthorized").ConfigureAwait(false);
            return;
        }

        // 请求体按协议是 { "source": "android" }。来源以 HTTP 通道为准固定为 android（不信任 body 自称 pc），
        // 但 body 存在且不是合法 JSON 时按 400 处理。
        if (ctx.Request.ContentLength is > 0)
        {
            var body = await ReadJsonAsync<AckRequestDto>(ctx).ConfigureAwait(false);
            if (body is null)
            {
                await WriteErrorAsync(ctx, StatusCodes.Status400BadRequest, "bad_request").ConfigureAwait(false);
                return;
            }
        }

        var outcome = _acks.Acknowledge(alertId, AckService.SourceAndroid);
        switch (outcome.State)
        {
            case AckState.Applied when outcome.Record is { } record:
                await WriteJsonAsync(ctx, StatusCodes.Status200OK, new AckResponseDto
                {
                    AlertId = record.AlertId,
                    Acknowledged = true,
                    AcknowledgedBy = record.AcknowledgedBy ?? AckService.SourceAndroid,
                    AcknowledgedAt = record.AcknowledgedAt ?? DateTimeOffset.UtcNow,
                }).ConfigureAwait(false);
                break;

            case AckState.AlreadyAcked:
                await WriteErrorAsync(ctx, StatusCodes.Status409Conflict, "already_acked").ConfigureAwait(false);
                break;

            default:
                await WriteErrorAsync(ctx, StatusCodes.Status404NotFound, "not_found").ConfigureAwait(false);
                break;
        }
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    private async Task HandleAlertsSyncAsync(HttpContext ctx)
    {
        if (await AuthenticateAsync(ctx).ConfigureAwait(false) is null)
        {
            await WriteErrorAsync(ctx, StatusCodes.Status401Unauthorized, "unauthorized").ConfigureAwait(false);
            return;
        }

        var body = await ReadJsonAsync<AlertsSyncRequestDto>(ctx).ConfigureAwait(false);
        if (body is null)
        {
            await WriteErrorAsync(ctx, StatusCodes.Status400BadRequest, "bad_request").ConfigureAwait(false);
            return;
        }

        var items = new List<OfflineAckItem>();
        foreach (var item in body.Acked ?? Array.Empty<OfflineAckDto>())
        {
            if (item is null)
            {
                continue;
            }

            items.Add(new OfflineAckItem((item.AlertId ?? string.Empty).Trim(), item.AckedAt));
        }

        var outcome = _acks.AcknowledgeBatch(items);
        await WriteJsonAsync(ctx, StatusCodes.Status200OK, new AlertsSyncResponseDto
        {
            Applied = outcome.Applied,
            AlreadyAcked = outcome.AlreadyAcked,
            Unknown = outcome.Unknown,
        }).ConfigureAwait(false);
    }

    // ———————————————————————— §6 WebSocket ————————————————————————

    private async Task HandleWebSocketAsync(HttpContext ctx)
    {
        var ct = ctx.RequestAborted;
        using var ws = await ctx.WebSockets.AcceptWebSocketAsync().ConfigureAwait(false);

        // 首帧必须是 { "type": "auth", "token": "..." }；超时 / 非 auth / 令牌无效一律 4001 关闭。
        var first = await ReceiveWithTimeoutAsync(ws, _options.AuthTimeout, ct).ConfigureAwait(false);
        if (first.Status == WsFrameStatus.TimedOut)
        {
            _log?.Invoke("WebSocket 首帧鉴权超时，按 4001 关闭连接。");
            await CloseAndDrainAsync(ws, SyncProtocol.CloseUnauthorized, "unauthorized", first.Pending).ConfigureAwait(false);
            return;
        }

        if (first.Status == WsFrameStatus.Cancelled)
        {
            return;
        }

        if (first.Status != WsFrameStatus.Message
            || !TryReadAuthToken(first.Text, out var token)
            || token.Length > 512)
        {
            _log?.Invoke("WebSocket 首帧鉴权失败，按 4001 关闭连接。");
            await CloseAndDrainAsync(ws, SyncProtocol.CloseUnauthorized, "unauthorized", null).ConfigureAwait(false);
            return;
        }

        var entry = await _pairing.ValidateTokenAsync(token, ct).ConfigureAwait(false);
        if (entry is null)
        {
            _log?.Invoke("WebSocket 鉴权失败（令牌无效或已撤销），按 4001 关闭连接。");
            await CloseAndDrainAsync(ws, SyncProtocol.CloseUnauthorized, "unauthorized", null).ConfigureAwait(false);
            return;
        }

        var conn = await _hub.AttachAndSendSnapshotAsync(
            ws,
            entry.DeviceId,
            entry.DeviceName,
            async () => SnapshotFrame.From(await _snapshots.BuildAsync(ct).ConfigureAwait(false))).ConfigureAwait(false);

        if (conn is null)
        {
            return;
        }

        try
        {
            var pong = SyncJson.Serialize(new PongFrame());
            while (!ct.IsCancellationRequested)
            {
                if (ws.State is WebSocketState.Closed or WebSocketState.Aborted)
                {
                    return;
                }

                var frame = await ReceiveWithTimeoutAsync(ws, _options.HeartbeatTimeout, ct).ConfigureAwait(false);
                switch (frame.Status)
                {
                    case WsFrameStatus.Message:
                        if (TryReadMessageType(frame.Text, out var type)
                            && string.Equals(type, "ping", StringComparison.Ordinal))
                        {
                            if (!await _hub.SendAsync(conn, pong).ConfigureAwait(false))
                            {
                                return;
                            }
                        }

                        // 其他类型（含重复 auth）一律忽略：已鉴权的连接不因数据帧切换身份。
                        break;

                    case WsFrameStatus.TimedOut:
                        _log?.Invoke($"连接 {Safe(entry.DeviceName)} 超过 {_options.HeartbeatTimeout.TotalSeconds:0} 秒无心跳，断开。");
                        await CloseAndDrainAsync(ws, 1001, "heartbeat_timeout", frame.Pending).ConfigureAwait(false);
                        return;

                    case WsFrameStatus.TooLarge:
                        await CloseAndDrainAsync(ws, 1009, "message_too_big", null).ConfigureAwait(false);
                        return;

                    case WsFrameStatus.Closed:
                        if (ws.State == WebSocketState.CloseReceived)
                        {
                            await CloseOutputSafeAsync(ws, 1000, "bye").ConfigureAwait(false);
                        }

                        return;

                    default:
                        return;
                }
            }
        }
        catch (OperationCanceledException)
        {
            // 服务停止或客户端断开。
        }
        catch (WebSocketException)
        {
            // 对端异常断开。
        }
        catch (Exception ex)
        {
            _log?.Invoke($"WebSocket 会话出错（{ex.GetType().Name}）。");
        }
        finally
        {
            _hub.Detach(conn);
        }
    }

    private enum WsFrameStatus
    {
        Message,
        Closed,
        TimedOut,
        Cancelled,
        TooLarge,
        Error,
    }

    private sealed record WsFrameResult(WsFrameStatus Status, string? Text, Task<WsFrameResult>? Pending = null);

    /// <summary>
    /// 带超时收一帧。超时返回 TimedOut 并携带仍在等待的接收任务（Pending），由调用方发关闭帧并等对端回执；
    /// 不主动取消 ReceiveAsync，避免直接 abort 掉连接导致对端收不到关闭码。
    /// </summary>
    private async Task<WsFrameResult> ReceiveWithTimeoutAsync(WebSocket ws, TimeSpan timeout, CancellationToken ct)
    {
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var receiveTask = ReceiveTextAsync(ws, timeoutCts.Token);
        var delayTask = Task.Delay(timeout, ct);
        var winner = await Task.WhenAny(receiveTask, delayTask).ConfigureAwait(false);

        if (ReferenceEquals(winner, receiveTask))
        {
            try
            {
                return await receiveTask.ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return new WsFrameResult(WsFrameStatus.Cancelled, null);
            }
            catch (WebSocketException)
            {
                return new WsFrameResult(WsFrameStatus.Closed, null);
            }
            catch (Exception)
            {
                return new WsFrameResult(WsFrameStatus.Error, null);
            }
        }

        if (ct.IsCancellationRequested)
        {
            timeoutCts.Cancel();
            Observe(receiveTask);
            return new WsFrameResult(WsFrameStatus.Cancelled, null);
        }

        return new WsFrameResult(WsFrameStatus.TimedOut, null, receiveTask);
    }

    private static async Task<WsFrameResult> ReceiveTextAsync(WebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[4096];
        using var ms = new MemoryStream();
        while (true)
        {
            var result = await ws.ReceiveAsync(buffer, ct).ConfigureAwait(false);
            if (result.MessageType == WebSocketMessageType.Close)
            {
                return new WsFrameResult(WsFrameStatus.Closed, null);
            }

            if (result.MessageType != WebSocketMessageType.Text)
            {
                return new WsFrameResult(WsFrameStatus.Error, null);
            }

            if (ms.Length + result.Count > MaxWsFrameBytes)
            {
                return new WsFrameResult(WsFrameStatus.TooLarge, null);
            }

            ms.Write(buffer, 0, result.Count);
            if (result.EndOfMessage)
            {
                return new WsFrameResult(WsFrameStatus.Message, Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length));
            }
        }
    }

    /// <summary>发关闭帧（只发不等回执），再等对端回执最多 500ms（或等已挂起的接收任务结束）。</summary>
    private static async Task CloseAndDrainAsync(WebSocket ws, int code, string reason, Task<WsFrameResult>? pending)
    {
        await CloseOutputSafeAsync(ws, code, reason).ConfigureAwait(false);

        Task waitTask;
        if (pending is not null)
        {
            waitTask = pending;
        }
        else
        {
            waitTask = Task.Run(async () =>
            {
                try
                {
                    using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(500));
                    await ReceiveTextAsync(ws, cts.Token).ConfigureAwait(false);
                }
                catch (Exception)
                {
                    // 对端没回执或已断开，忽略。
                }
            });
        }

        await Task.WhenAny(waitTask, Task.Delay(TimeSpan.FromMilliseconds(500))).ConfigureAwait(false);
        Observe(waitTask);
    }

    private static async Task CloseOutputSafeAsync(WebSocket ws, int code, string reason)
    {
        try
        {
            if (ws.State is WebSocketState.Open or WebSocketState.CloseReceived)
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                await ws.CloseOutputAsync((WebSocketCloseStatus)code, reason, cts.Token).ConfigureAwait(false);
            }
        }
        catch (Exception)
        {
            try
            {
                ws.Abort();
            }
            catch (Exception)
            {
                // 忽略。
            }
        }
    }

    private static void Observe(Task task)
        => _ = task.ContinueWith(
            t => _ = t.Exception,
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);

    // ———————————————————————— 鉴权 / 读写辅助 ————————————————————————

    private async Task<LanSyncTokenEntry?> AuthenticateAsync(HttpContext ctx)
    {
        var header = ctx.Request.Headers.Authorization.ToString();
        if (string.IsNullOrEmpty(header))
        {
            return null;
        }

        var space = header.IndexOf(' ');
        if (space <= 0)
        {
            return null;
        }

        var scheme = header.Substring(0, space);
        if (!string.Equals(scheme, SyncProtocol.BearerScheme, StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }

        var token = header.Substring(space + 1).Trim();
        if (token.Length == 0 || token.Length > 512)
        {
            return null;
        }

        return await _pairing.ValidateTokenAsync(token, ctx.RequestAborted).ConfigureAwait(false);
    }

    private static async Task<T?> ReadJsonAsync<T>(HttpContext ctx) where T : class
    {
        if (ctx.Request.ContentLength is > MaxBodyBytes)
        {
            return null;
        }

        try
        {
            return await JsonSerializer.DeserializeAsync<T>(
                ctx.Request.Body, SyncJson.Options, ctx.RequestAborted).ConfigureAwait(false);
        }
        catch (JsonException)
        {
            return null;
        }
        catch (NotSupportedException)
        {
            return null;
        }
        catch (IOException)
        {
            return null;
        }
    }

    private static async Task WriteJsonAsync<T>(HttpContext ctx, int statusCode, T value)
    {
        ctx.Response.StatusCode = statusCode;
        ctx.Response.ContentType = "application/json; charset=utf-8";
        ctx.Response.Headers.CacheControl = "no-store";
        ctx.Response.Headers["X-Content-Type-Options"] = "nosniff";
        var bytes = SyncJson.SerializeToUtf8(value);
        ctx.Response.ContentLength = bytes.Length;
        await ctx.Response.Body.WriteAsync(bytes, ctx.RequestAborted).ConfigureAwait(false);
    }

    private static Task WriteErrorAsync(HttpContext ctx, int statusCode, string error)
        => WriteJsonAsync(ctx, statusCode, new ErrorResponseDto { Error = error });

    /// <summary>匹配 /alerts/{alertId}/ack（不匹配 /alerts/sync）。</summary>
    private static bool TryMatchAckPath(string path, out string alertId)
    {
        alertId = string.Empty;
        const string prefix = "/alerts/";
        const string suffix = "/ack";
        if (!path.StartsWith(prefix, StringComparison.Ordinal)
            || !path.EndsWith(suffix, StringComparison.Ordinal)
            || path.Length <= prefix.Length + suffix.Length)
        {
            return false;
        }

        var raw = path.Substring(prefix.Length, path.Length - prefix.Length - suffix.Length);
        if (raw.Length == 0 || raw.Contains('/'))
        {
            return false;
        }

        try
        {
            alertId = Uri.UnescapeDataString(raw);
        }
        catch (Exception)
        {
            alertId = raw;
        }

        return alertId.Length > 0;
    }

    private static bool TryReadAuthToken(string? json, out string token)
    {
        token = string.Empty;
        if (string.IsNullOrEmpty(json))
        {
            return false;
        }

        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return false;
            }

            if (!root.TryGetProperty("type", out var typeElement)
                || typeElement.ValueKind != JsonValueKind.String
                || !string.Equals(typeElement.GetString(), "auth", StringComparison.Ordinal))
            {
                return false;
            }

            if (!root.TryGetProperty("token", out var tokenElement) || tokenElement.ValueKind != JsonValueKind.String)
            {
                return false;
            }

            var value = tokenElement.GetString();
            if (string.IsNullOrWhiteSpace(value))
            {
                return false;
            }

            token = value.Trim();
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static bool TryReadMessageType(string? json, out string? type)
    {
        type = null;
        if (string.IsNullOrEmpty(json))
        {
            return false;
        }

        try
        {
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind == JsonValueKind.Object
                && root.TryGetProperty("type", out var typeElement)
                && typeElement.ValueKind == JsonValueKind.String)
            {
                type = typeElement.GetString();
                return type is not null;
            }
        }
        catch (JsonException)
        {
            // 非法帧按未知类型忽略。
        }

        return false;
    }

    private static string Safe(string text)
    {
        var single = (text ?? string.Empty).Replace('\r', ' ').Replace('\n', ' ').Trim();
        return single.Length <= 60 ? single : single[..60] + "…";
    }
}
