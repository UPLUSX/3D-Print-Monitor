// 跨模块契约：所有模块只依赖本文件，不得修改。
// 各模块由不同人并行开发，接口签名以此为准。
using System;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;

namespace PrintMonitor.Contracts;

/// <summary>品牌常量。</summary>
public static class Brands
{
    public const string Bambu = "bambu";
    public const string Creality = "creality";
    public const string Snapmaker = "snapmaker";
}

/// <summary>归一化后的任务状态。三家协议各自的状态码都由适配器映射到这里。</summary>
public enum JobState
{
    /// <summary>尚未收到任何状态。</summary>
    Unknown,
    /// <summary>空闲，无任务。</summary>
    Idle,
    /// <summary>预热、调平、准备中。</summary>
    Preparing,
    /// <summary>正在打印。</summary>
    Printing,
    /// <summary>已暂停。</summary>
    Paused,
    /// <summary>打印完成。</summary>
    Finished,
    /// <summary>打印失败。</summary>
    Failed,
    /// <summary>被用户取消或中止。</summary>
    Cancelled,
    /// <summary>连接断开，机器不可达。</summary>
    Offline,
}

/// <summary>状态机产出的事件类型。</summary>
public enum PrinterEventKind
{
    Started,
    Finished,
    Failed,
    Cancelled,
    Paused,
    Resumed,
    Offline,
    Online,
}

public enum NotificationKind
{
    Finished,
    Failed,
    Cancelled,
    Offline,
    Test,
}

/// <summary>适配器上报的归一化状态快照。</summary>
public sealed record PrinterStatus
{
    /// <summary>设备主键（MAC 地址，大写带冒号）。</summary>
    public required string DeviceId { get; init; }

    public bool Online { get; init; }

    public JobState State { get; init; }

    /// <summary>进度百分比 0~100；协议未提供时为 null。</summary>
    public double? ProgressPercent { get; init; }

    public int? RemainingMinutes { get; init; }

    public int? ElapsedSeconds { get; init; }

    public int? Layer { get; init; }

    public int? TotalLayers { get; init; }

    public string? FileName { get; init; }

    public double? NozzleTemp { get; init; }

    public double? BedTemp { get; init; }

    /// <summary>厂商错误码，没有则为 null。</summary>
    public string? ErrorCode { get; init; }

    /// <summary>
    /// 任务唯一标识，用于"漏报兜底"判定：同一任务内保持不变，换任务时改变。
    /// 拓竹用 task_id + subtask_name；创想用 printStartTime + 文件名；Moonraker 用文件名 + 任务起始时间戳。
    /// </summary>
    public string? JobKey { get; init; }

    /// <summary>原始报文（合并后的 JSON），仅用于诊断，可为 null。</summary>
    public string? Raw { get; init; }

    public DateTimeOffset Timestamp { get; init; } = DateTimeOffset.Now;
}

/// <summary>设备清单里的一条记录。不含任何凭证。</summary>
public sealed record Device
{
    /// <summary>主键：MAC 地址，大写带冒号，例如 "AA:BB:CC:DD:EE:FF"。不要用 IP 做主键。</summary>
    public required string Id { get; init; }

    /// <summary>取值见 <see cref="Brands"/>。</summary>
    public required string Brand { get; init; }

    public string? Model { get; init; }

    public string? Serial { get; init; }

    public string? Hostname { get; init; }

    /// <summary>界面显示名，用户可改。</summary>
    public string? DisplayName { get; init; }

    /// <summary>IP 或主机名。</summary>
    public string? Host { get; init; }

    public int? Port { get; init; }

    public bool Enabled { get; init; } = true;

    public string? Notes { get; init; }
}

/// <summary>状态机产出的事件。</summary>
public sealed record PrinterEvent
{
    public required string DeviceId { get; init; }

    public required PrinterEventKind Kind { get; init; }

    public JobState FromState { get; init; }

    public JobState ToState { get; init; }

    public PrinterStatus? Status { get; init; }

    public DateTimeOffset Timestamp { get; init; } = DateTimeOffset.Now;

