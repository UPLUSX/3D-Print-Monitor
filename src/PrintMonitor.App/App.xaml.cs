using System.Windows;
using System.Windows.Threading;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.App;

/// <summary>
/// 应用入口：单实例校验、托盘常驻、组合根接线、命令行开关。
/// 命令行：
///   --sim                 使用模拟实现（存储/发现/监控全部是内存版）
///   --sim-finish=秒       模拟多少秒后打印完成（默认 15）
///   --sim-multi           模拟两台机器同时完成
///   --sim-fail=秒         模拟多少秒后失败
///   --sim-offline=秒      模拟多少秒后离线
///   --sim-loop            完成后继续开新任务
///   --sim-no-stores       模拟模式下不接历史与状态日志（验证界面在存储为 null 时不崩）
///   --minimized           启动时不显示主窗口
///   --show-window-after=秒 该秒数后显示主窗口（配合 --minimized 验证）
///   --window-size=WxH      按 DIP 指定主窗口尺寸（截图核对用）
///   --log=路径            把运行日志写到文件（验证用）
///   --auto-ack=秒         提醒弹窗在该秒数后自动点「知道了」（验证用）
///   --exit-after=秒       运行该秒数后自动退出（验证用）
///   --close-window-after=秒  该秒数后模拟点主窗口右上角关闭（验证"最小化到托盘"）
///   --open-scan-after=秒   该秒数后自动打开「扫描添加设备」对话框（验证用）
///   --open-settings-after=秒 该秒数后自动打开设置窗口（验证用）
///   --auto-add=秒          对话框扫描完成后自动勾选并确认（验证用）
///   --select-first-after=秒 该秒数后自动选中列表第一台设备（验证详情面板）
///   --detail-segment=0|1|2 检查器默认分段：任务 / 历史 / 时间线（验证用）
///   --rename-first-after=秒 该秒数后对第一台设备弹改名对话框（验证用）
///   --rename-to=名称        改名对话框里预填的名称（默认「自动化改名测试」）
///   --confirm-delay=秒      改名/删除对话框在该秒数后自动确认（默认 2，验证用）
///   --delete-first-after=秒 该秒数后对第一台设备弹删除确认框（验证用）
///   --verify-report-after=秒[,秒...] 该秒数后把界面状态写进运行日志（验证用，可写多个时间点）
///   --theme=light|dark|system 强制指定界面主题（验证截图用，不写回设置；默认按设置里的模式）
///   --lan-sync            强制开启局域网同步（验证用，不改设置；默认按设置里的「开启局域网同步」）
///   --lan-sync-port=端口  覆盖监听端口（验证用，不改设置）
///   --auto-pair=allow|reject|timeout 配对确认窗自动应答（验证用；默认弹真实确认窗）
///   --auto-pair-delay=秒  自动允许/拒绝前的等待秒数（默认 1，验证用）
/// </summary>
public partial class App : Application
{
    private const string MutexName = @"Local\PrintMonitor.SingleInstance";

    private Mutex? _mutex;
    private TrayService? _tray;
    private SoundService? _sound;
    private UiNotifier? _notifier;
    private StatusTracker? _tracker;
    private MainWindow? _mainWindow;
    private AppServices? _services;
    private DispatcherTimer? _exitTimer;
    private EventHandler<string>? _diagnosticHandler;
    private bool _exiting;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        var args = RunLog.ParseArgs(e.Args);
        RunLog.Init(e.Args);
        RunLog.RegisterGlobalHandlers();
        StartHeartbeat();

        // 关机/注销时 CLR 不走 ProcessExit，单独记一笔，避免下次启动误判「上次异常结束」。
        SessionEnding += OnSessionEnding;

        // 单实例：第二个实例提示并退出。
        _mutex = new Mutex(initiallyOwned: true, MutexName, out var createdNew);
        if (!createdNew)
        {
            RunLog.Write("检测到已有实例，退出。");
            MessageBox.Show(
                "3D 打印监控已经在运行了。\n请在系统托盘里找到它的图标。",
                "3D 打印监控",
                MessageBoxButton.OK,
                MessageBoxImage.Information);
            Shutdown();
            return;
        }

        var sim = RunLog.GetBool(args, "sim");
        var settings = AppSettings.Load();

