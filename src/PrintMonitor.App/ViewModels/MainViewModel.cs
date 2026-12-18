using System.Collections.ObjectModel;
using System.Windows.Threading;
using PrintMonitor.App.Common;
using PrintMonitor.App.Models;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.App.ViewModels;

/// <summary>主窗口的视图模型：设备列表（任务概况）+ 详情面板 + 运行日志。</summary>
public sealed class MainViewModel : ObservableObject, IDisposable
{
    private const int MaxLogLines = 500;

    private readonly IMonitorService _monitor;
    private readonly ICredentialStore _credentials;
    private readonly StatusTracker _tracker;
    private readonly Dispatcher _dispatcher;
    private readonly LanSyncHost? _sync;
    private bool _disposed;

    private DeviceRowViewModel? _selectedRow;
    private int _segment;

    public MainViewModel(AppServices services, StatusTracker tracker, Dispatcher dispatcher)
    {
        _monitor = services.Monitor;
        _credentials = services.Credentials;
        _tracker = tracker;
        _dispatcher = dispatcher;
        _sync = services.Sync;

        Detail = new DeviceDetailViewModel(services.History, services.Transitions);
        Alerts = new AlertCenter(services.Monitor);
        Alerts.Changed += OnAlertsChanged;
        // 局域网同步默认关闭时也可以先桥接：不同步层不会监听端口，也没有任何外部请求；
        // 开启同步后，异常列表的新增/恢复/已读直接以同一 alertId 进出同步层。
        Alerts.AttachSync(services.Sync);
        // 整体状态（托盘图标/提示）要看异常是否已读：已读的不再算「有异常」。
        _tracker.IsAnomalyAcknowledged = (deviceId, state) => Alerts.IsAcknowledged(deviceId, state);

        _tracker.StatusUpdated += OnStatusUpdated;
        _monitor.Diagnostic += OnDiagnostic;
        _monitor.EventRaised += OnEventRaised;
    }

    public ObservableCollection<DeviceRowViewModel> Rows { get; } = new();

    public ObservableCollection<string> LogLines { get; } = new();

    /// <summary>详情面板（选中设备后才有内容）。</summary>
    public DeviceDetailViewModel Detail { get; }

    /// <summary>异常状态列表（离线 / 打印失败 / 任务取消），点击即已读。</summary>
    public AlertCenter Alerts { get; }

    /// <summary>是否一台设备都没有（用于空状态提示）。</summary>
    public bool IsEmpty => Rows.Count == 0;

    public bool HasSelection => _selectedRow is not null;

    // ---------- 顶部状态胶囊 / 副标题 ----------

    /// <summary>正在打印（含准备中、已暂停）的设备数。</summary>
    public int PrintingCount => Rows.Count(r =>
        r.State is JobState.Preparing or JobState.Printing or JobState.Paused);

    /// <summary>未读且未恢复的异常条数：决定顶部胶囊是否显示「有异常」。</summary>
    public int ActiveAnomalyCount => Alerts.ActiveCount;

    /// <summary>
    /// 顶部胶囊文字：只统计**未读**异常——已读之后不再显示异常，
    /// 回到「N 台打印中 / 全部空闲」。设备行里的实际状态（离线/失败）仍然照实显示。
    /// </summary>
    public string StatusPillText => ActiveAnomalyCount > 0
        ? $"{ActiveAnomalyCount} 条异常"
        : PrintingCount > 0
            ? $"{PrintingCount} 台打印中"
            : "全部空闲";

    /// <summary>胶囊配色分组：success / danger / neutral，由 XAML 里的 DataTrigger 映射到设计令牌。</summary>
    public string StatusTone => ActiveAnomalyCount > 0 ? "danger" : PrintingCount > 0 ? "success" : "neutral";

    /// <summary>大标题下方的副标题。</summary>
    public string DeviceSummaryText => $"{Rows.Count} 台设备 · 局域网直连 · 只读";

    // ---------- 检查器分段控件（0 任务 / 1 历史 / 2 时间线） ----------

    /// <summary>当前选中的分段。默认 0（任务），即原来的默认展示。</summary>
    public int Segment
    {
        get => _segment;
        set
        {
            if (!Set(ref _segment, value))
            {
                return;
            }

            Raise(nameof(IsTaskSegment));
            Raise(nameof(IsHistorySegment));
            Raise(nameof(IsTimelineSegment));
        }
    }

