// 端口扫描与结果合并测试。
using PrintMonitor.Contracts;
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class DeviceMergerTests
{
    private static DiscoveredDevice Bambu(string ip, string? model = "A1 mini") => new()
    {
        Ip = ip,
        Brand = Brands.Bambu,
        Model = model,
        Serial = "SN-" + ip,
        Hostname = "printer",
        ConnectionMode = "cloud",
        Source = "ssdp",
    };

    [Fact]
    public void 同一IP的SSDP与扫描结果合并成一条_SSDP优先()
    {
        var ssdp = new[] { Bambu("192.168.88.77") };
        var hits = new[] { new PortScanHit { Ip = "192.168.88.77", Port = 8883 } };

        var merged = DeviceMerger.Merge(ssdp, hits);

        Assert.Single(merged);
        var d = merged[0];
        Assert.Equal("192.168.88.77", d.Ip);
        Assert.Equal(Brands.Bambu, d.Brand);
        Assert.Equal("A1 mini", d.Model);
        Assert.Equal("SN-192.168.88.77", d.Serial);
        Assert.Equal("cloud", d.ConnectionMode);
        Assert.Equal(8883, d.Port);
        Assert.Equal("ssdp", d.Source);
    }

    [Fact]
    public void 只有扫描结果时按端口推断品牌()
    {
        var hits = new[]
        {
            new PortScanHit { Ip = "192.168.88.218", Port = 9999 },
            new PortScanHit { Ip = "192.168.88.218", Port = 7125 },
            new PortScanHit { Ip = "192.168.88.95", Port = 7125 },
            new PortScanHit { Ip = "192.168.88.95", Port = 8883 },
        };

        var merged = DeviceMerger.Merge(Array.Empty<DiscoveredDevice>(), hits);

        Assert.Equal(2, merged.Count);

        var creality = merged.Single(x => x.Ip == "192.168.88.218");
        Assert.Equal(Brands.Creality, creality.Brand);
        Assert.Equal(9999, creality.Port);
        Assert.Equal("portscan", creality.Source);

        var snapmaker = merged.Single(x => x.Ip == "192.168.88.95");
        Assert.Equal(Brands.Snapmaker, snapmaker.Brand);
        Assert.Equal(7125, snapmaker.Port);
    }

    [Fact]
    public void 创想优先于快造优先于拓竹()
    {
        Assert.Equal(Brands.Creality, DeviceMerger.InferBrand(new[] { 8883, 7125, 9999 })!.Value.Brand);
        Assert.Equal(Brands.Snapmaker, DeviceMerger.InferBrand(new[] { 8883, 7125 })!.Value.Brand);
        Assert.Equal(Brands.Bambu, DeviceMerger.InferBrand(new[] { 8883 })!.Value.Brand);
        Assert.Null(DeviceMerger.InferBrand(Array.Empty<int>()));
        Assert.Null(DeviceMerger.InferBrand(new[] { 22 }));
    }

    [Fact]
    public void SSDP品牌不被端口推断覆盖()
    {
        // 拓竹 SSDP 设备同时开了 7125，仍应识别为拓竹并优先选 8883
        var ssdp = new[] { Bambu("192.168.88.102", "A1") };
        var hits = new[]
        {
            new PortScanHit { Ip = "192.168.88.102", Port = 7125 },
            new PortScanHit { Ip = "192.168.88.102", Port = 8883 },
        };

        var d = Assert.Single(DeviceMerger.Merge(ssdp, hits));
        Assert.Equal(Brands.Bambu, d.Brand);
        Assert.Equal(8883, d.Port);
    }

    [Fact]
    public void 云模式拓竹未开8883时端口为空()
    {
        var merged = DeviceMerger.Merge(new[] { Bambu("192.168.88.77") }, Array.Empty<PortScanHit>());
        var d = Assert.Single(merged);
        Assert.Null(d.Port);
        Assert.Equal("ssdp", d.Source);
    }

    [Fact]
    public void 同一IP多条SSDP报文补全缺失字段()
    {
        var first = new DiscoveredDevice { Ip = "192.168.88.135", Brand = Brands.Bambu, Source = "ssdp" };
        var second = new DiscoveredDevice
        {
            Ip = "192.168.88.135",
            Brand = Brands.Bambu,
            Model = "A1",
            Serial = "03900D000000001",
            ConnectionMode = "cloud",
            Source = "ssdp",
        };

        var d = Assert.Single(DeviceMerger.Merge(new[] { first, second }, Array.Empty<PortScanHit>()));
        Assert.Equal("A1", d.Model);
        Assert.Equal("03900D000000001", d.Serial);
        Assert.Equal("cloud", d.ConnectionMode);
    }

    [Fact]
    public void 结果按IP升序排列()
    {
        var hits = new[]
        {
            new PortScanHit { Ip = "192.168.88.218", Port = 9999 },
            new PortScanHit { Ip = "192.168.88.77", Port = 8883 },
            new PortScanHit { Ip = "192.168.88.102", Port = 8883 },
        };

        var merged = DeviceMerger.Merge(Array.Empty<DiscoveredDevice>(), hits);
        Assert.Equal(new[] { "192.168.88.77", "192.168.88.102", "192.168.88.218" },
            merged.Select(x => x.Ip).ToArray());
    }

    [Fact]
    public void 空输入返回空列表()
    {
        Assert.Empty(DeviceMerger.Merge(Array.Empty<DiscoveredDevice>(), Array.Empty<PortScanHit>()));
        Assert.Empty(DeviceMerger.Merge(null!, null!));
    }
}

