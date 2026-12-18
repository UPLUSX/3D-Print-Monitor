using System.Collections.ObjectModel;
using PrintMonitor.App.Common;
using PrintMonitor.App.Models;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.App.ViewModels;

/// <summary>
/// 「异常状态」列表：把设备离线、打印失败、任务取消汇总成可点击已读的警报列表。
///
/// 规则：
///   * 同一设备、同一类型的异常合并成一条；新事件会把已有的已恢复条目前置并重新置为未读。
///   * 用户点一下 = 已读 → 从列表移除。如果设备仍处于该异常状态（比如还离线着），
///     记入抑制表，状态刷新不会把它反复加回来；等设备恢复正常后再解除抑制。
///   * 设备离线后恢复在线：条目标「已恢复」（绿色圆点）但保留在列表里，直到用户点掉。
///   * 已读（或已恢复）的异常不算「活跃异常」：顶部胶囊、托盘图标/提示都只看 <see cref="ActiveCount"/>，
///     所以用户点掉之后不会再显示「有异常」。
///   * 事件里的离线原因常常只有一句「设备离线。」，这里会从诊断日志里补上真实原因
///     （连接超时 / MQTT 握手失败 / 连接断开…）。
///   * 所有方法都必须在 UI 线程调用（MainViewModel 已统一切回 Dispatcher）。
/// </summary>
public sealed class AlertCenter : ObservableObject
{
    private static readonly HashSet<string> GenericReasons = new(StringComparer.Ordinal)
    {
        "设备离线", "首帧即为离线", "任务失败", "任务被取消", "任务已取消",
    };

    private static readonly string[] ErrorKeywords =
    {
        "超时", "失败", "断开", "错误", "异常", "无法", "未完成", "拒绝", "重置", "取消",
    };

    private readonly IMonitorService _monitor;

    /// <summary>每台设备最近一条诊断错误（用于离线原因）。</summary>
    private readonly Dictionary<string, string> _lastErrors = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>已读掉、但设备状态还没恢复的「设备|类型」，防止状态刷新把警报又加回来。</summary>
    private readonly HashSet<string> _dismissed = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>局域网同步桥（可为 null：未接入或已解除）。所有调用都吞掉异常，不影响 PC 原有异常列表行为。</summary>
    private IAlertSyncBridge? _sync;

    public AlertCenter(IMonitorService monitor)
    {
        _monitor = monitor;
    }

    /// <summary>
    /// 接入局域网同步（App 启动时由 MainViewModel 调用）：为已有警报分配同步 alertId，
    /// 并把当前设备清单交给同步层。传 null 解除；之后产生的警报/恢复/已读才会进出同步层。
    /// </summary>
    public void AttachSync(IAlertSyncBridge? sync)
    {
        _sync = sync;
        if (sync is null)
        {
            return;
        }

        foreach (var alert in Alerts)
        {
            RegisterWithSync(alert);
        }

        try
        {
            sync.SyncDevices(_monitor.Devices);
        }
        catch (Exception)
        {
            // 同步层故障不影响 PC 异常列表。
        }
    }

    /// <summary>当前异常列表，最新的在最前面。</summary>
    public ObservableCollection<AnomalyAlert> Alerts { get; } = new();

    /// <summary>列表里还有未读条目（含已恢复但没点掉的）。</summary>
    public bool HasAlerts => Alerts.Count > 0;

    /// <summary>未读且仍未恢复的异常条数：只有它决定「有没有异常」（顶部胶囊 / 托盘 / 是否显示红色）。</summary>
    public int ActiveCount
    {
        get
        {
            var count = 0;
            foreach (var alert in Alerts)
            {
                if (!alert.Resolved)
                {
                    count++;
                }
            }

            return count;
        }
    }

    public string CountText => $"{Alerts.Count} 条";

    /// <summary>列表内容或活跃异常数发生变化时触发（始终在 UI 线程）。</summary>
    public event Action? Changed;

    // ---------- 事件入口 ----------

