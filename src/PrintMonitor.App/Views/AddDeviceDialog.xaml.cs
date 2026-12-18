using System.Collections.ObjectModel;
using System.Windows;
using PrintMonitor.App.Models;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Views;

/// <summary>
/// 扫描并添加设备对话框。
/// 流程：IDiscoveryService.ScanAsync -> 列出设备 -> 拓竹自动匹配访问码 -> 写 IDeviceRegistry / ICredentialStore
/// -> IMonitorService.AddOrUpdateDeviceAsync。
/// </summary>
public partial class AddDeviceDialog : Window
{
    private readonly IDiscoveryService _discovery;
    private readonly IDeviceRegistry _registry;
    private readonly ICredentialStore _credentials;
    private readonly IMonitorService _monitor;

    private readonly ObservableCollection<DiscoveredRowViewModel> _rows = new();
    private IReadOnlyList<Device> _existing = Array.Empty<Device>();
    private bool _scanning;

    public AddDeviceDialog(
        IDiscoveryService discovery,
        IDeviceRegistry registry,
        ICredentialStore credentials,
        IMonitorService monitor)
    {
        InitializeComponent();
        _discovery = discovery;
        _registry = registry;
        _credentials = credentials;
        _monitor = monitor;

        DeviceList.ItemsSource = _rows;
        Loaded += async (_, _) => await ScanAsync();
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        WindowEffects.Apply(this, useBackdrop: false);
    }

    /// <summary>本次实际新增的设备数。</summary>
    public int AddedCount { get; private set; }

    /// <summary>大于 0 时，扫描完成后自动勾选所有可添加设备并确认，仅用于自动化验证。</summary>
    public int AutoConfirmSeconds { get; set; }

    private async void ScanButton_Click(object sender, RoutedEventArgs e) => await ScanAsync();

    private async Task ScanAsync()
    {
        if (_scanning)
        {
            return;
        }

        _scanning = true;
        ScanButton.IsEnabled = false;
        ConfirmButton.IsEnabled = false;
        SelectAllButton.IsEnabled = false;
        ClearAllButton.IsEnabled = false;
        ErrorText.Text = string.Empty;
        StatusText.Text = "正在扫描局域网…";
        _rows.Clear();
        EmptyText.Visibility = Visibility.Visible;

        try
        {
            _existing = await _registry.LoadAsync();
            var discovered = await _discovery.ScanAsync();

            // 拓竹访问码：序列号 -> 访问码。
            IReadOnlyDictionary<string, string> codes;
            try
            {
                codes = await _discovery.ReadBambuStudioAccessCodesAsync();
            }
            catch (Exception ex)
            {
                codes = new Dictionary<string, string>();
                RunLog.Write($"读取 Bambu Studio 访问码失败：{ex.Message}");
            }

            foreach (var d in discovered)
            {
                var already = _existing.Any(e => IsSame(e, d));
                var row = new DiscoveredRowViewModel(d, already);

                if (row.NeedsCredential && !already && !string.IsNullOrWhiteSpace(d.Serial)
                    && codes.TryGetValue(d.Serial!, out var code) && !string.IsNullOrWhiteSpace(code))
                {
                    row.SetAutoAccessCode(code);
                }

                _rows.Add(row);
            }

            EmptyText.Text = "没有发现设备。请确认打印机和电脑在同一局域网后重试。";
            EmptyText.Visibility = _rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            StatusText.Text = _rows.Count == 0
                ? "扫描完成，未发现设备。"
                : $"扫描完成，发现 {_rows.Count} 台设备，其中 {_rows.Count(r => r.AlreadyAdded)} 台已添加。";
        }
        catch (Exception ex)
        {
            StatusText.Text = "扫描失败。";
            ErrorText.Text = $"扫描失败：{ex.Message}";
            RunLog.Write($"扫描失败：{ex}");
        }
        finally
        {
            _scanning = false;
            ScanButton.IsEnabled = true;
            ConfirmButton.IsEnabled = _rows.Count > 0;
            SelectAllButton.IsEnabled = _rows.Count > 0;
            ClearAllButton.IsEnabled = _rows.Count > 0;
        }

        if (AutoConfirmSeconds > 0)
        {
            RunLog.Write($"--auto-add：{AutoConfirmSeconds} 秒后自动勾选并确认。");
            var timer = new System.Windows.Threading.DispatcherTimer
            {
                Interval = TimeSpan.FromSeconds(AutoConfirmSeconds),
            };
            timer.Tick += (_, _) =>
            {
                timer.Stop();
                foreach (var row in _rows.Where(r => r.CanSelect))
                {
                    row.IsSelected = true;
                }

                RunLog.Write($"自动勾选 {_rows.Count(r => r.IsSelected)} 台设备，准备确认。");
                ConfirmButton_Click(this, new RoutedEventArgs());
            };
            timer.Start();
        }
    }

