using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring;

/// <summary>
/// 单台设备的任务状态机：把适配器上报的 <see cref="PrinterStatus"/> 序列转成 <see cref="PrinterEvent"/>。
///
/// 规则：
/// 1. 只有状态发生变化才产出事件，重复状态不产出。
/// 2. 进入 Printing/Preparing → Started；Printing/Preparing/Paused → Finished 产出 Finished；
///    → Failed 产出 Failed；→ Cancelled 产出 Cancelled；→ Paused 产出 Paused；
///    从 Paused 回到 Printing（或 Preparing）产出 Resumed；
///    Online=false 或 State=Offline 产出 Offline；从 Offline 恢复产出 Online。
/// 3. 只有"前一个状态"属于 {Printing, Preparing, Paused} 时才允许产出 Finished / Failed / Cancelled，
///    从 Idle/Unknown 直接跳到 Finished 不产出（防误报）。
/// 4. 去抖：Finished 需要连续两次确认且两次间隔 ≥ 1 秒才产出；Failed / Cancelled 立即产出。
/// 5. 漏报兜底：构造时 persisted 为 Printing/Preparing/Paused，而第一条状态是 Finished；
///    或第一条状态是 Idle 且 JobKey 与 persisted 的 JobKey 不同 → 产出 Finished（Inferred=true）。
/// 6. 重启不补发：persisted 已是 Finished 且 JobKey 相同，第一条 Finished 不产出事件。
/// 7. 状态变化被确认后 <see cref="Snapshot"/> 反映最新状态（去抖等待期间仍保持旧状态）。
/// 补充 A：首帧就是 Offline 时也产出一次 Offline 事件，否则一直连不上的设备永远不会通知。
/// 补充 B（规则 3 的显式扩展）：断线前 ∈ {Printing, Preparing, Paused}，恢复连接时已是
/// Finished / Failed / Cancelled → 补报对应事件（Inferred=true）；
/// 恢复时是 Idle 且任务标识与断线前不同 → 补报 Finished（Inferred=true）；
/// 断线前不是进行中、或恢复时是 Idle 且任务标识没变 → 不补报。
///
/// 线程安全：<see cref="Update"/> 与 <see cref="Snapshot"/> 需由调用方串行调用（MonitorService 已加锁）。
/// </summary>
public sealed class JobStateMachine
{
    /// <summary>Finished 去抖所需的最小确认间隔。</summary>
    public static readonly TimeSpan DefaultFinishDebounce = TimeSpan.FromSeconds(1);

    private readonly string _deviceId;
    private readonly PersistedJobState? _persisted;
    private readonly TimeSpan _finishDebounce;

    private bool _initialized;
    private JobState _state;
    private string? _jobKey;
    private string? _fileName;
    private DateTimeOffset _updatedAt;

    // Finished 去抖：首次看到 Finished 时只记时间戳，不产出事件。
    private bool _finishPending;
    private DateTimeOffset _finishFirstSeen;
    private JobState _finishFromState;

    // 断线前的最后已知状态与任务标识：用于恢复连接后补报"断线期间结束的任务"。
    // 断线前本身是 Offline/Unknown 时，_offlineFromActive 为 false，记为"无"。
    private bool _offlineFromActive;
    private JobState _offlineFromState = JobState.Unknown;
    private string? _offlineJobKey;

    public JobStateMachine(string deviceId, PersistedJobState? persisted)
        : this(deviceId, persisted, DefaultFinishDebounce)
    {
    }

