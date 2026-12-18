using System.Drawing;
using System.Windows.Controls;
using Hardcodet.Wpf.TaskbarNotification;

namespace PrintMonitor.App.Services;

/// <summary>托盘常驻：图标随整体状态变化，右键菜单提供主要操作。</summary>
public sealed class TrayService : IDisposable
{
    private readonly TaskbarIcon _icon;
    private Icon? _current;
    private int _currentOverall = -1;
    private bool _disposed;

    public TrayService()
    {
        _icon = new TaskbarIcon
        {
            ToolTipText = "3D 打印监控",
            Visibility = System.Windows.Visibility.Visible,
        };

        var menu = new ContextMenu();

        var show = new MenuItem { Header = "显示主窗口" };
        show.Click += (_, _) => ShowMainWindowRequested?.Invoke(this, EventArgs.Empty);
        menu.Items.Add(show);

        var scan = new MenuItem { Header = "扫描添加设备" };
        scan.Click += (_, _) => ScanRequested?.Invoke(this, EventArgs.Empty);
        menu.Items.Add(scan);

        var test = new MenuItem { Header = "测试提醒" };
        test.Click += (_, _) => TestNotificationRequested?.Invoke(this, EventArgs.Empty);
        menu.Items.Add(test);

        var settings = new MenuItem { Header = "设置" };
        settings.Click += (_, _) => SettingsRequested?.Invoke(this, EventArgs.Empty);
        menu.Items.Add(settings);

        menu.Items.Add(new Separator());

        var exit = new MenuItem { Header = "退出" };
        exit.Click += (_, _) => ExitRequested?.Invoke(this, EventArgs.Empty);
        menu.Items.Add(exit);

        _icon.ContextMenu = menu;
        _icon.TrayMouseDoubleClick += (_, _) => ShowMainWindowRequested?.Invoke(this, EventArgs.Empty);

        SetOverall(0);
        RunLog.Write("托盘图标已创建。");
    }

    public event EventHandler? ShowMainWindowRequested;

    public event EventHandler? ScanRequested;

    public event EventHandler? TestNotificationRequested;

    public event EventHandler? SettingsRequested;

    public event EventHandler? ExitRequested;

    /// <summary>整体状态：0=全部空闲，1=有机器在打印，2=有异常。</summary>
    public void SetOverall(int overall)
    {
        if (_disposed || overall == _currentOverall)
        {
            return;
        }

        try
        {
            var icon = TrayIconFactory.Create(overall);
            var old = _current;
            _current = icon;
            _currentOverall = overall;
            _icon.Icon = icon;
            _icon.ToolTipText = overall switch
            {
                1 => "3D 打印监控：有机器正在打印",
                2 => "3D 打印监控：有异常",
                _ => "3D 打印监控：全部空闲",
            };
            old?.Dispose();
            RunLog.Write($"托盘状态切换为 {overall}。");
        }
        catch (Exception ex)
        {
            RunLog.Write($"更新托盘图标失败：{ex.Message}");
        }
    }

    public void ShowBalloon(string title, string body, bool warning = false)
    {
        if (_disposed)
        {
            return;
        }

        try
        {
            _icon.ShowBalloonTip(title, body, warning ? BalloonIcon.Warning : BalloonIcon.Info);
        }
        catch (Exception ex)
        {
            RunLog.Write($"托盘气泡失败：{ex.Message}");
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _icon.Visibility = System.Windows.Visibility.Collapsed;
        _icon.Dispose();
        _current?.Dispose();
        _current = null;
    }
}