        // 手改坏的 settings.json（端口越界/为 0）回退默认 8765，避免局域网同步以非法端口启动。
        if (settings.LanSyncPort < SyncProtocol.MinPort || settings.LanSyncPort > SyncProtocol.MaxPort)
        {
            RunLog.Write($"设置里的局域网同步端口 {settings.LanSyncPort} 无效，回退默认 {SyncProtocol.DefaultPort}。");
            settings.LanSyncPort = SyncProtocol.DefaultPort;
        }

        // 主题必须在建窗口之前定下来：调色板整本替换后，窗口第一次渲染就是目标配色，不会先闪一下浅色。
        var themeOverride = ParseThemeMode(args);
        var theme = themeOverride ?? settings.Theme;
        ThemeService.Initialize(theme);
        RunLog.Write($"界面主题：模式={theme}，实际={(ThemeService.IsDark ? "深色" : "浅色")}" +
                     (themeOverride is null ? "（来自设置）" : "（命令行覆盖）") + "。");

        _sound = new SoundService(settings);
        _tray = new TrayService();
        _tray.ShowMainWindowRequested += (_, _) => ShowMainWindow();
        _tray.ScanRequested += (_, _) => ShowScan();
        _tray.TestNotificationRequested += (_, _) => _mainWindow?.SendTestNotification();
        _tray.SettingsRequested += (_, _) => ShowSettings();
        _tray.ExitRequested += (_, _) => ExitApplication();

        _notifier = new UiNotifier(Dispatcher, _sound, _tray, ResolveDeviceName);
        _notifier.AutoAckSeconds = RunLog.GetInt(args, "auto-ack", 0);

        // 接入真实实现（存储 / 适配器 / 发现 / 监控核心）；--sim 时由组合根返回 null 走模拟实现。
        CompositionRoot.Override = RealComposition.Create;

        _services = CompositionRoot.Create(sim, _notifier, args);

        // 局域网同步（协议 §1–§8）：真实模式与 --sim 都接同一个宿主；默认不启动监听，设置里开启或 --lan-sync 验证时启动。
        // 配对确认窗由 App 层实现（WpfPairingPrompt → PairingDialog），同步层只依赖注入的 IPairingPrompt。
        var syncArgs = new Dictionary<string, string>(args, StringComparer.OrdinalIgnoreCase);
        var syncPort = RunLog.GetInt(syncArgs, "lan-sync-port", settings.LanSyncPort);
        if (syncPort < SyncProtocol.MinPort || syncPort > SyncProtocol.MaxPort)
        {
            RunLog.Write($"命令行 --lan-sync-port={syncPort} 超出范围，改用设置端口 {settings.LanSyncPort}。");
            syncPort = settings.LanSyncPort;
        }

        var pairingPrompt = new WpfPairingPrompt(Dispatcher, () => _mainWindow, EnsureMainWindowForPairing)
        {
            AutoMode = ParseAutoPairMode(syncArgs),
            AutoDelaySeconds = Math.Max(0, RunLog.GetInt(syncArgs, "auto-pair-delay", 1)),
        };
        var syncHost = new LanSyncHost(
            new LanSyncOptions
            {
                Port = syncPort,
                PcName = null,
                Log = message => RunLog.Write($"[同步] {message}"),
            },
            _services.Monitor,
            _services.Credentials,
            pairingPrompt);
        _services = _services with { Sync = syncHost };
        RunLog.Write($"局域网同步：设置={(settings.LanSyncEnabled ? "开启" : "关闭")}，端口={syncPort}" +
                     (RunLog.GetBool(syncArgs, "lan-sync") ? "，命令行强制开启（--lan-sync）" : string.Empty) + "。");

        // 设备级诊断（掉线原因、超时、连接失败）只进界面日志的话，排查时无从下手，这里同步写文件。
        // Diagnostic 可能在任意线程触发，RunLog 自身线程安全，直接写即可；不碰 UI。
        _diagnosticHandler = (_, message) => RunLog.Write($"[设备] {message}");
        _services.Monitor.Diagnostic += _diagnosticHandler;

        _tracker = new StatusTracker(_services.Monitor);
        // OverallChanged 可能在监控线程触发，托盘图标必须在 UI 线程更新。
        _tracker.OverallChanged += overall => Dispatcher.BeginInvoke(
            new Action(() => _tray.SetOverall(overall)));

        _mainWindow = new MainWindow(_services, _notifier, _tray, settings, _tracker);

