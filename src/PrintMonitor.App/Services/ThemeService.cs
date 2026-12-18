using System.Windows;
using System.Windows.Media;
using Microsoft.Win32;

namespace PrintMonitor.App.Services;

/// <summary>主题模式：跟随系统 / 固定浅色 / 固定深色。</summary>
public enum ThemeMode
{
    System,
    Light,
    Dark,
}

/// <summary>
/// 主题引擎：把 App.xaml 里合并的 Palette.*.xaml 整本换掉，视图里的 DynamicResource 会重新求值，
/// 不需要重启程序。字体、字号、圆角、间距不在调色板里，换肤只涉及颜色与画刷。
/// </summary>
public static class ThemeService
{
    private const string LightPalette = "/PrintMonitor.App;component/Themes/Palette.Light.xaml";
    private const string DarkPalette = "/PrintMonitor.App;component/Themes/Palette.Dark.xaml";

    private static readonly Uri LightPaletteUri = new(LightPalette, UriKind.Relative);
    private static readonly Uri DarkPaletteUri = new(DarkPalette, UriKind.Relative);

    private static readonly object Gate = new();

    private static bool _initialized;
    private static bool _systemEventsHooked;
    private static ThemeMode _mode = ThemeMode.System;
    private static bool _isDark;

    /// <summary>调色板已替换、窗口原生标题栏已重刷之后触发（UI 线程）。</summary>
    public static event EventHandler? Changed;

    /// <summary>用户选择的模式（跟随系统 / 浅色 / 深色）。</summary>
    public static ThemeMode Mode => _mode;

    /// <summary>实际生效的是否为深色（跟随系统时按注册表解析）。</summary>
    public static bool IsDark => _isDark;

    /// <summary>启动时调用一次：解析模式、替换调色板、开始监听系统主题变化。</summary>
    public static void Initialize(ThemeMode mode)
    {
        lock (Gate)
        {
            if (_initialized)
            {
                ApplyCore(mode, force: false);
                return;
            }

            _initialized = true;
        }

        ApplyCore(mode, force: true);
        HookSystemEvents();
    }

    /// <summary>切换主题（不负责持久化，调用方保存设置）。</summary>
    public static void Apply(ThemeMode mode) => ApplyCore(mode, force: false);

    /// <summary>
    /// 读取 Windows 的"应用模式"：HKCU\...\Themes\Personalize\AppsUseLightTheme，0 = 深色。
    /// 读不到（老系统 / 无权限）按浅色处理，绝不抛异常。
    /// </summary>
    public static bool IsSystemDark()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize");
            return key?.GetValue("AppsUseLightTheme") is int value && value == 0;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>按 key 取当前主题的画刷；找不到返回 null（调用方自己兜底，绝不抛）。</summary>
    public static Brush? TryGetBrush(string key)
    {
        try
        {
            return Application.Current?.TryFindResource(key) as Brush;
        }
        catch
        {
            return null;
        }
    }

    /// <summary>按 key 取当前主题的画刷，找不到用 fallback。</summary>
    public static Brush GetBrush(string key, Brush fallback) => TryGetBrush(key) ?? fallback;

    private static void ApplyCore(ThemeMode mode, bool force)
    {
        var dark = mode switch
        {
            ThemeMode.Dark => true,
            ThemeMode.Light => false,
            _ => IsSystemDark(),
        };

        var unchanged = !force && mode == _mode && dark == _isDark;
        _mode = mode;
        _isDark = dark;

        if (unchanged)
        {
            return;
        }

        ReplacePalette(dark ? DarkPaletteUri : LightPaletteUri);

        try
        {
            WindowEffects.ReapplyAll();
        }
        catch
        {
            // 原生标题栏只是观感，失败不影响换肤本身。
        }

        RunLog.Write($"[主题] 模式={ModeText(mode)}，实际={(dark ? "深色" : "浅色")}。");

        try
        {
            Changed?.Invoke(null, EventArgs.Empty);
        }
        catch (Exception ex)
        {
            RunLog.Write($"[主题] 通知界面刷新失败：{ex.Message}");
        }
    }

    /// <summary>把 App 级合并字典里的 Palette.* 换成目标调色板。</summary>
    private static void ReplacePalette(Uri paletteUri)
    {
        var application = Application.Current;
        if (application is null)
        {
            return;
        }

        var merged = application.Resources.MergedDictionaries;
        var dictionary = new ResourceDictionary { Source = paletteUri };

        for (var i = 0; i < merged.Count; i++)
        {
            var source = merged[i].Source;
            if (source is not null && source.OriginalString.Contains("Palette.", StringComparison.OrdinalIgnoreCase))
            {
                merged[i] = dictionary;
                return;
            }
        }

        // 正常情况下 App.xaml 已经合并了浅色调色板；没有就插到最前面，保证画刷 key 存在。
        merged.Insert(0, dictionary);
    }

    private static void HookSystemEvents()
    {
        if (_systemEventsHooked)
        {
            return;
        }

        _systemEventsHooked = true;
        try
        {
            SystemEvents.UserPreferenceChanged += OnUserPreferenceChanged;
        }
        catch (Exception ex)
        {
            RunLog.Write($"[主题] 无法监听系统主题变化：{ex.Message}");
        }
    }

    /// <summary>系统主题变了：只在「跟随系统」模式下重新解析并换肤。事件在系统线程上，切回 UI 线程。</summary>
    private static void OnUserPreferenceChanged(object sender, UserPreferenceChangedEventArgs e)
    {
        if (e.Category is not (UserPreferenceCategory.General or UserPreferenceCategory.VisualStyle))
        {
            return;
        }

        if (_mode != ThemeMode.System)
        {
            return;
        }

        var application = Application.Current;
        if (application is null)
        {
            return;
        }

        void Reapply() => ApplyCore(ThemeMode.System, force: false);

        if (application.Dispatcher.CheckAccess())
        {
            Reapply();
        }
        else
        {
            application.Dispatcher.BeginInvoke(new Action(Reapply));
        }
    }

    private static string ModeText(ThemeMode mode) => mode switch
    {
        ThemeMode.Light => "浅色",
        ThemeMode.Dark => "深色",
        _ => "跟随系统",
    };
}
