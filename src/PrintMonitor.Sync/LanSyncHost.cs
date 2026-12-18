using PrintMonitor.Contracts;

namespace PrintMonitor.Sync;

/// <summary>
/// PC 端异常列表（AlertCenter）与同步层之间的桥：
///  - 警报产生 / 内容补全 / 恢复 / PC 已读时通知同步层；
///  - 设备清单变化时由同步层算出 device.removed / device.state / 访问码变化并广播。
/// AlertCenter 只依赖这个接口；所有方法都不会抛异常，同步层故障不影响 PC 原有行为。
/// </summary>
public interface IAlertSyncBridge
{
    /// <summary>登记一条新警报，返回全局唯一 alertId（并广播 alert.raised）。</summary>
    string RegisterAlert(SyncAlertKind kind, string deviceId, string title, string detail, DateTimeOffset createdAt);

    /// <summary>更新未读警报的标题/详情（例如补全离线原因、已恢复后再次异常）；同 alertId 重发 alert.raised。</summary>
    void UpdateAlert(string alertId, SyncAlertKind kind, string title, string detail);

    /// <summary>设备恢复在线：把离线警报改成 Recovered（同 alertId 重发 alert.raised，不新增）。</summary>
    void MarkRecovered(string alertId);

    /// <summary>PC 端用户点了已读：标记已读并广播 alert.acked（acknowledgedBy = "pc"）。</summary>
    void AcknowledgeByPc(string alertId);

    /// <summary>设备清单变化：同步层据此广播 device.removed / device.state / accessCodes。</summary>
    void SyncDevices(IReadOnlyList<Device> devices);
}

public sealed class SyncAcknowledgedEventArgs : EventArgs
{
    public SyncAcknowledgedEventArgs(SyncAlertRecord record)
    {
        Record = record;
        AlertId = record.AlertId;
        DeviceId = record.DeviceId;
        Kind = record.Kind;
        AcknowledgedBy = record.AcknowledgedBy ?? AckService.SourceAndroid;
        AcknowledgedAt = record.AcknowledgedAt ?? DateTimeOffset.UtcNow;
    }

    public string AlertId { get; }

    public string DeviceId { get; }

    public SyncAlertKind Kind { get; }

    public string AcknowledgedBy { get; }

    public DateTimeOffset AcknowledgedAt { get; }

    public SyncAlertRecord Record { get; }
}

/// <summary>
/// 局域网同步服务的宿主/门面：把监控、凭证、警报登记、已读、配对与 Kestrel 服务接在一起。
/// App 层只与它打交道（启动/停止、配对弹窗由 IPairingPrompt 注入、设置页查配对设备与撤销、AlertCenter 桥接）。
/// 构造后即可用（AlertCenter 可随时桥接）；只有调用 <see cref="StartAsync"/> 才会真正监听端口。
/// 默认关闭由 App 根据设置决定是否 Start；不启动时不会监听任何端口、不弹任何配对窗。
/// </summary>
public sealed class LanSyncHost : IAsyncDisposable, IAlertSyncBridge
{
    /// <summary>设备恢复在线后警报的标题（与 PC 异常列表「已恢复」对应）。</summary>
    public const string RecoveredTitle = "设备恢复在线";

    private readonly LanSyncOptions _options;
    private readonly IMonitorService _monitor;
    private readonly Action<string> _log;
    private readonly Func<DateTimeOffset> _utcNow;

    private readonly SyncAlertStore _store = new();
    private readonly LatestStatusCache _statuses = new();
    private readonly SyncHub _hub;
    private readonly PairingService _pairing;
    private readonly AckService _acks;
    private readonly SnapshotBuilder _snapshots;
    private readonly LanSyncServer _server;

    private readonly object _devicesGate = new();
    private readonly Dictionary<string, Device> _knownDevices = new(StringComparer.OrdinalIgnoreCase);
    private readonly SemaphoreSlim _accessCodeGate = new(1, 1);
    private readonly object _accessCodeLock = new();
    private Dictionary<string, string> _lastAccessCodes = new(StringComparer.Ordinal);
    private readonly object _lifecycleGate = new();
    private bool _disposed;

