using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

/// <summary>
/// MonitorService 的任务记录与状态时间线测试。
/// 用内存假存储验证：写入内容正确、顺序正确、失败不影响监控主流程。
/// </summary>
public class TaskHistoryAndTransitionTests
{
    private const string A = "AA:BB:CC:DD:EE:01";

    private static readonly DateTimeOffset T0 = new(2026, 1, 1, 12, 0, 0, TimeSpan.FromHours(8));

    private static Device Dev(string id = A) => new()
    {
        Id = id,
        Brand = Brands.Creality,
        Host = "192.168.1.10",
        Enabled = true,
    };

    private static PrinterStatus St(
        JobState state,
        int seconds,
        string? jobKey = "job-1",
        double? progress = null,
        int? layer = null,
        int? totalLayers = null,
        string? errorCode = null) => new()
    {
        DeviceId = A,
        Online = true,
        State = state,
        JobKey = jobKey,
        FileName = "cube.gcode",
        ProgressPercent = progress,
        Layer = layer,
        TotalLayers = totalLayers,
        ErrorCode = errorCode,
        Timestamp = T0.AddSeconds(seconds),
    };

    private sealed class Harness : IAsyncDisposable
    {
        public Harness(
            ITaskHistoryStore? history = null,
            IStateTransitionLog? transitions = null,
            PersistedJobState? persisted = null)
        {
            Registry = new FakeDeviceRegistry(Dev());
            States = persisted is null ? new FakeStateStore() : new FakeStateStore(persisted);
            Service = new MonitorService(
                Registry,
                new FakeCredentialStore(),
                States,
                Factory,
                new FakeNotifier(),
                TimeSpan.FromMilliseconds(50),
                history,
                transitions);

            Service.EventRaised += (_, e) =>
            {
                lock (Events)
                {
                    Events.Add(e);
                }
            };

            Service.Diagnostic += (_, m) =>
            {
                lock (Diagnostics)
                {
                    Diagnostics.Add(m);
                }
            };
        }

        public FakeDeviceRegistry Registry { get; }

        public FakeStateStore States { get; }

        public FakeAdapterFactory Factory { get; } = new();

        public MonitorService Service { get; }

        public List<PrinterEvent> Events { get; } = new();

        public List<string> Diagnostics { get; } = new();

        public FakeAdapter Adapter
            => Factory.Last(A) ?? throw new InvalidOperationException("适配器还没创建。");

        public async Task StartAsync() => await Service.StartAsync();

        public async Task PushAsync(params PrinterStatus[] statuses)
        {
            foreach (var status in statuses)
            {
                Adapter.Push(status);
            }

            await Service.FlushHistoryWritesAsync();
        }

        public bool HasEvent(PrinterEventKind kind)
        {
            lock (Events)
            {
                return Events.Any(e => e.Kind == kind);
            }
        }

        public bool HasDiagnostic(string fragment)
        {
            lock (Diagnostics)
            {
                return Diagnostics.Any(d => d.Contains(fragment, StringComparison.Ordinal));
            }
        }

        public async ValueTask DisposeAsync() => await Service.DisposeAsync();
    }

    // ———————————————— 状态时间线 ————————————————

    [Fact]
    public async Task 首个状态的持续秒数为null()
    {
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(St(JobState.Idle, 0));

        var item = Assert.Single(transitions.Items);
        Assert.Equal(A, item.DeviceId);
        Assert.Equal(JobState.Unknown, item.FromState);
        Assert.Equal(JobState.Idle, item.ToState);
        Assert.Equal(T0, item.At);
        Assert.Null(item.PreviousStateSeconds);
        Assert.Equal("cube.gcode", item.FileName);
    }

