using System.Globalization;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using PrintMonitor.App.Services;
using PrintMonitor.Sync;

namespace PrintMonitor.App.Views;

/// <summary>
/// 设置窗口：主题选择、提示音开关与循环次数、开机自启开关、测试提醒、局域网同步（开关 / 端口 / 已配对设备撤销）。
/// </summary>
public partial class SettingsWindow : Window
{
    private readonly AppSettings _settings;
    private readonly LanSyncHost? _sync;
    private bool _loading = true;
    private bool _syncBusy;
    private List<PairedDeviceRow> _paired = new();

    /// <summary>用户在设置里切换了主题（只上报，保存与换肤由主窗口统一负责）。</summary>
    public event EventHandler<ThemeMode>? ThemeModeChanged;

    /// <summary>提示音开关或循环次数变了（主窗口据此让正在响的提示音立刻生效）。</summary>
    public event EventHandler? SoundSettingsChanged;

    public SettingsWindow(AppSettings settings, LanSyncHost? sync = null)
    {
        InitializeComponent();
        _settings = settings;
        _sync = sync;

        SoundCheckBox.IsChecked = settings.SoundEnabled;
        SoundOnceRadio.IsChecked = settings.SoundRepeat == SoundRepeatMode.Once;
        SoundThreeRadio.IsChecked = settings.SoundRepeat == SoundRepeatMode.ThreeTimes;
        SoundLoopRadio.IsChecked = settings.SoundRepeat == SoundRepeatMode.Loop;
        UpdateSoundRepeatEnabled();

        StartupCheckBox.IsChecked = StartupManager.IsEnabled();
        HintText.Text = "开机自启通过注册表 HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run 实现。";
        VersionText.Text = $"v{typeof(SettingsWindow).Assembly.GetName().Version?.ToString(3) ?? "0.0.0"}";
        DataPathBox.Text = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "PrintMonitor");

        // 局域网同步卡片：同步宿主缺失时（理论上不会发生）整块隐藏，不影响其它设置。
        if (_sync is null)
        {
            SyncSection.Visibility = Visibility.Collapsed;
        }
        else
        {
            SyncCheckBox.IsChecked = settings.LanSyncEnabled || _sync.IsRunning;
            PortBox.Text = settings.LanSyncPort.ToString(CultureInfo.InvariantCulture);
            UpdateSyncHint();
        }

        // 回显当前主题选择（此时 _loading 仍为 true，不会触发事件）。
        SystemThemeRadio.IsChecked = settings.Theme == ThemeMode.System;
        LightThemeRadio.IsChecked = settings.Theme == ThemeMode.Light;
        DarkThemeRadio.IsChecked = settings.Theme == ThemeMode.Dark;
        _loading = false;

