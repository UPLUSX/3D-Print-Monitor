using System.Text;
using PrintMonitor.Storage;

namespace PrintMonitor.Storage.Tests;

public class DpapiCredentialStoreTests
{
    private const string DeviceId = "AA:BB:CC:DD:EE:FF";
    private const string Secret = "s3cr3t-access-code-123456";

    [Fact]
    public async Task 没有文件时返回null()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        Assert.Null(await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 写入后能读回明文()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync(DeviceId, Secret);

        Assert.Equal(Secret, await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 多个设备互不干扰()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync("AA:BB:CC:DD:EE:01", "code-1");
        await store.SetAsync("AA:BB:CC:DD:EE:02", "code-2");

        Assert.Equal("code-1", await store.GetAsync("AA:BB:CC:DD:EE:01"));
        Assert.Equal("code-2", await store.GetAsync("AA:BB:CC:DD:EE:02"));
        Assert.Null(await store.GetAsync("AA:BB:CC:DD:EE:03"));
    }

    [Fact]
    public async Task 主键大小写不敏感()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync(DeviceId, Secret);

        Assert.Equal(Secret, await store.GetAsync(DeviceId.ToLowerInvariant()));
    }

    [Fact]
    public async Task 落盘内容是密文_不含明文凭证()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync(DeviceId, Secret);

        var bytes = await File.ReadAllBytesAsync(store.FilePath);
        var text = Encoding.UTF8.GetString(bytes);

        Assert.DoesNotContain(Secret, text, StringComparison.Ordinal);
        Assert.DoesNotContain(Secret, Convert.ToBase64String(bytes), StringComparison.Ordinal);
        // DPAPI 密文不会短到和明文一样长。
        Assert.True(bytes.Length > Secret.Length);
    }

    [Fact]
    public async Task 密文不是明文字节()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync(DeviceId, Secret);

        var bytes = await File.ReadAllBytesAsync(store.FilePath);
        var plain = Encoding.UTF8.GetBytes(Secret);

        Assert.False(bytes.AsSpan().IndexOf(plain) >= 0);
    }

    [Fact]
    public async Task 换一个新实例也能读回_说明确实落盘了()
    {
        using var dir = new TempDirectory();
        await new DpapiCredentialStore(dir.Path).SetAsync(DeviceId, Secret);

        var reopened = new DpapiCredentialStore(dir.Path);

        Assert.Equal(Secret, await reopened.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 覆盖写入生效()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.SetAsync(DeviceId, Secret);
        await store.SetAsync(DeviceId, "new-code");

        Assert.Equal("new-code", await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 删除后读不到()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await store.SetAsync(DeviceId, Secret);

        await store.DeleteAsync(DeviceId);

        Assert.Null(await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 删除不存在的设备不抛异常()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        await store.DeleteAsync("AA:BB:CC:DD:EE:00");
    }

    [Fact]
    public async Task 传null等于删除()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await store.SetAsync(DeviceId, Secret);

        await store.SetAsync(DeviceId, null);

        Assert.Null(await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 文件被篡改时不抛异常_备份并当空处理()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await store.SetAsync(DeviceId, Secret);

        await File.WriteAllBytesAsync(store.FilePath, new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 });

        Assert.Null(await store.GetAsync(DeviceId));
        Assert.True(File.Exists(store.FilePath + ".bak"));
    }

    [Fact]
    public async Task 损坏之后可以重新写入()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await File.WriteAllBytesAsync(store.FilePath, new byte[] { 9, 9, 9 });

        Assert.Null(await store.GetAsync(DeviceId));

        await store.SetAsync(DeviceId, Secret);
        Assert.Equal(Secret, await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 空文件不抛异常()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await File.WriteAllBytesAsync(store.FilePath, Array.Empty<byte>());

        Assert.Null(await store.GetAsync(DeviceId));
    }

    [Fact]
    public async Task 异常消息里不出现明文凭证()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await store.SetAsync(DeviceId, Secret);

        var exceptions = new List<Exception>();

        // 主键为空：读写删三条路径都会抛。
        foreach (var act in new Func<Task>[]
                 {
                     () => store.GetAsync("   "),
                     () => store.SetAsync("   ", Secret),
                     () => store.DeleteAsync("   "),
                 })
        {
            var ex = await Record.ExceptionAsync(act);
            if (ex is not null)
            {
                exceptions.Add(ex);
            }
        }

        Assert.NotEmpty(exceptions);
        foreach (var ex in exceptions)
        {
            Assert.DoesNotContain(Secret, ex.Message, StringComparison.Ordinal);
            Assert.DoesNotContain(Secret, ex.ToString(), StringComparison.Ordinal);
        }
    }

    [Fact]
    public async Task 密文被替换后读取失败也不泄露明文()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);
        await store.SetAsync(DeviceId, Secret);
        await File.WriteAllBytesAsync(store.FilePath, Encoding.UTF8.GetBytes("not-encrypted-" + Secret));

        var ex = await Record.ExceptionAsync(() => store.GetAsync(DeviceId));

        Assert.Null(ex);
    }

    [Fact]
    public async Task 并发写入不会破坏文件()
    {
        using var dir = new TempDirectory();
        var store = new DpapiCredentialStore(dir.Path);

        var tasks = Enumerable.Range(0, 8)
            .Select(i => store.SetAsync($"AA:BB:CC:DD:EE:{i:X2}", $"code-{i}"))
            .ToArray();

        await Task.WhenAll(tasks);

        for (var i = 0; i < 8; i++)
        {
            Assert.Equal($"code-{i}", await store.GetAsync($"AA:BB:CC:DD:EE:{i:X2}"));
        }

        Assert.Empty(Directory.GetFiles(dir.Path, "*.tmp"));
    }
}
