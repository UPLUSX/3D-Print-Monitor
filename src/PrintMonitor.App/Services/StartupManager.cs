using System.IO;
using Microsoft.Win32;

namespace PrintMonitor.App.Services;

/// <summary>开机自启：写 HKCU\Software\Microsoft\Windows\CurrentVersion\Run。</summary>
public static class StartupManager
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "PrintMonitor";

    private static string ExePath
    {
        get
        {
            var path = Environment.ProcessPath;
            if (!string.IsNullOrWhiteSpace(path))
            {
                return path;
            }

            var asm = System.Reflection.Assembly.GetEntryAssembly()?.Location ?? string.Empty;
            return asm.EndsWith(".dll", StringComparison.OrdinalIgnoreCase)
                ? Path.ChangeExtension(asm, ".exe")
                : asm;
        }
    }

    public static bool IsEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey, writable: false);
            var value = key?.GetValue(ValueName) as string;
            return !string.IsNullOrWhiteSpace(value);
        }
        catch (Exception ex)
        {
            RunLog.Write($"读取开机自启失败：{ex.Message}");
            return false;
        }
    }

    public static void Set(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKey, writable: true);
            if (key is null)
            {
                return;
            }

            if (enabled)
            {
                // 带 --minimized，开机后直接进托盘，不弹主窗口。
                key.SetValue(ValueName, $"\"{ExePath}\" --minimized");
                RunLog.Write("已写入开机自启注册表项。");
            }
            else
            {
                key.DeleteValue(ValueName, throwOnMissingValue: false);
                RunLog.Write("已删除开机自启注册表项。");
            }
        }
        catch (Exception ex)
        {
            RunLog.Write($"设置开机自启失败：{ex.Message}");
            throw;
        }
    }
}