    public LanSyncHost(
        LanSyncOptions options,
        IMonitorService monitor,
        ICredentialStore credentials,
        IPairingPrompt prompt)
    {
        _options = options ?? throw new ArgumentNullException(nameof(options));
        _monitor = monitor ?? throw new ArgumentNullException(nameof(monitor));
        ArgumentNullException.ThrowIfNull(credentials);
        ArgumentNullException.ThrowIfNull(prompt);

        _log = options.Log ?? (_ => { });
        _utcNow = options.UtcNow ?? (() => DateTimeOffset.UtcNow);

        _hub = new SyncHub(_log);
        _pairing = new PairingService(
            prompt,
            new LanSyncTokenStore(options.DataDirectory),
            options.PcName,
            options.PairingTimeout,
            _utcNow,
            _log);
        _acks = new AckService(_store, _utcNow);
        _snapshots = new SnapshotBuilder(monitor, credentials, _store, _statuses, _utcNow, _log);
        _server = new LanSyncServer(options, _pairing, _acks, _snapshots, _hub);

        _acks.Acknowledged += OnAlertAcknowledged;
        _pairing.TokenInvalidated += OnTokenInvalidated;
        _monitor.StatusUpdated += OnStatusUpdated;
    }

    /// <summary>配对服务（设置页查列表 / 撤销）。</summary>
    public PairingService Pairing => _pairing;

    public bool IsRunning => _server.IsRunning;

    /// <summary>当前端口：运行中为实际监听端口，未运行为配置端口。</summary>
    public int Port => _server.IsRunning ? _server.ActualPort : _options.Port;

    /// <summary>实际监听地址（如 http://192.168.1.20:8765），未运行为空。</summary>
    public IReadOnlyList<string> ListenEndpoints => _server.ListenEndpoints;

    /// <summary>最近一次启动/改端口失败的用户可读原因（不含任何敏感数据）；成功时清空。</summary>
    public string? LastError { get; private set; }

    /// <summary>当前已鉴权的 WebSocket 连接数。</summary>
    public int OnlineConnectionCount => _hub.ConnectionCount;

    /// <summary>任一端第一次确认警报时触发（android 确认 → App 移除 PC 警报/停提示音；pc 确认 → 仅用于日志去重）。</summary>
    public event EventHandler<SyncAcknowledgedEventArgs>? Acknowledged;

    // ———————————————————————— 生命周期 ————————————————————————

    /// <summary>启动监听。失败返回 false，原因见 <see cref="LastError"/>；不会抛异常。</summary>
    public async Task<bool> StartAsync(CancellationToken ct = default)
    {
        lock (_lifecycleGate)
        {
            if (_disposed)
            {
                LastError = "同步服务已释放。";
                return false;
            }

            if (_server.IsRunning)
            {
                LastError = null;
                return true;
            }

            if (_options.Port == 0)
            {
                if (!_options.AllowLoopback)
                {
                    LastError = "端口未配置。";
                    return false;
                }
            }
            else if (_options.Port < SyncProtocol.MinPort || _options.Port > SyncProtocol.MaxPort)
            {
                LastError = $"端口必须在 {SyncProtocol.MinPort}–{SyncProtocol.MaxPort} 之间。";
                return false;
            }
        }

        LastError = null;
        try
        {
            await _server.StartAsync(ct).ConfigureAwait(false);
            return true;
        }
        catch (Exception ex)
        {
            LastError = DescribeStartError(ex, _options.Port);
            _log($"开启局域网同步失败（{ex.GetType().Name}）：{LastError}");
            return false;
        }
    }

    /// <summary>停止监听（会先广播 pc.shutdown 并关闭 WebSocket）。不会抛异常。</summary>
    public async Task StopAsync()
    {
        try
        {
            await _server.StopAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log($"停止局域网同步服务时出错（{ex.GetType().Name}）。");
        }

        if (_options.AllowLoopback)
        {
            // 仅测试：允许再次以随机端口启动。
            _options.Port = 0;
        }
    }

