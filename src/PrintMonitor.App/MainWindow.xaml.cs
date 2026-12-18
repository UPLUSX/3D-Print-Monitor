using System.Collections.Specialized;
using System.Windows;
using PrintMonitor.App.Models;
using PrintMonitor.App.Services;
using PrintMonitor.App.ViewModels;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.App;

/// <summary>主窗口：设备列表（任务概况）+ 详情面板 + 运行日志。点右上角关闭 = 最小化到托盘，不退出程序。</summary>
public partial class MainWindow : Window
{
    private readonly AppServices _services;
    private readonly UiNotifier _notifier;
    private readonly TrayService _tray;
    private readonly AppSettings _settings;
    private readonly StatusTracker _tracker;
    private readonly MainViewModel _viewModel;

    public MainWindow(
        AppServices services,
        UiNotifier notifier,
        TrayService tray,
        AppSettings settings,
        StatusTracker tracker)
    {
        InitializeComponent();

        _services = services;
        _notifier = notifier;
        _tray = tray;
        _settings = settings;
        _tracker = tracker;

        _viewModel = new MainViewModel(services, tracker, Dispatcher);
        DataContext = _viewModel;

        _viewModel.LogLines.CollectionChanged += OnLogLinesChanged;
        tracker.OverallChanged += OnOverallChanged;
        ThemeService.Changed += OnThemeChanged;

        // 协议 §7 双端确认：仅当局域网同步开启时生效；同步关闭时保持原有提醒行为不变。
        _notifier.IsAcknowledged = (deviceId, kind) => _services.Sync is { IsRunning: true } && _viewModel.IsAlertAcknowledged(deviceId, kind);
        _notifier.NotificationAcknowledged = (kind, deviceIds) => _viewModel.AcknowledgeAlertsFromNotification(kind, deviceIds);
        if (_services.Sync is not null)
        {
            _services.Sync.Acknowledged += OnSyncAcknowledged;
        }

        Closed += (_, _) =>
        {
            tracker.OverallChanged -= OnOverallChanged;
            _viewModel.LogLines.CollectionChanged -= OnLogLinesChanged;
            ThemeService.Changed -= OnThemeChanged;
            if (_services.Sync is not null)
            {
                _services.Sync.Acknowledged -= OnSyncAcknowledged;
            }

            _notifier.IsAcknowledged = null;
            _notifier.NotificationAcknowledged = null;
            _viewModel.Dispose();
        };
    }

    /// <summary>点右上角关闭时最小化到托盘。</summary>
    public bool MinimizeToTrayOnClose { get; set; } = true;

    /// <summary>窗口真正要关掉（程序退出）时置 true。</summary>
    public bool AllowRealClose { get; set; }

    /// <summary>大于 0 时，添加设备对话框扫描完成后自动勾选并确认（验证用）。</summary>
    public int AutoAddSeconds { get; set; }

    public void RefreshDevices() => _viewModel.RebuildRows();

    public void AppendLog(string message) => _viewModel.AppendLog(message);

    private void OnLogLinesChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (e.Action != NotifyCollectionChangedAction.Add || _viewModel.LogLines.Count == 0)
        {
            return;
        }

        var last = _viewModel.LogLines[^1];

