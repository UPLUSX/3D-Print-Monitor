using System.Globalization;
using System.Windows.Media;
using PrintMonitor.App.Common;
using PrintMonitor.App.Services;

namespace PrintMonitor.App.Models;

/// <summary>异常类型：设备离线 / 打印失败 / 任务被取消。</summary>
public enum AnomalyKind
{
    Offline,
    Failed,
    Cancelled,
}

/// <summary>
/// 「异常状态」列表里的一条。点一下 = 已读，由 <see cref="ViewModels.AlertCenter"/> 从列表移除。
/// 离线异常在设备恢复后会先标成「已恢复」，仍留在列表里等用户点掉。
/// </summary>
public sealed class AnomalyAlert : ObservableObject
{
    private string _deviceName;
    private string _reason;
    private string _fileName;
    private bool _resolved;
    private DateTime _time;

    public AnomalyAlert(
        AnomalyKind kind,
        string deviceId,
        string deviceName,
        string? fileName,
        string? reason,
        DateTime time,
        bool resolved = false)
    {
        Kind = kind;
        DeviceId = deviceId;
        _deviceName = deviceName;
        _fileName = fileName ?? string.Empty;
        _reason = reason ?? string.Empty;
        _time = time;
        _resolved = resolved;
    }

    public AnomalyKind Kind { get; }

    public string DeviceId { get; }

    /// <summary>
    /// 局域网同步层的全局唯一警报 ID（PC 端生成）。未接入同步时为 null；已读/恢复广播都以它为准。
    /// 由 AlertCenter 通过 IAlertSyncBridge.RegisterAlert 分配，PC 端原有行为不依赖它。
    /// </summary>
    public string? SyncAlertId { get; set; }

    public DateTime Time => _time;

    public bool Resolved => _resolved;

    public string Title => Kind switch
    {
        AnomalyKind.Offline => "设备离线",
        AnomalyKind.Failed => "打印失败",
        AnomalyKind.Cancelled => "任务被取消",
        _ => "异常",
    };

    /// <summary>一行说明：设备名 · 文件名（任务类）· 原因。</summary>
    public string Detail
    {
        get
        {
            var parts = new List<string>(3);
            if (!string.IsNullOrWhiteSpace(_deviceName))
            {
                parts.Add(_deviceName);
            }

            if (Kind != AnomalyKind.Offline && !string.IsNullOrWhiteSpace(_fileName))
            {
                parts.Add(_fileName);
            }

            if (!string.IsNullOrWhiteSpace(_reason))
            {
                parts.Add(_reason);
            }

            return parts.Count == 0 ? DeviceId : string.Join(" · ", parts);
        }
    }

    /// <summary>今天显示 HH:mm，跨天显示 MM-dd HH:mm。</summary>
    public string TimeText => _time.Date == DateTime.Today
        ? _time.ToString("HH:mm", CultureInfo.InvariantCulture)
        : _time.ToString("MM-dd HH:mm", CultureInfo.InvariantCulture);

    /// <summary>左侧圆点：未读按严重级别（离线/失败红、取消橙），已恢复绿。</summary>
    public Brush IndicatorBrush => _resolved
        ? ThemeService.GetBrush("BrushSuccess", Brushes.Gray)
        : Kind == AnomalyKind.Cancelled
            ? ThemeService.GetBrush("BrushWarning", Brushes.Gray)
            : ThemeService.GetBrush("BrushDanger", Brushes.Gray);

    /// <summary>整行按钮的无障碍名称（读屏器 / 自动化点击用）。</summary>
    public string AckAutomationName => $"标为已读：{Title}，{Detail}";

    /// <summary>事件 / 状态带来的新信息：更新内容并重新置为未读（时间取最新一次）。</summary>
    public void Update(string deviceName, string? fileName, string? reason, DateTime time, bool resolved)
    {
        _deviceName = deviceName;
        if (!string.IsNullOrWhiteSpace(fileName))
        {
            _fileName = fileName!;
        }

        if (!string.IsNullOrWhiteSpace(reason))
        {
            _reason = reason!;
        }

        _time = time;
        _resolved = resolved;
        RaiseAll();
    }

    /// <summary>状态刷新时的幂等更新：只补设备名和缺失的原因/文件名，不动时间与已恢复状态。</summary>
    public void UpdateMissing(string deviceName, string? fileName, string? reason)
    {
        var changed = false;
        if (!string.IsNullOrWhiteSpace(deviceName) && !string.Equals(_deviceName, deviceName, StringComparison.Ordinal))
        {
            _deviceName = deviceName;
            changed = true;
        }

        if (!string.IsNullOrWhiteSpace(fileName) && string.IsNullOrEmpty(_fileName))
        {
            _fileName = fileName!;
            changed = true;
        }

        if (!string.IsNullOrWhiteSpace(reason) && string.IsNullOrEmpty(_reason))
        {
            _reason = reason!;
            changed = true;
        }

        if (changed)
        {
            RaiseAll();
        }
    }

    /// <summary>仅更新设备显示名（改名后同步列表里的文字）。</summary>
    public void UpdateDeviceName(string deviceName)
    {
        if (string.IsNullOrWhiteSpace(deviceName) || string.Equals(_deviceName, deviceName, StringComparison.Ordinal))
        {
            return;
        }

        _deviceName = deviceName;
        RaiseAll();
    }

    /// <summary>设备恢复在线：离线条目标「已恢复」，保留到用户点击已读。</summary>
    public void SetResolved(bool resolved)
    {
        if (_resolved == resolved)
        {
            return;
        }

        _resolved = resolved;
        Raise(nameof(Resolved));
        Raise(nameof(IndicatorBrush));
    }

    /// <summary>换肤后重新取圆点颜色。</summary>
    public void RefreshTheme() => Raise(nameof(IndicatorBrush));

    private void RaiseAll()
    {
        Raise(nameof(Resolved));
        Raise(nameof(Detail));
        Raise(nameof(TimeText));
        Raise(nameof(IndicatorBrush));
        Raise(nameof(AckAutomationName));
    }
}
