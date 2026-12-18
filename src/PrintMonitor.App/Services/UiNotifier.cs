using System.Windows.Threading;
using PrintMonitor.App.Views;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Services;

/// <summary>
/// INotifier 的界面实现：把通知分发到弹窗、提示音、托盘气泡。
/// 通知可能来自任意线程，这里统一切回 UI Dispatcher。
///
/// 弹窗采用「接管」模式：同一时刻只允许一个提醒窗口，新通知到来时不再排队，
/// 而是把当前未确认的窗口内容替换为最新一条，并重新开始提示音。
/// 这样不会出现「前一条不确认，后面几条全被压住」的情况。
/// </summary>
public sealed class UiNotifier : INotifier
{
    private readonly Dispatcher _dispatcher;
    private readonly SoundService _sound;
    private readonly TrayService _tray;
    private readonly Func<string, string> _nameResolver;

    private AlertWindow? _current;
    private NotificationKind? _currentKind;
    private IReadOnlyList<string> _currentDeviceIds = Array.Empty<string>();
    private DispatcherTimer? _autoAckTimer;
    private int _supersededCount;
    private int _autoAckSeconds;

    public UiNotifier(
        Dispatcher dispatcher,
        SoundService sound,
        TrayService tray,
        Func<string, string> nameResolver)
    {
        _dispatcher = dispatcher;
        _sound = sound;
        _tray = tray;
        _nameResolver = nameResolver;
    }

    /// <summary>大于 0 时，弹窗在该秒数后自动点「知道了」，仅用于自动化验证。</summary>
    public int AutoAckSeconds
    {
        get => _autoAckSeconds;
        set => _autoAckSeconds = value;
    }

    /// <summary>
    /// 协议 §7：该设备该类型的警报是否已被确认。仅由 MainWindow 在局域网同步开启时注入判定；
    /// 同步关闭时为 null，弹窗/提示音行为与原来完全一致。
    /// </summary>
    public Func<string, NotificationKind, bool>? IsAcknowledged { get; set; }

    /// <summary>用户在提醒弹窗点「知道了」时回调（同步开启时用于确认对应警报并广播 alert.acked）。</summary>
    public Action<NotificationKind, IReadOnlyList<string>>? NotificationAcknowledged { get; set; }

    /// <summary>当前是否有弹窗开着。</summary>
    public bool HasOpenAlert => _current is not null;

    public Task ShowAsync(Notification notification, CancellationToken ct = default)
    {
        if (_dispatcher.HasShutdownStarted || _dispatcher.HasShutdownFinished)
        {
            return Task.CompletedTask;
        }

        if (_dispatcher.CheckAccess())
        {
            Handle(notification);
        }
        else
        {
            _dispatcher.InvokeAsync(() => Handle(notification), DispatcherPriority.ApplicationIdle);
        }

        return Task.CompletedTask;
    }

    private void Handle(Notification notification)
    {
        if (_dispatcher.HasShutdownStarted || _dispatcher.HasShutdownFinished)
        {
            return;
        }

        RunLog.Write($"收到通知：{notification.Kind} / {notification.Title}");

        // §7：这段等待聚合的 3 秒内若已被任一端确认（例如安卓端已读），不再弹窗/响铃/气泡。
        if (AllAcknowledged(notification.Kind, notification.DeviceIds))
        {
            RunLog.Write($"提醒对应警报已确认（双端已读），跳过弹窗与提示音：{notification.Kind} / {notification.Title}");
            return;
        }

        if (notification.Kind == NotificationKind.Offline)
        {
            // 离线只做托盘气泡，不弹窗。
            _tray.ShowBalloon(notification.Title, notification.Body, warning: true);
            RunLog.Write($"已显示托盘气泡（离线）：{notification.Title}");
            return;
        }

        var names = notification.DeviceIds
            .Select(_nameResolver)
            .Where(n => !string.IsNullOrWhiteSpace(n))
            .ToList();

        if (_current is null)
        {
            Open(notification, names);
            return;
        }

        Supersede(notification, names);
    }

    private void Open(Notification notification, IReadOnlyList<string> names)
    {
        var window = new AlertWindow(notification, names, _sound.DescribeHint());
        _current = window;
        _currentKind = notification.Kind;
        _currentDeviceIds = notification.DeviceIds;
        _supersededCount = 0;

        window.Acknowledged += OnAcknowledged;
        window.Show();
        window.Activate();
        window.Topmost = true;

        RunLog.Write($"弹出提醒窗口：{notification.Title}（设备 {names.Count} 台）");

        // 提示音按设置播放：1 次 / 3 次 / 无限循环（直到确认）。
        _sound.StartReminder(notification.Kind);
        ScheduleAutoAck(window);
    }

    /// <summary>已有未确认窗口：把内容替换为最新一条，并换用对应的提示音重新计时。</summary>
    private void Supersede(Notification notification, IReadOnlyList<string> names)
    {
        var window = _current!;
        _currentKind = notification.Kind;
        _currentDeviceIds = notification.DeviceIds;
        _supersededCount++;

        try
        {
            window.UpdateContent(notification, names, _supersededCount, _sound.DescribeHint());
        }
        catch (Exception ex)
        {
            RunLog.Write($"更新提醒窗口失败：{ex.Message}");
        }

        // 让用户注意到内容已经换了：抬到最前。
        try
        {
            window.Activate();
            window.Topmost = true;
        }
        catch
        {
            // 窗口正在关闭时可能抛异常，忽略。
        }

        RunLog.Write($"提醒已更新为最新一条（前一条未确认，累计合并 {_supersededCount} 条）：" +
                     $"{notification.Kind} / {notification.Title}");

        // 提示音切换为最新通知的音效，并重新按设置开始播放。
        _sound.StartReminder(notification.Kind);
        ScheduleAutoAck(window);
    }

