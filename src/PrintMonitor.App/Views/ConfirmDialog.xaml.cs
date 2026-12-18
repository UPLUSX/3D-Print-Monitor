using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;
using PrintMonitor.App.Services;

namespace PrintMonitor.App.Views;

/// <summary>二次确认对话框：删除设备这类不可逆操作前用。</summary>
public partial class ConfirmDialog : Window
{
    public ConfirmDialog(string title, string message, string yesText = "删除", string noText = "取消")
    {
        InitializeComponent();
        TitleText.Text = title;
        MessageText.Text = message;
        YesButton.Content = yesText;
        NoButton.Content = noText;
        Loaded += (_, _) => NoButton.Focus();
    }

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        WindowEffects.Apply(this, useBackdrop: false);
    }

    /// <summary>无边框窗口：按住卡片空白处可以拖动。</summary>
    private void Root_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton != MouseButton.Left)
        {
            return;
        }

        try
        {
            DragMove();
        }
        catch
        {
            // 极少数情况下（窗口已释放）会抛错，忽略。
        }
    }

    /// <summary>大于 0 时，该秒数后自动点「确认」，仅用于自动化验证。</summary>
    public int AutoConfirmSeconds { get; set; }

    private bool _closed;

    protected override void OnClosed(EventArgs e)
    {
        _closed = true;
        base.OnClosed(e);
    }

    private void Yes_Click(object sender, RoutedEventArgs e) => Confirm();

    private void No_Click(object sender, RoutedEventArgs e) => Close();

    private void Confirm()
    {
        if (_closed)
        {
            // 窗口已经关掉了（用户手快，或自动确认晚到），再设 DialogResult 会抛异常。
            return;
        }

        DialogResult = true;
        Close();
    }

    /// <summary>自动化验证用：延迟若干秒后自动点确认。</summary>
    public void StartAutoConfirm()
    {
        if (AutoConfirmSeconds <= 0)
        {
            return;
        }

        var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(AutoConfirmSeconds) };
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            if (!_closed && IsVisible)
            {
                Confirm();
            }
        };

        timer.Start();
    }
}