    private static bool IsSame(Device existing, DiscoveredDevice found)
    {
        if (!string.IsNullOrWhiteSpace(found.Mac)
            && string.Equals(existing.Id, NormalizeMac(found.Mac), StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        if (!string.IsNullOrWhiteSpace(found.Serial)
            && string.Equals(existing.Serial, found.Serial, StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        return false;
    }

    private static string NormalizeMac(string mac)
        => mac.Trim().ToUpperInvariant().Replace('-', ':');

    private void CancelButton_Click(object sender, RoutedEventArgs e) => Close();

    private void SelectAllButton_Click(object sender, RoutedEventArgs e) => SetAllSelected(true);

    private void ClearAllButton_Click(object sender, RoutedEventArgs e) => SetAllSelected(false);

    private void SetAllSelected(bool value)
    {
        foreach (var row in _rows)
        {
            row.IsSelected = value;
        }
    }

    private async void ConfirmButton_Click(object sender, RoutedEventArgs e)
    {
        var selected = _rows.Where(r => r.IsSelected).ToList();
        if (selected.Count == 0)
        {
            ErrorText.Text = "请先勾选要添加或更新的设备。";
            return;
        }

        var missing = selected.Where(r => r.RequiresCredential && !r.CanConfirm).ToList();
        if (missing.Count > 0)
        {
            ErrorText.Text = $"以下拓竹设备缺少访问码：{string.Join("、", missing.Select(r => r.Ip))}";
            return;
        }

        ConfirmButton.IsEnabled = false;
        ScanButton.IsEnabled = false;
        SelectAllButton.IsEnabled = false;
        ClearAllButton.IsEnabled = false;
        ErrorText.Text = string.Empty;

        var devices = _existing.ToList();
        var added = 0;
        var errors = new List<string>();

        foreach (var row in selected)
        {
            try
            {
                var id = await ResolveIdAsync(row.Device);
                if (string.IsNullOrWhiteSpace(id))
                {
                    errors.Add($"{row.Ip} 解析不到 MAC，无法作为设备主键");
                    continue;
                }

                var idx = devices.FindIndex(d => string.Equals(d.Id, id, StringComparison.OrdinalIgnoreCase));
                var existingDevice = idx >= 0 ? devices[idx] : null;

                // 已添加的设备留空访问码表示不修改凭证。
                var secret = row.NeedsCredential && !string.IsNullOrWhiteSpace(row.AccessCode)
                    ? row.AccessCode
                    : null;

                var device = new Device
                {
                    Id = id!,
                    Brand = row.Device.Brand ?? existingDevice?.Brand ?? string.Empty,
                    Model = row.Device.Model ?? existingDevice?.Model,
                    Serial = row.Device.Serial ?? existingDevice?.Serial,
                    Hostname = row.Device.Hostname ?? existingDevice?.Hostname,
                    Host = row.Device.Ip ?? existingDevice?.Host,
                    Port = row.Device.Port ?? existingDevice?.Port,
                    // 用户改过的名字要保留，不能被扫描结果覆盖。
                    DisplayName = existingDevice?.DisplayName ?? row.Device.Model ?? row.Device.Hostname ?? id,
                    Notes = existingDevice?.Notes,
                    Enabled = existingDevice?.Enabled ?? true,
                };

                if (idx >= 0)
                {
                    devices[idx] = device;
                }
                else
                {
                    devices.Add(device);
                }

                await _registry.SaveAsync(devices);

                if (secret is not null)
                {
                    await _credentials.SetAsync(id!, secret);
                }

                await _monitor.AddOrUpdateDeviceAsync(device, secret);
                added++;
                RunLog.Write($"已{(existingDevice is null ? "添加" : "更新")}设备 {device.DisplayName}（{id}）。");
            }
            catch (Exception ex)
            {
                errors.Add($"{row.Ip}：{ex.Message}");
                RunLog.Write($"添加设备失败 {row.Ip}：{ex}");
            }
        }

        AddedCount = added;

        if (errors.Count > 0)
        {
            ErrorText.Text = $"部分设备处理失败：{string.Join("；", errors)}";
            ConfirmButton.IsEnabled = true;
            ScanButton.IsEnabled = true;
            SelectAllButton.IsEnabled = true;
            ClearAllButton.IsEnabled = true;
            return;
        }

        DialogResult = true;
        Close();
    }

    private async Task<string?> ResolveIdAsync(DiscoveredDevice found)
    {
        if (!string.IsNullOrWhiteSpace(found.Mac))
        {
            return NormalizeMac(found.Mac!);
        }

        if (string.IsNullOrWhiteSpace(found.Ip))
        {
            return null;
        }

        var mac = await _discovery.ResolveMacAsync(found.Ip!);
        return string.IsNullOrWhiteSpace(mac) ? null : NormalizeMac(mac!);
    }
}
