using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;

namespace PrintMonitor.App.Services;

/// <summary>
/// Windows 11 质感的窗口效果：圆角 + Mica 背板 + 原生标题栏配色。
/// 标题栏颜色跟着当前主题走（深色主题下不再强制浅色），否则 Settings / 扫描对话框
/// 的原生标题栏会和内容脱节。老系统或 DWM 调用失败时一律静默忽略——这些只是观感，不能影响启动。
/// </summary>
internal static class WindowEffects
{
    private const int DwmwaWindowCornerPreference = 33;
    private const int DwmwaBorderColor = 34;
    private const int DwmwaCaptionColor = 35;
    private const int DwmwaTextColor = 36;
    private const int DwmwaSystembackdropType = 38;
    private const int DwmwaUseImmersiveDarkMode = 20;
    private const int DwmwcpRound = 2;
    private const int DwmwcpDoNotRound = 1;
    private const int DwmsbtMainWindow = 2;

    /// <summary>COLORREF 是 0x00BBGGRR。</summary>
    private const int FallbackCaptionColor = 0x00F7F2F2;  // #F2F2F7（浅色）
    private const int FallbackBorderColor = 0x00EAE5E5;   // #E5E5EA（浅色）
    private const int FallbackCaptionTextColor = 0x00000000;

    /// <summary>Win11 22H2 起才支持 Mica（build 22621）。</summary>
    private const int MicaMinimumBuild = 22621;

    /// <summary>记录每个窗口是否需要 Mica 背板，主题切换后按原参数重刷。</summary>
    private static readonly DependencyProperty UseBackdropProperty = DependencyProperty.RegisterAttached(
        "UseBackdrop", typeof(bool), typeof(WindowEffects), new PropertyMetadata(true));

    [DllImport("dwmapi.dll", PreserveSig = true)]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    /// <summary>在窗口 OnSourceInitialized 里调用。</summary>
    /// <param name="window">目标窗口。</param>
    /// <param name="useBackdrop">是否尝试 Mica 背板（无边框/透明窗口不建议开）。</param>
    public static void Apply(Window window, bool useBackdrop = true)
    {
        try
        {
            window.SetValue(UseBackdropProperty, useBackdrop);

            var handle = new WindowInteropHelper(window).Handle;
            if (handle == IntPtr.Zero)
            {
                return;
            }

            // 透明窗口（提醒 / 确认 / 改名等自绘卡片）自己带 20px 透明外边距和卡片阴影。
            // 如果还给 DWM 设圆角/边框/标题栏颜色，DWM 会在「窗口矩形」上画一圈边，
            // 透过透明区域就能看到一层奇怪的外轮廓——所以这类窗口只告诉 DWM 不要圆角，其余全部跳过。
            if (window.AllowsTransparency)
            {
                var noRound = DwmwcpDoNotRound;
                _ = DwmSetWindowAttribute(handle, DwmwaWindowCornerPreference, ref noRound, sizeof(int));
                return;
            }

            var round = DwmwcpRound;
            _ = DwmSetWindowAttribute(handle, DwmwaWindowCornerPreference, ref round, sizeof(int));

            // 标题栏跟随主题：深色主题给深色标题栏 + 白字，浅色反之。
            var dark = ThemeService.IsDark ? 1 : 0;
            _ = DwmSetWindowAttribute(handle, DwmwaUseImmersiveDarkMode, ref dark, sizeof(int));

            var caption = ResolveColorRef("ColorCaptionBar", FallbackCaptionColor);
            _ = DwmSetWindowAttribute(handle, DwmwaCaptionColor, ref caption, sizeof(int));

            var captionText = ResolveColorRef("ColorCaptionText", FallbackCaptionTextColor);
            _ = DwmSetWindowAttribute(handle, DwmwaTextColor, ref captionText, sizeof(int));

            var border = ResolveColorRef("ColorWindowBorder", FallbackBorderColor);
            _ = DwmSetWindowAttribute(handle, DwmwaBorderColor, ref border, sizeof(int));

            if (!useBackdrop || Environment.OSVersion.Version.Build < MicaMinimumBuild)
            {
                return;
            }

            var backdrop = DwmsbtMainWindow;
            _ = DwmSetWindowAttribute(handle, DwmwaSystembackdropType, ref backdrop, sizeof(int));
        }
        catch
        {
            // 老系统、远程桌面、DWM 关闭等情况都会失败，忽略即可。
        }
    }

    /// <summary>主题切换后重刷所有已创建窗口的原生标题栏颜色。</summary>
    internal static void ReapplyAll()
    {
        var application = Application.Current;
        if (application is null)
        {
            return;
        }

        foreach (Window? window in application.Windows)
        {
            if (window is null)
            {
                continue;
            }

            try
            {
                if (new WindowInteropHelper(window).Handle == IntPtr.Zero)
                {
                    continue;
                }

                var useBackdrop = window.GetValue(UseBackdropProperty) is bool value && value;
                Apply(window, useBackdrop);
            }
            catch
            {
                // 单个窗口失败（比如正在关闭）不影响其它窗口。
            }
        }
    }

    /// <summary>从当前调色板取颜色，转成 DWM 需要的 COLORREF；取不到用兜底值。</summary>
    private static int ResolveColorRef(string key, int fallback)
    {
        try
        {
            if (Application.Current?.TryFindResource(key) is Color color)
            {
                return color.R | (color.G << 8) | (color.B << 16);
            }
        }
        catch
        {
            // 资源还没加载好（比如窗口在启动阶段初始化）时用兜底值。
        }

        return fallback;
    }
}