public class PortScannerTests
{
    [Fact]
    public void 展开24位网段_254个主机()
    {
        var hosts = PortScanner.EnumerateHosts("192.168.88.0/24");
        Assert.Equal(254, hosts.Count);
        Assert.Equal("192.168.88.1", hosts[0]);
        Assert.Equal("192.168.88.254", hosts[^1]);
        Assert.DoesNotContain("192.168.88.0", hosts);
        Assert.DoesNotContain("192.168.88.255", hosts);
    }

    [Fact]
    public void 非标准前缀_网络地址被正确归一()
    {
        var hosts = PortScanner.EnumerateHosts("192.168.88.130/26");
        Assert.Equal("192.168.88.129", hosts[0]);
        Assert.Equal("192.168.88.190", hosts[^1]);
        Assert.Equal(62, hosts.Count);
    }

    [Fact]
    public void 单个IP视为32位()
    {
        var hosts = PortScanner.EnumerateHosts("192.168.88.77");
        Assert.Equal(new[] { "192.168.88.77" }, hosts);
    }

    [Theory]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("not-an-ip")]
    [InlineData("192.168.88.0/33")]
    [InlineData("::1/64")]
    public void 非法网段返回空列表(string cidr)
    {
        Assert.Empty(PortScanner.EnumerateHosts(cidr));
    }

    [Fact]
    public void 扫描端口集合为8883_9999_7125()
    {
        Assert.Equal(new[] { 9999, 7125, 8883 }, PortScanner.Ports.ToArray());
    }

    [Fact]
    public void 并发上限与超时符合约定()
    {
        Assert.Equal(200, PortScanner.MaxConcurrency);
        Assert.Equal(TimeSpan.FromMilliseconds(500), PortScanner.ConnectTimeout);
    }

    [Fact]
    public async Task 探测本机未监听端口_返回未开放()
    {
        // 1.2.3.4 不可达，必然超时或失败
        var open = await PortScanner.ProbeAsync("192.0.2.1", 9999, TimeSpan.FromMilliseconds(300));
        Assert.False(open);
    }

    [Fact]
    public async Task 扫描非法网段_返回空结果()
    {
        var hits = await PortScanner.ScanAsync("not-a-cidr");
        Assert.Empty(hits);
    }
}
