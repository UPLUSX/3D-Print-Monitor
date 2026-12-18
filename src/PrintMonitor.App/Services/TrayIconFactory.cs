using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;

namespace PrintMonitor.App.Services;

/// <summary>托盘图标工厂：以应用图标为底，右下角叠加一个状态色点。</summary>
public static class TrayIconFactory
{
    private const string IconResource = "pack://application:,,,/Assets/app.ico";

    private static readonly object BaseGate = new();
    private static Bitmap? _baseBitmap;
    private static bool _baseLoaded;

    /// <summary>整体状态：0=全部空闲，1=有机器在打印，2=有异常。</summary>
    public static Icon Create(int overall)
    {
        var badge = overall switch
        {
            1 => Color.FromArgb(0x1E, 0x88, 0xE5), // 蓝：打印中
            2 => Color.FromArgb(0xE5, 0x39, 0x35), // 红：有异常
            _ => Color.FromArgb(0x9E, 0x9E, 0x9E), // 灰：全部空闲
        };

        using var bitmap = new Bitmap(32, 32, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(bitmap))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
            g.Clear(Color.Transparent);

            var baseBitmap = GetBaseBitmap();
            if (baseBitmap is not null)
            {
                g.DrawImage(baseBitmap, new Rectangle(0, 0, 32, 32));
            }
            else
            {
                // 资源缺失时退回纯色圆点，保证托盘图标始终可用。
                using var fill = new SolidBrush(badge);
                g.FillEllipse(fill, 2, 2, 28, 28);
            }

            // 右下角状态点：白色描边 + 状态色，一眼能看出当前有没有异常。
            using var ring = new SolidBrush(Color.White);
            using var dot = new SolidBrush(badge);
            g.FillEllipse(ring, 16, 16, 16, 16);
            g.FillEllipse(dot, 18, 18, 12, 12);
        }

        return BitmapToIcon(bitmap);
    }

    /// <summary>
    /// 取应用图标并缓存成位图。
    /// 注意：Icon(Stream) 要求流在整个图标生命周期内保持打开，所以这里一次性读成位图并拷贝，
    /// 之后不再依赖资源流，也不会每次更新托盘都重新读资源。
    /// </summary>
    private static Bitmap? GetBaseBitmap()
    {
        lock (BaseGate)
        {
            if (_baseLoaded)
            {
                return _baseBitmap;
            }

            _baseLoaded = true;
            try
            {
                var info = System.Windows.Application.GetResourceStream(new Uri(IconResource, UriKind.Absolute));
                if (info is null)
                {
                    return null;
                }

                using var stream = info.Stream;
                using var icon = new Icon(stream, 32, 32);
                using var temp = icon.ToBitmap();
                _baseBitmap = new Bitmap(temp);
            }
            catch
            {
                _baseBitmap = null;
            }

            return _baseBitmap;
        }
    }

    private static Icon BitmapToIcon(Bitmap bitmap)
    {
        var hIcon = bitmap.GetHicon();
        try
        {
            // Icon.FromHandle 不会复制句柄，这里先复制一份再销毁原始句柄，避免句柄泄漏。
            using var temp = Icon.FromHandle(hIcon);
            return (Icon)temp.Clone();
        }
        finally
        {
            NativeMethods.DestroyIcon(hIcon);
        }
    }

    private static class NativeMethods
    {
        [System.Runtime.InteropServices.DllImport("user32.dll", SetLastError = true)]
        [return: System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.Bool)]
        public static extern bool DestroyIcon(IntPtr hIcon);
    }
}
