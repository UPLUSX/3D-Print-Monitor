using System.Net;

namespace PrintMonitor.Sync;

/// <summary>
/// 局域网同步服务配置。App 层从 AppSettings 填端口 / 数据目录；其余默认值即协议 v1 的约定。
/// </summary>
public sealed class LanSyncOptions
{
    /// <summary>监听端口；默认 8765（§1）。传 0 表示由系统分配（仅测试用）。设置页改端口时宿主会更新此值。</summary>
    public int Port { get; set; } = SyncProtocol.DefaultPort;

    /// <summary>令牌表所在数据目录；null 用 %APPDATA%\PrintMonitor。</summary>
    public string? DataDirectory { get; init; }

    /// <summary>配对响应里的 pcName；null 用本机计算机名。</summary>
    public string? PcName { get; init; }

    /// <summary>§2 配对确认超时，默认 60 秒。</summary>
    public TimeSpan PairingTimeout { get; init; } = SyncProtocol.PairingTimeout;

    /// <summary>WebSocket 首帧 auth 的等待时间（协议未规定；超时按鉴权失败 4001 关闭）。</summary>
    public TimeSpan AuthTimeout { get; init; } = TimeSpan.FromSeconds(10);

    /// <summary>§6 心跳超时：超过该时间收不到客户端任何帧（含 ping）即断开，默认 60 秒。</summary>
    public TimeSpan HeartbeatTimeout { get; init; } = SyncProtocol.HeartbeatTimeout;

    /// <summary>监听地址；null = 自动枚举本机私有网段 IPv4（只监听私有网段，§1）。</summary>
    public IReadOnlyList<IPAddress>? BindAddresses { get; init; }

    /// <summary>仅供自动化测试：绑定 127.0.0.1 并接受回环来源。生产配置保持 false，回环同样被 §1 拒绝。</summary>
    public bool AllowLoopback { get; init; }

    /// <summary>运行日志出口（App 写 RunLog；测试收集断言）。日志里绝不出现令牌与访问码。</summary>
    public Action<string>? Log { get; init; }

    /// <summary>时钟（测试注入固定时间）。</summary>
    public Func<DateTimeOffset>? UtcNow { get; init; }
}