    /// <summary>true 表示这是靠持久化状态推断出来的（漏报兜底），不是实时边沿。</summary>
    public bool Inferred { get; init; }

    public string? Reason { get; init; }
}

/// <summary>发给界面层的通知。</summary>
public sealed record Notification
{
    public required NotificationKind Kind { get; init; }

    public required string Title { get; init; }

    public required string Body { get; init; }

    /// <summary>合并进来的一批设备主键（多台同时完成时会有多个）。</summary>
    public IReadOnlyList<string> DeviceIds { get; init; } = Array.Empty<string>();

    public DateTimeOffset Timestamp { get; init; } = DateTimeOffset.Now;
}

/// <summary>扫描发现到的一台设备。</summary>
public sealed record DiscoveredDevice
{
    public string? Ip { get; init; }

    public string? Mac { get; init; }

    public string? Brand { get; init; }

    public string? Model { get; init; }

    public string? Serial { get; init; }

    public string? Hostname { get; init; }

    public int? Port { get; init; }

    /// <summary>拓竹连接模式：lan / cloud。</summary>
    public string? ConnectionMode { get; init; }

    /// <summary>发现来源：ssdp / portscan / studio-config。</summary>
    public string? Source { get; init; }
}

/// <summary>持久化的上次任务状态，用于重启不补发、漏报兜底。</summary>
public sealed record PersistedJobState
{
    public required string DeviceId { get; init; }

    public JobState State { get; init; }

    public string? JobKey { get; init; }

    public string? FileName { get; init; }

    public DateTimeOffset UpdatedAt { get; init; } = DateTimeOffset.Now;
}

/// <summary>单台打印机的连接适配器。只读，绝不下发任何控制指令。</summary>
public interface IPrinterAdapter : IAsyncDisposable
{
    string DeviceId { get; }

    bool IsConnected { get; }

    /// <summary>每次状态变化触发一次。断线时先发一条 State=Offline 的状态。</summary>
    event EventHandler<PrinterStatus>? StatusChanged;

    /// <summary>诊断信息（连接失败原因、重连提示等）。</summary>
    event EventHandler<string>? ErrorOccurred;

    Task StartAsync(CancellationToken ct = default);

    Task StopAsync();
}

/// <summary>按品牌创建适配器。</summary>
public interface IAdapterFactory
{
    /// <summary>secret 为访问码等凭证；创想与快造传 null。</summary>
    IPrinterAdapter Create(Device device, string? secret);
}

public interface IDeviceRegistry
{
    Task<IReadOnlyList<Device>> LoadAsync(CancellationToken ct = default);

    Task SaveAsync(IEnumerable<Device> devices, CancellationToken ct = default);
}

public interface ICredentialStore
{
    Task<string?> GetAsync(string deviceId, CancellationToken ct = default);

    Task SetAsync(string deviceId, string? secret, CancellationToken ct = default);

    Task DeleteAsync(string deviceId, CancellationToken ct = default);
}

public interface IStateStore
{
    Task<PersistedJobState?> GetAsync(string deviceId, CancellationToken ct = default);

    Task SaveAsync(PersistedJobState state, CancellationToken ct = default);
}

/// <summary>界面层实现：弹窗 + 提示音 + 托盘提示。</summary>
public interface INotifier
{
    Task ShowAsync(Notification notification, CancellationToken ct = default);
}

public interface IDiscoveryService
{
    /// <summary>SSDP 监听 + 可选网段端口扫描，返回合并后的结果。</summary>
    Task<IReadOnlyList<DiscoveredDevice>> ScanAsync(
        string? cidr = null,
        TimeSpan? ssdpTimeout = null,
        CancellationToken ct = default);

    /// <summary>通过 ARP 表把 IP 解析成 MAC（大写带冒号）。</summary>
    Task<string?> ResolveMacAsync(string ip, CancellationToken ct = default);

    /// <summary>读取 Bambu Studio 配置里的 access_code 段，返回 序列号 -> 访问码。</summary>
    Task<IReadOnlyDictionary<string, string>> ReadBambuStudioAccessCodesAsync(CancellationToken ct = default);
}

