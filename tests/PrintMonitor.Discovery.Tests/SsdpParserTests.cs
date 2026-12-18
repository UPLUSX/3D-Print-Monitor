// SSDP 报文解析与型号映射测试。样本为真实抓包格式。
using PrintMonitor.Contracts;
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class SsdpParserTests
{
    /// <summary>真实 NOTIFY 广播样本（A1 mini，云模式）。</summary>
    private const string NotifyA1Mini =
        "NOTIFY * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        "Server: UPnP/1.0\r\n" +
        "Location: 192.168.88.77\r\n" +
        "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
        "USN: 0300AA000000001\r\n" +
        "Cache-Control: max-age=1800\r\n" +
        "DevModel.bambu.com: N1\r\n" +
        "DevName.bambu.com: A1mini\r\n" +
        "DevSignal.bambu.com: -47\r\n" +
        "DevConnect.bambu.com: cloud\r\n" +
        "DevBind.bambu.com: occupied\r\n" +
        "DevSecLink.bambu.com: secure\r\n" +
        "DevVersion.bambu.com: 01.05.00.00\r\n" +
        "DevCap.bambu.com: 1\r\n\r\n";

    private const string NotifyA1 =
        "NOTIFY * HTTP/1.1\r\n" +
        "HOST: 239.255.255.250:1900\r\n" +
        "Location: 192.168.88.102\r\n" +
        "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
        "USN: 03919D000000001\r\n" +
        "DevModel.bambu.com: N2S\r\n" +
        "DevName.bambu.com: A1-1\r\n" +
        "DevConnect.bambu.com: cloud\r\n\r\n";

    private const string NotifyP1S =
        "NOTIFY * HTTP/1.1\r\n" +
        "Location: 192.168.88.123\r\n" +
        "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
        "USN: 01P00A000000002\r\n" +
        "DevModel.bambu.com: C12\r\n" +
        "DevName.bambu.com: P1-2\r\n" +
        "DevConnect.bambu.com: lan\r\n\r\n";

    [Fact]
    public void 解析真实报文_序列号型号连接模式都正确()
    {
        var device = SsdpParser.ToDevice(NotifyA1Mini, "192.168.88.79");

        Assert.NotNull(device);
        Assert.Equal("192.168.88.77", device!.Ip);
        Assert.Equal("0300AA000000001", device.Serial);
        Assert.Equal("A1 mini", device.Model);
        Assert.Equal("cloud", device.ConnectionMode);
        Assert.Equal(Brands.Bambu, device.Brand);
        Assert.Equal("A1mini", device.Hostname);
        Assert.Equal("ssdp", device.Source);
    }

    [Fact]
    public void 解析N2S与C12_型号映射正确()
    {
        var a1 = SsdpParser.ToDevice(NotifyA1, "192.168.88.79");
        var p1s = SsdpParser.ToDevice(NotifyP1S, "192.168.88.79");

        Assert.Equal("A1", a1!.Model);
        Assert.Equal("03919D000000001", a1.Serial);
        Assert.Equal("cloud", a1.ConnectionMode);

        Assert.Equal("P1S", p1s!.Model);
        Assert.Equal("01P00A000000002", p1s.Serial);
        Assert.Equal("lan", p1s.ConnectionMode);
    }

    [Fact]
    public void 未知型号代码保留原值()
    {
        Assert.Equal("X1C", SsdpParser.MapModel("X1C"));
        Assert.Equal("H2D", SsdpParser.MapModel("H2D"));
        Assert.Null(SsdpParser.MapModel(null));
        Assert.Null(SsdpParser.MapModel("  "));
    }

    [Fact]
    public void 本机发出的MSEARCH回环被过滤()
    {
        var packet = SsdpParser.BuildSearchPacket(1990);
        var text = System.Text.Encoding.ASCII.GetString(packet);

        Assert.True(SsdpParser.Parse(text).IsSearchRequest);
        Assert.Null(SsdpParser.ToDevice(text, "192.168.88.79"));
    }

    [Fact]
    public void 非拓竹设备被忽略()
    {
        const string other =
            "NOTIFY * HTTP/1.1\r\n" +
            "Location: 192.168.88.50\r\n" +
            "NT: upnp:rootdevice\r\n" +
            "USN: uuid:12345678-1234-1234-1234-123456789012::upnp:rootdevice\r\n\r\n";

        Assert.Null(SsdpParser.ToDevice(other, "192.168.88.50"));
    }

    [Fact]
    public void Location缺失时回退到来源IP()
    {
        const string noLocation =
            "NOTIFY * HTTP/1.1\r\n" +
            "USN: 0300AA000000001\r\n" +
            "DevModel.bambu.com: N1\r\n\r\n";

        var device = SsdpParser.ToDevice(noLocation, "192.168.88.135");
        Assert.Equal("192.168.88.135", device!.Ip);
    }

    [Theory]
    [InlineData("uuid:0300AA000000001::urn:bambulab-com:device:3dprinter:1", "0300AA000000001")]
    [InlineData("0300AA000000001::urn:bambulab-com:device:3dprinter:1", "0300AA000000001")]
    [InlineData("0300AA000000001", "0300AA000000001")]
    public void USN各种写法都能取出序列号(string usn, string expected)
    {
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["usn"] = usn,
        };

        Assert.Equal(expected, SsdpParser.ExtractSerial(headers));
    }

    [Fact]
    public void DevSerial优先于USN()
    {
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["devserial.bambu.com"] = "ABC123",
            ["usn"] = "uuid:ZZZ::urn:bambulab-com:device:3dprinter:1",
        };

        Assert.Equal("ABC123", SsdpParser.ExtractSerial(headers));
    }

    [Fact]
    public void 头部键大小写不敏感()
    {
        const string mixedCase =
            "NOTIFY * HTTP/1.1\r\n" +
            "LOCATION: 192.168.88.124\r\n" +
            "usn: 01P00A000000001\r\n" +
            "DEVMODEL.BAMBU.COM: C12\r\n" +
            "DEVCONNECT.BAMBU.COM: CLOUD\r\n\r\n";

        var device = SsdpParser.ToDevice(mixedCase, "192.168.88.79");
        Assert.Equal("192.168.88.124", device!.Ip);
        Assert.Equal("P1S", device.Model);
        Assert.Equal("cloud", device.ConnectionMode);
    }

    [Fact]
    public void 空报文返回null()
    {
        Assert.Null(SsdpParser.ToDevice(string.Empty, "192.168.88.79"));
        Assert.Null(SsdpParser.ToDevice("   \r\n", "192.168.88.79"));
    }
}