        // 窗口里的"测试提醒"和托盘共用同一个 INotifier。
        DispatcherUnhandledException += OnDispatcherUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += (_, ex) =>
            RunLog.Write($"未处理异常：{ex.ExceptionObject}");

        try
        {
            await _services.Monitor.StartAsync();
        }
        catch (Exception ex)
        {
            RunLog.Write($"启动监控失败：{ex}");
            MessageBox.Show($"启动监控失败：{ex.Message}", "3D 打印监控", MessageBoxButton.OK, MessageBoxImage.Error);
        }

        _tracker.Refresh();
        _mainWindow.RefreshDevices();

        // 局域网同步：仅在设置里开启（或命令行 --lan-sync 验证）时才真正监听端口；默认关闭，不影响现有用户。
        if (settings.LanSyncEnabled || RunLog.GetBool(syncArgs, "lan-sync"))
        {
            var sync = _services.Sync;
            if (sync is not null && await sync.StartAsync())
            {
                RunLog.Write($"局域网同步已开启，监听：{string.Join("、", sync.ListenEndpoints)}");
            }
            else
            {
                RunLog.Write($"局域网同步开启失败（不自动改动设置，可在设置里重试）：{sync?.LastError ?? "未创建同步宿主"}");
            }
        }

        // 验证钩子要在显示窗口之前挂上：窗口显示时的任何异常都不该让后续流程（含 --exit-after）失效。
        SetupVerificationHooks(args);

        if (RunLog.GetBool(args, "minimized"))
        {
            RunLog.Write("以 --minimized 启动，不显示主窗口。");
        }
        else
        {
            _mainWindow.ShowAndActivate();
        }

