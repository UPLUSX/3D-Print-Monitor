using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>
/// 模拟的监控总控：不连任何真实设备，按时间表推进状态并产出事件与通知。
/// 只用于 --sim 验证界面流程，不代表真实协议行为。
/// </summary>
public sealed class SimulatedMonitorService : IMonitorService
{
    private readonly IDeviceRegistry _registry;
    private readonly ICredentialStore _credentials;
    private readonly INotifier _notifier;
    private readonly SimulatedOptions _options;
    private readonly ITaskHistoryStore? _history;
    private readonly IStateTransitionLog? _transitions;

    private readonly object _gate = new();
    private readonly List<Device> _devices = new();
    private readonly Dictionary<string, SimJob> _jobs = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>每台设备上一次状态变化的时刻，用来算「上一状态持续了多少秒」。</summary>
    private readonly Dictionary<string, DateTimeOffset> _lastTransitionAt = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>每台设备当前任务的开始时间与任务键。</summary>
    private readonly Dictionary<string, (string Key, DateTimeOffset StartedAt, string? FileName)> _taskKeys =
        new(StringComparer.OrdinalIgnoreCase);

    private CancellationTokenSource? _cts;
    private Task? _loop;
    private DateTimeOffset _startedAt;
    private int _jobCounter;

    public SimulatedMonitorService(
        IDeviceRegistry registry,
        ICredentialStore credentials,
        INotifier notifier,
        SimulatedOptions options,
        ITaskHistoryStore? history = null,
        IStateTransitionLog? transitions = null)
    {
        _registry = registry;
        _credentials = credentials;
        _notifier = notifier;
        _options = options;
        _history = history;
        _transitions = transitions;
    }

    public IReadOnlyList<Device> Devices
    {
        get
        {
            lock (_gate)
            {
                return _devices.ToList();
            }
        }
    }

    public event EventHandler<PrinterStatus>? StatusUpdated;

    public event EventHandler<PrinterEvent>? EventRaised;

    public event EventHandler<string>? Diagnostic;

    public async Task StartAsync(CancellationToken ct = default)
    {
        var loaded = await _registry.LoadAsync(ct).ConfigureAwait(false);
        lock (_gate)
        {
            _devices.Clear();
            _devices.AddRange(loaded);
        }

        if (loaded.Count == 0)
        {
            var seed = CreateSeedDevices();
            lock (_gate)
            {
                _devices.AddRange(seed);
            }

            await _registry.SaveAsync(seed, ct).ConfigureAwait(false);
            Diag($"模拟模式：设备清单为空，已写入 {seed.Count} 台模拟设备。");
        }

        _startedAt = DateTimeOffset.Now;
        AssignRoles();
        await SeedHistoryAsync(ct).ConfigureAwait(false);

        _cts = new CancellationTokenSource();
        _loop = Task.Run(() => RunAsync(_cts.Token), CancellationToken.None);
        Diag($"模拟监控已启动，共 {_devices.Count} 台设备。");
    }

