using System.Windows;
using System.Windows.Media;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Views;

/// <summary>
/// 完成/失败/取消提醒弹窗。置顶显示，直到用户点「知道了」才关闭。
/// 同一时刻只允许一个：新通知到来时由 UiNotifier 调用 <see cref="UpdateContent"/> 直接接管本窗口，
/// 不再另开新窗口排队。关闭时会抛出 <see cref="Acknowledged"/>，由 UiNotifier 负责停止提示音。
/// </summary>
public partial class AlertWindow : Window
{
    // 图标一律用 Path 画，不依赖字体里的符号字形。
    private static readonly Geometry CheckGeometry = Geometry.Parse("M5,12.5 L10,17.5 L19,7");

    private static readonly Geometry CrossGeometry =
        Geometry.Parse("M6.5,6.5 L17.5,17.5 M17.5,6.5 L6.5,17.5");

    private static readonly Geometry ExclamationGeometry =
        Geometry.Parse("M12,4.5 L12,13.6 M10.4,17.6 A1.6,1.6 0 1 1 13.6,17.6 A1.6,1.6 0 1 1 10.4,17.6 Z");

    private static readonly Geometry NoteGeometry =
        Geometry.Parse("M11.6,16.2 L11.6,5 L18,3.4 M6.3,16.4 A2.7,2.3 0 1 1 11.7,16.4 A2.7,2.3 0 1 1 6.3,16.4 Z");

    private bool _acknowledged;

    /// <summary>本窗口当前展示的提醒类型，换肤后重刷图标颜色要用。</summary>
    private NotificationKind _kind;

    /// <summary>提示音说明（随「提示音开关 + 循环次数」变化），例如「提示音会响 3 次。」。</summary>
    private string _soundHint;

    public AlertWindow(Notification notification, IReadOnlyList<string> deviceNames, string soundHint)
    {
        InitializeComponent();
        _soundHint = soundHint;
        UpdateContent(notification, deviceNames, supersededCount: 0);

        // 图标颜色是代码赋值的，调色板换掉之后要重新取一次。
        Services.ThemeService.Changed += OnThemeChanged;
    }

    /// <summary>用户点了「知道了」。</summary>
    public event EventHandler? Acknowledged;

    /// <summary>
    /// 用最新一条通知接管本窗口：标题、正文、设备列表、配色、图标全部刷新，
    /// 并显示此前被合并掉的条数（0 表示不显示）。
    /// </summary>
    public void UpdateContent(
        Notification notification,
        IReadOnlyList<string> deviceNames,
        int supersededCount,
        string? soundHint = null)
    {
        if (soundHint is not null)
        {
            _soundHint = soundHint;
        }

        Title = notification.Title;
        TitleText.Text = notification.Title;
        BodyText.Text = notification.Body;

        DeviceList.ItemsSource = deviceNames;
        DeviceList.Visibility = deviceNames.Count > 0 ? Visibility.Visible : Visibility.Collapsed;

        _kind = notification.Kind;
        ApplyStyle(notification.Kind);

        if (supersededCount > 0)
        {
            MergedText.Text = $"另有 {supersededCount} 条提醒已合并（上面显示的是最新一条）。";
            MergedText.Visibility = Visibility.Visible;
        }
        else
        {
            MergedText.Text = string.Empty;
            MergedText.Visibility = Visibility.Collapsed;
        }
    }

    /// <summary>设置里改了提示音开关 / 循环次数：正在显示的弹窗同步更新提示文字。</summary>
    public void SetSoundHint(string soundHint)
    {
        _soundHint = soundHint;
        ApplyStyle(_kind);
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        // 透明无边框窗口自带圆角，不再套 DWM 圆角。
        Services.WindowEffects.Apply(this, useBackdrop: false);
    }

    /// <summary>换肤后重新给图标取色（主题事件本就在 UI 线程触发，保险起见再确认一次）。</summary>
    private void OnThemeChanged(object? sender, EventArgs e)
    {
        if (Dispatcher.CheckAccess())
        {
            ApplyStyle(_kind);
        }
        else
        {
            Dispatcher.BeginInvoke(new Action(() => ApplyStyle(_kind)));
        }
    }

    private void ApplyStyle(NotificationKind kind)
    {
        switch (kind)
        {
            case NotificationKind.Failed:
                SetIcon(CrossGeometry, "BrushDanger", "BrushDangerFill");
                HintText.Text = $"这台机器出问题了，请尽快检查。{_soundHint}";
                break;
            case NotificationKind.Cancelled:
                SetIcon(ExclamationGeometry, "BrushWarning", "BrushWarningFill");
                HintText.Text = $"任务被中止。{_soundHint}";
                break;
            case NotificationKind.Test:
                SetIcon(NoteGeometry, "BrushAccent", "BrushAccentFill");
                HintText.Text = $"这是一条测试提醒。{_soundHint}";
                break;
            default:
                SetIcon(CheckGeometry, "BrushSuccess", "BrushSuccessFill");
                // 接管时可能是从「失败」变成「完成」，必须把上一次的提示文字换回来。
                HintText.Text = _soundHint;
                break;
        }
    }

    /// <summary>图标与淡色底都取设计令牌，令牌缺失时退化为灰色，绝不抛异常。</summary>
    private void SetIcon(Geometry geometry, string strokeKey, string fillKey)
    {
        IconPath.Data = geometry;
        IconPath.Stroke = TryFindBrush(strokeKey) ?? Brushes.Gray;
        IconCircle.Background = TryFindBrush(fillKey) ?? Brushes.Transparent;
    }

    private Brush? TryFindBrush(string key)
    {
        var found = Application.Current?.TryFindResource(key);
        return found as Brush;
    }

    private void AckButton_Click(object sender, RoutedEventArgs e) => Acknowledge();

    public void Acknowledge()
    {
        if (_acknowledged)
        {
            return;
        }

        _acknowledged = true;
        Acknowledged?.Invoke(this, EventArgs.Empty);
        Close();
    }

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        // 直接点右上角关闭等价于「知道了」，否则无限循环时提示音会一直响且无法停止。
        if (!_acknowledged)
        {
            _acknowledged = true;
            Acknowledged?.Invoke(this, EventArgs.Empty);
        }

        base.OnClosing(e);
    }

    protected override void OnClosed(EventArgs e)
    {
        Services.ThemeService.Changed -= OnThemeChanged;
        base.OnClosed(e);
    }
}