        Loaded += (_, _) => _ = RefreshPairedAsync();
        // 设置窗打开期间可能完成了配对（配对确认窗是模态的，关闭后设置窗重新激活）：重新读取列表。
        Activated += (_, _) =>
        {
            if (_sync is not null && !_syncBusy)
            {
                _ = RefreshPairedAsync();
            }
        };
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        WindowEffects.Apply(this, useBackdrop: false);
    }

    /// <summary>用户点了「发送测试提醒」。</summary>
    public event EventHandler? TestNotificationRequested;

    private void SoundCheckBox_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        _settings.SoundEnabled = SoundCheckBox.IsChecked == true;
        _settings.Save();
        UpdateSoundRepeatEnabled();
        SoundSettingsChanged?.Invoke(this, EventArgs.Empty);
    }

    private void SoundRepeatRadio_Checked(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        var mode = SoundOnceRadio.IsChecked == true
            ? SoundRepeatMode.Once
            : SoundLoopRadio.IsChecked == true
                ? SoundRepeatMode.Loop
                : SoundRepeatMode.ThreeTimes;

        if (mode == _settings.SoundRepeat)
        {
            return;
        }

        _settings.SoundRepeat = mode;
        _settings.Save();
        SoundSettingsChanged?.Invoke(this, EventArgs.Empty);
    }

    /// <summary>提示音关闭时，循环次数整行置灰（不可点），避免误以为还会响。</summary>
    private void UpdateSoundRepeatEnabled()
    {
        var enabled = SoundCheckBox.IsChecked == true;
        SoundRepeatPanel.IsEnabled = enabled;
        SoundRepeatPanel.Opacity = enabled ? 1.0 : 0.45;
    }

    private void StartupCheckBox_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        var want = StartupCheckBox.IsChecked == true;
        try
        {
            StartupManager.Set(want);
            _settings.RunAtStartup = want;
            _settings.Save();
            HintText.Text = want ? "已设置为开机自动启动。" : "已取消开机自动启动。";
        }
        catch (Exception ex)
        {
            HintText.Text = $"设置开机自启失败：{ex.Message}";
            _loading = true;
            StartupCheckBox.IsChecked = !want;
            _loading = false;
        }
    }

    /// <summary>用户切换了主题分段控件。</summary>
    private void ThemeRadio_Checked(object sender, RoutedEventArgs e)
    {
        if (_loading)
        {
            return;
        }

        var mode = LightThemeRadio.IsChecked == true
            ? ThemeMode.Light
            : DarkThemeRadio.IsChecked == true
                ? ThemeMode.Dark
                : ThemeMode.System;

        if (mode == _settings.Theme)
        {
            return;
        }

        // 这里不写设置、不换肤：主窗口负责保存并调用 ThemeService.Apply。
        ThemeModeChanged?.Invoke(this, mode);
    }

    private void TestButton_Click(object sender, RoutedEventArgs e)
        => TestNotificationRequested?.Invoke(this, EventArgs.Empty);

    private void CloseButton_Click(object sender, RoutedEventArgs e) => Close();

    // ———————————————————————— 局域网同步 ————————————————————————

    /// <summary>开启/关闭局域网同步：开启失败时回滚开关与设置，并把原因写到提示行。</summary>
    private async void SyncCheckBox_Changed(object sender, RoutedEventArgs e)
    {
        if (_loading || _sync is null || _syncBusy)
        {
            return;
        }

        _syncBusy = true;
        SyncCheckBox.IsEnabled = false;
        try
        {
            var want = SyncCheckBox.IsChecked == true;
            if (want)
            {
                var ok = await _sync.StartAsync();
                if (ok)
                {
                    _settings.LanSyncEnabled = true;
                    _settings.Save();
                    RunLog.Write($"设置：开启局域网同步，监听 {string.Join("、", _sync.ListenEndpoints)}。");
                    UpdateSyncHint();
                }
                else
                {
                    _settings.LanSyncEnabled = false;
                    _settings.Save();
                    _loading = true;
                    SyncCheckBox.IsChecked = false;
                    _loading = false;
                    var error = _sync.LastError ?? "未知原因";
                    RunLog.Write($"设置：开启局域网同步失败：{error}");
                    HintText.Text = $"开启局域网同步失败：{error}";
                }
            }
            else
            {
                await _sync.StopAsync();
                _settings.LanSyncEnabled = false;
                _settings.Save();
                RunLog.Write("设置：关闭局域网同步。");
                UpdateSyncHint();
            }
        }
        finally
        {
            _syncBusy = false;
            SyncCheckBox.IsEnabled = true;
        }

        await RefreshPairedAsync();
    }

    /// <summary>修改端口：校验 1024–65535；运行中会重启监听，失败回滚到旧端口。</summary>
    private async void ApplyPortButton_Click(object sender, RoutedEventArgs e)
    {
        if (_loading || _sync is null || _syncBusy)
        {
            return;
        }

        var text = PortBox.Text.Trim();
        if (!int.TryParse(text, NumberStyles.Integer, CultureInfo.InvariantCulture, out var port)
            || port < SyncProtocol.MinPort || port > SyncProtocol.MaxPort)
        {
            HintText.Text = $"端口必须是 {SyncProtocol.MinPort}–{SyncProtocol.MaxPort} 之间的整数。";
            PortBox.Text = _sync.Port.ToString(CultureInfo.InvariantCulture);
            return;
        }

        _syncBusy = true;
        ApplyPortButton.IsEnabled = false;
        try
        {
            var wasRunning = _sync.IsRunning;
            var ok = await _sync.ChangePortAsync(port);
            if (ok)
            {
                _settings.LanSyncPort = port;
                _settings.Save();
                RunLog.Write($"设置：局域网同步端口设为 {port}（{(wasRunning ? "已重启监听" : "尚未开启")}）。");
                HintText.Text = wasRunning
                    ? $"端口已改为 {port}，局域网同步已重启。"
                    : $"端口已设为 {port}，开启同步后生效。";
            }
            else
            {
                PortBox.Text = _sync.Port.ToString(CultureInfo.InvariantCulture);
                var error = _sync.LastError ?? "未知原因";
                RunLog.Write($"设置：修改局域网同步端口失败：{error}");
                HintText.Text = $"修改端口失败：{error}";
            }
        }
        finally
        {
            _syncBusy = false;
            ApplyPortButton.IsEnabled = true;
        }
    }

    /// <summary>撤销某台已配对设备的令牌：确认后立即失效并断开它的 WebSocket。</summary>
    private async void RevokeButton_Click(object sender, RoutedEventArgs e)
    {
        if (_sync is null || _syncBusy)
        {
            return;
        }

        if (sender is not Button { Tag: string deviceId } || string.IsNullOrWhiteSpace(deviceId))
        {
            return;
        }

        var info = _paired.FirstOrDefault(p => string.Equals(p.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase));
        var name = info?.Name ?? deviceId;
        var ip = info?.Ip ?? "未知地址";

        var dialog = new ConfirmDialog(
            "撤销配对",
            $"确定要撤销设备「{name}」（{ip}）的配对吗？\n\n撤销后该设备会立即断开，需要重新配对才能继续同步。",
            yesText: "撤销",
            noText: "取消")
        {
            Owner = this,
        };

        if (dialog.ShowDialog() != true)
        {
            return;
        }

        _syncBusy = true;
        try
        {
            var revoked = await _sync.Pairing.RevokeAsync(deviceId);
            RunLog.Write(revoked
                ? $"设置：已撤销局域网配对：{name}（{deviceId}）。"
                : $"设置：撤销局域网配对未生效（可能已被撤销）：{name}。");
            HintText.Text = revoked
                ? $"已撤销「{name}」的配对，该设备令牌立即失效。"
                : $"撤销未生效：{name} 可能已不在配对列表中。";
        }
        catch (Exception ex)
        {
            RunLog.Write($"设置：撤销局域网配对时出错（{ex.GetType().Name}）。");
            HintText.Text = $"撤销失败（{ex.GetType().Name}）。";
        }
        finally
        {
            _syncBusy = false;
        }

        await RefreshPairedAsync();
    }

    private async Task RefreshPairedAsync()
    {
        if (_sync is null)
        {
            return;
        }

        try
        {
            var devices = await _sync.Pairing.ListDevicesAsync();
            _paired = devices.Select(d =>
            {
                var ip = string.IsNullOrWhiteSpace(d.RemoteIp) ? "未知地址" : d.RemoteIp!;
                var pairedAt = d.PairedAt.LocalDateTime.ToString("MM-dd HH:mm", CultureInfo.InvariantCulture);
                var version = string.IsNullOrWhiteSpace(d.AppVersion) ? string.Empty : $" · App {d.AppVersion}";
                return new PairedDeviceRow
                {
                    DeviceId = d.DeviceId,
                    Name = string.IsNullOrWhiteSpace(d.DeviceName) ? "未知设备" : d.DeviceName,
                    Ip = ip,
                    Detail = $"{ip} · 配对于 {pairedAt}{version}",
                };
            }).ToList();

            PairedList.ItemsSource = _paired;
            PairedTitleText.Text = _paired.Count > 0 ? $"已配对设备（{_paired.Count}）" : "已配对设备";
            PairedEmptyText.Text = "尚未配对任何设备";
            PairedEmptyText.Visibility = _paired.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            RunLog.Write($"读取已配对设备失败（{ex.GetType().Name}）。");
            PairedEmptyText.Text = "读取已配对设备失败";
            PairedEmptyText.Visibility = Visibility.Visible;
        }
    }

    /// <summary>底部提示：同步状态（监听地址 / 未开启 / 失败原因）。</summary>
    private void UpdateSyncHint()
    {
        if (_sync is null)
        {
            return;
        }

        if (_sync.IsRunning)
        {
            var endpoints = _sync.ListenEndpoints.Count > 0
                ? string.Join("、", _sync.ListenEndpoints)
                : $"端口 {_sync.Port}";
            HintText.Text = $"局域网同步已开启：{endpoints}。请在安卓端填写此地址配对（首次配对需在本机确认）。";
        }
        else if (_settings.LanSyncEnabled)
        {
            var error = string.IsNullOrWhiteSpace(_sync.LastError) ? "服务未在监听，可在上方重新开关" : _sync.LastError;
            HintText.Text = $"局域网同步未在监听：{error}。";
        }
        else
        {
            HintText.Text = "局域网同步未开启（默认关闭）。开启后仅监听本机私有网段地址（10/8、172.16/12、192.168/16），配对需在本机确认。";
        }
    }

    /// <summary>「已配对设备」列表的一行（供 DataTemplate 绑定，类型必须是 public 才能稳定被 WPF 反射绑定）。</summary>
    public sealed class PairedDeviceRow
    {
        public required string DeviceId { get; init; }

        public required string Name { get; init; }

        public required string Ip { get; init; }

        public required string Detail { get; init; }
    }
}
