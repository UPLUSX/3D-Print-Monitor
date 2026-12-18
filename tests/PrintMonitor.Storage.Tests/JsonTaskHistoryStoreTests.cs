using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage.Tests;

/// <summary>任务记录存储 history.json 的测试。</summary>
public class JsonTaskHistoryStoreTests
{
    private const string A = "AA:BB:CC:DD:EE:01";
    private const string B = "AA:BB:CC:DD:EE:02";

    private static readonly DateTimeOffset T0 = new(2026, 1, 1, 12, 0, 0, TimeSpan.FromHours(8));

    private static readonly JsonSerializerOptions SeedOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        Converters = { new JsonStringEnumConverter() },
    };

    private static TaskRecord Record(
        string deviceId = A,
        string taskKey = "task-1",
        int startSeconds = 0,
        TaskOutcome outcome = TaskOutcome.Running) => new()
    {
        DeviceId = deviceId,
        TaskKey = taskKey,
        FileName = "cube.gcode",
        StartedAt = T0.AddSeconds(startSeconds),
        Outcome = outcome,
    };

    /// <summary>直接往文件里塞一批记录，用来快速测条数上限。</summary>
    private static async Task SeedAsync(string path, IEnumerable<TaskRecord> records)
        => await File.WriteAllTextAsync(path, JsonSerializer.Serialize(records.ToList(), SeedOptions));

    [Fact]
    public async Task 没有记录时返回空()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        Assert.Empty(await store.GetRecentAsync(A));
        Assert.Empty(await store.GetAllRecentAsync());
    }

    [Fact]
    public async Task 写入后能完整读回()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(new TaskRecord
        {
            DeviceId = A,
            TaskKey = "task-1",
            FileName = "cube.gcode",
            StartedAt = T0,
            EndedAt = T0.AddMinutes(30),
            Outcome = TaskOutcome.Finished,
            ProgressPercent = 100,
            Layer = 320,
            TotalLayers = 320,
            ErrorCode = null,
            Inferred = true,
        });

        var loaded = Assert.Single(await store.GetRecentAsync(A));
        Assert.Equal(A, loaded.DeviceId);
        Assert.Equal("task-1", loaded.TaskKey);
        Assert.Equal("cube.gcode", loaded.FileName);
        Assert.Equal(T0, loaded.StartedAt);
        Assert.Equal(T0.AddMinutes(30), loaded.EndedAt);
        Assert.Equal(TaskOutcome.Finished, loaded.Outcome);
        Assert.Equal(100, loaded.ProgressPercent);
        Assert.Equal(320, loaded.Layer);
        Assert.Equal(320, loaded.TotalLayers);
        Assert.True(loaded.Inferred);
    }

    [Fact]
    public async Task 同设备同任务覆盖更新()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(startSeconds: 0));
        await store.AppendOrUpdateAsync(Record(startSeconds: 0) with
        {
            EndedAt = T0.AddMinutes(10),
            Outcome = TaskOutcome.Finished,
            ProgressPercent = 100,
        });

        var loaded = Assert.Single(await store.GetRecentAsync(A));
        Assert.Equal(TaskOutcome.Finished, loaded.Outcome);
        Assert.Equal(T0, loaded.StartedAt);
        Assert.Equal(T0.AddMinutes(10), loaded.EndedAt);
    }

    [Fact]
    public async Task 不同任务互不覆盖()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(taskKey: "task-1"));
        await store.AppendOrUpdateAsync(Record(taskKey: "task-2"));

        Assert.Equal(2, (await store.GetRecentAsync(A)).Count);
    }

    [Fact]
    public async Task 设备主键大小写不同视为同一台()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(deviceId: "aa:bb:cc:dd:ee:01"));
        await store.AppendOrUpdateAsync(Record(deviceId: A) with { Outcome = TaskOutcome.Finished });

        var loaded = Assert.Single(await store.GetRecentAsync(A));
        Assert.Equal(TaskOutcome.Finished, loaded.Outcome);
    }

    [Fact]
    public async Task 按开始时间倒序返回()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(taskKey: "t1", startSeconds: 100));
        await store.AppendOrUpdateAsync(Record(taskKey: "t2", startSeconds: 300));
        await store.AppendOrUpdateAsync(Record(taskKey: "t3", startSeconds: 200));

        var recent = await store.GetRecentAsync(A);
        Assert.Equal(new[] { "t2", "t3", "t1" }, recent.Select(r => r.TaskKey).ToArray());
    }

    [Fact]
    public async Task 全部设备按开始时间倒序返回()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(deviceId: A, taskKey: "a1", startSeconds: 100));
        await store.AppendOrUpdateAsync(Record(deviceId: B, taskKey: "b1", startSeconds: 300));
        await store.AppendOrUpdateAsync(Record(deviceId: A, taskKey: "a2", startSeconds: 200));

        var all = await store.GetAllRecentAsync();
        Assert.Equal(new[] { "b1", "a2", "a1" }, all.Select(r => r.TaskKey).ToArray());
    }

    [Fact]
    public async Task maxCount生效()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        for (var i = 0; i < 5; i++)
        {
            await store.AppendOrUpdateAsync(Record(taskKey: $"t{i}", startSeconds: i * 10));
        }

        Assert.Equal(2, (await store.GetRecentAsync(A, 2)).Count);
        Assert.Equal(3, (await store.GetAllRecentAsync(3)).Count);
        Assert.Empty(await store.GetRecentAsync(A, 0));
        Assert.Empty(await store.GetAllRecentAsync(-1));
    }

    [Fact]
    public async Task 单设备超过上限时丢弃最旧的()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await SeedAsync(store.FilePath, Enumerable.Range(0, JsonTaskHistoryStore.MaxPerDevice)
            .Select(i => Record(taskKey: $"t{i}", startSeconds: i)));

        await store.AppendOrUpdateAsync(Record(taskKey: "newest", startSeconds: 10_000));

        var all = await store.GetRecentAsync(A, JsonTaskHistoryStore.MaxPerDevice * 2);
        Assert.Equal(JsonTaskHistoryStore.MaxPerDevice, all.Count);
        Assert.Equal("newest", all[0].TaskKey);
        Assert.DoesNotContain(all, r => r.TaskKey == "t0");
        Assert.Contains(all, r => r.TaskKey == "t1");
    }

    [Fact]
    public async Task 合计超过上限时丢弃最旧的()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        // 6 台设备各 100 条 = 600 条 > 500。
        var seeded = new List<TaskRecord>();
        for (var d = 0; d < 6; d++)
        {
            for (var i = 0; i < JsonTaskHistoryStore.MaxPerDevice; i++)
            {
                seeded.Add(Record(deviceId: $"AA:BB:CC:DD:EE:{d:X2}", taskKey: $"t{i}", startSeconds: i));
            }
        }

        await SeedAsync(store.FilePath, seeded);
        await store.AppendOrUpdateAsync(Record(deviceId: "AA:BB:CC:DD:EE:FF", taskKey: "newest", startSeconds: 100_000));

        var all = await store.GetAllRecentAsync(10_000);
        Assert.Equal(JsonTaskHistoryStore.MaxTotal, all.Count);
        Assert.Equal("newest", all[0].TaskKey);
    }

    [Fact]
    public async Task 文件损坏时备份并当空处理()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);
        await store.AppendOrUpdateAsync(Record());

        await File.WriteAllTextAsync(store.FilePath, "<<< 坏掉的 JSON >>>");

        Assert.Empty(await store.GetRecentAsync(A));
        Assert.True(File.Exists(store.FilePath + ".bak"));
    }

    [Fact]
    public async Task 损坏后可以恢复写入()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);
        await File.WriteAllTextAsync(store.FilePath, "不是 JSON");

        Assert.Empty(await store.GetAllRecentAsync());

        await store.AppendOrUpdateAsync(Record());
        Assert.Single(await store.GetRecentAsync(A));
    }

    [Fact]
    public async Task 写入原子_不留临时文件()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        for (var i = 0; i < 20; i++)
        {
            await store.AppendOrUpdateAsync(Record(taskKey: $"task-{i}", startSeconds: i));
        }

        Assert.Equal("task-19", (await store.GetRecentAsync(A))[0].TaskKey);
        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }

    [Fact]
    public async Task 结局枚举以文本保存_便于人工排查()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await store.AppendOrUpdateAsync(Record(outcome: TaskOutcome.Cancelled));

        var text = await File.ReadAllTextAsync(store.FilePath);
        Assert.Contains("Cancelled", text, StringComparison.Ordinal);
    }

    [Fact]
    public async Task 主键或任务标识为空时抛异常()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        await Assert.ThrowsAsync<ArgumentException>(() => store.GetRecentAsync(" "));
        await Assert.ThrowsAsync<ArgumentException>(() =>
            store.AppendOrUpdateAsync(Record(deviceId: " ")));
        await Assert.ThrowsAsync<ArgumentException>(() =>
            store.AppendOrUpdateAsync(Record(taskKey: " ")));
    }

    [Fact]
    public async Task 并发写入不会破坏文件()
    {
        using var dir = new TempDirectory();
        var store = new JsonTaskHistoryStore(dir.Path);

        var tasks = Enumerable.Range(0, 8)
            .Select(i => store.AppendOrUpdateAsync(Record(deviceId: $"AA:BB:CC:DD:EE:{i:X2}", taskKey: "t1")))
            .ToArray();

        await Task.WhenAll(tasks);

        for (var i = 0; i < 8; i++)
        {
            Assert.Single(await store.GetRecentAsync($"AA:BB:CC:DD:EE:{i:X2}"));
        }
    }
}