    /// <summary>
    /// 设置页修改端口：未运行则只记下新端口；运行中则重启监听。
    /// 新端口启动失败会回滚到旧端口并返回 false（LastError 保留新端口的失败原因）。
    /// </summary>
    public async Task<bool> ChangePortAsync(int newPort)
    {
        if (newPort < SyncProtocol.MinPort || newPort > SyncProtocol.MaxPort)
        {
            LastError = $"端口必须在 {SyncProtocol.MinPort}–{SyncProtocol.MaxPort} 之间。";
            return false;
        }

        int oldPort;
        bool running;
        lock (_lifecycleGate)
        {
            oldPort = _options.Port;
            running = _server.IsRunning;
            if (oldPort == newPort)
            {
                LastError = null;
                return true;
            }

            if (!running)
            {
                _options.Port = newPort;
                LastError = null;
                return true;
            }
        }

        await _server.StopAsync().ConfigureAwait(false);
        lock (_lifecycleGate)
        {
            _options.Port = newPort;
        }

        if (await StartAsync().ConfigureAwait(false))
        {
            return true;
        }

        var failure = LastError;
        await _server.StopAsync().ConfigureAwait(false);
        lock (_lifecycleGate)
        {
            _options.Port = oldPort;
        }

        await StartAsync().ConfigureAwait(false);
        LastError = failure;
        return false;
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

        _monitor.StatusUpdated -= OnStatusUpdated;
        _pairing.TokenInvalidated -= OnTokenInvalidated;
        _acks.Acknowledged -= OnAlertAcknowledged;

        try
        {
            await _server.DisposeAsync().ConfigureAwait(false);
        }
        catch (Exception)
        {
            // 忽略释放异常。
        }
    }

    // ———————————————————————— IAlertSyncBridge ————————————————————————

    public string RegisterAlert(SyncAlertKind kind, string deviceId, string title, string detail, DateTimeOffset createdAt)
    {
        var alertId = _store.Register(deviceId, kind, title, detail, createdAt);
        var record = _store.Get(alertId);
        if (record is not null)
        {
            BroadcastAlertRaised(record);
        }

        return alertId;
    }

    public void UpdateAlert(string alertId, SyncAlertKind kind, string title, string detail)
    {
        var updated = _store.Update(alertId, kind, title, detail);
        if (updated is not null)
        {
            BroadcastAlertRaised(updated);
        }
    }

    public void MarkRecovered(string alertId)
    {
        var updated = _store.MarkRecovered(alertId, RecoveredTitle);
        if (updated is not null)
        {
            BroadcastAlertRaised(updated);
        }
    }

    public void AcknowledgeByPc(string alertId)
    {
        _acks.Acknowledge(alertId, AckService.SourcePc);
    }

    public void SyncDevices(IReadOnlyList<Device> devices)
    {
        if (devices is null)
        {
            return;
        }

        var current = new Dictionary<string, Device>(StringComparer.OrdinalIgnoreCase);
        foreach (var device in devices)
        {
            if (device is not null && !string.IsNullOrEmpty(device.Id))
            {
                current[device.Id] = device;
            }
        }

        List<string> removed = new();
        List<Device> added = new();
        List<Device> changed = new();

        lock (_devicesGate)
        {
            foreach (var id in _knownDevices.Keys)
            {
                if (!current.ContainsKey(id))
                {
                    removed.Add(id);
                }
            }

            foreach (var (id, device) in current)
            {
                if (!_knownDevices.TryGetValue(id, out var old))
                {
                    added.Add(device);
                }
                else if (!Equals(old, device))
                {
                    changed.Add(device);
                }
            }

            _knownDevices.Clear();
            foreach (var (id, device) in current)
            {
                _knownDevices[id] = device;
            }
        }

        foreach (var id in removed)
        {
            _statuses.Remove(id);
            _ = _hub.BroadcastAsync(new DeviceRemovedFrame { DeviceId = id });
        }

        foreach (var device in added.Concat(changed))
        {
            var dto = SnapshotBuilder.BuildDeviceDto(device, _statuses.Get(device.Id), _utcNow());
            _ = _hub.BroadcastAsync(new DeviceStateFrame { Device = dto });
        }

        // 访问码可能因新增/删除设备或改凭证而变化：有变化才推 accessCodes 全量帧（不进日志）。
        // 仅设备清单变化时调用（启动、增删改设备），默认关闭同步时也只是读一次 DPAPI 比较，开销可忽略；
        // 这里不按「当前是否有连接」跳过，避免无连接期间访问码变化后缓存变旧、重新连上后漏推变化。
        _ = PublishAccessCodesIfChangedAsync();
    }