    [Fact]
    public async Task 状态变化时记录上一状态持续秒数()
    {
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 10),
            St(JobState.Finished, 25));

        var items = transitions.Items;
        Assert.Equal(3, items.Count);
        Assert.Null(items[0].PreviousStateSeconds);

        Assert.Equal(JobState.Idle, items[1].FromState);
        Assert.Equal(JobState.Printing, items[1].ToState);
        Assert.Equal(10d, items[1].PreviousStateSeconds);

        Assert.Equal(JobState.Printing, items[2].FromState);
        Assert.Equal(JobState.Finished, items[2].ToState);
        Assert.Equal(15d, items[2].PreviousStateSeconds);
        Assert.Equal(T0.AddSeconds(25), items[2].At);
    }

    [Fact]
    public async Task 状态没变不追加()
    {
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Printing, 0),
            St(JobState.Printing, 10),
            St(JobState.Printing, 20));

        Assert.Single(transitions.Items);
    }

    [Fact]
    public async Task 时间戳倒退时不填持续秒数()
    {
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 100),
            St(JobState.Printing, 10));

        var items = transitions.Items;
        Assert.Equal(2, items.Count);
        Assert.Null(items[1].PreviousStateSeconds);
    }

    [Fact]
    public async Task 不传状态日志时照常监控()
    {
        await using var harness = new Harness();
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 5),
            St(JobState.Finished, 30),
            St(JobState.Finished, 40));

        Assert.True(harness.HasEvent(PrinterEventKind.Started));
        Assert.True(harness.HasEvent(PrinterEventKind.Finished));
    }

    // ———————————————— 任务记录 ————————————————

    [Fact]
    public async Task 任务开始建记录_完成时覆盖更新()
    {
        var history = new FakeTaskHistoryStore();
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 5),
            St(JobState.Finished, 30),
            St(JobState.Finished, 40, progress: 100, layer: 320, totalLayers: 320));

        Assert.True(harness.HasEvent(PrinterEventKind.Started));
        Assert.True(harness.HasEvent(PrinterEventKind.Finished));

        var record = Assert.Single(history.Records);
        Assert.Equal(A, record.DeviceId);
        Assert.Equal("job-1", record.TaskKey);
        Assert.Equal("cube.gcode", record.FileName);
        Assert.Equal(T0.AddSeconds(5), record.StartedAt);
        Assert.Equal(T0.AddSeconds(40), record.EndedAt);
        Assert.Equal(TaskOutcome.Finished, record.Outcome);
        Assert.Equal(100, record.ProgressPercent);
        Assert.Equal(320, record.Layer);
        Assert.Equal(320, record.TotalLayers);
        Assert.False(record.Inferred);
    }

    [Fact]
    public async Task 任务失败时覆盖更新并带上错误码()
    {
        var history = new FakeTaskHistoryStore();
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 5),
            St(JobState.Failed, 20, progress: 42, errorCode: "E-17"));

        var record = Assert.Single(history.Records);
        Assert.Equal(TaskOutcome.Failed, record.Outcome);
        Assert.Equal(T0.AddSeconds(5), record.StartedAt);
        Assert.Equal(T0.AddSeconds(20), record.EndedAt);
        Assert.Equal("E-17", record.ErrorCode);
        Assert.Equal(42, record.ProgressPercent);
    }

    [Fact]
    public async Task 找不到进行中记录时补一条()
    {
        var history = new FakeTaskHistoryStore();
        var persisted = new PersistedJobState
        {
            DeviceId = A,
            State = JobState.Printing,
            JobKey = "job-1",
            FileName = "cube.gcode",
            UpdatedAt = T0.AddMinutes(-5),
        };

        await using var harness = new Harness(history: history, persisted: persisted);
        await harness.StartAsync();

        // 程序在任务中途启动：首帧就是已完成，没有对应的 Running 记录。
        await harness.PushAsync(St(JobState.Finished, 10, progress: 100));

        Assert.True(harness.HasEvent(PrinterEventKind.Finished));

        var record = Assert.Single(history.Records);
        Assert.Equal("job-1", record.TaskKey);
        Assert.Equal(TaskOutcome.Finished, record.Outcome);
        Assert.Equal(T0.AddSeconds(10), record.StartedAt);
        Assert.Equal(T0.AddSeconds(10), record.EndedAt);
        Assert.True(record.Inferred);
    }

    [Fact]
    public async Task 任务标识为null时只写状态时间线()
    {
        var history = new FakeTaskHistoryStore();
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(history: history, transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0, jobKey: null),
            St(JobState.Printing, 5, jobKey: null),
            St(JobState.Failed, 20, jobKey: null));

        Assert.Empty(history.Records);
        Assert.Equal(0, history.AppendCount);
        Assert.Equal(3, transitions.Items.Count);
    }

    [Fact]
    public async Task 不传任务记录存储时照常监控()
    {
        var transitions = new FakeStateTransitionLog();
        await using var harness = new Harness(transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 5),
            St(JobState.Cancelled, 20));

        Assert.True(harness.HasEvent(PrinterEventKind.Started));
        Assert.True(harness.HasEvent(PrinterEventKind.Cancelled));
        Assert.Equal(3, transitions.Items.Count);
    }

    // ———————————————— 写入失败不影响主流程 ————————————————

    [Fact]
    public async Task 写入失败只记日志不影响监控()
    {
        var history = new FakeTaskHistoryStore { ThrowOnWrite = new IOException("磁盘已满") };
        var transitions = new FakeStateTransitionLog { ThrowOnWrite = new IOException("磁盘已满") };
        await using var harness = new Harness(history: history, transitions: transitions);
        await harness.StartAsync();

        await harness.PushAsync(
            St(JobState.Idle, 0),
            St(JobState.Printing, 5),
            St(JobState.Finished, 30),
            St(JobState.Finished, 40));

        Assert.True(harness.HasEvent(PrinterEventKind.Started));
        Assert.True(harness.HasEvent(PrinterEventKind.Finished));
        Assert.True(harness.HasDiagnostic("写入状态时间线失败"));
        Assert.True(harness.HasDiagnostic("写入任务记录失败"));
    }

    [Fact]
    public async Task 写入失败后监控仍可继续()
    {
        var history = new FakeTaskHistoryStore { ThrowOnWrite = new IOException("磁盘已满") };
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(St(JobState.Idle, 0), St(JobState.Printing, 5));

        history.ThrowOnWrite = null;
        await harness.PushAsync(St(JobState.Cancelled, 20));

        var record = Assert.Single(history.Records);
        Assert.Equal(TaskOutcome.Cancelled, record.Outcome);
    }

    // ———————————————— 进行中记录的收敛（重启/断线遗留的幽灵记录） ————————————————

    private static TaskRecord RunningRecord(string taskKey, int startedSeconds) => new()
    {
        DeviceId = A,
        TaskKey = taskKey,
        FileName = "old.gcode",
        StartedAt = T0.AddSeconds(startedSeconds),
        Outcome = TaskOutcome.Running,
    };

    [Fact]
    public async Task 重启后新任务的进行中记录会把旧记录标为未记录结束()
    {
        var history = new FakeTaskHistoryStore();
        await history.AppendOrUpdateAsync(RunningRecord("old-job", -600));
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(St(JobState.Printing, 0, "new-job"));

        var old = Assert.Single(history.Records.Where(r => r.TaskKey == "old-job"));
        Assert.Equal(TaskOutcome.Interrupted, old.Outcome);
        Assert.NotNull(old.EndedAt);

        var current = Assert.Single(history.Records.Where(r => r.TaskKey == "new-job"));
        Assert.Equal(TaskOutcome.Running, current.Outcome);

        // 同一设备任何时候最多一条"进行中"。
        Assert.Single(history.Records.Where(r => r.Outcome == TaskOutcome.Running));
    }

    [Fact]
    public async Task 结束事件对不上进行中记录时旧记录被收敛()
    {
        var history = new FakeTaskHistoryStore();
        await history.AppendOrUpdateAsync(RunningRecord("old-job", -600));
        var persisted = new PersistedJobState
        {
            DeviceId = A,
            State = JobState.Printing,
            JobKey = "old-job",
            FileName = "old.gcode",
            UpdatedAt = T0.AddMinutes(-5),
        };

        await using var harness = new Harness(history: history, persisted: persisted);
        await harness.StartAsync();

        // 重启后第一条状态就是完成（漏报兜底），此时 TaskKey 已经变了。
        await harness.PushAsync(St(JobState.Finished, 5, "new-job"));

        var old = Assert.Single(history.Records.Where(r => r.TaskKey == "old-job"));
        Assert.Equal(TaskOutcome.Interrupted, old.Outcome);

        var finished = Assert.Single(history.Records.Where(r => r.TaskKey == "new-job"));
        Assert.Equal(TaskOutcome.Finished, finished.Outcome);
        Assert.True(finished.Inferred);
    }

    [Fact]
    public async Task 同一个任务不会被标记为未记录结束()
    {
        var history = new FakeTaskHistoryStore();
        await history.AppendOrUpdateAsync(RunningRecord("job-1", -30));
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(St(JobState.Printing, 0, "job-1"));

        var record = Assert.Single(history.Records);
        Assert.Equal(TaskOutcome.Running, record.Outcome);
        Assert.Null(record.EndedAt);
    }

    [Fact]
    public async Task 当前任务已有记录时也会收敛更早的遗留记录()
    {
        // 真实场景：程序重启后当前任务的记录还在（同 TaskKey），但更早几次重启留下的记录还挂着。
        var history = new FakeTaskHistoryStore();
        await history.AppendOrUpdateAsync(RunningRecord("older-job", -1200));
        await history.AppendOrUpdateAsync(RunningRecord("current-job", -60));
        await using var harness = new Harness(history: history);
        await harness.StartAsync();

        await harness.PushAsync(St(JobState.Printing, 0, "current-job"));

        var older = Assert.Single(history.Records.Where(r => r.TaskKey == "older-job"));
        Assert.Equal(TaskOutcome.Interrupted, older.Outcome);

        var current = Assert.Single(history.Records.Where(r => r.TaskKey == "current-job"));
        Assert.Equal(TaskOutcome.Running, current.Outcome);
        Assert.Single(history.Records.Where(r => r.Outcome == TaskOutcome.Running));
    }
}