        RunLog.Write("启动完成，进入托盘常驻。");
    }

    private void SetupVerificationHooks(IReadOnlyDictionary<string, string> args)
    {
        var dict = new Dictionary<string, string>(args, StringComparer.OrdinalIgnoreCase);

        // --window-size=1260x760：按 DIP 指定主窗口尺寸（仅用于截图核对）。
        if (dict.TryGetValue("window-size", out var sizeText))
        {
            var parts = sizeText.Split('x', 'X');
            if (parts.Length == 2
                && int.TryParse(parts[0], out var width) && width > 0
                && int.TryParse(parts[1], out var height) && height > 0
                && _mainWindow is not null)
            {
                _mainWindow.Width = width;
                _mainWindow.Height = height;
                RunLog.Write($"[验证] 主窗口尺寸设为 {width}x{height} DIP。");
            }
        }

        var closeAfter = RunLog.GetInt(dict, "close-window-after", 0);
        if (closeAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(closeAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("模拟点击主窗口右上角关闭。");
                _mainWindow?.Close();
            };
            t.Start();
        }

        var autoAdd = RunLog.GetInt(dict, "auto-add", 0);
        var showWindowAfter = RunLog.GetInt(dict, "show-window-after", 0);
        if (showWindowAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(showWindowAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("自动显示主窗口（--show-window-after）。");
                _mainWindow?.ShowAndActivate();
            };
            t.Start();
        }

        var scanAfter = RunLog.GetInt(dict, "open-scan-after", 0);
        var settingsAfter = RunLog.GetInt(dict, "open-settings-after", 0);
        if (settingsAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(settingsAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("自动打开设置窗口（--open-settings-after）。");
                ShowSettings();
            };
            t.Start();
        }
        if (scanAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(scanAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("自动打开「扫描添加设备」对话框。");
                if (_mainWindow is not null)
                {
                    _mainWindow.AutoAddSeconds = autoAdd;
                }

                ShowScan();
            };
            t.Start();
        }

        var selectFirstAfter = RunLog.GetInt(dict, "select-first-after", 0);
        var selectIndex = RunLog.GetInt(dict, "select-index", 0);
        if (selectFirstAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(selectFirstAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                _mainWindow?.SelectDeviceAt(selectIndex);
            };
            t.Start();
        }

        // --detail-segment=1/2：直接切到「历史」或「时间线」分段（验证用）。
        var detailSegment = RunLog.GetInt(dict, "detail-segment", -1);
        if (detailSegment >= 0)
        {
            _mainWindow?.SetDetailSegment(detailSegment);
        }

        // 改名 / 删除对话框里的自动确认延迟（验证用，默认 2 秒）。
        var confirmDelay = Math.Max(1, RunLog.GetInt(dict, "confirm-delay", 2));

        var renameAfter = RunLog.GetInt(dict, "rename-first-after", 0);
        if (renameAfter > 0)
        {
            var newName = dict.TryGetValue("rename-to", out var v) && !string.IsNullOrWhiteSpace(v)
                ? v
                : "自动化改名测试";
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(renameAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("自动打开改名对话框。");
                _mainWindow?.AutoRenameFirstDevice(confirmDelay, newName);
            };
            t.Start();
        }

        var deleteAfter = RunLog.GetInt(dict, "delete-first-after", 0);
        if (deleteAfter > 0)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(deleteAfter) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                RunLog.Write("自动打开删除确认框。");
                _mainWindow?.AutoDeleteFirstDevice(confirmDelay);
            };
            t.Start();
        }

        // 可以写多个时间点，逗号分隔，例如 --verify-report-after=5,9,13
        var reportAfter = dict.TryGetValue("verify-report-after", out var reportRaw)
            ? reportRaw.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
                .Select(s => int.TryParse(s, out var n) ? n : 0)
                .Where(n => n > 0)
                .ToList()
            : new List<int>();

        foreach (var seconds in reportAfter)
        {
            var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(seconds) };
            t.Tick += (_, _) =>
            {
                t.Stop();
                _mainWindow?.WriteVerifyReport();
            };
            t.Start();
        }

        var exitAfter = RunLog.GetInt(dict, "exit-after", 0);
        if (exitAfter > 0)
        {
            _exitTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(exitAfter) };
            _exitTimer.Tick += (_, _) =>
            {
                _exitTimer!.Stop();
                RunLog.Write($"到达 --exit-after={exitAfter} 秒，自动退出。");
                ExitApplication();
            };
            _exitTimer.Start();
        }
    }

    /// <summary>
    /// 解析 --theme=light|dark|system 命令行覆盖（只用于截图验证，不写回设置）。
    /// 值不认识时返回 null，退回设置里的模式。
    /// </summary>
    private static ThemeMode? ParseThemeMode(IReadOnlyDictionary<string, string> args)
    {
        if (!args.TryGetValue("theme", out var text) || string.IsNullOrWhiteSpace(text))
        {
            return null;
        }

        return text.Trim().ToLowerInvariant() switch
        {
            "light" => ThemeMode.Light,
            "dark" => ThemeMode.Dark,
            "system" => ThemeMode.System,
            _ => null,
        };
    }

    /// <summary>配对请求到达时把主窗口从托盘显示出来，作为确认窗的 Owner（确认窗在 UI 线程弹出）。</summary>
    private void EnsureMainWindowForPairing()
    {
        if (_mainWindow is not null && !_mainWindow.IsVisible)
        {
            _mainWindow.ShowAndActivate();
        }
    }

    /// <summary>解析 --auto-pair=allow|reject|timeout（验证用；不认识的值按弹真实确认窗处理）。</summary>
    private static AutoPairMode ParseAutoPairMode(IReadOnlyDictionary<string, string> args)
    {
        if (!args.TryGetValue("auto-pair", out var text) || string.IsNullOrWhiteSpace(text))
        {
            return AutoPairMode.None;
        }

        return text.Trim().ToLowerInvariant() switch
        {
            "allow" => AutoPairMode.Allow,
            "reject" => AutoPairMode.Reject,
            "timeout" => AutoPairMode.Timeout,
            _ => AutoPairMode.None,
        };
    }

    private string ResolveDeviceName(string deviceId)
    {
        var d = _services?.Monitor.Devices.FirstOrDefault(
            x => string.Equals(x.Id, deviceId, StringComparison.OrdinalIgnoreCase));
        return d?.DisplayName ?? d?.Model ?? deviceId;
    }

    private void ShowMainWindow() => _mainWindow?.ShowAndActivate();

    private void ShowScan()
    {
        if (_mainWindow is null)
        {
            return;
        }

        if (!_mainWindow.IsVisible)
        {
            _mainWindow.ShowAndActivate();
        }

        _mainWindow.ShowAddDeviceDialog();
    }

    private void ShowSettings()
    {
        if (_mainWindow is null)
        {
            return;
        }

        if (!_mainWindow.IsVisible)
        {
            _mainWindow.ShowAndActivate();
        }

        _mainWindow.ShowSettings();
    }

    private void OnDispatcherUnhandledException(object sender, DispatcherUnhandledExceptionEventArgs e)
    {
        // 这里只记日志、不弹框：弹框会在异常处理中再次进入 Dispatcher，容易递归爆栈。
        RunLog.Write($"UI 未处理异常：{e.Exception}");
        e.Handled = true;
    }

    /// <summary>系统关机/注销：先落一条日志，RunLog 下次启动据此不再误报「异常结束」。</summary>
    private void OnSessionEnding(object sender, SessionEndingCancelEventArgs e)
    {
        RunLog.Write($"系统即将关机/注销（SessionEnding）。原因={e.ReasonSessionEnding}");
    }

    /// <summary>退出阶段摘掉全局订阅，避免关闭过程中还在往日志里写诊断。</summary>
    private void DetachGlobalHandlers()
    {
        if (_diagnosticHandler is not null && _services is not null)
        {
            try
            {
                _services.Monitor.Diagnostic -= _diagnosticHandler;
            }
            catch
            {
                // 监控已在释放中，忽略。
            }
        }

        _diagnosticHandler = null;
        SessionEnding -= OnSessionEnding;
    }

    /// <summary>
    /// 每 30 秒刷新一次心跳文件。进程被强杀或崩溃时日志可能来不及写，
    /// 心跳文件能看出它最后存活的时间，配合日志里的 ProcessExit 标记就能区分"正常退出"和"被杀"。
    /// </summary>
    private void StartHeartbeat()
    {
        try
        {
            var dir = System.IO.Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "PrintMonitor");
            System.IO.Directory.CreateDirectory(dir);
            var path = System.IO.Path.Combine(dir, "heartbeat.txt");

            var timer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(30) };
            timer.Tick += (_, _) =>
            {
                try
                {
                    System.IO.File.WriteAllText(
                        path, $"{DateTime.Now:yyyy-MM-dd HH:mm:ss} PID={Environment.ProcessId}");
                }
                catch
                {
                    // 心跳写不进去不影响主流程。
                }
            };
            timer.Start();
        }
        catch
        {
            // 心跳只是诊断手段，失败不影响主流程。
        }
    }

    private async void ExitApplication()
    {
        if (_exiting)
        {
            return;
        }

        _exiting = true;
        RunLog.Write("开始退出。");

        // 先摘订阅：后面停监控时会触发一堆诊断，不该再写进退出日志。
        DetachGlobalHandlers();

        try
        {
            _notifier?.CloseAll();
            if (_services is not null)
            {
                // 先广播 pc.shutdown 并停掉监听，再停监控（退出时安卓端能立即切回直连）。
                if (_services.Sync is not null)
                {
                    try
                    {
                        await _services.Sync.StopAsync();
                    }
                    catch (Exception ex)
                    {
                        RunLog.Write($"停止局域网同步时出错：{ex.Message}");
                    }
                }

                await _services.Monitor.StopAsync();
                await _services.Monitor.DisposeAsync();

                if (_services.Sync is not null)
                {
                    try
                    {
                        await _services.Sync.DisposeAsync();
                    }
                    catch (Exception ex)
                    {
                        RunLog.Write($"释放局域网同步时出错：{ex.Message}");
                    }
                }
            }
        }
        catch (Exception ex)
        {
            RunLog.Write($"停止监控时出错：{ex.Message}");
        }

        if (_mainWindow is not null)
        {
            _mainWindow.AllowRealClose = true;
            _mainWindow.Close();
        }

        _tracker?.Dispose();
        _tray?.Dispose();
        _sound?.Dispose();

        try
        {
            _mutex?.ReleaseMutex();
        }
        catch
        {
            // 忽略。
        }

        _mutex?.Dispose();
        RunLog.Write("已退出。");
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        DetachGlobalHandlers();

        // 非 ExitApplication 路径退出（例如系统关机）：尽力广播 pc.shutdown 并停掉监听，最多等 2 秒。
        var sync = _services?.Sync;
        if (sync is not null)
        {
            try
            {
                sync.StopAsync().Wait(TimeSpan.FromSeconds(2));
            }
            catch (Exception)
            {
                // 进程正在退出，忽略。
            }
        }

        _tray?.Dispose();
        _sound?.Dispose();
        _mutex?.Dispose();
        base.OnExit(e);
    }
}
