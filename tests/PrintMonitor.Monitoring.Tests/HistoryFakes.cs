using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

/// <summary>内存版任务记录存储：可统计写入次数，也可配置成写入抛异常。</summary>
public sealed class FakeTaskHistoryStore : ITaskHistoryStore
{
    private readonly object _sync = new();
    private readonly List<TaskRecord> _records = new();

    /// <summary>写入时抛出的异常（模拟磁盘满、文件被占用等）。</summary>
    public Exception? ThrowOnWrite { get; set; }

    public int AppendCount { get; private set; }

    public IReadOnlyList<TaskRecord> Records
    {
        get
        {
            lock (_sync)
            {
                return _records.ToArray();
            }
        }
    }

    public Task<IReadOnlyList<TaskRecord>> GetRecentAsync(
        string deviceId,
        int maxCount = 20,
        CancellationToken ct = default)
    {
        lock (_sync)
        {
            IReadOnlyList<TaskRecord> result = _records
                .Where(r => string.Equals(r.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(r => r.StartedAt)
                .Take(maxCount)
                .ToArray();
            return Task.FromResult(result);
        }
    }

    public Task<IReadOnlyList<TaskRecord>> GetAllRecentAsync(int maxCount = 50, CancellationToken ct = default)
    {
        lock (_sync)
        {
            IReadOnlyList<TaskRecord> result = _records
                .OrderByDescending(r => r.StartedAt)
                .Take(maxCount)
                .ToArray();
            return Task.FromResult(result);
        }
    }

    public Task AppendOrUpdateAsync(TaskRecord record, CancellationToken ct = default)
    {
        if (ThrowOnWrite is not null)
        {
            throw ThrowOnWrite;
        }

        lock (_sync)
        {
            var index = _records.FindIndex(r =>
                string.Equals(r.DeviceId, record.DeviceId, StringComparison.OrdinalIgnoreCase)
                && string.Equals(r.TaskKey, record.TaskKey, StringComparison.Ordinal));

            if (index >= 0)
            {
                _records[index] = record;
            }
            else
            {
                _records.Add(record);
            }

            AppendCount++;
        }

        return Task.CompletedTask;
    }
}

/// <summary>内存版状态变化日志。</summary>
public sealed class FakeStateTransitionLog : IStateTransitionLog
{
    private readonly object _sync = new();
    private readonly List<StateTransition> _items = new();

    /// <summary>写入时抛出的异常。</summary>
    public Exception? ThrowOnWrite { get; set; }

    public IReadOnlyList<StateTransition> Items
    {
        get
        {
            lock (_sync)
            {
                return _items.ToArray();
            }
        }
    }

    public Task AppendAsync(StateTransition transition, CancellationToken ct = default)
    {
        if (ThrowOnWrite is not null)
        {
            throw ThrowOnWrite;
        }

        lock (_sync)
        {
            _items.Add(transition);
        }

        return Task.CompletedTask;
    }

    public Task<IReadOnlyList<StateTransition>> GetRecentAsync(
        string deviceId,
        int maxCount = 50,
        CancellationToken ct = default)
    {
        lock (_sync)
        {
            IReadOnlyList<StateTransition> result = _items
                .Where(t => string.Equals(t.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(t => t.At)
                .Take(maxCount)
                .ToArray();
            return Task.FromResult(result);
        }
    }
}