    /// <param name="finishDebounce">Finished 去抖间隔；仅测试需要改小。</param>
    public JobStateMachine(string deviceId, PersistedJobState? persisted, TimeSpan finishDebounce)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }

        _deviceId = deviceId;
        _persisted = persisted;
        _finishDebounce = finishDebounce < TimeSpan.Zero ? TimeSpan.Zero : finishDebounce;

        _state = persisted?.State ?? JobState.Unknown;
        _jobKey = persisted?.JobKey;
        _fileName = persisted?.FileName;
        _updatedAt = persisted?.UpdatedAt ?? DateTimeOffset.Now;
    }

    /// <summary>当前已确认的状态。</summary>
    public JobState CurrentState => _state;

    /// <summary>当前任务标识。</summary>
    public string? CurrentJobKey => _jobKey;

    /// <summary>Finished 是否正处于去抖等待中（尚未确认）。</summary>
    public bool IsFinishPending => _finishPending;

    /// <summary>当前状态快照，供外部持久化。</summary>
    public PersistedJobState Snapshot() => new()
    {
        DeviceId = _deviceId,
        State = _state,
        JobKey = _jobKey,
        FileName = _fileName,
        UpdatedAt = _updatedAt,
    };

    /// <summary>喂入一条状态，返回本次产出的事件（可能为空）。</summary>
    public IReadOnlyList<PrinterEvent> Update(PrinterStatus status)
    {
        ArgumentNullException.ThrowIfNull(status);

        var events = new List<PrinterEvent>();
        var effective = Effective(status);
        var timestamp = status.Timestamp == default ? DateTimeOffset.Now : status.Timestamp;

        if (!_initialized)
        {
            _initialized = true;
            HandleFirstStatus(status, effective, timestamp, events);
            return events;
        }

        var prev = _state;

        // —— Finished 去抖 ——
        if (effective == JobState.Finished && IsActive(prev))
        {
            if (!_finishPending)
            {
                // 第一次确认：只记录，不产出事件。
                _finishPending = true;
                _finishFirstSeen = timestamp;
                _finishFromState = prev;
                return events;
            }

            if (timestamp - _finishFirstSeen < _finishDebounce)
            {
                // 间隔不够，继续等。
                return events;
            }

            _finishPending = false;
            ApplyState(JobState.Finished, status, timestamp);
            events.Add(NewEvent(
                PrinterEventKind.Finished,
                _finishFromState,
                JobState.Finished,
                status,
                timestamp,
                inferred: false,
                reason: "连续两次确认任务已完成（去抖通过）。"));
            return events;
        }

        // 任何其他状态都会取消尚未确认的 Finished 去抖。
        _finishPending = false;

        if (effective == prev)
        {
            // 重复状态不产出事件。
            return events;
        }

        // 断线前的最后已知状态只在这一拍有效，用完即清。
        var offlineFromActive = false;
        var offlineFromState = JobState.Unknown;
        string? offlineJobKey = null;

        if (effective == JobState.Offline)
        {
            // 进入离线：记下断线前的状态与任务标识。
            _offlineFromActive = IsActive(prev);
            _offlineFromState = prev;
            _offlineJobKey = _jobKey;
        }
        else if (prev == JobState.Offline)
        {
            offlineFromActive = _offlineFromActive;
            offlineFromState = _offlineFromState;
            offlineJobKey = _offlineJobKey;
            _offlineFromActive = false;
            _offlineFromState = JobState.Unknown;
            _offlineJobKey = null;
        }

        ApplyState(effective, status, timestamp);

        if (prev == JobState.Offline && effective != JobState.Offline)
        {
            events.Add(NewEvent(
                PrinterEventKind.Online,
                prev,
                effective,
                status,
                timestamp,
                inferred: false,
                reason: "设备恢复连接。"));

            // 规则 3 的扩展：断线期间结束的任务要补报，否则 WiFi 机型最容易漏报。
            AddAfterOfflineEvents(offlineFromActive, offlineFromState, offlineJobKey, effective, status, timestamp, events);
        }

        switch (effective)
        {
            case JobState.Printing:
            case JobState.Preparing:
                if (prev == JobState.Paused)
                {
                    events.Add(NewEvent(
                        PrinterEventKind.Resumed,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred: false,
                        reason: "任务从暂停恢复。"));
                }
                else if (!IsActive(prev) && !IsSameJobAfterOffline(prev, offlineFromActive, offlineJobKey, status))
                {
                    events.Add(NewEvent(
                        PrinterEventKind.Started,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred: false,
                        reason: "任务开始。"));
                }

                break;

            case JobState.Paused:
                events.Add(NewEvent(
                    PrinterEventKind.Paused,
                    prev,
                    effective,
                    status,
                    timestamp,
                    inferred: false,
                    reason: "任务已暂停。"));
                break;

            case JobState.Finished:
                // 前一个状态不是打印中：按规则 3 不产出事件，只更新状态。
                break;

            case JobState.Failed:
                if (IsActive(prev))
                {
                    events.Add(NewEvent(
                        PrinterEventKind.Failed,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred: false,
                        reason: status.ErrorCode is null ? "任务失败。" : $"任务失败（错误码 {status.ErrorCode}）。"));
                }

                break;

            case JobState.Cancelled:
                if (IsActive(prev))
                {
                    events.Add(NewEvent(
                        PrinterEventKind.Cancelled,
                        prev,
                        effective,
                        status,
                        timestamp,
                        inferred: false,
                        reason: "任务被取消。"));
                }

                break;

            case JobState.Offline:
                events.Add(NewEvent(
                    PrinterEventKind.Offline,
                    prev,
                    effective,
                    status,
                    timestamp,
                    inferred: false,
                    reason: status.ErrorCode is null ? "设备离线。" : $"设备离线（{status.ErrorCode}）。"));
                break;
        }

        return events;
    }

    private void HandleFirstStatus(
        PrinterStatus status,
        JobState effective,
        DateTimeOffset timestamp,
        List<PrinterEvent> events)
    {
        var previous = _persisted?.State ?? JobState.Unknown;

        if (effective == JobState.Offline)
        {
            // 首帧就离线：断线前的最后已知状态取持久化状态。
            _offlineFromActive = IsActive(previous);
            _offlineFromState = previous;
            _offlineJobKey = _persisted?.JobKey ?? _jobKey;
        }

        ApplyState(effective, status, timestamp);

        // 首帧就是离线：从"没有状态"变成"连不上"，必须报一次，否则一直连不上的设备永远不通知。
        if (effective == JobState.Offline)
        {
            events.Add(NewEvent(
                PrinterEventKind.Offline,
                previous,
                JobState.Offline,
                status,
                timestamp,
                inferred: false,
                reason: status.ErrorCode is null ? "首帧即为离线。" : $"首帧即为离线（{status.ErrorCode}）。"));
            return;
        }

        // 规则 6：persisted 已是 Finished 且 JobKey 相同 → 首帧 Finished 不补发（上面的状态更新已经够了）。
        // 规则 5：漏报兜底。
        if (_persisted is not null && IsActive(previous))
        {
            if (effective == JobState.Finished)
            {
                events.Add(NewEvent(
                    PrinterEventKind.Finished,
                    previous,
                    JobState.Finished,
                    status,
                    timestamp,
                    inferred: true,
                    reason: "上次持久化状态为打印中，重启后首帧即为已完成，推断任务已完成（漏报兜底）。"));
                return;
            }

            if (effective == JobState.Idle && !SameJob(_persisted.JobKey, status.JobKey))
            {
                events.Add(NewEvent(
                    PrinterEventKind.Finished,
                    previous,
                    JobState.Idle,
                    status,
                    timestamp,
                    inferred: true,
                    reason: "上次持久化状态为打印中，重启后首帧为空闲且任务标识已变化，推断任务已完成（漏报兜底）。"));
            }
        }
    }

    private void ApplyState(JobState state, PrinterStatus status, DateTimeOffset timestamp)
    {
        _state = state;
        if (!string.IsNullOrEmpty(status.JobKey))
        {
            _jobKey = status.JobKey;
        }

        if (!string.IsNullOrEmpty(status.FileName))
        {
            _fileName = status.FileName;
        }

        _updatedAt = timestamp;
    }

    private static bool IsSameJobAfterOffline(
        JobState prev,
        bool offlineFromActive,
        string? offlineJobKey,
        PrinterStatus status)
    {
        // 断线前就在打印、恢复后还是同一个任务：不重复报 Started。
        return prev == JobState.Offline
               && offlineFromActive
               && SameJob(offlineJobKey, status.JobKey);
    }

    /// <summary>
    /// 断线期间结束的任务补报（规则 3 的显式扩展）：
    /// 断线前 ∈ {Printing, Preparing, Paused}，恢复后为 Finished / Failed / Cancelled → 补报，Inferred=true；
    /// 恢复后为 Idle 且任务标识已变 → 补报 Finished，Inferred=true；
    /// 断线前不是进行中，或恢复后为 Idle 且任务标识没变 → 不补报（保守，避免误报）。
    /// </summary>
    private void AddAfterOfflineEvents(
        bool offlineFromActive,
        JobState offlineFromState,
        string? offlineJobKey,
        JobState effective,
        PrinterStatus status,
        DateTimeOffset timestamp,
        List<PrinterEvent> events)
    {
        if (!offlineFromActive)
        {
            return;
        }

        switch (effective)
        {
            case JobState.Finished:
                events.Add(NewEvent(
                    PrinterEventKind.Finished,
                    offlineFromState,
                    JobState.Finished,
                    status,
                    timestamp,
                    inferred: true,
                    reason: "断线期间完成：断线前任务仍在进行，恢复连接时已结束。"));
                break;

            case JobState.Failed:
                events.Add(NewEvent(
                    PrinterEventKind.Failed,
                    offlineFromState,
                    JobState.Failed,
                    status,
                    timestamp,
                    inferred: true,
                    reason: status.ErrorCode is null
                        ? "断线期间失败：断线前任务仍在进行，恢复连接时已失败。"
                        : $"断线期间失败：断线前任务仍在进行，恢复连接时已失败（错误码 {status.ErrorCode}）。"));
                break;

            case JobState.Cancelled:
                events.Add(NewEvent(
                    PrinterEventKind.Cancelled,
                    offlineFromState,
                    JobState.Cancelled,
                    status,
                    timestamp,
                    inferred: true,
                    reason: "断线期间取消：断线前任务仍在进行，恢复连接时已被取消。"));
                break;

            case JobState.Idle:
                if (!SameJob(offlineJobKey, status.JobKey))
                {
                    events.Add(NewEvent(
                        PrinterEventKind.Finished,
                        offlineFromState,
                        JobState.Idle,
                        status,
                        timestamp,
                        inferred: true,
                        reason: "断线期间结束：断线前任务仍在进行，恢复连接时已空闲且任务标识已变化。"));
                }

                break;
        }
    }

    private PrinterEvent NewEvent(
        PrinterEventKind kind,
        JobState from,
        JobState to,
        PrinterStatus status,
        DateTimeOffset timestamp,
        bool inferred,
        string reason) => new()
    {
        DeviceId = _deviceId,
        Kind = kind,
        FromState = from,
        ToState = to,
        Status = status,
        Timestamp = timestamp,
        Inferred = inferred,
        Reason = reason,
    };

    private static JobState Effective(PrinterStatus status)
        => !status.Online || status.State == JobState.Offline ? JobState.Offline : status.State;

    /// <summary>是否属于"任务进行中"的状态（只有这类状态才允许产出 Finished/Failed/Cancelled）。</summary>
    public static bool IsActive(JobState state)
        => state is JobState.Printing or JobState.Preparing or JobState.Paused;

    private static bool SameJob(string? a, string? b) => string.Equals(a, b, StringComparison.Ordinal);
}