    public bool IsTaskSegment => _segment == 0;

    public bool IsHistorySegment => _segment == 1;

    public bool IsTimelineSegment => _segment == 2;

    /// <summary>状态变化后刷新胶囊与副标题（供窗口在整体状态变化时调用）。</summary>
    public void RefreshSummary() => OnUi(RaiseSummary);

    /// <summary>
    /// 换肤后刷新：行状态色与历史徽章都是代码取的语义画刷，DynamicResource 管不到。
    /// 历史徽章是每次重新读取时新建的，靠重载详情拿到新配色。
    /// </summary>
    public void RefreshTheme()
    {
        OnUi(() =>
        {
            foreach (var row in Rows)
            {
                row.RefreshTheme();
            }

            RaiseSummary();

            // 详情面板进度条颜色也是代码取的语义画刷，换肤后要重新求值。
            Detail.RefreshTheme();
            Alerts.RefreshTheme();

            if (_selectedRow is not null)
            {
                _ = ReloadDetailAsync();
            }
        });
    }

    /// <summary>当前选中的设备行。</summary>
    public DeviceRowViewModel? SelectedRow
    {
        get => _selectedRow;
        set
        {
            if (!Set(ref _selectedRow, value))
            {
                return;
            }

            Raise(nameof(HasSelection));

            if (value is null)
            {
                Detail.Clear();
                return;
            }

            _ = ReloadDetailAsync();
        }
    }

    /// <summary>按当前设备清单重建行（新增/移除/改名设备后调用）。</summary>
    public void RebuildRows()
    {
        OnUi(() =>
        {
            var devices = _monitor.Devices;
            var alive = devices.Select(d => d.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);

            for (var i = Rows.Count - 1; i >= 0; i--)
            {
                if (!alive.Contains(Rows[i].Id))
                {
                    Rows.RemoveAt(i);
                }
            }

            foreach (var device in devices)
            {
                var row = Rows.FirstOrDefault(r => string.Equals(r.Id, device.Id, StringComparison.OrdinalIgnoreCase));
                if (row is null)
                {
                    row = new DeviceRowViewModel(device);
                    Rows.Add(row);
                }
                else
                {
                    row.ApplyDevice(device);
                }

                var status = _tracker.Get(device.Id);
                if (status is not null)
                {
                    row.ApplyStatus(status);
                }
            }

            if (_selectedRow is not null && !Rows.Contains(_selectedRow))
            {
                SelectedRow = null;
            }
            else if (_selectedRow is not null)
            {
                // 改名后详情标题要跟着变。
                Detail.SetDeviceName(_selectedRow.DisplayName);
            }

            Raise(nameof(IsEmpty));
            Raise(nameof(DeviceSummaryText));
            RaiseSummary();

            // 设备增删改后：同步异常列表（删掉已删设备的条目、更新改名后的显示名）。
            Alerts.SyncDevices();
        });
    }

    public void AppendLog(string message)
    {
        OnUi(() =>
        {
            LogLines.Add($"[{DateTime.Now:HH:mm:ss}] {message}");
            while (LogLines.Count > MaxLogLines)
            {
                LogLines.RemoveAt(0);
            }
        });
    }

    public void ClearLog() => OnUi(LogLines.Clear);

    /// <summary>异常条目点一下 = 已读：从异常列表移除，并记一笔日志。</summary>
    public void AcknowledgeAlert(AnomalyAlert alert)
    {
        if (!Alerts.Acknowledge(alert))
        {
            return;
        }

        var text = $"[异常] 已读：{alert.Title} · {alert.Detail}";
        AppendLog(text);
        RunLog.Write(text);
    }

    /// <summary>
    /// 安卓端已读（由 MainWindow 从同步层 Acknowledged 事件转来，已在 UI 线程）：
    /// 从 PC 异常列表移除并写日志；PC 端已读触发的回调因条目已先移除而返回 false（不重复记日志）。
    /// </summary>
    public void HandleRemoteAck(string alertId, string acknowledgedBy)
    {
        OnUi(() =>
        {
            if (_disposed)
            {
                return;
            }

            var removed = Alerts.HandleRemoteAck(alertId, acknowledgedBy);
            if (removed is null)
            {
                return;
            }

            var text = string.Equals(acknowledgedBy, AckService.SourceAndroid, StringComparison.OrdinalIgnoreCase)
                ? $"[异常] 安卓端已读：{removed.Title} · {removed.Detail}"
                : $"[异常] 已读：{removed.Title} · {removed.Detail}";
            AppendLog(text);
            RunLog.Write(text);
        });
    }

