// arp -a 输出解析测试，含中文 Windows 的 GBK 编码样本。
using System.Text;
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class ArpTableParserTests
{
    private const string ChineseArpText = @"
接口: 192.168.88.79 --- 0xa
  Internet 地址         物理地址              类型
  192.168.88.1          a4-39-b3-c8-e7-a0     动态
  192.168.88.77         1c-db-d4-44-d5-fc     动态
  192.168.88.95         40-d9-5a-7c-47-a8     动态
  192.168.88.102        94-a9-90-2c-32-3c     动态
  192.168.88.123        44-bd-8d-fc-14-0c     动态
  192.168.88.124        9c-13-9e-25-b8-a0     动态
  192.168.88.135        20-6e-f1-92-51-ec     动态
  192.168.88.218        b8-41-d9-fa-ea-b7     动态
  192.168.88.255        ff-ff-ff-ff-ff-ff     静态

接口: 100.69.233.112 --- 0x21
  Internet 地址         物理地址              类型
  198.51.100.87                                动态
";

    private static byte[] Gbk(string text)
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        return Encoding.GetEncoding(936).GetBytes(text);
    }

    [Fact]
    public void 解析中文GBK字节_能正确取出MAC()
    {
        var table = ArpTableParser.Parse(Gbk(ChineseArpText));

        Assert.Equal("1C:DB:D4:44:D5:FC", ArpTableParser.Lookup(table, "192.168.88.77"));
        Assert.Equal("40:D9:5A:7C:47:A8", ArpTableParser.Lookup(table, "192.168.88.95"));
        Assert.Equal("94:A9:90:2C:32:3C", ArpTableParser.Lookup(table, "192.168.88.102"));
        Assert.Equal("44:BD:8D:FC:14:0C", ArpTableParser.Lookup(table, "192.168.88.123"));
        Assert.Equal("9C:13:9E:25:B8:A0", ArpTableParser.Lookup(table, "192.168.88.124"));
        Assert.Equal("20:6E:F1:92:51:EC", ArpTableParser.Lookup(table, "192.168.88.135"));
        Assert.Equal("B8:41:D9:FA:EA:B7", ArpTableParser.Lookup(table, "192.168.88.218"));
    }

    [Fact]
    public void GBK样本里确实含非ASCII字节_证明编码生效()
    {
        var raw = Gbk(ChineseArpText);
        Assert.Contains(raw, b => b >= 0x80);

        // 若按 UTF-8 解码，中文会变成替换字符；按 GBK 才能还原
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        var utf8 = Encoding.UTF8.GetString(raw);
        Assert.Contains('\uFFFD', utf8);
        Assert.Equal(ChineseArpText, Encoding.GetEncoding(936).GetString(raw));
    }

    [Fact]
    public void 广播地址与缺失物理地址的条目被忽略()
    {
        var table = ArpTableParser.Parse(Gbk(ChineseArpText));

        Assert.False(table.ContainsKey("192.168.88.255"));
        Assert.Null(ArpTableParser.Lookup(table, "198.51.100.87"));
    }

    [Fact]
    public void 查不到返回null()
    {
        var table = ArpTableParser.Parse(Gbk(ChineseArpText));
        Assert.Null(ArpTableParser.Lookup(table, "192.168.88.200"));
        Assert.Null(ArpTableParser.Lookup(table, string.Empty));
        Assert.Null(ArpTableParser.Lookup(table, null!));
    }

    [Fact]
    public void 英文系统输出同样可解析()
    {
        const string english = @"
Interface: 192.168.1.10 --- 0xc
  Internet Address      Physical Address      Type
  192.168.1.20          aa-bb-cc-dd-ee-ff     dynamic
";
        var table = ArpTableParser.Parse(english);
        Assert.Equal("AA:BB:CC:DD:EE:FF", ArpTableParser.Lookup(table, "192.168.1.20"));
    }

    [Theory]
    [InlineData("aa-bb-cc-dd-ee-ff", "AA:BB:CC:DD:EE:FF")]
    [InlineData("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF")]
    [InlineData("00-00-00-00-00-00", null)]
    [InlineData("ff-ff-ff-ff-ff-ff", null)]
    [InlineData("aa-bb-cc", null)]
    [InlineData("", null)]
    public void MAC归一化为大写带冒号(string raw, string? expected)
    {
        Assert.Equal(expected, ArpTableParser.Normalize(raw));
    }

    [Fact]
    public void 空输入返回空字典()
    {
        Assert.Empty(ArpTableParser.Parse(Array.Empty<byte>()));
        Assert.Empty(ArpTableParser.Parse(string.Empty));
        Assert.Empty(ArpTableParser.Parse((string?)null!));
    }
}