    /// <summary>设置里的提示音开关 / 循环次数变了：正在响的提醒立刻跟着变，弹窗上的说明也同步更新。</summary>
    public void ApplySoundSettings()
    {
        var enabledBefore = _sound.Enabled;
        _sound.ApplySettings();
        _current?.SetSoundHint(_sound.DescribeHint());

        // 原来关着提示音、弹窗还开着，用户又打开了：给这一轮补上提示音。
        if (!enabledBefore && _sound.Enabled && _current is not null && _currentKind is not null)
        {
            _sound.StartReminder(_currentKind.Value);
        }
    }

    /// <summary>--auto-ack 验证用：每次接管都从最新一条重新计时。</summary>
    private void ScheduleAutoAck(AlertWindow window)
    {
        StopAutoAck();

        if (_autoAckSeconds <= 0)
        {
            return;
        }

        var timer = new DispatcherTimer(DispatcherPriority.Normal, _dispatcher)
        {
            Interval = TimeSpan.FromSeconds(_autoAckSeconds),
        };
        timer.Tick += (_, _) =>
        {
            timer.Stop();
            if (!ReferenceEquals(_current, window))
            {
                return;
            }

            RunLog.Write("自动点击「知道了」（--auto-ack）。");
            window.Acknowledge();
        };
        _autoAckTimer = timer;
        timer.Start();
    }

    private void StopAutoAck()
    {
        var timer = _autoAckTimer;
        _autoAckTimer = null;
        timer?.Stop();
    }

    private void OnAcknowledged(object? sender, EventArgs e)
    {
        if (sender is AlertWindow window)
        {
            window.Acknowledged -= OnAcknowledged;
        }

        var kind = _currentKind;
        var deviceIds = _currentDeviceIds;
        StopAutoAck();
        _current = null;
        _currentKind = null;
        _currentDeviceIds = Array.Empty<string>();
        _supersededCount = 0;
        RunLog.Write("用户已确认提醒。");

        _sound.Stop();

        // §7：同步开启时，弹窗「知道了」同时确认对应警报（标记已读并广播 alert.acked，安卓端一起停音）。
        if (kind is not null && deviceIds.Count > 0)
        {
            try
            {
                NotificationAcknowledged?.Invoke(kind.Value, deviceIds);
            }
            catch (Exception ex)
            {
                RunLog.Write($"通知确认回调失败（{ex.GetType().Name}）。");
            }
        }
    }

    /// <summary>
    /// 同步层有警报被确认（可能来自安卓端）：若当前弹窗里的设备已全部被确认，
    /// 立即停止提示音并关闭弹窗（协议 §7「任一端确认后两端都停止提示音并移除警报」）。
    /// 可在任意线程调用，内部切回 UI 线程。
    /// </summary>
    public void RecheckCurrent()
    {
        if (_dispatcher.HasShutdownStarted || _dispatcher.HasShutdownFinished)
        {
            return;
        }

        if (!_dispatcher.CheckAccess())
        {
            _dispatcher.BeginInvoke(new Action(RecheckCurrent), DispatcherPriority.Normal);
            return;
        }

        if (_current is null || _currentKind is not { } kind)
        {
            return;
        }

        if (!AllAcknowledged(kind, _currentDeviceIds))
        {
            return;
        }

        var window = _current;
        StopAutoAck();
        _current = null;
        _currentKind = null;
        _currentDeviceIds = Array.Empty<string>();
        _supersededCount = 0;
        window.Acknowledged -= OnAcknowledged;
        _sound.Stop();
        RunLog.Write("提醒对应警报已确认（另一端已读），已停止提示音并关闭弹窗。");
        try
        {
            window.Close();
        }
        catch (Exception)
        {
            // 窗口可能已经关了。
        }
    }

    private bool AllAcknowledged(NotificationKind kind, IReadOnlyList<string>? deviceIds)
    {
        var predicate = IsAcknowledged;
        if (predicate is null || deviceIds is null || deviceIds.Count == 0)
        {
            return false;
        }

        foreach (var id in deviceIds)
        {
            if (!predicate(id, kind))
            {
                return false;
            }
        }

        return true;
    }

    /// <summary>退出前关闭残留弹窗并停掉声音。</summary>
    public void CloseAll()
    {
        StopAutoAck();
        var window = _current;
        _current = null;
        _currentKind = null;
        _currentDeviceIds = Array.Empty<string>();
        _supersededCount = 0;
        _sound.Stop();

        if (window is not null)
        {
            // 退出阶段关窗不再算「用户确认」，先摘掉回调避免多余的日志。
            window.Acknowledged -= OnAcknowledged;
            try
            {
                window.Close();
            }
            catch
            {
                // 忽略。
            }
        }
    }
}