    /// <summary>
    /// 提醒弹窗/提示音判定：该设备该类型的警报是否已被确认（弹窗「知道了」或另一端已读）。
    /// 只映射异常类通知（离线/失败/取消）；完成/测试返回 false。
    /// </summary>
    public bool IsAlertAcknowledged(string deviceId, NotificationKind kind)
    {
        AnomalyKind? map = kind switch
        {
            NotificationKind.Offline => AnomalyKind.Offline,
            NotificationKind.Failed => AnomalyKind.Failed,
            NotificationKind.Cancelled => AnomalyKind.Cancelled,
            _ => null,
        };
        return map is not null && Alerts.IsDismissed(deviceId, map.Value);
    }

    /// <summary>
    /// 协议 §7：开启局域网同步时，用户在提醒弹窗点「知道了」= 确认对应警报 →
    /// 标记已读并由同步层广播 alert.acked，让安卓端也停止提示音并移除警报。
    /// 同步未开启时什么都不做（保持 PC 原有行为：弹窗确认只关弹窗，不动异常列表）。
    /// </summary>
    public void AcknowledgeAlertsFromNotification(NotificationKind kind, IReadOnlyList<string> deviceIds)
    {
        if (_sync is not { IsRunning: true } || deviceIds is null || deviceIds.Count == 0)
        {
            return;
        }

        AnomalyKind? map = kind switch
        {
            NotificationKind.Offline => AnomalyKind.Offline,
            NotificationKind.Failed => AnomalyKind.Failed,
            NotificationKind.Cancelled => AnomalyKind.Cancelled,
            _ => null,
        };

        if (map is null)
        {
            return;
        }

        OnUi(() =>
        {
            if (_disposed)
            {
                return;
            }

            var targets = Alerts.Alerts
                .Where(a => a.Kind == map.Value
                            && deviceIds.Any(id => string.Equals(id, a.DeviceId, StringComparison.OrdinalIgnoreCase)))
                .ToList();

            foreach (var alert in targets)
            {
                if (!Alerts.Acknowledge(alert))
                {
                    continue;
                }

                var text = $"[异常] 已读：{alert.Title} · {alert.Detail}";
                AppendLog(text);
                RunLog.Write(text);
            }
        });
    }

    /// <summary>「全部已读」：清空异常列表并记日志。</summary>
    public void AcknowledgeAllAlerts()
    {
        var count = Alerts.AcknowledgeAll();
        if (count == 0)
        {
            return;
        }

        var text = $"[异常] 已读全部（{count} 条）。";
        AppendLog(text);
        RunLog.Write(text);
    }

    /// <summary>改名：只改 DisplayName，凭证不动（secret 传 null）。</summary>
    public async Task RenameDeviceAsync(DeviceRowViewModel row, string newName, CancellationToken ct = default)
    {
        var device = row.Device with { DisplayName = newName };
        await _monitor.AddOrUpdateDeviceAsync(device, secret: null, ct).ConfigureAwait(true);
        AppendLog($"[{newName}] 已改名（原名：{row.DisplayName}）。");
        RebuildRows();
    }

    /// <summary>删除：先停掉监控，再清理已保存的访问码。</summary>
    public async Task DeleteDeviceAsync(DeviceRowViewModel row, CancellationToken ct = default)
    {
        var name = row.DisplayName;
        await _monitor.RemoveDeviceAsync(row.Id, ct).ConfigureAwait(true);
        await _credentials.DeleteAsync(row.Id, ct).ConfigureAwait(true);
        AppendLog($"[{name}] 已删除，监控与访问码已清理。");
        RebuildRows();
    }

    /// <summary>重新读取选中设备的详情。</summary>
    public async Task ReloadDetailAsync()
    {
        var row = _selectedRow;
        if (row is null || _disposed)
        {
            return;
        }

        try
        {
            await Detail.LoadAsync(row.Id, row.DisplayName, row.LastStatus ?? _tracker.Get(row.Id)).ConfigureAwait(true);
        }
        catch (Exception ex)
        {
            AppendLog($"刷新详情失败：{ex.Message}");
        }
    }