    public async Task StopAsync()
    {
        if (_cts is null)
        {
            return;
        }

        try
        {
            _cts.Cancel();
            if (_loop is not null)
            {
                await _loop.ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // 正常取消。
        }
        finally
        {
            _cts.Dispose();
            _cts = null;
            _loop = null;
        }

        Diag("模拟监控已停止。");
    }

    public async Task AddOrUpdateDeviceAsync(Device device, string? secret = null, CancellationToken ct = default)
    {
        lock (_gate)
        {
            var idx = _devices.FindIndex(d => string.Equals(d.Id, device.Id, StringComparison.OrdinalIgnoreCase));
            if (idx >= 0)
            {
                _devices[idx] = device;
            }
            else
            {
                _devices.Add(device);
            }

            if (!_jobs.ContainsKey(device.Id))
            {
                _jobs[device.Id] = new SimJob { DeviceId = device.Id, State = JobState.Idle };
            }
        }

        if (!string.IsNullOrEmpty(secret))
        {
            await _credentials.SetAsync(device.Id, secret, ct).ConfigureAwait(false);
        }

        Diag($"已加入设备：{device.DisplayName ?? device.Model ?? device.Id}（{device.Host}）");
        PublishStatus(device.Id);
    }

    public async Task RemoveDeviceAsync(string deviceId, CancellationToken ct = default)
    {
        lock (_gate)
        {
            _devices.RemoveAll(d => string.Equals(d.Id, deviceId, StringComparison.OrdinalIgnoreCase));
            _jobs.Remove(deviceId);
            _taskKeys.Remove(deviceId);
            _lastTransitionAt.Remove(deviceId);
        }

        await _credentials.DeleteAsync(deviceId, ct).ConfigureAwait(false);
        var rest = Devices;
        await _registry.SaveAsync(rest, ct).ConfigureAwait(false);
        Diag($"已移除设备：{deviceId}");
    }

    public Task<PrinterStatus?> TestDeviceAsync(
        Device device,
        string? secret,
        TimeSpan timeout,
        CancellationToken ct = default)
    {
        Diag($"测试连接：{device.DisplayName ?? device.Id}（模拟，始终成功）");
        return Task.FromResult<PrinterStatus?>(new PrinterStatus
        {
            DeviceId = device.Id,
            Online = true,
            State = JobState.Idle,
            NozzleTemp = 26,
            BedTemp = 24,
            Timestamp = DateTimeOffset.Now,
        });
    }

    public async Task ReloadAsync(CancellationToken ct = default)
    {
        var loaded = await _registry.LoadAsync(ct).ConfigureAwait(false);
        lock (_gate)
        {
            _devices.Clear();
            _devices.AddRange(loaded);
        }

        AssignRoles();
        Diag("已重新加载设备清单。");
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync().ConfigureAwait(false);
    }

    private static List<Device> CreateSeedDevices() => new()
    {
        new Device
        {
            Id = "AA:BB:CC:00:00:01",
            Brand = Brands.Bambu,
            Model = "X1 Carbon",
            Serial = "01P00A000000001",
            DisplayName = "X1C 书房",
            Host = "192.168.88.201",
            Port = 8883,
        },
        new Device
        {
            Id = "AA:BB:CC:00:00:03",
            Brand = Brands.Creality,
            Model = "K2 Pro",
            DisplayName = "K2 Pro 车间",
            Host = "192.168.88.203",
            Port = 9999,
        },
        new Device
        {
            Id = "AA:BB:CC:00:00:04",
            Brand = Brands.Snapmaker,
            Model = "U1",
            DisplayName = "U1 阳台",
            Host = "192.168.88.204",
            Port = 7125,
        },
        new Device
        {
            Id = "AA:BB:CC:00:00:05",
            Brand = Brands.Bambu,
            Model = "A1 mini",
            Serial = "03900D000000001",
            DisplayName = "A1 mini 客厅",
            Host = "192.168.88.205",
            Port = 8883,
        },
    };

    private enum Role
    {
        Idle,
        Finish,
        Fail,
        Offline,
    }

    private sealed class SimJob
    {
        public string DeviceId { get; set; } = string.Empty;

        public JobState State { get; set; } = JobState.Idle;

        public Role Script { get; set; } = Role.Idle;

        public string? FileName { get; set; }

        public string? JobKey { get; set; }

        public double Progress { get; set; }

        public double Nozzle { get; set; } = 26;

        public double Bed { get; set; } = 24;

        public int TotalMinutes { get; set; } = 120;

        public bool Online { get; set; } = true;

        public bool FinishedOnce { get; set; }

        /// <summary>离线剧本只演一次，避免反复弹气泡。</summary>
        public bool OfflineDone { get; set; }

        /// <summary>进入完成态的时刻，用于"完成后停留几秒再回空闲"。</summary>
        public double FinishedAtElapsed { get; set; }
    }

    private void AssignRoles()
    {
        List<Device> snapshot;
        lock (_gate)
        {
            snapshot = _devices.ToList();
            foreach (var d in snapshot)
            {
                if (!_jobs.ContainsKey(d.Id))
                {
                    _jobs[d.Id] = new SimJob { DeviceId = d.Id, State = JobState.Idle };
                }
            }

            foreach (var job in _jobs.Values)
            {
                job.Script = Role.Idle;
            }
        }

        var index = 0;
        void Take(Role role)
        {
            if (index >= snapshot.Count)
            {
                return;
            }

            var id = snapshot[index++].Id;
            lock (_gate)
            {
                _jobs[id].Script = role;
            }
        }

        Take(Role.Finish);
        if (_options.MultiFinish)
        {
            Take(Role.Finish);
        }

        if (_options.FailureAfterSeconds > 0)
        {
            Take(Role.Fail);
        }

        if (_options.OfflineAfterSeconds > 0)
        {
            Take(Role.Offline);
        }
    }

    private async Task RunAsync(CancellationToken ct)
    {
        var delay = TimeSpan.FromMilliseconds(Math.Max(200, _options.TickMilliseconds));
        var finishedThisRound = new List<string>();

        while (!ct.IsCancellationRequested)
        {
            try
            {
                await Task.Delay(delay, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }

            var elapsed = (DateTimeOffset.Now - _startedAt).TotalSeconds;
            finishedThisRound.Clear();

            List<string> ids;
            lock (_gate)
            {
                ids = _jobs.Keys.ToList();
            }

            foreach (var id in ids)
            {
                SimJob? job;
                lock (_gate)
                {
                    if (!_jobs.TryGetValue(id, out job))
                    {
                        continue;
                    }
                }

                Step(id, job, elapsed, finishedThisRound);
            }

            if (finishedThisRound.Count > 0)
            {
                await NotifyAsync(NotificationKind.Finished, finishedThisRound).ConfigureAwait(false);
            }
        }
    }

    private void Step(string id, SimJob job, double elapsed, List<string> finished)
    {
        switch (job.Script)
        {
            case Role.Finish:
                StepFinish(id, job, elapsed, finished);
                break;
            case Role.Fail:
                StepFail(id, job, elapsed);
                break;
            case Role.Offline:
                StepOffline(id, job, elapsed);
                break;
            default:
                if (job.State != JobState.Idle)
                {
                    job.State = JobState.Idle;
                    job.FileName = null;
                    job.Progress = 0;
                }

                break;
        }

        PublishStatus(id);
    }

    private void StepFinish(string id, SimJob job, double elapsed, List<string> finished)
    {
        var total = Math.Max(3, _options.FinishAfterSeconds);
        if (job.FinishedOnce && !_options.Loop)
        {
            if (job.State != JobState.Idle)
            {
                job.State = JobState.Idle;
                job.FileName = null;
                job.Progress = 0;
            }

            return;
        }

        if (job.State is JobState.Idle or JobState.Unknown)
        {
            StartJob(job);
            Diag($"[{NameOf(id)}] 开始打印：{job.FileName}");
            RaiseEvent(id, PrinterEventKind.Started, JobState.Idle, JobState.Printing, job);
            return;
        }

        if (job.State == JobState.Finished)
        {
            // 完成后停留 5 秒再回到空闲。
            if (elapsed - job.FinishedAtElapsed >= 5)
            {
                job.State = JobState.Idle;
                job.FileName = null;
                job.Progress = 0;
            }

            return;
        }

        if (job.State != JobState.Printing)
        {
            return;
        }

        var percent = Math.Clamp(elapsed / total * 100.0, 0, 100);
        job.Progress = percent;
        job.Nozzle = 215 + (Math.Sin(elapsed) * 1.5);
        job.Bed = 60 + (Math.Sin(elapsed / 2) * 0.8);

        if (percent >= 100)
        {
            job.State = JobState.Finished;
            job.Progress = 100;
            job.FinishedOnce = true;
            job.FinishedAtElapsed = elapsed;
            job.Nozzle = 60;
            job.Bed = 45;
            RaiseEvent(id, PrinterEventKind.Finished, JobState.Printing, JobState.Finished, job);
            finished.Add(id);
            Diag($"[{NameOf(id)}] 打印完成：{job.FileName}");
        }
    }

    private void StepFail(string id, SimJob job, double elapsed)
    {
        var total = _options.FailureAfterSeconds;
        if (total <= 0)
        {
            return;
        }

        if (job.State is JobState.Idle or JobState.Unknown)
        {
            if (elapsed >= Math.Max(0, total - 6))
            {
                StartJob(job);
                RaiseEvent(id, PrinterEventKind.Started, JobState.Idle, JobState.Printing, job);
            }

            return;
        }

        if (job.State == JobState.Printing)
        {
            job.Progress = Math.Clamp(elapsed / Math.Max(1, total) * 60.0, 0, 60);
            job.Nozzle = 220;
            job.Bed = 60;
            if (elapsed >= total)
            {
                job.State = JobState.Failed;
                RaiseEvent(id, PrinterEventKind.Failed, JobState.Printing, JobState.Failed, job, "模拟：喷嘴堵头（HMS_0300_0100）");
                Diag($"[{NameOf(id)}] 打印失败：{job.FileName}");
                _ = NotifyAsync(NotificationKind.Failed, new List<string> { id });
            }
        }
    }

    private void StepOffline(string id, SimJob job, double elapsed)
    {
        var total = _options.OfflineAfterSeconds;
        if (total <= 0)
        {
            return;
        }

        if (job.Online)
        {
            // 只离线一次：恢复在线后不再反复掉线（OfflineDone 保持 true）。
            if (job.OfflineDone || elapsed < total)
            {
                return;
            }

            job.Online = false;
            job.OfflineDone = true;
            var from = job.State;
            job.State = JobState.Offline;
            RaiseEvent(id, PrinterEventKind.Offline, from, JobState.Offline, job, "模拟：连接断开");
            Diag($"[{NameOf(id)}] 离线");
            _ = NotifyAsync(NotificationKind.Offline, new List<string> { id });
            return;
        }

        // 离线 20 秒后恢复在线（用来验证「已恢复」状态与异常列表）。
        if (elapsed >= total + 20)
        {
            job.Online = true;
            job.State = JobState.Idle;
            RaiseEvent(id, PrinterEventKind.Online, JobState.Offline, JobState.Idle, job);
            Diag($"[{NameOf(id)}] 恢复在线");
        }
    }

    private void StartJob(SimJob job)
    {
        _jobCounter++;
        job.State = JobState.Printing;
        job.Progress = 0;
        job.JobKey = $"sim-{_jobCounter}";
        job.FileName = _jobCounter % 2 == 0 ? "benchy_v2.3mf" : "cable_clip_x4.3mf";
        job.TotalMinutes = 120;
        job.Nozzle = 215;
        job.Bed = 60;
    }

    private void RaiseEvent(string id, PrinterEventKind kind, JobState from, JobState to, SimJob job, string? reason = null)
    {
        var status = BuildStatus(id, job);
        EventRaised?.Invoke(this, new PrinterEvent
        {
            DeviceId = id,
            Kind = kind,
            FromState = from,
            ToState = to,
            Status = status,
            Reason = reason,
        });

        RecordTransition(id, from, to, job);
        RecordTask(id, kind, job, status);
    }

    /// <summary>把一次状态变化写进时间线，并算出上一状态持续了多少秒。</summary>
    private void RecordTransition(string id, JobState from, JobState to, SimJob job)
    {
        var now = DateTimeOffset.Now;

        double? previousSeconds = null;
        lock (_gate)
        {
            if (_lastTransitionAt.TryGetValue(id, out var last))
            {
                previousSeconds = Math.Max(0, (now - last).TotalSeconds);
            }

            _lastTransitionAt[id] = now;
        }

        if (_transitions is null)
        {
            return;
        }

        try
        {
            _transitions.AppendAsync(new StateTransition
            {
                DeviceId = id,
                FromState = from,
                ToState = to,
                At = now,
                PreviousStateSeconds = previousSeconds,
                FileName = job.FileName,
            }).GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            Diag($"写入状态变化失败：{ex.Message}");
        }
    }

    /// <summary>把任务的开始与结束写进任务记录。</summary>
    private void RecordTask(string id, PrinterEventKind kind, SimJob job, PrinterStatus status)
    {
        if (_history is null)
        {
            return;
        }

        // 离线/上线不是任务节点，不写任务记录。
        if (kind is PrinterEventKind.Offline or PrinterEventKind.Online)
        {
            return;
        }

        var now = DateTimeOffset.Now;
        string key;
        DateTimeOffset startedAt;
        string? fileName;

        lock (_gate)
        {
            if (!_taskKeys.TryGetValue(id, out var current))
            {
                // 没有起点时（异常路径）按当前时间补一条。
                current = (job.JobKey ?? $"sim-{_jobCounter}", now, job.FileName);
            }

            key = current.Key;
            startedAt = current.StartedAt;
            fileName = job.FileName ?? current.FileName;

            if (kind is PrinterEventKind.Finished or PrinterEventKind.Failed or PrinterEventKind.Cancelled)
            {
                _taskKeys.Remove(id);
            }
            else
            {
                _taskKeys[id] = (key, startedAt, fileName);
            }
        }

        var outcome = kind switch
        {
            PrinterEventKind.Finished => TaskOutcome.Finished,
            PrinterEventKind.Failed => TaskOutcome.Failed,
            PrinterEventKind.Cancelled => TaskOutcome.Cancelled,
            _ => TaskOutcome.Running,
        };

        try
        {
            _history.AppendOrUpdateAsync(new TaskRecord
            {
                DeviceId = id,
                TaskKey = key,
                FileName = fileName,
                StartedAt = startedAt,
                EndedAt = outcome == TaskOutcome.Running ? null : now,
                Outcome = outcome,
                ProgressPercent = status.ProgressPercent,
                Layer = status.Layer,
                TotalLayers = status.TotalLayers,
                ErrorCode = status.ErrorCode,
            }).GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            Diag($"写入任务记录失败：{ex.Message}");
        }
    }

    /// <summary>预置几条历史记录和时间线，方便在界面上一眼看到详情面板的效果。</summary>
    private async Task SeedHistoryAsync(CancellationToken ct)
    {
        if (_history is null && _transitions is null)
        {
            return;
        }

        var now = DateTimeOffset.Now;
        foreach (var device in Devices)
        {
            var t0 = now.AddMinutes(-95);
            var t1 = now.AddMinutes(-40);
            var t2 = now.AddMinutes(-35);

            if (_history is not null)
            {
                await _history.AppendOrUpdateAsync(new TaskRecord
                {
                    DeviceId = device.Id,
                    TaskKey = $"seed-{device.Id}-1",
                    FileName = "demo_bracket_v1.3mf",
                    StartedAt = t0,
                    EndedAt = t1,
                    Outcome = TaskOutcome.Finished,
                    ProgressPercent = 100,
                    Layer = 300,
                    TotalLayers = 300,
                }, ct).ConfigureAwait(false);

                await _history.AppendOrUpdateAsync(new TaskRecord
                {
                    DeviceId = device.Id,
                    TaskKey = $"seed-{device.Id}-2",
                    FileName = "spool_holder.3mf",
                    StartedAt = t1.AddMinutes(1),
                    EndedAt = t2,
                    Outcome = TaskOutcome.Cancelled,
                    ProgressPercent = 12.5,
                    Layer = 38,
                    TotalLayers = 300,
                }, ct).ConfigureAwait(false);
            }

            if (_transitions is not null)
            {
                await _transitions.AppendAsync(new StateTransition
                {
                    DeviceId = device.Id,
                    FromState = JobState.Idle,
                    ToState = JobState.Printing,
                    At = t0,
                    PreviousStateSeconds = null,
                    FileName = "demo_bracket_v1.3mf",
                }, ct).ConfigureAwait(false);

                await _transitions.AppendAsync(new StateTransition
                {
                    DeviceId = device.Id,
                    FromState = JobState.Printing,
                    ToState = JobState.Finished,
                    At = t1,
                    PreviousStateSeconds = (t1 - t0).TotalSeconds,
                    FileName = "demo_bracket_v1.3mf",
                }, ct).ConfigureAwait(false);

                await _transitions.AppendAsync(new StateTransition
                {
                    DeviceId = device.Id,
                    FromState = JobState.Finished,
                    ToState = JobState.Idle,
                    At = t1.AddSeconds(42),
                    PreviousStateSeconds = 42,
                    FileName = "demo_bracket_v1.3mf",
                }, ct).ConfigureAwait(false);
            }

            lock (_gate)
            {
                _lastTransitionAt[device.Id] = t1.AddSeconds(42);
            }
        }
    }

    private void PublishStatus(string id)
    {
        SimJob? job;
        lock (_gate)
        {
            _jobs.TryGetValue(id, out job);
        }

        if (job is null)
        {
            return;
        }

        StatusUpdated?.Invoke(this, BuildStatus(id, job));
    }

    private PrinterStatus BuildStatus(string id, SimJob job)
    {
        int? remaining = null;
        if (job.State == JobState.Printing)
        {
            remaining = (int)Math.Max(0, Math.Round(job.TotalMinutes * (100 - job.Progress) / 100.0));
        }

        return new PrinterStatus
        {
            DeviceId = id,
            Online = job.Online,
            State = job.State,
            ProgressPercent = job.State is JobState.Printing or JobState.Finished or JobState.Paused or JobState.Failed
                ? job.Progress
                : null,
            RemainingMinutes = remaining,
            ElapsedSeconds = job.State == JobState.Printing ? (int)(job.Progress * 72) : null,
            Layer = job.State == JobState.Printing ? (int)(job.Progress * 3) : null,
            TotalLayers = 300,
            FileName = job.FileName,
            NozzleTemp = Math.Round(job.Nozzle, 1),
            BedTemp = Math.Round(job.Bed, 1),
            ErrorCode = job.State == JobState.Failed ? "HMS_0300_0100" : null,
            JobKey = job.JobKey,
            Timestamp = DateTimeOffset.Now,
        };
    }

    private async Task NotifyAsync(NotificationKind kind, List<string> deviceIds)
    {
        var names = deviceIds.Select(NameOf).ToList();
        var (title, body) = kind switch
        {
            NotificationKind.Finished when names.Count > 1 => ("多台打印机已完成", $"共 {names.Count} 台打印完成：{string.Join("、", names)}"),
            NotificationKind.Finished => ("打印完成", $"{names[0]} 的任务已完成。"),
            NotificationKind.Failed => ("打印失败", $"{names[0]} 的任务异常中止，请检查机器。"),
            NotificationKind.Offline => ("设备离线", $"{names[0]} 连接断开。"),
            _ => ("打印监控", string.Join("、", names)),
        };

        try
        {
            await _notifier.ShowAsync(new Notification
            {
                Kind = kind,
                Title = title,
                Body = body,
                DeviceIds = deviceIds,
            }).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            Diag($"发送通知失败：{ex.Message}");
        }
    }

    private string NameOf(string deviceId)
    {
        lock (_gate)
        {
            var d = _devices.FirstOrDefault(x => string.Equals(x.Id, deviceId, StringComparison.OrdinalIgnoreCase));
            return d?.DisplayName ?? d?.Model ?? deviceId;
        }
    }

    private void Diag(string message)
        => Diagnostic?.Invoke(this, $"[模拟] {message}");
}
