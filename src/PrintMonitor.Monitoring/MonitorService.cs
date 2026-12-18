using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring;

/// <summary>
/// 监控总控：每台 Enabled 的设备一个适配器 + 一个状态机，
/// 状态机事件 → <see cref="NotificationAggregator"/> → <see cref="INotifier"/>。
/// 单台设备的异常只影响它自己。
/// </summary>
public sealed class MonitorService : IMonitorService
{
    private readonly IDeviceRegistry _registry;
    private readonly ICredentialStore _credentials;
    private readonly IStateStore _states;
    private readonly IAdapterFactory _factory;
    private readonly NotificationAggregator _aggregator;
    private readonly ITaskHistoryStore? _history;
    private readonly IStateTransitionLog? _transitions;

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly Dictionary<string, DeviceRuntime> _runtimes = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _devicesLock = new();

    // 任务记录与状态时间线的写入串成一条后台链：保证先后顺序，且绝不阻塞监控主流程。
    private readonly object _writeLock = new();
    private Task _writeChain = Task.CompletedTask;

    private List<Device> _devices = new();

    private CancellationTokenSource? _shutdown;
    private bool _started;
    private bool _disposed;

    /// <summary>查"是否存在进行中的记录"时最多回看多少条（与存储的单设备上限一致）。</summary>
    private const int HistoryLookupCount = 100;

    public MonitorService(
        IDeviceRegistry registry,
        ICredentialStore credentials,
        IStateStore states,
        IAdapterFactory factory,
        INotifier notifier)
        : this(registry, credentials, states, factory, notifier, null, null, null)
    {
    }

    /// <param name="aggregationWindow">通知聚合窗口；传 null 用默认 3 秒。</param>
    public MonitorService(
        IDeviceRegistry registry,
        ICredentialStore credentials,
        IStateStore states,
        IAdapterFactory factory,
        INotifier notifier,
        TimeSpan? aggregationWindow)
        : this(registry, credentials, states, factory, notifier, aggregationWindow, null, null)
    {
    }

    /// <param name="aggregationWindow">通知聚合窗口；传 null 用默认 3 秒。</param>
    /// <param name="history">任务记录存储；传 null 时不写任务记录。</param>
    /// <param name="transitions">状态变化日志；传 null 时不写状态时间线。</param>
    public MonitorService(
        IDeviceRegistry registry,
        ICredentialStore credentials,
        IStateStore states,
        IAdapterFactory factory,
        INotifier notifier,
        TimeSpan? aggregationWindow = null,
        ITaskHistoryStore? history = null,
        IStateTransitionLog? transitions = null)
    {
        _registry = registry ?? throw new ArgumentNullException(nameof(registry));
        _credentials = credentials ?? throw new ArgumentNullException(nameof(credentials));
        _states = states ?? throw new ArgumentNullException(nameof(states));
        _factory = factory ?? throw new ArgumentNullException(nameof(factory));
        ArgumentNullException.ThrowIfNull(notifier);

        _history = history;
        _transitions = transitions;

        _aggregator = new NotificationAggregator(
            notifier,
            aggregationWindow,
            displayNameResolver: ResolveDisplayName,
            onError: message => RaiseDiagnostic(message));
    }

    /// <summary>聚合器（测试里可以直接 Flush）。</summary>
    public NotificationAggregator Aggregator => _aggregator;

    public IReadOnlyList<Device> Devices
    {
        get
        {
            lock (_devicesLock)
            {
                return _devices.ToArray();
            }
        }
    }

    public event EventHandler<PrinterStatus>? StatusUpdated;

    public event EventHandler<PrinterEvent>? EventRaised;

    public event EventHandler<string>? Diagnostic;

