using PrintMonitor.Contracts;
using PrintMonitor.Storage;

namespace PrintMonitor.Storage.Tests;

/// <summary>每个测试一个临时目录，测完删掉。</summary>
public sealed class TempDirectory : IDisposable
{
    public TempDirectory()
    {
        Path = System.IO.Path.Combine(
            System.IO.Path.GetTempPath(),
            "PrintMonitorTests",
            Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(Path);
    }

    public string Path { get; }

    public void Dispose()
    {
        try
        {
            if (Directory.Exists(Path))
            {
                Directory.Delete(Path, recursive: true);
            }
        }
        catch (Exception)
        {
            // 清理失败不影响测试结果。
        }
    }
}

public class JsonDeviceRegistryTests
{
    private static Device SampleDevice(string id = "AA:BB:CC:DD:EE:FF") => new()
    {
        Id = id,
        Brand = Brands.Bambu,
        Model = "X1C",
        Serial = "SN-001",
        Host = "192.168.1.50",
        Port = 8883,
        DisplayName = "书房打印机",
        Enabled = true,
        Notes = "测试设备",
    };

    [Fact]
    public async Task 目录不存在时返回空列表()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        var devices = await registry.LoadAsync();

        Assert.Empty(devices);
    }

    [Fact]
    public async Task 保存后能原样读回()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);
        var device = SampleDevice();

        await registry.SaveAsync(new[] { device });
        var devices = await registry.LoadAsync();

        var loaded = Assert.Single(devices);
        Assert.Equal(device.Id, loaded.Id);
        Assert.Equal(device.Brand, loaded.Brand);
        Assert.Equal(device.Model, loaded.Model);
        Assert.Equal(device.Serial, loaded.Serial);
        Assert.Equal(device.Host, loaded.Host);
        Assert.Equal(device.Port, loaded.Port);
        Assert.Equal(device.DisplayName, loaded.DisplayName);
        Assert.Equal(device.Enabled, loaded.Enabled);
        Assert.Equal(device.Notes, loaded.Notes);
    }

    [Fact]
    public async Task 多台设备往返()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        await registry.SaveAsync(new[]
        {
            SampleDevice("AA:BB:CC:DD:EE:01"),
            SampleDevice("AA:BB:CC:DD:EE:02"),
            SampleDevice("AA:BB:CC:DD:EE:03"),
        });

        var devices = await registry.LoadAsync();

        Assert.Equal(3, devices.Count);
        Assert.Equal(
            new[] { "AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03" },
            devices.Select(d => d.Id).ToArray());
    }

    [Fact]
    public async Task 覆盖保存只保留最后一次的内容()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        await registry.SaveAsync(new[] { SampleDevice("AA:BB:CC:DD:EE:01") });
        await registry.SaveAsync(new[] { SampleDevice("AA:BB:CC:DD:EE:02") });

        var devices = await registry.LoadAsync();

        Assert.Equal("AA:BB:CC:DD:EE:02", Assert.Single(devices).Id);
    }

    [Fact]
    public async Task 写入是原子的_目标文件始终是完整JSON且不留临时文件()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        await registry.SaveAsync(new[] { SampleDevice() });
        var before = await File.ReadAllTextAsync(registry.FilePath);

        // 连续写很多次，中途任何一次都不应该留下半截文件。
        for (var i = 0; i < 20; i++)
        {
            await registry.SaveAsync(new[] { SampleDevice($"AA:BB:CC:DD:EE:{i:X2}") });
        }

        var after = await File.ReadAllTextAsync(registry.FilePath);
        Assert.NotEqual(before, after);

        var devices = await registry.LoadAsync();
        Assert.Equal("AA:BB:CC:DD:EE:13", Assert.Single(devices).Id);

        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }

    [Fact]
    public async Task 文件损坏时备份成bak并返回空列表()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);
        await registry.SaveAsync(new[] { SampleDevice() });

        await File.WriteAllTextAsync(registry.FilePath, "{ 这不是合法 JSON ]]");

        var devices = await registry.LoadAsync();

        Assert.Empty(devices);
        Assert.False(File.Exists(registry.FilePath));
        Assert.True(File.Exists(registry.FilePath + ".bak"));
    }

    [Fact]
    public async Task 损坏后可以重新写入并恢复正常()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);
        await File.WriteAllTextAsync(registry.FilePath, "garbage");

        Assert.Empty(await registry.LoadAsync());

        await registry.SaveAsync(new[] { SampleDevice() });
        var devices = await registry.LoadAsync();

        Assert.Single(devices);
    }

    [Fact]
    public async Task 空文件不抛异常()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);
        await File.WriteAllTextAsync(registry.FilePath, string.Empty);

        Assert.Empty(await registry.LoadAsync());
    }

    [Fact]
    public async Task 主键重复时抛异常()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        await Assert.ThrowsAsync<ArgumentException>(() => registry.SaveAsync(new[]
        {
            SampleDevice("AA:BB:CC:DD:EE:FF"),
            SampleDevice("aa:bb:cc:dd:ee:ff"),
        }));
    }

    [Fact]
    public async Task 并发保存不会破坏文件()
    {
        using var dir = new TempDirectory();
        var registry = new JsonDeviceRegistry(dir.Path);

        var tasks = Enumerable.Range(0, 8)
            .Select(i => registry.SaveAsync(new[] { SampleDevice($"AA:BB:CC:DD:EE:{i:X2}") }))
            .ToArray();

        await Task.WhenAll(tasks);

        var devices = await registry.LoadAsync();
        Assert.Single(devices);
        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }
}
