using System.Net.WebSockets;
using System.Text;

namespace PrintMonitor.Sync;

/// <summary>一条已通过首帧鉴权的 WebSocket 连接。</summary>
public sealed class SyncConnection
{
    internal SyncConnection(WebSocket socket, string deviceId, string deviceName)
    {
        Socket = socket;
        DeviceId = deviceId;
        DeviceName = deviceName;
    }

    public string DeviceId { get; }

    public string DeviceName { get; }

    internal WebSocket Socket { get; }

    /// <summary>串行化同一连接上的所有发送（快照、广播、pong、关闭帧）。</summary>
    internal SemaphoreSlim SendLock { get; } = new(1, 1);

    /// <summary>握手完成前到达的广播帧先排队，快照发出后再按顺序补发，避免丢事件或乱序。</summary>
    internal List<string> Pending { get; } = new();

    internal bool Ready { get; set; }

    internal bool Closed { get; set; }
}

/// <summary>
/// WebSocket 连接表与广播（协议 §6）。
///  - 握手顺序：登记连接（未就绪，期间的广播进 Pending）→ 发初始快照 → 依次补发 Pending → 标记就绪；
///  - 所有写操作走连接级 SendLock，保证单连接帧顺序；
///  - 令牌撤销 / 同设备重配时用 4001 关闭旧连接；
///  - 停止服务前广播 pc.shutdown 再关连接。
/// </summary>
public sealed class SyncHub
{
    private static readonly TimeSpan SendTimeout = TimeSpan.FromSeconds(5);

    private readonly object _gate = new();
    private readonly List<SyncConnection> _connections = new();
    private readonly Action<string>? _log;

    public SyncHub(Action<string>? log = null)
    {
        _log = log;
    }

    /// <summary>当前已鉴权的在线连接数。</summary>
    public int ConnectionCount
    {
        get
        {
            lock (_gate)
            {
                return _connections.Count(c => !c.Closed);
            }
        }
    }

    public IReadOnlyList<string> ConnectedDeviceIds
    {
        get
        {
            lock (_gate)
            {
                return _connections.Where(c => !c.Closed).Select(c => c.DeviceId).ToList();
            }
        }
    }

    /// <summary>登记连接并发送初始快照；失败返回 null（连接已移除）。</summary>
    public async Task<SyncConnection?> AttachAndSendSnapshotAsync(
        WebSocket socket,
        string deviceId,
        string deviceName,
        Func<Task<SnapshotFrame>> snapshotFactory)
    {
        var conn = new SyncConnection(socket, deviceId, deviceName);
        lock (_gate)
        {
            _connections.Add(conn);
        }

        await conn.SendLock.WaitAsync().ConfigureAwait(false);
        try
        {
            string snapshotJson;
            try
            {
                snapshotJson = SyncJson.Serialize(await snapshotFactory().ConfigureAwait(false));
            }
            catch (Exception ex)
            {
                _log?.Invoke($"构建初始快照失败（{ex.GetType().Name}），停止本次推送。");
                Detach(conn);
                return null;
            }

            if (!await SendRawLockedAsync(conn, snapshotJson).ConfigureAwait(false))
            {
                Detach(conn);
                return null;
            }

            while (true)
            {
                string? next = null;
                lock (_gate)
                {
                    if (conn.Closed)
                    {
                        return null;
                    }

                    if (conn.Pending.Count > 0)
                    {
                        next = conn.Pending[0];
                        conn.Pending.RemoveAt(0);
                    }
                    else
                    {
                        conn.Ready = true;
                    }
                }

                if (next is null)
                {
                    break;
                }

                if (!await SendRawLockedAsync(conn, next).ConfigureAwait(false))
                {
                    Detach(conn);
                    return null;
                }
            }

            _log?.Invoke($"安卓端已连接：{Safe(deviceName)}（{deviceId}），在线连接 {ConnectionCount} 个。");
            return conn;
        }
        finally
        {
            conn.SendLock.Release();
        }
    }

    /// <summary>向单条连接发送一帧（pong 等）；连接已关闭或发送失败返回 false。</summary>
    public async Task<bool> SendAsync(SyncConnection conn, string frame)
    {
        if (conn is null)
        {
            return false;
        }

        try
        {
            await conn.SendLock.WaitAsync().ConfigureAwait(false);
            try
            {
                if (conn.Closed)
                {
                    return false;
                }

                if (!await SendRawLockedAsync(conn, frame).ConfigureAwait(false))
                {
                    Detach(conn);
                    return false;
                }

                return true;
            }
            finally
            {
                conn.SendLock.Release();
            }
        }
        catch (Exception ex)
        {
            _log?.Invoke($"发送失败（{ex.GetType().Name}），连接已移除。");
            Detach(conn);
            return false;
        }
    }

    /// <summary>广播一帧；不会抛异常（发送失败只移除对应连接）。</summary>
    public async Task BroadcastAsync<T>(T frame)
    {
        // 没有任何在线/握手中的连接时直接返回：默认关闭同步时，PC 的状态更新不需要任何 JSON 序列化开销。
        if (ConnectionCount == 0)
        {
            return;
        }

        string json;
        try
        {
            json = SyncJson.Serialize(frame);
        }
        catch (Exception ex)
        {
            _log?.Invoke($"序列化推送帧失败（{ex.GetType().Name}）。");
            return;
        }

        await BroadcastRawAsync(json).ConfigureAwait(false);
    }