    public async Task StartAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_started || _disposed)
            {
                return;
            }

            _started = true;
            _shutdown = new CancellationTokenSource();

            var devices = await _registry.LoadAsync(ct).ConfigureAwait(false);
            SetDevices(devices);
            RaiseDiagnostic($"已加载 {devices.Count} 台设备，开始监控。");

            foreach (var device in devices)
            {
                await StartDeviceCoreAsync(device, ct).ConfigureAwait(false);
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task StopAsync()
    {
        await _gate.WaitAsync().ConfigureAwait(false);
        try
        {
            if (!_started)
            {
                return;
            }

            _started = false;
            foreach (var id in _runtimes.Keys.ToArray())
            {
                await StopDeviceCoreAsync(id).ConfigureAwait(false);
            }

            try
            {
                _shutdown?.Cancel();
            }
            catch (Exception)
            {
                // 忽略。
            }

            _shutdown?.Dispose();
            _shutdown = null;

            await _aggregator.FlushAsync().ConfigureAwait(false);

            try
            {
                // 最后一次完成事件也要落盘；最多等 5 秒，超时不影响停止。
                await FlushHistoryWritesAsync().WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"等待任务记录写入时出错：{SafeMessage(ex)}");
            }

            RaiseDiagnostic("监控已停止。");
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task AddOrUpdateDeviceAsync(Device device, string? secret = null, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(device);
        if (string.IsNullOrWhiteSpace(device.Id))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(device));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var devices = (await _registry.LoadAsync(ct).ConfigureAwait(false)).ToList();
            var index = devices.FindIndex(d => string.Equals(d.Id, device.Id, StringComparison.OrdinalIgnoreCase));
            if (index >= 0)
            {
                devices[index] = device;
            }
            else
            {
                devices.Add(device);
            }

            await _registry.SaveAsync(devices, ct).ConfigureAwait(false);

            if (secret is not null)
            {
                // secret 为 null 表示"不改动已有凭证"；传空串表示清空。
                await _credentials.SetAsync(device.Id, secret.Length == 0 ? null : secret, ct).ConfigureAwait(false);
            }

            SetDevices(devices);
            RaiseDiagnostic($"已保存设备 {NameOf(device)}。");

            if (_started)
            {
                await StopDeviceCoreAsync(device.Id).ConfigureAwait(false);
                await StartDeviceCoreAsync(device, ct).ConfigureAwait(false);
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task RemoveDeviceAsync(string deviceId, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var devices = (await _registry.LoadAsync(ct).ConfigureAwait(false))
                .Where(d => !string.Equals(d.Id, deviceId, StringComparison.OrdinalIgnoreCase))
                .ToList();

            await _registry.SaveAsync(devices, ct).ConfigureAwait(false);

            try
            {
                await _credentials.DeleteAsync(deviceId, ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"删除设备凭证失败：{SafeMessage(ex)}");
            }

            try
            {
                // 抹掉持久化状态，避免设备重新加回来时被"漏报兜底"误报一次完成。
                await _states.SaveAsync(
                    new PersistedJobState { DeviceId = deviceId, State = JobState.Unknown },
                    ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"清理设备状态失败：{SafeMessage(ex)}");
            }

            SetDevices(devices);
            await StopDeviceCoreAsync(deviceId).ConfigureAwait(false);
            RaiseDiagnostic($"已移除设备 {deviceId}。");
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<PrinterStatus?> TestDeviceAsync(
        Device device,
        string? secret,
        TimeSpan timeout,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(device);

        string? effectiveSecret = secret;
        if (effectiveSecret is null)
        {
            try
            {
                effectiveSecret = await _credentials.GetAsync(device.Id, ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"读取设备凭证失败：{SafeMessage(ex)}");
            }
        }

        IPrinterAdapter? adapter = null;
        try
        {
            adapter = _factory.Create(device, effectiveSecret);
            if (adapter is null)
            {
                RaiseDiagnostic($"测试连接 {NameOf(device)} 失败：适配器工厂没有返回适配器。");
                return null;
            }

            var first = new TaskCompletionSource<PrinterStatus>(TaskCreationOptions.RunContinuationsAsynchronously);
            void Handler(object? sender, PrinterStatus status)
            {
                if (status is not null)
                {
                    first.TrySetResult(status);
                }
            }

            adapter.StatusChanged += Handler;
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                var startTask = adapter.StartAsync(cts.Token);
                ObserveFailure(startTask);

                var startDelay = Task.Delay(timeout, ct);
                ObserveFailure(startDelay);

                var winner = await Task.WhenAny(startTask, startDelay).ConfigureAwait(false);
                if (winner != startTask)
                {
                    RaiseDiagnostic($"测试连接 {NameOf(device)} 超时。");
                    return null;
                }

                await startTask.ConfigureAwait(false);

                var frameDelay = Task.Delay(timeout, ct);
                ObserveFailure(frameDelay);

                var frame = await Task.WhenAny(first.Task, frameDelay).ConfigureAwait(false);
                if (frame != first.Task)
                {
                    RaiseDiagnostic($"测试连接 {NameOf(device)} 超时（未收到状态）。");
                    return null;
                }

                var status = await first.Task.ConfigureAwait(false);
                RaiseDiagnostic($"测试连接 {NameOf(device)} 成功：{DescribeStatus(status)}");
                return status;
            }
            finally
            {
                adapter.StatusChanged -= Handler;
            }
        }
        catch (OperationCanceledException)
        {
            RaiseDiagnostic($"测试连接 {NameOf(device)} 已取消。");
            return null;
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"测试连接 {NameOf(device)} 失败：{SafeMessage(ex, effectiveSecret)}");
            return null;
        }
        finally
        {
            if (adapter is not null)
            {
                try
                {
                    await adapter.StopAsync().ConfigureAwait(false);
                }
                catch (Exception)
                {
                    // 忽略。
                }

                try
                {
                    await adapter.DisposeAsync().ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    RaiseDiagnostic($"释放测试适配器失败：{SafeMessage(ex, effectiveSecret)}");
                }
            }
        }
    }

    public async Task ReloadAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var devices = await _registry.LoadAsync(ct).ConfigureAwait(false);
            SetDevices(devices);

            if (!_started)
            {
                RaiseDiagnostic($"已重新加载 {devices.Count} 台设备（监控未启动）。");
                return;
            }

            // 清单里已经没有了 / 被停用的：停掉。
            foreach (var id in _runtimes.Keys.ToArray())
            {
                var stillThere = devices.Any(
                    d => d.Enabled && string.Equals(d.Id, id, StringComparison.OrdinalIgnoreCase));
                if (!stillThere)
                {
                    await StopDeviceCoreAsync(id).ConfigureAwait(false);
                }
            }

            // 新增的 / 配置变了的：重启。
            foreach (var device in devices)
            {
                if (!device.Enabled)
                {
                    continue;
                }

                if (_runtimes.TryGetValue(device.Id, out var runtime) && runtime.Device == device)
                {
                    continue;
                }

                await StopDeviceCoreAsync(device.Id).ConfigureAwait(false);
                await StartDeviceCoreAsync(device, ct).ConfigureAwait(false);
            }

            RaiseDiagnostic($"已重新加载 {devices.Count} 台设备。");
        }
        finally
        {
            _gate.Release();
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;

        try
        {
            await StopAsync().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"停止监控时出错：{SafeMessage(ex)}");
        }

        await _aggregator.DisposeAsync().ConfigureAwait(false);
        _gate.Dispose();
    }

    // ———————————————————————— 设备运行时 ————————————————————————

    private async Task StartDeviceCoreAsync(Device device, CancellationToken ct)
    {
        var runtime = new DeviceRuntime(device);
        _runtimes[device.Id] = runtime;

        if (!device.Enabled)
        {
            RaiseDiagnostic($"设备 {NameOf(device)} 已停用，跳过连接。");
            return;
        }

        string? secret = null;
        try
        {
            secret = await _credentials.GetAsync(device.Id, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"读取设备 {NameOf(device)} 的凭证失败：{SafeMessage(ex)}");
        }

        if (string.Equals(device.Brand, Brands.Bambu, StringComparison.OrdinalIgnoreCase)
            && string.IsNullOrEmpty(secret))
        {
            RaiseDiagnostic($"设备 {NameOf(device)}（拓竹）没有配置访问码，已跳过连接；请在设备设置里填写访问码。");
            return;
        }

        PersistedJobState? persisted = null;
        try
        {
            persisted = await _states.GetAsync(device.Id, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"读取设备 {NameOf(device)} 的上次状态失败：{SafeMessage(ex)}");
        }

        // 状态机先建好：后面创建适配器或连接失败时要靠它产出 Offline 事件。
        runtime.Machine = new JobStateMachine(device.Id, persisted);

        IPrinterAdapter? adapter;
        try
        {
            adapter = _factory.Create(device, secret);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"创建设备 {NameOf(device)} 的适配器失败：{SafeMessage(ex, secret)}");
            FeedOffline(runtime, $"创建适配器失败：{SafeMessage(ex, secret)}");
            return;
        }

        if (adapter is null)
        {
            RaiseDiagnostic($"设备 {NameOf(device)} 没有可用的适配器，已跳过。");
            return;
        }

        runtime.Secret = secret;
        runtime.Adapter = adapter;

        adapter.StatusChanged += (_, status) => OnStatusChanged(runtime, status);
        adapter.ErrorOccurred += (_, message) => OnAdapterError(runtime, message);

        var linked = CancellationTokenSource.CreateLinkedTokenSource(
            _shutdown?.Token ?? CancellationToken.None);
        runtime.Cts = linked;
        runtime.RunTask = Task.Run(() => RunDeviceAsync(runtime, adapter, linked.Token), CancellationToken.None);
    }

    private async Task RunDeviceAsync(DeviceRuntime runtime, IPrinterAdapter adapter, CancellationToken ct)
    {
        try
        {
            await adapter.StartAsync(ct).ConfigureAwait(false);
            if (!ct.IsCancellationRequested && !runtime.Stopped)
            {
                RaiseDiagnostic($"设备 {NameOf(runtime.Device)} 已连接。");
            }
        }
        catch (OperationCanceledException)
        {
            // 正常停止。
        }
        catch (Exception ex)
        {
            if (runtime.Stopped || ct.IsCancellationRequested)
            {
                return;
            }

            RaiseDiagnostic($"设备 {NameOf(runtime.Device)} 连接失败：{SafeMessage(ex, runtime.Secret)}");
            FeedOffline(runtime, $"连接失败：{SafeMessage(ex, runtime.Secret)}");
        }
    }

    private async Task StopDeviceCoreAsync(string deviceId)
    {
        if (!_runtimes.TryGetValue(deviceId, out var runtime))
        {
            return;
        }

        _runtimes.Remove(deviceId);
        runtime.Stopped = true;

        try
        {
            runtime.Cts?.Cancel();
        }
        catch (Exception)
        {
            // 忽略。
        }

        var adapter = runtime.Adapter;
        runtime.Adapter = null;

        if (adapter is not null)
        {
            try
            {
                await adapter.StopAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"停止设备 {NameOf(runtime.Device)} 的适配器出错：{SafeMessage(ex, runtime.Secret)}");
            }

            try
            {
                await adapter.DisposeAsync().ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"释放设备 {NameOf(runtime.Device)} 的适配器出错：{SafeMessage(ex, runtime.Secret)}");
            }
        }

        if (runtime.RunTask is not null)
        {
            try
            {
                await runtime.RunTask.WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 超时或异常都不影响主流程。
            }
        }

        try
        {
            runtime.Cts?.Dispose();
        }
        catch (Exception)
        {
            // 忽略。
        }

        runtime.Cts = null;
        runtime.RunTask = null;
        runtime.Machine = null;
    }

    private void OnStatusChanged(DeviceRuntime runtime, PrinterStatus? status)
    {
        if (runtime.Stopped || status is null)
        {
            return;
        }

        try
        {
            List<PrinterEvent> events;
            StateTransition? transition;
            bool ensureRunning;
            lock (runtime.SyncRoot)
            {
                if (runtime.Machine is null)
                {
                    return;
                }

                events = runtime.Machine.Update(status).ToList();
                transition = TrackTransition(runtime, status);
                ensureRunning = TryMarkEnsureRunning(runtime, status);
            }

            try
            {
                StatusUpdated?.Invoke(this, status);
            }
            catch (Exception ex)
            {
                RaiseDiagnostic($"界面更新状态时出错：{SafeMessage(ex)}");
            }

            if (transition is not null)
            {
                var pending = transition;
                EnqueueWrite(() => _transitions!.AppendAsync(pending), "状态时间线");
            }

            if (ensureRunning)
            {
                // 程序启动或重连后才第一次看到这个任务：补一条"进行中"记录，
                // 否则界面拿不到当前任务，结束时的补录也会变成零耗时。
                var snapshot = status;
                EnqueueWrite(() => EnsureRunningRecordAsync(runtime.Device.Id, snapshot), "任务记录");
            }

            foreach (var printerEvent in events)
            {
                HandleEvent(runtime, printerEvent);
            }

            _ = PersistAsync(runtime);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"处理设备 {NameOf(runtime.Device)} 的状态时出错：{SafeMessage(ex, runtime.Secret)}");
        }
    }

    private void OnAdapterError(DeviceRuntime runtime, string? message)
    {
        if (runtime.Stopped)
        {
            return;
        }

        RaiseDiagnostic($"设备 {NameOf(runtime.Device)}：{SafeMessage(message, runtime.Secret)}");
    }

    private void HandleEvent(DeviceRuntime runtime, PrinterEvent printerEvent)
    {
        try
        {
            EventRaised?.Invoke(this, printerEvent);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"界面处理事件时出错：{SafeMessage(ex)}");
        }

        RaiseDiagnostic($"[{NameOf(runtime.Device)}] {DescribeEvent(printerEvent)}");

        try
        {
            _aggregator.Handle(printerEvent);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"聚合通知时出错：{SafeMessage(ex)}");
        }

        EnqueueTaskRecord(printerEvent);
    }

    // ———————————————————————— 状态时间线与任务记录 ————————————————————————

    /// <summary>
    /// 记录"上一次看到的原始 JobState"与"上一次变化的时间"。
    /// 原始 JobState 与上次不同就产出一条 <see cref="StateTransition"/>；
    /// PreviousStateSeconds 用状态自带的时间戳相减得到，不用墙上时钟，避免时钟跳变。
    /// 首个状态 PreviousStateSeconds 为 null。调用方需持有 runtime.SyncRoot。
    /// </summary>
    private StateTransition? TrackTransition(DeviceRuntime runtime, PrinterStatus status)
    {
        if (_transitions is null)
        {
            return null;
        }

        var at = status.Timestamp == default ? DateTimeOffset.Now : status.Timestamp;
        var raw = status.State;

        if (runtime.LastRawState is not { } previous)
        {
            runtime.LastRawState = raw;
            runtime.LastRawStateAt = at;
            return new StateTransition
            {
                DeviceId = runtime.Device.Id,
                FromState = JobState.Unknown,
                ToState = raw,
                At = at,
                PreviousStateSeconds = null,
                FileName = status.FileName,
            };
        }

        if (previous == raw)
        {
            // 状态没变：不追加。
            return null;
        }

        var since = runtime.LastRawStateAt ?? at;
        runtime.LastRawState = raw;
        runtime.LastRawStateAt = at;

        double? seconds = null;
        var elapsed = (at - since).TotalSeconds;
        if (elapsed >= 0)
        {
            seconds = elapsed;
        }

        return new StateTransition
        {
            DeviceId = runtime.Device.Id,
            FromState = previous,
            ToState = raw,
            At = at,
            PreviousStateSeconds = seconds,
            FileName = status.FileName,
        };
    }

    /// <summary>把状态机事件转成任务记录写入（后台执行，不阻塞主流程）。</summary>
    private void EnqueueTaskRecord(PrinterEvent printerEvent)
    {
        if (_history is null)
        {
            return;
        }

        var outcome = printerEvent.Kind switch
        {
            PrinterEventKind.Started => (TaskOutcome?)TaskOutcome.Running,
            PrinterEventKind.Finished => TaskOutcome.Finished,
            PrinterEventKind.Failed => TaskOutcome.Failed,
            PrinterEventKind.Cancelled => TaskOutcome.Cancelled,
            _ => null,
        };

        if (outcome is null)
        {
            return;
        }

        var status = printerEvent.Status;
        var taskKey = status?.JobKey;
        if (string.IsNullOrEmpty(taskKey))
        {
            // 没有任务标识就无法去重，只写状态时间线。
            return;
        }

        var deviceId = printerEvent.DeviceId;
        var eventAt = printerEvent.Timestamp == default ? DateTimeOffset.Now : printerEvent.Timestamp;
        var fileName = status?.FileName;
        var kind = outcome.Value;

        EnqueueWrite(
            () => WriteTaskRecordAsync(deviceId, taskKey!, fileName, eventAt, kind, printerEvent.Inferred, status),
            "任务记录");
    }

    private async Task WriteTaskRecordAsync(
        string deviceId,
        string taskKey,
        string? fileName,
        DateTimeOffset eventAt,
        TaskOutcome outcome,
        bool inferred,
        PrinterStatus? status)
    {
        var history = _history!;

        if (outcome == TaskOutcome.Running)
        {
            // 新任务开始：把该设备遗留的"进行中"记录收敛掉（重启/断线后 TaskKey 变了，旧记录匹配不到结束事件）。
            await CloseStaleRunningAsync(deviceId, taskKey, eventAt).ConfigureAwait(false);
            await history.AppendOrUpdateAsync(new TaskRecord
            {
                DeviceId = deviceId,
                TaskKey = taskKey,
                FileName = fileName,
                StartedAt = eventAt,
                EndedAt = null,
                Outcome = TaskOutcome.Running,
                Inferred = inferred,
            }).ConfigureAwait(false);
            return;
        }

        // 结束事件：找同 DeviceId + TaskKey 的进行中记录，有就覆盖更新，没有就补一条。
        var existing = await history.GetRecentAsync(deviceId, HistoryLookupCount).ConfigureAwait(false);
        var running = existing.FirstOrDefault(
            r => string.Equals(r.TaskKey, taskKey, StringComparison.Ordinal)
                 && r.Outcome == TaskOutcome.Running);

        if (running is null)
        {
            // 结束事件对不上任何"进行中"记录：把该设备遗留下来、永远关不掉的旧记录收敛为"未记录结束"。
            await CloseStaleRunningAsync(deviceId, taskKey, eventAt).ConfigureAwait(false);
        }

        var record = running is null
            ? new TaskRecord
            {
                DeviceId = deviceId,
                TaskKey = taskKey,
                FileName = fileName,
                StartedAt = BackComputeStart(eventAt, status?.ElapsedSeconds),
                EndedAt = eventAt,
                Outcome = outcome,
                ProgressPercent = status?.ProgressPercent,
                Layer = status?.Layer,
                TotalLayers = status?.TotalLayers,
                ErrorCode = status?.ErrorCode,
                Inferred = true,
            }
            : new TaskRecord
            {
                DeviceId = deviceId,
                TaskKey = taskKey,
                FileName = string.IsNullOrEmpty(fileName) ? running.FileName : fileName,
                StartedAt = running.StartedAt,
                EndedAt = eventAt,
                Outcome = outcome,
                ProgressPercent = status?.ProgressPercent,
                Layer = status?.Layer,
                TotalLayers = status?.TotalLayers,
                ErrorCode = status?.ErrorCode,
                Inferred = inferred,
            };

        await history.AppendOrUpdateAsync(record).ConfigureAwait(false);
    }

    /// <summary>有已打印时长就反推开始时间，否则退回给定时间。</summary>
    private static DateTimeOffset BackComputeStart(DateTimeOffset at, int? elapsedSeconds)
        => elapsedSeconds is > 0 ? at.AddSeconds(-elapsedSeconds.Value) : at;

    /// <summary>
    /// 首次观测到某任务处于打印中、且还没为它补过记录时返回 true（同一个任务只返回一次）。
    /// 调用方需持有 runtime.SyncRoot。
    /// </summary>
    private bool TryMarkEnsureRunning(DeviceRuntime runtime, PrinterStatus status)
    {
        if (_history is null)
        {
            return false;
        }

        if (status.State != JobState.Printing && status.State != JobState.Preparing)
        {
            return false;
        }

        var key = status.JobKey;
        if (string.IsNullOrEmpty(key) || string.Equals(runtime.LastEnsuredTaskKey, key, StringComparison.Ordinal))
        {
            return false;
        }

        runtime.LastEnsuredTaskKey = key;
        return true;
    }

    /// <summary>为"程序中途才看到"的任务补一条进行中记录；已有同键记录则跳过补录，但仍会收敛旧记录。</summary>
    private async Task EnsureRunningRecordAsync(string deviceId, PrinterStatus status)
    {
        var history = _history!;
        var taskKey = status.JobKey!;

        var at = status.Timestamp == default ? DateTimeOffset.Now : status.Timestamp;
        var startAt = BackComputeStart(at, status.ElapsedSeconds);

        // 无论当前任务是否已有记录，都先收敛该设备遗留的旧"进行中"记录。
        // 典型场景：程序重启后当前任务的记录还在，但之前几次重启遗留的记录永远关不掉。
        await CloseStaleRunningAsync(deviceId, taskKey, startAt).ConfigureAwait(false);

        var existing = await history.GetRecentAsync(deviceId, HistoryLookupCount).ConfigureAwait(false);
        if (existing.Any(r => string.Equals(r.TaskKey, taskKey, StringComparison.Ordinal)))
        {
            return;
        }

        await history.AppendOrUpdateAsync(new TaskRecord
        {
            DeviceId = deviceId,
            TaskKey = taskKey,
            FileName = status.FileName,
            StartedAt = startAt,
            EndedAt = null,
            Outcome = TaskOutcome.Running,
            Inferred = true,
        }).ConfigureAwait(false);
    }

    /// <summary>
    /// 同一设备只保留一条"进行中"记录：把除 <paramref name="keepTaskKey"/> 之外的 Running
    /// 收敛为 <see cref="TaskOutcome.Interrupted"/>（结束时间取新任务开始时间）。
    /// 程序重启或断线后适配器会重新生成 TaskKey，结束事件匹配不到旧记录，旧记录会永远显示"进行中"。
    /// </summary>
    private async Task CloseStaleRunningAsync(string deviceId, string keepTaskKey, DateTimeOffset endedAt)
    {
        var history = _history!;
        var recent = await history.GetRecentAsync(deviceId, HistoryLookupCount).ConfigureAwait(false);

        foreach (var record in recent)
        {
            if (record.Outcome != TaskOutcome.Running)
            {
                continue;
            }

            if (string.Equals(record.TaskKey, keepTaskKey, StringComparison.Ordinal))
            {
                continue;
            }

            // 时钟倒退时不要让结束时间早于开始时间。
            var closeAt = endedAt < record.StartedAt ? record.StartedAt : endedAt;
            await history.AppendOrUpdateAsync(record with
            {
                Outcome = TaskOutcome.Interrupted,
                EndedAt = closeAt,
            }).ConfigureAwait(false);
        }
    }

    /// <summary>把一次写入排进后台链：顺序执行、失败只记日志、绝不阻塞调用方。</summary>
    private void EnqueueWrite(Func<Task> work, string description)
    {
        lock (_writeLock)
        {
            _writeChain = _writeChain.ContinueWith(
                _ => RunWriteAsync(work, description),
                CancellationToken.None,
                TaskContinuationOptions.None,
                TaskScheduler.Default);
        }
    }

    private async Task RunWriteAsync(Func<Task> work, string description)
    {
        try
        {
            await work().ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"写入{description}失败：{SafeMessage(ex)}");
        }
    }

    /// <summary>等待所有已排队的任务记录与状态时间线写入完成（测试与优雅退出用）。</summary>
    public async Task FlushHistoryWritesAsync()
    {
        while (true)
        {
            Task pending;
            lock (_writeLock)
            {
                pending = _writeChain;
            }

            await pending.ConfigureAwait(false);

            lock (_writeLock)
            {
                if (ReferenceEquals(pending, _writeChain))
                {
                    return;
                }
            }
        }
    }

    private async Task PersistAsync(DeviceRuntime runtime)
    {
        try
        {
            PersistedJobState snapshot;
            lock (runtime.SyncRoot)
            {
                if (runtime.Machine is null)
                {
                    return;
                }

                snapshot = runtime.Machine.Snapshot();
            }

            await _states.SaveAsync(snapshot).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            RaiseDiagnostic($"保存设备 {NameOf(runtime.Device)} 的状态失败：{SafeMessage(ex)}");
        }
    }

    /// <summary>把"连不上/出错"统一转成一条 Offline 状态喂给状态机，让离线通知照常走。</summary>
    private void FeedOffline(DeviceRuntime runtime, string reason)
    {
        var status = new PrinterStatus
        {
            DeviceId = runtime.Device.Id,
            Online = false,
            State = JobState.Offline,
            ErrorCode = reason,
            Timestamp = DateTimeOffset.Now,
        };

        OnStatusChanged(runtime, status);
    }

    // ———————————————————————— 辅助 ————————————————————————

    private void SetDevices(IReadOnlyList<Device> devices)
    {
        lock (_devicesLock)
        {
            _devices = devices.ToList();
        }
    }

    private string ResolveDisplayName(string deviceId)
    {
        lock (_devicesLock)
        {
            foreach (var device in _devices)
            {
                if (string.Equals(device.Id, deviceId, StringComparison.OrdinalIgnoreCase))
                {
                    return NameOf(device);
                }
            }
        }

        return deviceId;
    }

    private static string NameOf(Device device)
        => string.IsNullOrWhiteSpace(device.DisplayName) ? device.Id : device.DisplayName!;

    private void RaiseDiagnostic(string message)
    {
        try
        {
            Diagnostic?.Invoke(this, message);
        }
        catch (Exception)
        {
            // 日志订阅者出错不影响主流程。
        }
    }

    /// <summary>把异常消息里的凭证抹掉，避免明文凭证进日志。</summary>
    private static string SafeMessage(Exception ex, string? secret = null)
        => SafeMessage(ex.Message, secret);

    private static string SafeMessage(string? message, string? secret = null)
    {
        var text = string.IsNullOrWhiteSpace(message) ? "未知错误" : message!;
        if (!string.IsNullOrEmpty(secret))
        {
            text = text.Replace(secret!, "***", StringComparison.Ordinal);
        }

        return text;
    }

    private static string DescribeStatus(PrinterStatus status)
        => status.Online
            ? $"在线，状态 {status.State}"
              + (status.ProgressPercent is { } p ? $"，进度 {p:0.#}%" : string.Empty)
            : "离线";

    private static string DescribeEvent(PrinterEvent printerEvent)
    {
        var inferred = printerEvent.Inferred ? "（推断）" : string.Empty;
        return printerEvent.Kind switch
        {
            PrinterEventKind.Started => "任务开始",
            PrinterEventKind.Finished => $"任务完成{inferred}",
            PrinterEventKind.Failed => "任务失败",
            PrinterEventKind.Cancelled => "任务已取消",
            PrinterEventKind.Paused => "任务已暂停",
            PrinterEventKind.Resumed => "任务恢复",
            PrinterEventKind.Offline => "设备离线",
            PrinterEventKind.Online => "设备恢复在线",
            _ => printerEvent.Kind.ToString(),
        };
    }

    private static void ObserveFailure(Task task)
        => _ = task.ContinueWith(
            t => _ = t.Exception,
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);

    private sealed class DeviceRuntime
    {
        public DeviceRuntime(Device device) => Device = device;

        public Device Device { get; }

        public object SyncRoot { get; } = new();

        public IPrinterAdapter? Adapter { get; set; }

        public JobStateMachine? Machine { get; set; }

        public CancellationTokenSource? Cts { get; set; }

        public Task? RunTask { get; set; }

        public string? Secret { get; set; }

        /// <summary>上一次看到的原始 JobState（状态时间线用）；null 表示还没收到过状态。</summary>
        public JobState? LastRawState { get; set; }

        /// <summary>上一次原始 JobState 变化的时间（取状态自带的时间戳）。</summary>
        public DateTimeOffset? LastRawStateAt { get; set; }

        /// <summary>已经补过"进行中"记录的任务标识，避免同一任务重复补录。</summary>
        public string? LastEnsuredTaskKey { get; set; }

        public volatile bool Stopped;
    }
}