    /// <summary>状态机事件：失败 / 取消 / 离线 → 生成或刷新警报；在线 / 新任务 → 解除恢复状态与抑制。</summary>
    public void HandleEvent(PrinterEvent e)
    {
        var deviceId = e.DeviceId;
        var name = NameOf(deviceId);
        var time = e.Timestamp.LocalDateTime;

        switch (e.Kind)
        {
            case PrinterEventKind.Offline:
                UpsertFromEvent(AnomalyKind.Offline, deviceId, name, e.Status?.FileName,
                    PickReason(e.Reason, ErrorFor(deviceId)), time);
                break;

            case PrinterEventKind.Failed:
                UpsertFromEvent(AnomalyKind.Failed, deviceId, name, e.Status?.FileName,
                    PickReason(e.Reason, ErrorFor(deviceId)), time);
                break;

            case PrinterEventKind.Cancelled:
                UpsertFromEvent(AnomalyKind.Cancelled, deviceId, name, e.Status?.FileName,
                    PickReason(e.Reason, null), time);
                break;

            case PrinterEventKind.Online:
                Resolve(AnomalyKind.Offline, deviceId);
                _dismissed.Remove(Key(deviceId, AnomalyKind.Offline));
                break;

            case PrinterEventKind.Started:
            case PrinterEventKind.Resumed:
            case PrinterEventKind.Finished:
                // 进入新任务 / 任务结束：之前「已读」的失败、取消抑制解除，下次再发生会重新提示。
                _dismissed.Remove(Key(deviceId, AnomalyKind.Failed));
                _dismissed.Remove(Key(deviceId, AnomalyKind.Cancelled));
                break;
        }
    }

    /// <summary>
    /// 状态快照：用于程序启动时已经在离线/失败/取消状态的设备（这种没有边沿事件），
    /// 以及离线恢复（非异常状态）时把离线条目标成已恢复。
    /// </summary>
    public void HandleStatus(PrinterStatus status)
    {
        var deviceId = status.DeviceId;
        var name = NameOf(deviceId);
        var time = status.Timestamp.LocalDateTime;

        switch (status.State)
        {
            case JobState.Offline:
                UpsertFromStatus(AnomalyKind.Offline, deviceId, name, status.FileName, ErrorFor(deviceId), time);
                break;

            case JobState.Failed:
                UpsertFromStatus(AnomalyKind.Failed, deviceId, name, status.FileName, StatusErrorReason(status), time);
                break;

            case JobState.Cancelled:
                UpsertFromStatus(AnomalyKind.Cancelled, deviceId, name, status.FileName, string.Empty, time);
                break;

            default:
                if (status.State != JobState.Unknown)
                {
                    Resolve(AnomalyKind.Offline, deviceId);
                    _dismissed.Remove(Key(deviceId, AnomalyKind.Offline));
                    _dismissed.Remove(Key(deviceId, AnomalyKind.Failed));
                    _dismissed.Remove(Key(deviceId, AnomalyKind.Cancelled));
                }

                break;
        }
    }

    /// <summary>
    /// 从诊断日志里抓每台设备最近一条错误（连接超时、MQTT 握手失败、断开…），
    /// 作为离线警报的原因；如果离线警报已经生成但还没有原因，顺手补上。
    /// </summary>
    public void ObserveDiagnostic(string message)
    {
        if (string.IsNullOrWhiteSpace(message) || !LooksLikeError(message))
        {
            return;
        }

        foreach (var device in _monitor.Devices)
        {
            var diagName = DiagnosticName(device);
            var prefix = "设备 " + diagName;
            if (!message.StartsWith(prefix, StringComparison.Ordinal))
            {
                continue;
            }

            var rest = message.Substring(prefix.Length).TrimStart('：', ':', ' ', '，', ',');
            rest = rest.TrimEnd('。', '.', ' ');
            if (string.IsNullOrWhiteSpace(rest))
            {
                return;
            }

            _lastErrors[device.Id] = rest;

            var alert = Find(AnomalyKind.Offline, device.Id);
            alert?.UpdateMissing(NameOfDevice(device), null, rest);
            if (alert is not null)
            {
                // 离线原因补全：同 alertId 再发一次 alert.raised 更新 detail（Android 按 alertId 原地更新）。
                UpdateSync(alert);
            }

            return;
        }
    }

    // ---------- 已读 ----------

    /// <summary>点一下标为已读：从列表移除；设备还没恢复的话记入抑制表。</summary>
    public bool Acknowledge(AnomalyAlert alert)
    {
        if (alert is null || !Alerts.Remove(alert))
        {
            return false;
        }

        if (!alert.Resolved)
        {
            _dismissed.Add(Key(alert.DeviceId, alert.Kind));
        }

        // PC 端已读 → 同步层标记已读并广播 alert.acked（acknowledgedBy = "pc"）。
        AcknowledgeInSync(alert);
        RaiseListChanged();
        return true;
    }

