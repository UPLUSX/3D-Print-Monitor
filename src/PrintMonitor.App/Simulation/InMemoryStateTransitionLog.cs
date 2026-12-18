using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>内存版状态变化日志，仅用于 --sim 验证界面流程。每台设备最多保留固定条数。</summary>
public sealed class InMemoryStateTransitionLog : IStateTransitionLog
{
    /// <summary>每台设备最多保留多少条状态变化。</summary>
    public const int MaxPerDevice = 200;

    private readonly object _gate = new();
    private readonly List<StateTransition> _items = new();

    public Task AppendAsync(StateTransition transition, CancellationToken ct = default)
    {
        lock (_gate)
        {
            _items.Add(transition);

            var overflow = _items
                .Where(t => string.Equals(t.DeviceId, transition.DeviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(t => t.At)
                .Skip(MaxPerDevice)
                .ToList();

            foreach (var old in overflow)
            {
                _items.Remove(old);
            }
        }

        return Task.CompletedTask;
    }

    public Task<IReadOnlyList<StateTransition>> GetRecentAsync(
        string deviceId,
        int maxCount = 50,
        CancellationToken ct = default)
    {
        lock (_gate)
        {
            // 按时间倒序返回，最新的排最前面。
            IReadOnlyList<StateTransition> result = _items
                .Where(t => string.Equals(t.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(t => t.At)
                .Take(Math.Max(0, maxCount))
                .ToList();

            return Task.FromResult(result);
        }
    }
}
