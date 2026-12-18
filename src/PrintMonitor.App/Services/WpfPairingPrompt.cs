using System.Windows;
using System.Windows.Threading;
using PrintMonitor.App.Views;
using PrintMonitor.Sync;

namespace PrintMonitor.App.Services;

/// <summary>命令行验证用：自动应答配对确认窗（正常运行时为 None，必须人工点「允许」）。</summary>
public enum AutoPairMode
{
    None,
    Allow,
    Reject,
    Timeout,
}

/// <summary>
/// IPairingPrompt 的 WPF 实现：把同步层（HTTP 线程）的配对请求切回 UI 线程，
/// 弹出与现有对话框同风格的 <see cref="PairingDialog"/>，显示设备名与 IP，60 秒未操作按超时处理。
/// 弹窗时若主窗口在托盘里，会先把它显示出来作为 Owner，避免确认窗孤零零地出现。
/// </summary>
public sealed class WpfPairingPrompt : IPairingPrompt
{
    private readonly Dispatcher _dispatcher;
    private readonly Func<Window?> _ownerProvider;
    private readonly Action _ensureMainWindow;
    private readonly TimeSpan _timeout;
    private PairingDialog? _activeDialog;

    public WpfPairingPrompt(
        Dispatcher dispatcher,
        Func<Window?> ownerProvider,
        Action ensureMainWindow,
        TimeSpan? timeout = null)
    {
        _dispatcher = dispatcher ?? throw new ArgumentNullException(nameof(dispatcher));
        _ownerProvider = ownerProvider ?? throw new ArgumentNullException(nameof(ownerProvider));
        _ensureMainWindow = ensureMainWindow ?? throw new ArgumentNullException(nameof(ensureMainWindow));
        _timeout = timeout is { } t && t > TimeSpan.Zero ? t : SyncProtocol.PairingTimeout;
    }

    /// <summary>--auto-pair=allow|reject|timeout 验证用；None 时弹真实确认窗。</summary>
    public AutoPairMode AutoMode { get; set; } = AutoPairMode.None;

    /// <summary>自动允许/拒绝前的等待秒数（仅验证用）。</summary>
    public int AutoDelaySeconds { get; set; } = 1;

    public async Task<PairingDecision> ConfirmAsync(PairingRequest request, CancellationToken ct)
    {
        if (AutoMode != AutoPairMode.None)
        {
            return await AutoConfirmAsync(request, ct).ConfigureAwait(false);
        }

        var tcs = new TaskCompletionSource<PairingDecision>(TaskCreationOptions.RunContinuationsAsynchronously);

        _ = _dispatcher.BeginInvoke(new Action(() =>
        {
            if (ct.IsCancellationRequested)
            {
                tcs.TrySetResult(PairingDecision.Timeout);
                return;
            }

            try
            {
                _ensureMainWindow();
                var owner = _ownerProvider();
                var dialog = new PairingDialog(request, (int)Math.Ceiling(_timeout.TotalSeconds));
                if (owner is { IsLoaded: true })
                {
                    dialog.Owner = owner;
                }

                _activeDialog = dialog;
                dialog.ShowDialog();
                _activeDialog = null;
                tcs.TrySetResult(dialog.Decision);
            }
            catch (Exception ex)
            {
                _activeDialog = null;
                RunLog.Write($"配对确认窗异常（{ex.GetType().Name}），按拒绝处理。");
                tcs.TrySetResult(PairingDecision.Reject);
            }
        }));

        // 同步层 60 秒超时会取消 ct：关闭确认窗并按超时返回（即使窗口还没关完）。
        using var registration = ct.Register(() =>
        {
            tcs.TrySetResult(PairingDecision.Timeout);
            _ = _dispatcher.BeginInvoke(new Action(() =>
            {
                var dialog = _activeDialog;
                if (dialog is null)
                {
                    return;
                }

                try
                {
                    dialog.Close();
                }
                catch (Exception)
                {
                    // 窗口可能已经关闭。
                }
            }));
        });

        return await tcs.Task.ConfigureAwait(false);
    }

    private async Task<PairingDecision> AutoConfirmAsync(PairingRequest request, CancellationToken ct)
    {
        RunLog.Write($"[验证] 自动应答配对请求（{AutoMode}）：{request.DeviceName}（{request.RemoteIp}）。");

        if (AutoMode == AutoPairMode.Timeout)
        {
            // 一直等到配对服务 60 秒超时取消 ct，返回 Timeout（与真实用户不操作一致）。
            try
            {
                await Task.Delay(_timeout, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return PairingDecision.Timeout;
            }

            return PairingDecision.Timeout;
        }

        var decision = AutoMode == AutoPairMode.Allow ? PairingDecision.Allow : PairingDecision.Reject;
        try
        {
            if (AutoDelaySeconds > 0)
            {
                await Task.Delay(TimeSpan.FromSeconds(AutoDelaySeconds), ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            return PairingDecision.Timeout;
        }

        RunLog.Write($"[验证] 已自动{(decision == PairingDecision.Allow ? "允许" : "拒绝")}配对：{request.DeviceName}。");
        return decision;
    }
}
