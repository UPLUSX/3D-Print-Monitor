using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.App.Services;

/// <summary>
/// 界面层用到的服务。组合根在集成阶段替换 <see cref="CompositionRoot"/> 即可接入真实实现。
/// History / Transitions 可为 null：界面会显示「暂无记录」，不会崩。
/// </summary>
public sealed record AppServices(
    IMonitorService Monitor,
    IDiscoveryService Discovery,
    IDeviceRegistry Registry,
    ICredentialStore Credentials,
    bool Simulated,
    ITaskHistoryStore? History = null,
    IStateTransitionLog? Transitions = null,
    LanSyncHost? Sync = null);

/// <summary>
/// 组合根占位：目前只提供模拟实现。
/// 集成阶段请把 <see cref="Override"/> 指向真实实现的工厂（见交付说明）。
/// </summary>
public static class CompositionRoot
{
    /// <summary>
    /// 真实实现的工厂。参数：sim 表示是否 --sim；notifier 是界面层 INotifier（必须传给监控核心）。
    /// 返回 null 表示不接管。
    /// </summary>
    public static Func<bool, INotifier, AppServices?>? Override { get; set; }

    public static AppServices Create(bool sim, INotifier notifier, IReadOnlyDictionary<string, string> args)
    {
        if (!sim && Override is not null)
        {
            var real = Override(false, notifier);
            if (real is not null)
            {
                RunLog.Write("已使用组合根提供的真实实现。");
                return real;
            }
        }

        RunLog.Write(sim ? "使用模拟实现（--sim）。" : "未提供真实实现（CompositionRoot.Override 为空），回退到模拟实现。");

        var dict = new Dictionary<string, string>(args, StringComparer.OrdinalIgnoreCase);

        var options = new Simulation.SimulatedOptions
        {
            FinishAfterSeconds = RunLog.GetInt(dict, "sim-finish", 15),
            MultiFinish = RunLog.GetBool(dict, "sim-multi"),
            FailureAfterSeconds = RunLog.GetInt(dict, "sim-fail", 0),
            OfflineAfterSeconds = RunLog.GetInt(dict, "sim-offline", 0),
            Loop = RunLog.GetBool(dict, "sim-loop"),
        };

        var registry = new Simulation.InMemoryDeviceRegistry();
        var credentials = new Simulation.InMemoryCredentialStore();
        var discovery = new Simulation.SimulatedDiscoveryService();

        // --sim-no-stores：故意不接历史与状态日志，验证界面在 History/Transitions 为 null 时不崩、显示「暂无记录」。
        var noStores = RunLog.GetBool(dict, "sim-no-stores");
        Simulation.InMemoryTaskHistoryStore? history = noStores ? null : new Simulation.InMemoryTaskHistoryStore();
        Simulation.InMemoryStateTransitionLog? transitions = noStores ? null : new Simulation.InMemoryStateTransitionLog();

        if (noStores)
        {
            RunLog.Write("--sim-no-stores：历史与状态日志为 null。");
        }

        var monitor = new Simulation.SimulatedMonitorService(
            registry, credentials, notifier, options, history, transitions);

        return new AppServices(
            monitor, discovery, registry, credentials, Simulated: true, history, transitions);
    }
}
