// DiscoveryService 的行为测试（不含真机网络扫描，真机用例见 LiveScanTests）。
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class DiscoveryServiceTests
{
    [Fact]
    public void 实现IDiscoveryService接口()
    {
        var service = new DiscoveryService();
        Assert.IsAssignableFrom<PrintMonitor.Contracts.IDiscoveryService>(service);
    }

    [Fact]
    public void 默认使用AppData下的BambuStudio配置()
    {
        var service = new DiscoveryService();
        Assert.Equal(BambuStudioConfigParser.DefaultPath, service.BambuStudioConfigPath);
    }

    [Fact]
    public void 可指定配置文件路径()
    {
        var service = new DiscoveryService(@"C:\temp\custom.conf");
        Assert.Equal(@"C:\temp\custom.conf", service.BambuStudioConfigPath);
    }

    [Theory]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("not-an-ip")]
    [InlineData("999.999.999.999")]
    public async Task 非法IP解析MAC返回null且不抛异常(string ip)
    {
        var service = new DiscoveryService();
        Assert.Null(await service.ResolveMacAsync(ip));
    }

    [Fact]
    public async Task 不可达IP解析MAC不抛异常()
    {
        var service = new DiscoveryService();
        // 192.0.2.0/24 是保留的文档网段，必然不可达
        var mac = await service.ResolveMacAsync("192.0.2.123");
        Assert.Null(mac);
    }

    [Fact]
    public async Task 配置文件不存在时返回空字典且不抛异常()
    {
        var path = Path.Combine(Path.GetTempPath(), $"pm-none-{Guid.NewGuid():N}.conf");
        var service = new DiscoveryService(path);

        var codes = await service.ReadBambuStudioAccessCodesAsync();
        Assert.Empty(codes);
    }

    [Fact]
    public async Task 访问码字典的键是序列号_与DiscoveredDevice序列号格式一致()
    {
        var path = Path.Combine(Path.GetTempPath(), $"pm-{Guid.NewGuid():N}.conf");
        const string sample = @"{
    ""access_code"": {
        ""0300AA000000001"": ""00000003""
    }
}";
        try
        {
            await File.WriteAllTextAsync(path, sample);
            var service = new DiscoveryService(path);
            var codes = await service.ReadBambuStudioAccessCodesAsync();

            Assert.Single(codes);
            Assert.Equal("00000003", codes["0300AA000000001"]);

            // 扫描结果的 Serial 就是这个键
            var device = SsdpParser.ToDevice(
                "NOTIFY * HTTP/1.1\r\nUSN: 0300AA000000001\r\nDevModel.bambu.com: N1\r\n",
                "192.168.88.77");
            Assert.NotNull(device!.Serial);
            Assert.True(codes.ContainsKey(device.Serial!));
        }
        finally
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
    }

    [Fact]
    public async Task 不传网段时只做SSDP_不抛异常()
    {
        var service = new DiscoveryService();
        // 0 秒超时 = 跳过 SSDP，也不扫描，结果为空
        var devices = await service.ScanAsync(null, TimeSpan.Zero);
        Assert.Empty(devices);
    }
}
