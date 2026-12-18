using System.Text;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>§2 配对：允许 / 拒绝 / 超时、256 位令牌、同设备替换、撤销、DPAPI 持久化。</summary>
public class PairingServiceTests
{
    private const string DeviceId = "7f3c0000-0000-4000-8000-000000000001";

    private static (PairingService Service, FakePairingPrompt Prompt, TempDirectory Dir, LanSyncTokenStore Store) Create(
        TimeSpan? timeout = null,
        TempDirectory? dir = null,
        Func<DateTimeOffset>? clock = null)
    {
        dir ??= new TempDirectory();
        var store = new LanSyncTokenStore(dir.Path);
        var prompt = new FakePairingPrompt();
        var service = new PairingService(
            prompt,
            store,
            pcName: "书房电脑",
            pairingTimeout: timeout ?? TimeSpan.FromSeconds(5),
            utcNow: clock);
        return (service, prompt, dir, store);
    }

    private static PairingRequest Request(string deviceName = "Pixel 8", string deviceId = DeviceId)
        => new(deviceName, deviceId, "1.0.0", "192.168.88.88", DateTimeOffset.UtcNow);

    [Fact]
    public async Task 允许配对_签发256位随机令牌()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;

        var outcome = await service.PairAsync(Request());

        Assert.Equal(PairingStatus.Allowed, outcome.Status);
        Assert.Equal("书房电脑", outcome.PcName);
        Assert.Equal(1, outcome.ProtocolVersion);
        Assert.NotNull(outcome.Token);

        var raw = Base64UrlDecode(outcome.Token!);
        Assert.Equal(32, raw.Length); // 256 位
        Assert.Equal(43, outcome.Token!.Length); // base64url 无填充
        Assert.DoesNotContain('=', outcome.Token);
        Assert.DoesNotContain('+', outcome.Token);
        Assert.DoesNotContain('/', outcome.Token);

        // 确认窗收到的是请求方设备名与 IP
        Assert.Equal(1, prompt.CallCount);
        Assert.Equal("Pixel 8", prompt.LastRequest!.DeviceName);
        Assert.Equal(DeviceId, prompt.LastRequest.DeviceId);
        Assert.Equal("192.168.88.88", prompt.LastRequest.RemoteIp);
        Assert.Equal("1.0.0", prompt.LastRequest.AppVersion);