    /// <summary>全部标为已读，返回清掉的条数。</summary>
    public int AcknowledgeAll()
    {
        if (Alerts.Count == 0)
        {
            return 0;
        }

        var items = Alerts.ToList();
        Alerts.Clear();
        foreach (var alert in items)
        {
            if (!alert.Resolved)
            {
                _dismissed.Add(Key(alert.DeviceId, alert.Kind));
            }
        }

        foreach (var alert in items)
        {
            AcknowledgeInSync(alert);
        }

        RaiseListChanged();
        return items.Count;
    }

    /// <summary>
    /// 另一端（安卓）已读：PC 为权威，收到 ack 后把该条从列表移除并写入抑制表（设备仍异常时不会立刻加回来）。
    /// 返回被移除的条目（供界面记日志）；找不到返回 null（例如 PC 已先读过，属于幂等重复，不算错误）。
    /// </summary>
    public AnomalyAlert? HandleRemoteAck(string alertId, string acknowledgedBy)
    {
        if (string.IsNullOrEmpty(alertId))
        {
            return null;
        }

        AnomalyAlert? target = null;
        foreach (var alert in Alerts)
        {
            if (string.Equals(alert.SyncAlertId, alertId, StringComparison.Ordinal))
            {
                target = alert;
                break;
            }
        }

        if (target is null || !Alerts.Remove(target))
        {
            return null;
        }

        if (!target.Resolved)
        {
            _dismissed.Add(Key(target.DeviceId, target.Kind));
        }

        // 已读后停止提示音/关闭弹窗由界面层（UiNotifier）根据 IsAcknowledged 判定。
        RaiseListChanged();
        return target;
    }

    /// <summary>
    /// 该设备该类型的异常当前是否处于「已读/被移除」的抑制状态（含另一端已读）。
    /// 界面层用它判断提醒弹窗/提示音是否已被确认、可以跳过或停止。
    /// </summary>
    public bool IsDismissed(string deviceId, AnomalyKind kind) => _dismissed.Contains(Key(deviceId, kind));

    /// <summary>
    /// 某台设备的这种异常状态是否已被用户「已读」掉（还在等它恢复）。
    /// 整体状态（托盘图标 / 顶部胶囊）据此判断是否还显示「有异常」。
    /// </summary>
    public bool IsAcknowledged(string deviceId, JobState state)
    {
        AnomalyKind kind;
        switch (state)
        {
            case JobState.Offline:
                kind = AnomalyKind.Offline;
                break;
            case JobState.Failed:
                kind = AnomalyKind.Failed;
                break;
            case JobState.Cancelled:
                kind = AnomalyKind.Cancelled;
                break;
            default:
                return false;
        }

        return _dismissed.Contains(Key(deviceId, kind));
    }

    // ---------- 设备清单变化 / 换肤 ----------

    /// <summary>设备增删改后同步：去掉已删除设备的警报与抑制记录，并更新改名设备的显示名。</summary>
    public void SyncDevices()
    {
        var alive = new Dictionary<string, Device>(StringComparer.OrdinalIgnoreCase);
        foreach (var device in _monitor.Devices)
        {
            alive[device.Id] = device;
        }

        var removed = false;
        var removedAlerts = new List<AnomalyAlert>();
        for (var i = Alerts.Count - 1; i >= 0; i--)
        {
            if (!alive.ContainsKey(Alerts[i].DeviceId))
            {
                removedAlerts.Add(Alerts[i]);
                Alerts.RemoveAt(i);
                removed = true;
            }
        }

        // 设备已删除：PC 端条目被移除，同步层按「PC 已读」归档并广播 alert.acked，避免安卓端残留死设备警报。
        foreach (var alert in removedAlerts)
        {
            AcknowledgeInSync(alert);
        }

        foreach (var alert in Alerts)
        {
            if (alive.TryGetValue(alert.DeviceId, out var device))
            {
                alert.UpdateDeviceName(NameOfDevice(device));
            }
        }

        foreach (var key in _dismissed.ToList())
        {
            var id = key.Split('|')[0];
            if (!alive.ContainsKey(id))
            {
                _dismissed.Remove(key);
            }
        }

        foreach (var id in _lastErrors.Keys.ToList())
        {
            if (!alive.ContainsKey(id))
            {
                _lastErrors.Remove(id);
            }
        }

        // 设备增删改：同步层据此广播 device.removed / device.state / 访问码变化。
        try
        {
            _sync?.SyncDevices(_monitor.Devices);
        }
        catch (Exception)
        {
            // 同步层故障不影响 PC 异常列表。
        }

        if (removed)
        {
            RaiseListChanged();
        }
    }