    public async Task BroadcastRawAsync(string frame)
    {
        List<SyncConnection> targets;
        lock (_gate)
        {
            targets = new List<SyncConnection>();
            foreach (var conn in _connections)
            {
                if (conn.Closed)
                {
                    continue;
                }

                if (!conn.Ready)
                {
                    // 握手尚未完成：排队，等初始快照发完再按顺序补发。
                    conn.Pending.Add(frame);
                }
                else
                {
                    targets.Add(conn);
                }
            }
        }

        if (targets.Count == 0)
        {
            return;
        }

        try
        {
            await Task.WhenAll(targets.Select(c => SendToAsync(c, frame))).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log?.Invoke($"广播失败（{ex.GetType().Name}）。");
        }
    }

    /// <summary>令牌撤销 / 重配替换：用 4001 关闭该设备的所有在线连接（客户端据此清令牌回未配对）。</summary>
    public async Task<int> CloseForDeviceAsync(string deviceId, int closeCode = SyncProtocol.CloseUnauthorized, string reason = "unauthorized")
    {
        List<SyncConnection> targets;
        lock (_gate)
        {
            targets = _connections
                .Where(c => !c.Closed && string.Equals(c.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .ToList();
            foreach (var conn in targets)
            {
                conn.Closed = true;
                _connections.Remove(conn);
            }
        }

        foreach (var conn in targets)
        {
            await CloseOutputAsync(conn, closeCode, reason).ConfigureAwait(false);
        }

        if (targets.Count > 0)
        {
            _log?.Invoke($"已关闭设备 {Safe(targets[0].DeviceName)} 的 {targets.Count} 个推送连接（令牌已失效）。");
        }

        return targets.Count;
    }

    /// <summary>停止服务：先广播 pc.shutdown，再关闭全部连接。</summary>
    public async Task CloseAllAsync(bool notifyShutdown)
    {
        if (notifyShutdown)
        {
            await BroadcastAsync(new PcShutdownFrame()).ConfigureAwait(false);
        }

        List<SyncConnection> targets;
        lock (_gate)
        {
            targets = _connections.ToList();
            foreach (var conn in targets)
            {
                conn.Closed = true;
            }

            _connections.Clear();
        }

        foreach (var conn in targets)
        {
            await CloseOutputAsync(conn, 1001, "pc_shutdown").ConfigureAwait(false);
        }
    }

    /// <summary>服务端接收循环退出时调用：只做清理，不主动发关闭帧（除非调用方已发）。</summary>
    public void Detach(SyncConnection conn)
    {
        if (conn is null)
        {
            return;
        }

        bool wasOpen;
        lock (_gate)
        {
            wasOpen = !conn.Closed;
            conn.Closed = true;
            _connections.Remove(conn);
        }

        if (wasOpen)
        {
            _log?.Invoke($"安卓端连接已断开：{Safe(conn.DeviceName)}（{conn.DeviceId}），在线连接 {ConnectionCount} 个。");
        }
    }

    private async Task SendToAsync(SyncConnection conn, string frame)
    {
        try
        {
            await conn.SendLock.WaitAsync().ConfigureAwait(false);
            try
            {
                if (conn.Closed)
                {
                    return;
                }

                if (!await SendRawLockedAsync(conn, frame).ConfigureAwait(false))
                {
                    Detach(conn);
                }
            }
            finally
            {
                conn.SendLock.Release();
            }
        }
        catch (Exception ex)
        {
            _log?.Invoke($"推送失败（{ex.GetType().Name}），连接已移除。");
            Detach(conn);
        }
    }

    /// <summary>调用方必须持有 conn.SendLock。</summary>
    private async Task<bool> SendRawLockedAsync(SyncConnection conn, string frame)
    {
        if (conn.Closed)
        {
            return false;
        }

        try
        {
            using var cts = new CancellationTokenSource(SendTimeout);
            var bytes = Encoding.UTF8.GetBytes(frame);
            await conn.Socket.SendAsync(bytes, WebSocketMessageType.Text, endOfMessage: true, cts.Token).ConfigureAwait(false);
            return true;
        }
        catch (Exception)
        {
            conn.Closed = true;
            return false;
        }
    }

    /// <summary>
    /// 只发关闭帧、不等对端回执（CloseOutputAsync）：对端接收循环仍在 ReceiveAsync 时不能用 CloseAsync，
    /// 否则同一 socket 上会并发两个接收。
    /// </summary>
    private async Task CloseOutputAsync(SyncConnection conn, int code, string reason)
    {
        try
        {
            if (conn.Socket.State is not (WebSocketState.Open or WebSocketState.CloseReceived))
            {
                return;
            }

            await conn.SendLock.WaitAsync().ConfigureAwait(false);
            try
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                await conn.Socket.CloseOutputAsync((WebSocketCloseStatus)code, reason, cts.Token).ConfigureAwait(false);
            }
            finally
            {
                conn.SendLock.Release();
            }
        }
        catch (Exception)
        {
            try
            {
                conn.Socket.Abort();
            }
            catch (Exception)
            {
                // 忽略。
            }
        }
    }

    private static string Safe(string text)
    {
        var single = (text ?? string.Empty).Replace('\r', ' ').Replace('\n', ' ').Trim();
        return single.Length <= 60 ? single : single[..60] + "…";
    }
}