        // 令牌可校验
        var entry = await service.ValidateTokenAsync(outcome.Token);
        Assert.NotNull(entry);
        Assert.Equal(DeviceId, entry!.DeviceId);
        Assert.Equal("Pixel 8", entry.DeviceName);
    }

    [Fact]
    public async Task 每次配对生成不同令牌()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;

        var a = await service.PairAsync(Request(deviceId: "device-a"));
        var b = await service.PairAsync(Request(deviceId: "device-b"));

        Assert.NotEqual(a.Token, b.Token);
    }

    [Fact]
    public async Task 拒绝配对_返回Rejected且不产生令牌()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, store) = Create(dir: dir);
        prompt.Decision = PairingDecision.Reject;

        var outcome = await service.PairAsync(Request());

        Assert.Equal(PairingStatus.Rejected, outcome.Status);
        Assert.Null(outcome.Token);
        Assert.False(File.Exists(store.FilePath));
        Assert.Empty(await service.ListDevicesAsync());
    }

    [Fact]
    public async Task 用户60秒未操作_返回Timeout()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, store) = Create(timeout: TimeSpan.FromMilliseconds(200), dir: dir);
        prompt.WaitForCancellation = true; // 用户始终不点

        var started = DateTime.UtcNow;
        var outcome = await service.PairAsync(Request());
        var elapsed = DateTime.UtcNow - started;

        Assert.Equal(PairingStatus.Timeout, outcome.Status);
        Assert.Null(outcome.Token);
        Assert.True(elapsed < TimeSpan.FromSeconds(5), $"超时等待应接近配置值，实际 {elapsed}。");
        Assert.False(File.Exists(store.FilePath));
    }

    [Fact]
    public async Task 确认窗返回Timeout时按超时处理()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Timeout;

        var outcome = await service.PairAsync(Request());

        Assert.Equal(PairingStatus.Timeout, outcome.Status);
        Assert.Null(outcome.Token);
    }

    [Fact]
    public async Task 缺少设备名或设备ID_返回InvalidRequest()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);

        var missingName = await service.PairAsync(new PairingRequest("  ", DeviceId, null, "192.168.1.2", DateTimeOffset.UtcNow));
        var missingId = await service.PairAsync(new PairingRequest("Pixel 8", " ", null, "192.168.1.2", DateTimeOffset.UtcNow));

        Assert.Equal(PairingStatus.InvalidRequest, missingName.Status);
        Assert.Equal(PairingStatus.InvalidRequest, missingId.Status);
        Assert.Equal(0, prompt.CallCount);
    }

    [Fact]
    public async Task 同一deviceId重复配对_旧令牌立即失效()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;

        var first = await service.PairAsync(Request(deviceName: "Pixel 8"));
        var invalidated = new List<string>();
        service.TokenInvalidated += (_, id) => invalidated.Add(id);

        var second = await service.PairAsync(Request(deviceName: "Pixel 8 新名字"));

        Assert.NotEqual(first.Token, second.Token);
        Assert.Null(await service.ValidateTokenAsync(first.Token));
        Assert.NotNull(await service.ValidateTokenAsync(second.Token));
        Assert.Single(await service.ListDevicesAsync());
        Assert.Equal("Pixel 8 新名字", (await service.ListDevicesAsync())[0].DeviceName);
        Assert.Equal(new[] { DeviceId }, invalidated);
    }

    [Fact]
    public async Task 撤销后令牌立即失效且列表移除()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;
        var token = (await service.PairAsync(Request())).Token!;
        Assert.NotNull(await service.ValidateTokenAsync(token));

        var invalidated = new List<string>();
        service.TokenInvalidated += (_, id) => invalidated.Add(id);

        Assert.True(await service.RevokeAsync(DeviceId));
        Assert.False(await service.RevokeAsync(DeviceId)); // 幂等
        Assert.Null(await service.ValidateTokenAsync(token));
        Assert.Empty(await service.ListDevicesAsync());
        Assert.Equal(new[] { DeviceId }, invalidated);
    }

    [Fact]
    public async Task 令牌表DPAPI持久化_重建服务后仍有效且文件不含明文令牌()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, store) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;
        var token = (await service.PairAsync(Request())).Token!;

        // 令牌表落在数据目录的 lan-sync-tokens.bin，内容为 DPAPI 密文：不含明文令牌，也不含明文摘要 JSON。
        Assert.True(File.Exists(store.FilePath));
        Assert.Equal(LanSyncTokenStore.FileName, Path.GetFileName(store.FilePath));
        var cipher = await File.ReadAllBytesAsync(store.FilePath);
        Assert.True(cipher.Length > 0);
        var asText = Encoding.UTF8.GetString(cipher);
        Assert.DoesNotContain(token, asText, StringComparison.Ordinal);
        Assert.DoesNotContain(DeviceId, asText, StringComparison.Ordinal);
        Assert.DoesNotContain("Pixel 8", asText, StringComparison.Ordinal);

        // 新进程（新服务实例）从 DPAPI 读回令牌表
        var (reloaded, _, _, _) = Create(dir: dir);
        var entry = await reloaded.ValidateTokenAsync(token);
        Assert.NotNull(entry);
        Assert.Equal(DeviceId, entry!.DeviceId);
        Assert.Equal("Pixel 8", entry.DeviceName);
    }

    [Fact]
    public async Task 无效令牌一律返回null()
    {
        using var dir = new TempDirectory();
        var (service, prompt, _, _) = Create(dir: dir);
        prompt.Decision = PairingDecision.Allow;
        var token = (await service.PairAsync(Request())).Token!;

        Assert.Null(await service.ValidateTokenAsync(null));
        Assert.Null(await service.ValidateTokenAsync(""));
        Assert.Null(await service.ValidateTokenAsync("   "));
        Assert.Null(await service.ValidateTokenAsync(token + "x"));
        Assert.Null(await service.ValidateTokenAsync(token[..^1]));
        Assert.Null(await service.ValidateTokenAsync("not-a-token"));
        Assert.NotNull(await service.ValidateTokenAsync(token));
    }

    [Fact]
    public void 令牌摘要不是明文令牌()
    {
        var token = PairingService.GenerateToken();
        var hash = PairingService.HashToken(token);
        Assert.Equal(64, hash.Length);
        Assert.NotEqual(token, hash);
        Assert.Equal(hash, PairingService.HashToken(token));
        Assert.NotEqual(hash, PairingService.HashToken(PairingService.GenerateToken()));
    }

    private static byte[] Base64UrlDecode(string text)
    {
        var padded = text.Replace('-', '+').Replace('_', '/');
        switch (padded.Length % 4)
        {
            case 2: padded += "=="; break;
            case 3: padded += "="; break;
        }

        return Convert.FromBase64String(padded);
    }
}