    private void OnStatusUpdated(PrinterStatus status)
    {
        OnUi(() =>
        {
            var row = Rows.FirstOrDefault(r => string.Equals(r.Id, status.DeviceId, StringComparison.OrdinalIgnoreCase));
            if (row is null)
            {
                // 设备清单里还没有这行（刚添加），先按清单补齐。
                var device = _monitor.Devices.FirstOrDefault(
                    d => string.Equals(d.Id, status.DeviceId, StringComparison.OrdinalIgnoreCase));
                if (device is null)
                {
                    return;
                }

                row = new DeviceRowViewModel(device);
                Rows.Add(row);
                Raise(nameof(IsEmpty));
                Raise(nameof(DeviceSummaryText));
            }

            row.ApplyStatus(status);
            Alerts.HandleStatus(status);
            RaiseSummary();

            if (ReferenceEquals(row, _selectedRow))
            {
                Detail.ApplyStatus(status);
            }
        });
    }

    private void RaiseSummary()
    {
        Raise(nameof(PrintingCount));
        Raise(nameof(ActiveAnomalyCount));
        Raise(nameof(StatusPillText));
        Raise(nameof(StatusTone));
    }

    /// <summary>
    /// 异常列表变化（新增 / 已读 / 恢复 / 删除设备）：
    /// 刷新顶部胶囊，并让整体状态重算——已读之后托盘图标与提示不能还写着「有异常」。
    /// </summary>
    private void OnAlertsChanged()
    {
        OnUi(() =>
        {
            RaiseSummary();
            _tracker.Recompute();
        });
    }

    private void OnDiagnostic(object? sender, string e)
    {
        AppendLog(e);
        // 诊断里带着离线/失败的真实原因（连接超时、MQTT 握手失败…），异常列表拿它做说明。
        OnUi(() => Alerts.ObserveDiagnostic(e));
    }

    private void OnEventRaised(object? sender, PrinterEvent e)
    {
        var name = NameOf(e.DeviceId);
        var text = e.Kind switch
        {
            PrinterEventKind.Started => $"[{name}] 开始打印",
            PrinterEventKind.Finished => $"[{name}] 打印完成",
            PrinterEventKind.Failed => $"[{name}] 打印失败{(e.Reason is null ? string.Empty : $"：{e.Reason}")}",
            PrinterEventKind.Cancelled => $"[{name}] 任务被取消",
            PrinterEventKind.Paused => $"[{name}] 已暂停",
            PrinterEventKind.Resumed => $"[{name}] 继续打印",
            PrinterEventKind.Offline => $"[{name}] 离线",
            PrinterEventKind.Online => $"[{name}] 恢复在线",
            _ => $"[{name}] {e.Kind}",
        };

        AppendLog(text);

        // 事件可能在监控线程触发：切回 UI 线程，更新异常列表并重读该设备的历史与时间线。
        OnUi(() =>
        {
            Alerts.HandleEvent(e);

            if (_selectedRow is not null
                && string.Equals(_selectedRow.Id, e.DeviceId, StringComparison.OrdinalIgnoreCase))
            {
                _ = ReloadDetailAsync();
            }
        });
    }

    private string NameOf(string deviceId)
    {
        var d = _monitor.Devices.FirstOrDefault(x => string.Equals(x.Id, deviceId, StringComparison.OrdinalIgnoreCase));
        return d?.DisplayName ?? d?.Model ?? deviceId;
    }

    private void OnUi(Action action)
    {
        if (_disposed)
        {
            return;
        }

        if (_dispatcher.HasShutdownStarted || _dispatcher.HasShutdownFinished)
        {
            return;
        }

        if (_dispatcher.CheckAccess())
        {
            action();
        }
        else
        {
            _dispatcher.BeginInvoke(action, DispatcherPriority.Background);
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _tracker.StatusUpdated -= OnStatusUpdated;
        _tracker.IsAnomalyAcknowledged = null;
        Alerts.Changed -= OnAlertsChanged;
        _monitor.Diagnostic -= OnDiagnostic;
        _monitor.EventRaised -= OnEventRaised;
        Alerts.AttachSync(null);
        Detail.Dispose();
    }
}