    /// <summary>换肤后刷新圆点颜色。</summary>
    public void RefreshTheme()
    {
        foreach (var alert in Alerts)
        {
            alert.RefreshTheme();
        }
    }

    // ---------- 局域网同步桥接 ----------

    private static SyncAlertKind SyncKindOf(AnomalyAlert alert)
        => alert.Kind switch
        {
            AnomalyKind.Offline => alert.Resolved ? SyncAlertKind.Recovered : SyncAlertKind.Offline,
            AnomalyKind.Failed => SyncAlertKind.Failed,
            _ => SyncAlertKind.Cancelled,
        };

    private static string SyncTitleOf(AnomalyAlert alert)
        => alert.Kind == AnomalyKind.Offline && alert.Resolved ? LanSyncHost.RecoveredTitle : alert.Title;

    private void RegisterWithSync(AnomalyAlert alert)
    {
        if (_sync is null || alert.SyncAlertId is not null)
        {
            return;
        }

        try
        {
            alert.SyncAlertId = _sync.RegisterAlert(
                SyncKindOf(alert),
                alert.DeviceId,
                SyncTitleOf(alert),
                alert.Detail,
                new DateTimeOffset(alert.Time).ToUniversalTime());
        }
        catch (Exception)
        {
            // 同步层故障不能让异常列表加不进来；PC 原有行为优先。
        }
    }

    private void UpdateSync(AnomalyAlert alert)
    {
        if (_sync is null || alert.SyncAlertId is null)
        {
            return;
        }

        try
        {
            _sync.UpdateAlert(alert.SyncAlertId, SyncKindOf(alert), SyncTitleOf(alert), alert.Detail);
        }
        catch (Exception)
        {
            // 忽略。
        }
    }

    private void MarkRecoveredInSync(AnomalyAlert alert)
    {
        if (_sync is null || alert.SyncAlertId is null)
        {
            return;
        }

        try
        {
            _sync.MarkRecovered(alert.SyncAlertId);
        }
        catch (Exception)
        {
            // 忽略。
        }
    }

    private void AcknowledgeInSync(AnomalyAlert alert)
    {
        if (_sync is null || alert.SyncAlertId is null)
        {
            return;
        }

        try
        {
            _sync.AcknowledgeByPc(alert.SyncAlertId);
        }
        catch (Exception)
        {
            // 忽略。
        }
    }

    // ---------- 内部实现 ----------

    private void UpsertFromEvent(
        AnomalyKind kind, string deviceId, string deviceName, string? fileName, string reason, DateTime time)
    {
        var key = Key(deviceId, kind);
        // 新事件代表新的一次异常：即使之前点过已读/已恢复，也要重新提示。
        _dismissed.Remove(key);

        var existing = Find(kind, deviceId);
        if (existing is null)
        {
            var created = new AnomalyAlert(kind, deviceId, deviceName, fileName, reason, time);
            RegisterWithSync(created);
            Alerts.Insert(0, created);
            RaiseListChanged();
            return;
        }

        existing.Update(deviceName, fileName, reason, time, resolved: false);
        UpdateSync(existing);
        MoveToTop(existing);
        RaiseListChanged();
    }

    private void UpsertFromStatus(
        AnomalyKind kind, string deviceId, string deviceName, string? fileName, string reason, DateTime time)
    {
        var key = Key(deviceId, kind);
        var existing = Find(kind, deviceId);
        if (existing is not null)
        {
            if (!existing.Resolved)
            {
                // 状态刷新很频繁：只补缺失的信息，不动时间，也不挪顺序。
                existing.UpdateMissing(deviceName, fileName, reason);
                UpdateSync(existing);
                return;
            }

            // 之前已恢复、现在又进入同一异常：重新置为未读并置顶（同步层同 alertId 从 Recovered 回到 Offline）。
            existing.Update(deviceName, fileName, reason, time, resolved: false);
            UpdateSync(existing);
            MoveToTop(existing);
            RaiseListChanged();
            return;
        }

        if (_dismissed.Contains(key))
        {
            // 用户已读掉，而设备还在这个异常状态里：不要反复加回来，等它恢复后再解除。
            return;
        }

        var created = new AnomalyAlert(kind, deviceId, deviceName, fileName, reason, time);
        RegisterWithSync(created);
        Alerts.Insert(0, created);
        RaiseListChanged();
    }

