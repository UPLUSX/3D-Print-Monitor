using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage.Tests;

/// <summary>状态变化日志 transitions.json 的测试。</summary>
public class JsonStateTransitionLogTests
{
    private const string A = "AA:BB:CC:DD:EE:01";
    private const string B = "AA:BB:CC:DD:EE:02";

    private static readonly DateTimeOffset T0 = new(2026, 1, 1, 12, 0, 0, TimeSpan.FromHours(8));

    private static readonly JsonSerializerOptions SeedOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        Converters = { new JsonStringEnumConverter() },
    };

    private static StateTransition Transition(
        string deviceId = A,
        JobState from = JobState.Printing,
        JobState to = JobState.Finished,
        int seconds = 0,
        double? previousSeconds = null) => new()
    {
        DeviceId = deviceId,
        FromState = from,
        ToState = to,
        At = T0.AddSeconds(seconds),
        PreviousStateSeconds = previousSeconds,
        FileName = "cube.gcode",
    };

    private static async Task SeedAsync(string path, IEnumerable<StateTransition> items)
        => await File.WriteAllTextAsync(path, JsonSerializer.Serialize(items.ToList(), SeedOptions));

    [Fact]
    public async Task 没有记录时返回空()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        Assert.Empty(await log.GetRecentAsync(A));
    }

    [Fact]
    public async Task 追加后能完整读回()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(new StateTransition
        {
            DeviceId = A,
            FromState = JobState.Printing,
            ToState = JobState.Finished,
            At = T0,
            PreviousStateSeconds = 50.5,
            FileName = "cube.gcode",
        });

        var loaded = Assert.Single(await log.GetRecentAsync(A));
        Assert.Equal(A, loaded.DeviceId);
        Assert.Equal(JobState.Printing, loaded.FromState);
        Assert.Equal(JobState.Finished, loaded.ToState);
        Assert.Equal(T0, loaded.At);
        Assert.Equal(50.5, loaded.PreviousStateSeconds);
        Assert.Equal("cube.gcode", loaded.FileName);
    }

    [Fact]
    public async Task 首个状态的持续秒数为null也能往返()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(Transition(from: JobState.Unknown, to: JobState.Idle, previousSeconds: null));

        var loaded = Assert.Single(await log.GetRecentAsync(A));
        Assert.Null(loaded.PreviousStateSeconds);
    }

    [Fact]
    public async Task 只追加_重复内容也各留一条()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(Transition(seconds: 0));
        await log.AppendAsync(Transition(seconds: 0));

        Assert.Equal(2, (await log.GetRecentAsync(A)).Count);
    }

    [Fact]
    public async Task 按时间倒序返回()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(Transition(to: JobState.Idle, seconds: 100));
        await log.AppendAsync(Transition(to: JobState.Printing, seconds: 300));
        await log.AppendAsync(Transition(to: JobState.Paused, seconds: 200));

        var recent = await log.GetRecentAsync(A);
        Assert.Equal(
            new[] { JobState.Printing, JobState.Paused, JobState.Idle },
            recent.Select(t => t.ToState).ToArray());
    }

    [Fact]
    public async Task 只返回本设备的记录()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(Transition(deviceId: A, seconds: 1));
        await log.AppendAsync(Transition(deviceId: B, seconds: 2));

        Assert.Single(await log.GetRecentAsync(A));
        Assert.Single(await log.GetRecentAsync(B));
    }

    [Fact]
    public async Task maxCount生效()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        for (var i = 0; i < 5; i++)
        {
            await log.AppendAsync(Transition(seconds: i * 10));
        }

        Assert.Equal(2, (await log.GetRecentAsync(A, 2)).Count);
        Assert.Empty(await log.GetRecentAsync(A, 0));
    }

    [Fact]
    public async Task 单设备超过上限时丢弃最旧的()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await SeedAsync(log.FilePath, Enumerable.Range(0, JsonStateTransitionLog.MaxPerDevice)
            .Select(i => Transition(seconds: i)));

        await log.AppendAsync(Transition(seconds: 100_000));

        var all = await log.GetRecentAsync(A, JsonStateTransitionLog.MaxPerDevice * 2);
        Assert.Equal(JsonStateTransitionLog.MaxPerDevice, all.Count);
        Assert.Equal(T0.AddSeconds(100_000), all[0].At);
        Assert.DoesNotContain(all, t => t.At == T0);
    }

    [Fact]
    public async Task 合计超过上限时丢弃最旧的()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        // 8 台设备各 260 条 = 2080 条 > 2000。
        var seeded = new List<StateTransition>();
        for (var d = 0; d < 8; d++)
        {
            for (var i = 0; i < 260; i++)
            {
                seeded.Add(Transition(deviceId: $"AA:BB:CC:DD:EE:{d:X2}", seconds: i));
            }
        }

        await SeedAsync(log.FilePath, seeded);
        await log.AppendAsync(Transition(deviceId: "AA:BB:CC:DD:EE:FF", seconds: 1_000_000));

        var total = 0;
        for (var d = 0; d < 8; d++)
        {
            total += (await log.GetRecentAsync($"AA:BB:CC:DD:EE:{d:X2}", 10_000)).Count;
        }

        total += (await log.GetRecentAsync("AA:BB:CC:DD:EE:FF", 10_000)).Count;

        Assert.Equal(JsonStateTransitionLog.MaxTotal, total);
        Assert.Single(await log.GetRecentAsync("AA:BB:CC:DD:EE:FF", 10_000));
    }

    [Fact]
    public async Task 文件损坏时备份并当空处理()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);
        await log.AppendAsync(Transition());

        await File.WriteAllTextAsync(log.FilePath, "<<< 坏掉的 JSON >>>");

        Assert.Empty(await log.GetRecentAsync(A));
        Assert.True(File.Exists(log.FilePath + ".bak"));
    }

    [Fact]
    public async Task 损坏后可以恢复写入()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);
        await File.WriteAllTextAsync(log.FilePath, "不是 JSON");

        Assert.Empty(await log.GetRecentAsync(A));

        await log.AppendAsync(Transition());
        Assert.Single(await log.GetRecentAsync(A));
    }

    [Fact]
    public async Task 写入原子_不留临时文件()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        for (var i = 0; i < 20; i++)
        {
            await log.AppendAsync(Transition(seconds: i));
        }

        Assert.Equal(20, (await log.GetRecentAsync(A, 100)).Count);
        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }

    [Fact]
    public async Task 状态枚举以文本保存_便于人工排查()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await log.AppendAsync(Transition(to: JobState.Finished));

        var text = await File.ReadAllTextAsync(log.FilePath);
        Assert.Contains("Finished", text, StringComparison.Ordinal);
    }

    [Fact]
    public async Task 主键为空时抛异常()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        await Assert.ThrowsAsync<ArgumentException>(() => log.GetRecentAsync(" "));
        await Assert.ThrowsAsync<ArgumentException>(() => log.AppendAsync(Transition(deviceId: " ")));
    }

    [Fact]
    public async Task 并发追加不会破坏文件()
    {
        using var dir = new TempDirectory();
        var log = new JsonStateTransitionLog(dir.Path);

        var tasks = Enumerable.Range(0, 8)
            .Select(i => log.AppendAsync(Transition(deviceId: $"AA:BB:CC:DD:EE:{i:X2}")))
            .ToArray();

        await Task.WhenAll(tasks);

        for (var i = 0; i < 8; i++)
        {
            Assert.Single(await log.GetRecentAsync($"AA:BB:CC:DD:EE:{i:X2}"));
        }
    }
}
