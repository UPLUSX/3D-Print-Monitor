using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;
using PrintMonitor.App.Services;

namespace PrintMonitor.App.Views;

/// <summary>重命名设备对话框：预填当前名，校验非空。</summary>
public partial class RenameDeviceDialog : Window
{
    public RenameDeviceDialog(string currentName)
    {
        InitializeComponent();
        NameBox.Text = currentName ?? string.Empty;
        Loaded += (_, _) =>
        {
            NameBox.Focus();
            NameBox.SelectAll();
        };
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

    /// <summary>用户确认后的新名称（已去首尾空白）。</summary>
    public string NewName => NameBox.Text.Trim();

    /// <summary>大于 0 时，该秒数后自动确认，仅用于自动化验证。</summary>
    public int AutoConfirmSeconds { get; set; }

    private bool _closed;

    protected override void OnClosed(EventArgs e)
    {
        _closed = true;
        base.OnClosed(e);
    }

    private void NameBox_TextChanged(object sender, System.Windows.Controls.TextChangedEventArgs e)
        => ErrorText.Text = string.Empty;

    private void Ok_Click(object sender, RoutedEventArgs e) => Confirm();

    private void Cancel_Click(object sender, RoutedEventArgs e) => Close();

    private void Confirm()
    {
        if (_closed)
        {
            // 窗口已经关掉了（用户手快，或自动确认晚到），再设 DialogResult 会抛异常。
            return;
        }

        if (string.IsNullOrWhiteSpace(NameBox.Text))
        {
            ErrorText.Text = "名称不能为空。";
            NameBox.Focus();
            return;
        }

        DialogResult = true;
        Close();
    }

    /// <summary>自动化验证用：延迟若干秒后自动点「确定」。</summary>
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
