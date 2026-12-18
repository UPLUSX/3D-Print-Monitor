using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>模拟运行参数，全部来自命令行开关。</summary>
public sealed class SimulatedOptions
{
    /// <summary>启动后多少秒触发"打印完成"。</summary>
    public int FinishAfterSeconds { get; set; } = 15;

    /// <summary>true 表示两台机器同一时刻完成，用来验证"多台同时完成"的合并通知。</summary>
    public bool MultiFinish { get; set; }

    /// <summary>大于 0 时，该秒数后触发一次"打印失败"。</summary>
    public int FailureAfterSeconds { get; set; }

    /// <summary>大于 0 时，该秒数后触发一次"离线"。</summary>
    public int OfflineAfterSeconds { get; set; }

    /// <summary>任务完成后是否再开新任务（便于长时间演示）。</summary>
    public bool Loop { get; set; }

    /// <summary>状态刷新间隔。</summary>
    public int TickMilliseconds { get; set; } = 1000;
}
