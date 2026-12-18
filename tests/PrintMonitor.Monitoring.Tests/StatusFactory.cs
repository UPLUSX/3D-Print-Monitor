using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

/// <summary>构造状态机用的固定时间基点，保证去抖间隔可精确控制。</summary>
internal static class StatusFactory
{
    public const string DeviceId = "AA:BB:CC:DD:EE:FF";

    public static readonly DateTimeOffset T0 = new(2026, 1, 1, 12, 0, 0, TimeSpan.FromHours(8));

    public static PrinterStatus Make(
        JobState state,
        int seconds = 0,
        string? jobKey = "job-1",
        bool online = true,
        string? errorCode = null) => new()
    {
        DeviceId = DeviceId,
        Online = online,
        State = state,
        JobKey = jobKey,
        FileName = "cube.gcode",
        ErrorCode = errorCode,
        Timestamp = T0.AddSeconds(seconds),
    };

    public static PersistedJobState Persisted(JobState state, string? jobKey = "job-1") => new()
    {
        DeviceId = DeviceId,
        State = state,
        JobKey = jobKey,
        FileName = "cube.gcode",
        UpdatedAt = T0.AddMinutes(-5),
    };
}
