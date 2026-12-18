namespace PrintMonitor.App.Models;

/// <summary>把秒数格式化成「8 分 42 秒」这种可读形式。</summary>
public static class DurationText
{
    /// <summary>null 表示未知，返回「—」。</summary>
    public static string Format(double? seconds)
    {
        if (seconds is null)
        {
            return "—";
        }

        return Format((int)Math.Max(0, Math.Round(seconds.Value)));
    }

    public static string Format(int totalSeconds)
    {
        if (totalSeconds < 0)
        {
            return "—";
        }

        var h = totalSeconds / 3600;
        var m = totalSeconds % 3600 / 60;
        var s = totalSeconds % 60;

        if (h > 0)
        {
            return $"{h} 小时 {m} 分 {s} 秒";
        }

        return m > 0 ? $"{m} 分 {s} 秒" : $"{s} 秒";
    }
}
