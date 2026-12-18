using PrintMonitor.Contracts;
using PrintMonitor.Storage;

namespace PrintMonitor.Storage.Tests;

public class JsonStateStoreTests
{
    private static PersistedJobState Sample(string deviceId = "AA:BB:CC:DD:EE:FF") => new()
    {
        DeviceId = deviceId,
        State = JobState.Printing,
        JobKey = "task-1",
        FileName = "cube.gcode",
        UpdatedAt = DateTimeOffset.Now,
    };

    [Fact]
    public async Task 没有记录时返回null()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        Assert.Null(await store.GetAsync("AA:BB:CC:DD:EE:FF"));
    }

    [Fact]
    public async Task 保存后能读回()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);
        var state = Sample();

        await store.SaveAsync(state);
        var loaded = await store.GetAsync(state.DeviceId);

        Assert.NotNull(loaded);
        Assert.Equal(state.DeviceId, loaded!.DeviceId);
        Assert.Equal(state.State, loaded.State);
        Assert.Equal(state.JobKey, loaded.JobKey);
        Assert.Equal(state.FileName, loaded.FileName);
    }

    [Fact]
    public async Task 多台设备互不覆盖()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        await store.SaveAsync(Sample("AA:BB:CC:DD:EE:01") with { State = JobState.Printing });
        await store.SaveAsync(Sample("AA:BB:CC:DD:EE:02") with { State = JobState.Finished });

        Assert.Equal(JobState.Printing, (await store.GetAsync("AA:BB:CC:DD:EE:01"))!.State);
        Assert.Equal(JobState.Finished, (await store.GetAsync("AA:BB:CC:DD:EE:02"))!.State);
    }

    [Fact]
    public async Task 同一台设备重复保存以最后一次为准()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        await store.SaveAsync(Sample() with { State = JobState.Printing });
        await store.SaveAsync(Sample() with { State = JobState.Finished, JobKey = "task-2" });

        var loaded = await store.GetAsync("AA:BB:CC:DD:EE:FF");
        Assert.Equal(JobState.Finished, loaded!.State);
        Assert.Equal("task-2", loaded.JobKey);
    }

    [Fact]
    public async Task 写入原子_不留临时文件()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        for (var i = 0; i < 20; i++)
        {
            await store.SaveAsync(Sample() with { JobKey = $"task-{i}" });
        }

        Assert.Equal("task-19", (await store.GetAsync("AA:BB:CC:DD:EE:FF"))!.JobKey);
        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }

    [Fact]
    public async Task 文件损坏时备份并返回null()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);
        await store.SaveAsync(Sample());

        await File.WriteAllTextAsync(store.FilePath, "<<< 坏掉的 JSON >>>");

        Assert.Null(await store.GetAsync("AA:BB:CC:DD:EE:FF"));
        Assert.True(File.Exists(store.FilePath + ".bak"));
    }

    [Fact]
    public async Task 损坏后可以恢复写入()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);
        await File.WriteAllTextAsync(store.FilePath, "不是 JSON");

        Assert.Null(await store.GetAsync("AA:BB:CC:DD:EE:FF"));

        await store.SaveAsync(Sample());
        Assert.Equal(JobState.Printing, (await store.GetAsync("AA:BB:CC:DD:EE:FF"))!.State);
    }

    [Fact]
    public async Task 状态枚举以文本保存_便于人工排查()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        await store.SaveAsync(Sample() with { State = JobState.Finished });

        var text = await File.ReadAllTextAsync(store.FilePath);
        Assert.Contains("Finished", text, StringComparison.Ordinal);
    }

    [Fact]
    public async Task 主键为空时抛异常()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        await Assert.ThrowsAsync<ArgumentException>(() => store.GetAsync(" "));
        await Assert.ThrowsAsync<ArgumentException>(() =>
            store.SaveAsync(new PersistedJobState { DeviceId = " ", State = JobState.Idle }));
    }

    [Fact]
    public async Task 并发保存不会破坏文件()
    {
        using var dir = new TempDirectory();
        var store = new JsonStateStore(dir.Path);

        var tasks = Enumerable.Range(0, 8)
            .Select(i => store.SaveAsync(Sample($"AA:BB:CC:DD:EE:{i:X2}")))
            .ToArray();

        await Task.WhenAll(tasks);

        for (var i = 0; i < 8; i++)
        {
            Assert.NotNull(await store.GetAsync($"AA:BB:CC:DD:EE:{i:X2}"));
        }
    }
}