/// <summary>监控总控：管理全部设备的连接、状态机与通知。</summary>
public interface IMonitorService : IAsyncDisposable
{
    IReadOnlyList<Device> Devices { get; }

    event EventHandler<PrinterStatus>? StatusUpdated;

    event EventHandler<PrinterEvent>? EventRaised;

    /// <summary>运行日志，界面可展示。</summary>
    event EventHandler<string>? Diagnostic;

    Task StartAsync(CancellationToken ct = default);

    Task StopAsync();

    Task AddOrUpdateDeviceAsync(Device device, string? secret = null, CancellationToken ct = default);

    Task RemoveDeviceAsync(string deviceId, CancellationToken ct = default);

    /// <summary>临时连一次并返回首帧状态，用于"测试连接"。超时返回 null。</summary>
    Task<PrinterStatus?> TestDeviceAsync(
        Device device,
        string? secret,
        TimeSpan timeout,
        CancellationToken ct = default);

    Task ReloadAsync(CancellationToken ct = default);
}

/// <summary>任务结局。</summary>
public enum TaskOutcome
{
    /// <summary>进行中，尚未结束。</summary>
    Running,
    Finished,
    Failed,
    Cancelled,
    /// <summary>
    /// 未记录到结束。程序重启或断线期间换了任务标识，导致结束事件对不上这条记录。
    /// 界面显示为"未记录结束"，不要当成"进行中"。
    /// </summary>
    Interrupted,
}

/// <summary>一次打印任务的记录，用于"任务概况"和历史。</summary>
public sealed record TaskRecord
{
    public required string DeviceId { get; init; }

    /// <summary>任务唯一标识（与 PrinterStatus.JobKey 同源）。</summary>
    public required string TaskKey { get; init; }

    public string? FileName { get; init; }

    public DateTimeOffset StartedAt { get; init; }

    public DateTimeOffset? EndedAt { get; init; }

    public TaskOutcome Outcome { get; init; }

    /// <summary>结束时的进度百分比。</summary>
    public double? ProgressPercent { get; init; }

    public int? Layer { get; init; }

    public int? TotalLayers { get; init; }

    public string? ErrorCode { get; init; }

    /// <summary>true 表示这条记录是推断出来的（漏报兜底 / 断线补报）。</summary>
    public bool Inferred { get; init; }
}

/// <summary>一次状态变化，用于诊断"某个状态持续了多久"。</summary>
public sealed record StateTransition
{
    public required string DeviceId { get; init; }

    public JobState FromState { get; init; }

    public required JobState ToState { get; init; }

    public DateTimeOffset At { get; init; } = DateTimeOffset.Now;

    /// <summary>上一个状态持续了多少秒；首个状态为 null。</summary>
    public double? PreviousStateSeconds { get; init; }

    public string? FileName { get; init; }
}

/// <summary>任务记录存储。实现要限制条数，不能无限增长。</summary>
public interface ITaskHistoryStore
{
    /// <summary>某台设备最近的任务，按开始时间倒序。</summary>
    Task<IReadOnlyList<TaskRecord>> GetRecentAsync(
        string deviceId,
        int maxCount = 20,
        CancellationToken ct = default);

    /// <summary>全部设备最近的任务，按开始时间倒序。</summary>
    Task<IReadOnlyList<TaskRecord>> GetAllRecentAsync(int maxCount = 50, CancellationToken ct = default);

    /// <summary>同 DeviceId + TaskKey 的记录会被覆盖（用于把"进行中"更新成"已完成"）。</summary>
    Task AppendOrUpdateAsync(TaskRecord record, CancellationToken ct = default);
}

/// <summary>状态变化日志。实现要限制条数。</summary>
public interface IStateTransitionLog
{
    Task AppendAsync(StateTransition transition, CancellationToken ct = default);

    Task<IReadOnlyList<StateTransition>> GetRecentAsync(
        string deviceId,
        int maxCount = 50,
        CancellationToken ct = default);
}
