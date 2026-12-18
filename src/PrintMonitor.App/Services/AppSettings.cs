using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace PrintMonitor.App.Services;

/// <summary>提醒弹窗提示音的循环次数：1 次 / 3 次 / 无限循环（直到点「知道了」）。</summary>
public enum SoundRepeatMode
{
    /// <summary>只响 1 次。</summary>
    Once,

    /// <summary>响 3 次（每遍之间留 1.5 秒间隔）。</summary>
    ThreeTimes,

    /// <summary>无限循环，直到用户确认提醒。</summary>
    Loop,
}

/// <summary>用户设置，持久化到 %AppData%\PrintMonitor\settings.json。</summary>
public sealed class AppSettings
{
    private static readonly JsonSerializerOptions SerializerOptions = new()
    {
        WriteIndented = true,
        Converters = { new JsonStringEnumConverter() },
    };

    public bool SoundEnabled { get; set; } = true;

    /// <summary>提示音循环次数：默认响 3 次；可改成 1 次或无限循环。</summary>
    public SoundRepeatMode SoundRepeat { get; set; } = SoundRepeatMode.ThreeTimes;

    public bool RunAtStartup { get; set; }

    /// <summary>界面主题：跟随系统（默认）/ 浅色 / 深色。</summary>
    public ThemeMode Theme { get; set; } = ThemeMode.System;

    /// <summary>局域网同步（PC ↔ 安卓）开关：默认开启；开启后监听端口并接受配对请求（仅私有网段）。</summary>
    public bool LanSyncEnabled { get; set; } = true;

    /// <summary>局域网同步监听端口，默认 8765（协议 §1）。</summary>
    public int LanSyncPort { get; set; } = 8765;

    private static string FilePath
        => Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "PrintMonitor",
            "settings.json");

    public static AppSettings Load()
    {
        try
        {
            var path = FilePath;
            if (!File.Exists(path))
            {
                return new AppSettings();
            }

            var json = File.ReadAllText(path);
            return JsonSerializer.Deserialize<AppSettings>(json, SerializerOptions) ?? new AppSettings();
        }
        catch
        {
            return new AppSettings();
        }
    }

    public void Save()
    {
        try
        {
            var path = FilePath;
            var dir = Path.GetDirectoryName(path);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            var json = JsonSerializer.Serialize(this, SerializerOptions);
            File.WriteAllText(path, json);
        }
        catch (Exception ex)
        {
            RunLog.Write($"保存设置失败：{ex.Message}");
        }
    }
}