    private void Resolve(AnomalyKind kind, string deviceId)
    {
        var changed = false;
        foreach (var alert in Alerts)
        {
            if (alert.Kind == kind && SameDevice(alert.DeviceId, deviceId) && !alert.Resolved)
            {
                alert.SetResolved(true);
                // 恢复在线：同步层把离线警报改成 Recovered（同 alertId 重发 alert.raised，不新增、不响铃）。
                MarkRecoveredInSync(alert);
                changed = true;
            }
        }

        if (changed)
        {
            // 设备恢复了：列表里还留着「已恢复」条目，但它不再是活跃异常，顶部胶囊/托盘要跟着降级。
            RaiseActiveChanged();
        }
    }

    private AnomalyAlert? Find(AnomalyKind kind, string deviceId)
    {
        foreach (var alert in Alerts)
        {
            if (alert.Kind == kind && SameDevice(alert.DeviceId, deviceId))
            {
                return alert;
            }
        }

        return null;
    }

    private void MoveToTop(AnomalyAlert alert)
    {
        var index = Alerts.IndexOf(alert);
        if (index > 0)
        {
            Alerts.Move(index, 0);
        }
    }

    private void RaiseListChanged()
    {
        Raise(nameof(HasAlerts));
        Raise(nameof(CountText));
        RaiseActiveChanged();
    }

    private void RaiseActiveChanged()
    {
        Raise(nameof(ActiveCount));
        Changed?.Invoke();
    }

    private string NameOf(string deviceId)
    {
        foreach (var device in _monitor.Devices)
        {
            if (SameDevice(device.Id, deviceId))
            {
                return NameOfDevice(device);
            }
        }

        return deviceId;
    }

    private string ErrorFor(string deviceId)
        => _lastErrors.TryGetValue(deviceId, out var error) ? error : string.Empty;

    /// <summary>失败状态的错误码：厂商码（HMS_…）加点说明，否则退回诊断错误。</summary>
    private string StatusErrorReason(PrinterStatus status)
    {
        var code = status.ErrorCode;
        if (!string.IsNullOrWhiteSpace(code))
        {
            return code.Contains('：') || code.Contains(':') || code.Contains("失败", StringComparison.Ordinal)
                ? NormalizeReason(code)
                : $"错误码 {code.Trim()}";
        }

        return ErrorFor(status.DeviceId);
    }

    /// <summary>事件原因优先，事件里只有「任务失败。」这类空话时改用诊断日志里的错误。</summary>
    private static string PickReason(string? eventReason, string? lastError)
    {
        var normalized = NormalizeReason(eventReason);
        return normalized.Length > 0 ? normalized : NormalizeReason(lastError);
    }

    /// <summary>
    /// 把状态机给出的原因整理成适合列表展示的一行：
    /// 「设备离线（连接失败：xxx）。」→「连接失败：xxx」；「任务失败（错误码 X）。」→「错误码 X」；
    /// 「设备离线。」「任务失败。」这类没有信息量的一律丢掉。
    /// </summary>
    private static string NormalizeReason(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return string.Empty;
        }

        var text = raw.Trim().TrimEnd('。', '.', '，', ',', ' ', '；', ';');

        text = Unwrap(text, "设备离线（");
        text = Unwrap(text, "任务失败（");

        return GenericReasons.Contains(text) ? string.Empty : text;
    }

    private static string Unwrap(string text, string prefix)
    {
        if (text.StartsWith(prefix, StringComparison.Ordinal) && text.EndsWith("）", StringComparison.Ordinal))
        {
            return text.Substring(prefix.Length, text.Length - prefix.Length - 1).Trim();
        }

        return text;
    }

    private static bool LooksLikeError(string message)
    {
        foreach (var keyword in ErrorKeywords)
        {
            if (message.Contains(keyword, StringComparison.Ordinal))
            {
                return true;
            }
        }

        return false;
    }

    private static string Key(string deviceId, AnomalyKind kind) => $"{deviceId}|{(int)kind}";

    private static bool SameDevice(string a, string b) => string.Equals(a, b, StringComparison.OrdinalIgnoreCase);

    /// <summary>界面显示名：与主窗口设备行保持一致（DisplayName → Model → Id）。</summary>
    private static string NameOfDevice(Device device)
    {
        if (!string.IsNullOrWhiteSpace(device.DisplayName))
        {
            return device.DisplayName!;
        }

        return !string.IsNullOrWhiteSpace(device.Model) ? device.Model! : device.Id;
    }

    /// <summary>监控诊断日志里的设备名：MonitorService 用的是 DisplayName ?? Id。</summary>
    private static string DiagnosticName(Device device)
        => string.IsNullOrWhiteSpace(device.DisplayName) ? device.Id : device.DisplayName!;
}