        // 不能在 CollectionChanged 回调里直接 ScrollIntoView：那时生成器还在更新集合，
        // 会触发"ItemsControl 与项源不一致"。延后到布局阶段再滚动。
        Dispatcher.BeginInvoke(
            new Action(() =>
            {
                if (LogList.Items.Count > 0)
                {
                    LogList.ScrollIntoView(last);
                }
            }),
            System.Windows.Threading.DispatcherPriority.Loaded);
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        WindowEffects.Apply(this);
    }

    private void OnOverallChanged(int overall)
    {
        // 顶部胶囊的文字与配色由视图模型（ActiveAnomalyCount / PrintingCount）驱动，
        // 这里只做一次刷新，保证整体状态变化时计数一定是最新的。
        Dispatcher.BeginInvoke(new Action(() => _viewModel.RefreshSummary()));
    }

    /// <summary>
    /// 同步层有警报被确认（安卓端已读 / PC 端已读 / 批量补交）：切回 UI 线程移除 PC 异常列表里的条目；
    /// 如果当前提醒弹窗里的设备都已被确认，立即停止提示音并关闭弹窗（§7 双端确认）。
    /// 可能在任意线程触发（HTTP 请求线程 / 监控线程），统一 BeginInvoke。
    /// </summary>
    private void OnSyncAcknowledged(object? sender, SyncAcknowledgedEventArgs e)
    {
        Dispatcher.BeginInvoke(new Action(() =>
        {
            _viewModel.HandleRemoteAck(e.AlertId, e.AcknowledgedBy);
            _notifier.RecheckCurrent();
        }));
    }

    /// <summary>换肤完成后（UI 线程）刷新代码里赋值的语义画刷，并记一条运行日志。</summary>
    private void OnThemeChanged(object? sender, EventArgs e)
    {
        RunLog.Write($"主题已切换：模式={ThemeService.Mode}，实际={(ThemeService.IsDark ? "深色" : "浅色")}。");

        // DynamicResource 会自己重新求值，但行状态色和历史徽章是代码取的画刷，需要视图模型刷新。
        _viewModel.RefreshTheme();
    }

    private void MinimizeButton_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void MaximizeButton_Click(object sender, RoutedEventArgs e)
        => WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void CloseButton_Click(object sender, RoutedEventArgs e) => Close();

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        if (MinimizeToTrayOnClose && !AllowRealClose)
        {
            e.Cancel = true;
            Hide();
            RunLog.Write("主窗口关闭 -> 已最小化到托盘，进程继续运行。");
            _tray.ShowBalloon("3D 打印监控", "已最小化到托盘，仍在后台监控。");
            return;
        }

        base.OnClosing(e);
    }

    public void ShowAndActivate()
    {
        Show();
        if (WindowState == WindowState.Minimized)
        {
            WindowState = WindowState.Normal;
        }

        Activate();
        Topmost = true;
        Topmost = false;
    }

    private void ScanButton_Click(object sender, RoutedEventArgs e) => ShowAddDeviceDialog();

    public void ShowAddDeviceDialog()
    {
        var dialog = new Views.AddDeviceDialog(
            _services.Discovery,
            _services.Registry,
            _services.Credentials,
            _services.Monitor)
        {
            Owner = this,
            AutoConfirmSeconds = AutoAddSeconds,
        };

        var result = dialog.ShowDialog();
        _tracker.Refresh();
        RefreshDevices();

        if (result == true && dialog.AddedCount > 0)
        {
            _viewModel.AppendLog($"已添加/更新 {dialog.AddedCount} 台设备。");
        }
    }

    private void TestButton_Click(object sender, RoutedEventArgs e) => SendTestNotification();

    public void SendTestNotification()
    {
        _ = _notifier.ShowAsync(new Notification
        {
            Kind = NotificationKind.Test,
            Title = "测试提醒",
            Body = "这是一条测试提醒，用来确认弹窗和提示音工作正常。",
            DeviceIds = Array.Empty<string>(),
        });
    }

    private void SettingsButton_Click(object sender, RoutedEventArgs e) => ShowSettings();

    public void ShowSettings()
    {
        var window = new Views.SettingsWindow(_settings, _services.Sync) { Owner = this };
        window.TestNotificationRequested += (_, _) => SendTestNotification();
        // 提示音开关 / 循环次数改动后立刻作用到正在响的提醒，并同步弹窗上的说明文字。
        window.SoundSettingsChanged += (_, _) => _notifier.ApplySoundSettings();
        window.ThemeModeChanged += (_, mode) =>
        {
            _settings.Theme = mode;
            _settings.Save();

            // 换肤后会触发 ThemeService.Changed，界面刷新统一交给 OnThemeChanged，这里不重复刷新。
            ThemeService.Apply(mode);
        };
        window.ShowDialog();
    }

    private void ClearLogButton_Click(object sender, RoutedEventArgs e) => _viewModel.ClearLog();

    /// <summary>点异常列表里的某一条 = 标为已读，该条立即从列表消失。</summary>
    private void AlertRow_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: AnomalyAlert alert })
        {
            _viewModel.AcknowledgeAlert(alert);
        }
    }

    /// <summary>全部标为已读。</summary>
    private void AckAllAlertsButton_Click(object sender, RoutedEventArgs e) => _viewModel.AcknowledgeAllAlerts();

    // ---------- 设备管理 ----------

    private void RenameButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: DeviceRowViewModel row })
        {
            RenameDevice(row);
        }
    }

    private void DeleteButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: DeviceRowViewModel row })
        {
            DeleteDevice(row);
        }
    }

    /// <summary>弹出改名对话框并提交。autoConfirmSeconds 大于 0 时自动确认（仅验证用）。</summary>
    public bool RenameDevice(DeviceRowViewModel row, int autoConfirmSeconds = 0, string? presetName = null)
    {
        var dialog = new Views.RenameDeviceDialog(presetName ?? row.DisplayName)
        {
            Owner = this,
            AutoConfirmSeconds = autoConfirmSeconds,
        };

        dialog.StartAutoConfirm();
        if (dialog.ShowDialog() != true)
        {
            return false;
        }

        var newName = dialog.NewName;
        RunLog.Write($"改名确认：{row.DisplayName} -> {newName}");
        _ = RenameAsync(row, newName);
        return true;
    }

    private async Task RenameAsync(DeviceRowViewModel row, string newName)
    {
        try
        {
            await _viewModel.RenameDeviceAsync(row, newName);
            _tracker.Refresh();
            RunLog.Write($"改名完成：{newName}");
        }
        catch (Exception ex)
        {
            RunLog.Write($"改名失败：{ex}");
            _viewModel.AppendLog($"改名失败：{ex.Message}");
            MessageBox.Show($"改名失败：{ex.Message}", "3D 打印监控", MessageBoxButton.OK, MessageBoxImage.Error);
        }
    }

    /// <summary>二次确认后删除设备。autoConfirmSeconds 大于 0 时自动确认（仅验证用）。</summary>
    public bool DeleteDevice(DeviceRowViewModel row, int autoConfirmSeconds = 0)
    {
        var extra = row.IsBusy
            ? "\n\n注意：这台设备正在打印，删除后监控会立即停止，当前任务不再跟踪。"
            : string.Empty;

        var message =
            $"确定要删除设备「{row.DisplayName}」吗？\n\n" +
            $"会移除该设备的监控和已保存的访问码，此操作无法撤销。{extra}";

        var dialog = new Views.ConfirmDialog("删除设备", message)
        {
            Owner = this,
            AutoConfirmSeconds = autoConfirmSeconds,
        };

        dialog.StartAutoConfirm();
        if (dialog.ShowDialog() != true)
        {
            RunLog.Write($"删除取消：{row.DisplayName}");
            return false;
        }

        RunLog.Write($"删除确认：{row.DisplayName}（{row.Id}），" +
                     $"提示语：{(row.IsBusy ? "含「正在打印」额外提醒" : "普通")}");
        _ = DeleteAsync(row);
        return true;
    }

    private async Task DeleteAsync(DeviceRowViewModel row)
    {
        try
        {
            await _viewModel.DeleteDeviceAsync(row);
            _tracker.Refresh();
            RunLog.Write($"删除完成：{row.DisplayName}，剩余设备 {_services.Monitor.Devices.Count} 台。");
        }
        catch (Exception ex)
        {
            RunLog.Write($"删除失败：{ex}");
            _viewModel.AppendLog($"删除失败：{ex.Message}");
            MessageBox.Show($"删除失败：{ex.Message}", "3D 打印监控", MessageBoxButton.OK, MessageBoxImage.Error);
        }
    }

    // ---------- 自动化验证用 ----------

    /// <summary>切换检查器分段（0 任务 / 1 历史 / 2 时间线），验证用。</summary>
    public void SetDetailSegment(int segment) => _viewModel.Segment = segment is >= 0 and <= 2 ? segment : 0;

    /// <summary>选中列表里的第一台设备。</summary>
    public void SelectFirstDevice() => SelectDeviceAt(0);

    /// <summary>选中列表里第 index 台设备（0 起），越界忽略，验证用。</summary>
    public void SelectDeviceAt(int index)
    {
        if (index < 0 || index >= _viewModel.Rows.Count)
        {
            return;
        }

        _viewModel.SelectedRow = _viewModel.Rows[index];
        RunLog.Write($"[验证] 已选中第 {index + 1} 台设备：{_viewModel.Rows[index].DisplayName}");
    }

    /// <summary>对第一台设备走一遍改名流程（自动确认）。</summary>
    public void AutoRenameFirstDevice(int autoConfirmSeconds, string? newName)
    {
        if (_viewModel.Rows.Count == 0)
        {
            return;
        }

        RenameDevice(_viewModel.Rows[0], autoConfirmSeconds, newName);
    }

    /// <summary>对第一台设备走一遍删除流程（自动确认）。</summary>
    public void AutoDeleteFirstDevice(int autoConfirmSeconds)
    {
        if (_viewModel.Rows.Count == 0)
        {
            return;
        }

        DeleteDevice(_viewModel.Rows[0], autoConfirmSeconds);
    }

    /// <summary>把当前界面状态写进运行日志（验证用）。</summary>
    public void WriteVerifyReport()
    {
        RunLog.Write($"[验证] 设备数：{_services.Monitor.Devices.Count}");
        foreach (var d in _services.Monitor.Devices)
        {
            RunLog.Write($"[验证] 设备：{d.DisplayName}（{d.Id}）");
        }

        var selected = _viewModel.SelectedRow;
        RunLog.Write($"[验证] 选中行：{selected?.DisplayName ?? "（无）"}");
        RunLog.Write($"[验证] 列表行数：{_viewModel.Rows.Count}");
        if (selected is not null)
        {
            RunLog.Write($"[验证] 行字段：文件={selected.FileName} 进度={selected.Progress:0.#} " +
                         $"已打印={selected.ElapsedText} 剩余={selected.RemainingText} 层={selected.LayerText} " +
                         $"喷嘴={selected.NozzleText} 热床={selected.BedText} 状态={selected.StateText}");
        }

        var detail = _viewModel.Detail;
        RunLog.Write($"[验证] 详情：当前任务={detail.CurrentFileName} 开始={detail.CurrentStartedText} " +
                     $"已打印={detail.CurrentElapsedText} 进度={detail.CurrentProgressText} 层={detail.CurrentLayerText}");
        RunLog.Write($"[验证] 详情：历史 {detail.History.Count} 条，状态变化 {detail.Transitions.Count} 条");
        RunLog.Write($"[验证] 空态文案：历史「{detail.HistoryEmptyText}」 变化「{detail.TransitionsEmptyText}」");
        foreach (var h in detail.History.Take(3))
        {
            RunLog.Write($"[验证] 历史：{h.FileName} {h.StartedText} ~ {h.EndedText} {h.OutcomeText} {h.ProgressText}");
        }

        foreach (var t in detail.Transitions.Take(3))
        {
            RunLog.Write($"[验证] 变化：{t.TimeText} {t.ChangeText} {t.DurationText}");
        }
    }
}
