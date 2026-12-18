using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>内存版任务记录存储，仅用于 --sim 验证界面流程。每台设备最多保留固定条数。</summary>
public sealed class InMemoryTaskHistoryStore : ITaskHistoryStore
{
    /// <summary>每台设备最多保留多少条任务记录。</summary>
    public const int MaxPerDevice = 50;

    private readonly object _gate = new();
    private readonly List<TaskRecord> _records = new();

    public Task<IReadOnlyList<TaskRecord>> GetRecentAsync(
        string deviceId,
        int maxCount = 20,
        CancellationToken ct = default)
    {
        lock (_gate)
        {
            IReadOnlyList<TaskRecord> result = _records
                .Where(r => string.Equals(r.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(r => r.StartedAt)
                .Take(Math.Max(0, maxCount))
                .ToList();

            return Task.FromResult(result);
        }
    }

    public Task<IReadOnlyList<TaskRecord>> GetAllRecentAsync(int maxCount = 50, CancellationToken ct = default)
    {
        lock (_gate)
        {
            IReadOnlyList<TaskRecord> result = _records
                .OrderByDescending(r => r.StartedAt)
                .Take(Math.Max(0, maxCount))
                .ToList();

            return Task.FromResult(result);
        }
    }

    public Task AppendOrUpdateAsync(TaskRecord record, CancellationToken ct = default)
    {
        lock (_gate)
        {
            var idx = _records.FindIndex(r =>
                string.Equals(r.DeviceId, record.DeviceId, StringComparison.OrdinalIgnoreCase)
                && string.Equals(r.TaskKey, record.TaskKey, StringComparison.Ordinal));

            if (idx >= 0)
            {
                _records[idx] = record;
            }
            else
            {
                _records.Add(record);
                Trim(record.DeviceId);
            }
        }

        return Task.CompletedTask;
    }

    private void Trim(string deviceId)
    {
        var overflow = _records
            .Where(r => string.Equals(r.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
            .OrderByDescending(r => r.StartedAt)
            .Skip(MaxPerDevice)
            .ToList();

        foreach (var old in overflow)
        {
            _records.Remove(old);
        }
    }
}
