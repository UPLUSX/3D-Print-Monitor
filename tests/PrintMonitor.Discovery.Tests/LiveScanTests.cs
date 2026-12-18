// 真机集成用例：需要与打印机在同一局域网，默认跳过。
// 启用方式：设置环境变量 PRINTMONITOR_LIVE_SCAN=1 后运行 dotnet test。
using PrintMonitor.Contracts;
using PrintMonitor.Discovery;
using Xunit;
using Xunit.Abstractions;

namespace PrintMonitor.Discovery.Tests;

public class LiveScanTests
{
    private readonly ITestOutputHelper _output;

    public LiveScanTests(ITestOutputHelper output) => _output = output;

    private static bool Enabled =>
        !string.IsNullOrEmpty(Environment.GetEnvironmentVariable("PRINTMONITOR_LIVE_SCAN"));

    private static string Cidr => Environment.GetEnvironmentVariable("PRINTMONITOR_LIVE_CIDR") ?? "192.168.88.0/24";

    [Fact]
    [Trait("Category", "Live")]
    public async Task 扫描真实局域网()
    {
        if (!Enabled)
        {
            _output.WriteLine("未设置 PRINTMONITOR_LIVE_SCAN，跳过真机扫描。");
            return;
        }

        var service = new DiscoveryService();
        service.Diagnostic += (_, msg) => _output.WriteLine("[诊断] " + msg);

        var devices = await service.ScanAsync(Cidr, TimeSpan.FromSeconds(15));

        foreach (var d in devices.OrderBy(x => x.Ip))
        {
            _output.WriteLine(
                $"{d.Ip,-16} {d.Mac ?? "-",-18} {d.Brand ?? "-",-10} {d.Model ?? "-",-10} " +
                $"{d.Serial ?? "-",-18} 模式={d.ConnectionMode ?? "-",-6} 端口={d.Port?.ToString() ?? "-",-6} 来源={d.Source}");
        }

        Assert.NotEmpty(devices);

        // 拓竹 5 台：型号与连接模式
        var bambu = devices.Where(d => d.Brand == Brands.Bambu && d.Source == "ssdp").ToList();
        Assert.Contains(bambu, d => d.Ip == "192.168.88.77" && d.Model == "A1 mini");
        Assert.Contains(bambu, d => d.Ip == "192.168.88.102" && d.Model == "A1");
        Assert.Contains(bambu, d => d.Ip == "192.168.88.135" && d.Model == "A1");
        Assert.Contains(bambu, d => d.Ip == "192.168.88.123" && d.Model == "P1S");
        Assert.Contains(bambu, d => d.Ip == "192.168.88.124" && d.Model == "P1S");
        Assert.All(bambu, d => Assert.Equal("cloud", d.ConnectionMode));

        // 快造与创想
        Assert.Contains(devices, d => d.Ip == "192.168.88.95" && d.Brand == Brands.Snapmaker && d.Port == 7125);
        Assert.Contains(devices, d => d.Ip == "192.168.88.218" && d.Brand == Brands.Creality && d.Port == 9999);

        // MAC 都能解析出来
        foreach (var ip in new[] { "192.168.88.77", "192.168.88.102", "192.168.88.135", "192.168.88.123",
                                   "192.168.88.124", "192.168.88.95", "192.168.88.218" })
        {
            var device = devices.FirstOrDefault(d => d.Ip == ip);
            Assert.NotNull(device);
            Assert.False(string.IsNullOrEmpty(device!.Mac), $"{ip} 的 MAC 未解析出来");
            Assert.Matches("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$", device.Mac!);
        }
    }

    [Fact]
    [Trait("Category", "Live")]
    public async Task 读取本机BambuStudio访问码()
    {
        if (!Enabled)
        {
            _output.WriteLine("未设置 PRINTMONITOR_LIVE_SCAN，跳过。");
            return;
        }

        var service = new DiscoveryService();
        var codes = await service.ReadBambuStudioAccessCodesAsync();

        _output.WriteLine($"读取到 {codes.Count} 条 access_code 记录（值已隐去）。");
        foreach (var key in codes.Keys)
        {
            _output.WriteLine($"  序列号 {key}");
        }

        Assert.NotEmpty(codes);
        Assert.All(codes.Values, v => Assert.False(string.IsNullOrWhiteSpace(v)));
    }

    [Fact]
    [Trait("Category", "Live")]
    public async Task ARP解析本机已知IP()
    {
        if (!Enabled)
        {
            _output.WriteLine("未设置 PRINTMONITOR_LIVE_SCAN，跳过。");
            return;
        }

        var service = new DiscoveryService();
        var mac = await service.ResolveMacAsync("192.168.88.77");
        _output.WriteLine($"192.168.88.77 -> {mac ?? "(null)"}");

        Assert.NotNull(mac);
        Assert.Matches("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$", mac!);
    }
}
