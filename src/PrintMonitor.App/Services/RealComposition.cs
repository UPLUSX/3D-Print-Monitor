using PrintMonitor.Adapters;
using PrintMonitor.Contracts;
using PrintMonitor.Discovery;
using PrintMonitor.Monitoring;
using PrintMonitor.Storage;

namespace PrintMonitor.App.Services;

/// <summary>
/// 真实实现的组合根：把存储、适配器、发现、监控核心接到界面上。
/// 由 <see cref="App"/> 在启动时挂到 <see cref="CompositionRoot.Override"/>。
/// </summary>
public static class RealComposition
{
    /// <summary>
    /// 构造真实服务。带 --sim 时返回 null，交给界面层自己的模拟实现。
    /// </summary>
    public static AppServices? Create(bool sim, INotifier notifier)
    {
        if (sim)
        {
            return null;
        }

        // 数据都落在 %APPDATA%\PrintMonitor\ 下；凭证由 DPAPI 按当前用户加密。
        var registry = new JsonDeviceRegistry();
        var credentials = new DpapiCredentialStore();
        var states = new JsonStateStore();

        var factory = new AdapterFactory();
        var history = new JsonTaskHistoryStore();
        var transitions = new JsonStateTransitionLog();
        var monitor = new MonitorService(registry, credentials, states, factory, notifier,
            history: history, transitions: transitions);
        var discovery = new DiscoveryService();

        return new AppServices(monitor, discovery, registry, credentials, Simulated: false, history, transitions);
    }
}