    // ———————————————————————— 内部事件 ————————————————————————

    private void OnStatusUpdated(object? sender, PrinterStatus status)
    {
        if (status is null || string.IsNullOrEmpty(status.DeviceId))
        {
            return;
        }

        _statuses.Set(status);

        // 默认关闭同步（或没有安卓端连接）时不做任何 DTO 构造/序列化，保持 PC 既有开销。
        if (_hub.ConnectionCount == 0)
        {
            return;
        }

        Device? device = null;
        foreach (var candidate in _monitor.Devices)
        {
            if (string.Equals(candidate.Id, status.DeviceId, StringComparison.OrdinalIgnoreCase))
            {
                device = candidate;
                break;
            }
        }

        if (device is null)
        {
            return;
        }

        var dto = SnapshotBuilder.BuildDeviceDto(device, status, _utcNow());
        _ = _hub.BroadcastAsync(new DeviceStateFrame { Device = dto });
    }

    private void OnAlertAcknowledged(object? sender, AlertAckedEventArgs e)
    {
        var frame = new AlertAckedFrame
        {
            AlertId = e.AlertId,
            AcknowledgedBy = e.AcknowledgedBy,
            AcknowledgedAt = e.AcknowledgedAt,
        };

        _ = _hub.BroadcastAsync(frame);
        _log($"警报已读：{e.AlertId}（{e.AcknowledgedBy}）。");

        try
        {
            Acknowledged?.Invoke(this, new SyncAcknowledgedEventArgs(e.Record));
        }
        catch (Exception ex)
        {
            _log($"通知界面已读状态时出错（{ex.GetType().Name}）。");
        }
    }

    private void OnTokenInvalidated(object? sender, string deviceId)
    {
        // 撤销或同设备重配：旧令牌的 WebSocket 用 4001 关闭，客户端据此清令牌回到未配对。
        _ = _hub.CloseForDeviceAsync(deviceId, SyncProtocol.CloseUnauthorized, "unauthorized");
    }

    private void BroadcastAlertRaised(SyncAlertRecord record)
    {
        _ = _hub.BroadcastAsync(new AlertRaisedFrame { Alert = record.ToDto() });
    }

    private async Task PublishAccessCodesIfChangedAsync()
    {
        try
        {
            await _accessCodeGate.WaitAsync().ConfigureAwait(false);
            try
            {
                var codes = await _snapshots.BuildAccessCodesAsync().ConfigureAwait(false);
                var current = new Dictionary<string, string>(StringComparer.Ordinal);
                foreach (var (key, value) in codes)
                {
                    current[key] = value;
                }

                bool changed;
                lock (_accessCodeLock)
                {
                    changed = !SameCodes(_lastAccessCodes, current);
                    if (changed)
                    {
                        _lastAccessCodes = current;
                    }
                }

                if (changed)
                {
                    await _hub.BroadcastAsync(new AccessCodesFrame { AccessCodes = current }).ConfigureAwait(false);
                }
            }
            finally
            {
                _accessCodeGate.Release();
            }
        }
        catch (Exception ex)
        {
            // 只记异常类型，绝不输出访问码。
            _log($"推送访问码变化失败（{ex.GetType().Name}）。");
        }
    }

    private static bool SameCodes(Dictionary<string, string> a, Dictionary<string, string> b)
    {
        if (a.Count != b.Count)
        {
            return false;
        }

        foreach (var (key, value) in a)
        {
            if (!b.TryGetValue(key, out var other) || !string.Equals(value, other, StringComparison.Ordinal))
            {
                return false;
            }
        }

        return true;
    }

    private static string DescribeStartError(Exception ex, int port)
    {
        if (ex is InvalidOperationException)
        {
            // 我们自己抛的「没有可用的私有网段 IPv4 地址」等提示，可以直接展示。
            return ex.Message;
        }

        var name = ex.GetType().Name;
        if (ex is IOException or System.Net.Sockets.SocketException
            || name.Contains("AddressInUse", StringComparison.OrdinalIgnoreCase)
            || ex.InnerException is System.Net.Sockets.SocketException)
        {
            return $"无法监听端口 {port}：可能已被其他程序占用，或被系统保留（{name}）。";
        }

        return $"启动失败（{name}）。";
    }
}
