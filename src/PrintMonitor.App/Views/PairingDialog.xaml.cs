using System.ComponentModel;
using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;
using PrintMonitor.App.Services;
using PrintMonitor.Sync;

namespace PrintMonitor.App.Views;

/// <summary>
/// 协议 §2 配对确认窗：显示请求方设备名与 IP，允许 / 拒绝，60 秒未操作自动拒绝（超时）。
/// 风格与 ConfirmDialog 一致；默认焦点在「拒绝」，Enter / Esc 均按拒绝处理，避免误放行。
/// </summary>
public partial class PairingDialog : Window
{
    private readonly DispatcherTimer _timer;
    private int _remainingSeconds;
    private bool _decided;
    private bool _closed;

    public PairingDialog(PairingRequest request, int timeoutSeconds = 60)
    {
        InitializeComponent();

        DeviceNameText.Text = string.IsNullOrWhiteSpace(request.DeviceName) ? "未知设备" : request.DeviceName;
        IpText.Text = string.IsNullOrWhiteSpace(request.RemoteIp) ? "未知" : request.RemoteIp;
        if (string.IsNullOrWhiteSpace(request.AppVersion))
        {
            VersionRow.Visibility = Visibility.Collapsed;
        }
        else
        {
            VersionText.Text = request.AppVersion;
        }

        _remainingSeconds = Math.Max(1, timeoutSeconds);
        UpdateCountdown();

        _timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _timer.Tick += (_, _) =>
        {
            _remainingSeconds--;
            if (_remainingSeconds <= 0)
            {
                Decide(PairingDecision.Timeout);
                return;
            }

            UpdateCountdown();
        };

        Loaded += (_, _) =>
        {
            RejectButton.Focus();
            _timer.Start();
        };
    }

    /// <summary>用户选择：Allow / Reject / Timeout（60 秒未操作，或未选择就关闭窗口按拒绝处理）。</summary>
    public PairingDecision Decision { get; private set; } = PairingDecision.Reject;

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        WindowEffects.Apply(this, useBackdrop: false);
    }

    protected override void OnClosed(EventArgs e)
    {
        _timer.Stop();
        _closed = true;
        base.OnClosed(e);
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        _timer.Stop();
        if (!_decided)
        {
            // 按 Esc / 关闭窗口都视为拒绝（超时由定时器先置 Timeout）。
            _decided = true;
            Decision = PairingDecision.Reject;
        }

        base.OnClosing(e);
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
        catch (Exception)
        {
            // 极少数情况下（窗口已释放）会抛错，忽略。
        }
    }

    private void Allow_Click(object sender, RoutedEventArgs e) => Decide(PairingDecision.Allow);

    private void Decide(PairingDecision decision)
    {
        if (_closed || _decided)
        {
            return;
        }

        _decided = true;
        Decision = decision;
        Close();
    }

    private void UpdateCountdown()
        => CountdownText.Text = $"请在 {_remainingSeconds} 秒内操作；超时将自动拒绝（剩余 {_remainingSeconds} 秒）。";
}
