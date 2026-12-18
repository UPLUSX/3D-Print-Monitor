// BambuCertProbe 的单元测试：只覆盖 CN 解析（纯字符串），不真起 TLS 服务。
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class BambuCertProbeTests
{
    [Theory]
    [InlineData("CN=0300AA000000001, O=Bambu Lab", "0300AA000000001")]
    [InlineData("CN=01P00A000000000", "01P00A000000000")]
    [InlineData("O=Bambu Lab, CN=0300AA000000001", "0300AA000000001")]
    [InlineData("CN=0300AA000000001,O=Bambu Lab,C=CN", "0300AA000000001")]
    [InlineData("  CN = 0300AA000000001 , O=Bambu Lab", "0300AA000000001")]
    [InlineData("CN=\"0300AA000000001\", O=Bambu Lab", "0300AA000000001")]
    [InlineData("cn=0300AA000000001", "0300AA000000001")]
    [InlineData("CN=A1\\, Mini, O=Bambu Lab", "A1\\, Mini")]
    public void 从Subject解析出CN(string subject, string expected)
    {
        Assert.Equal(expected, BambuCertProbe.ExtractCommonName(subject));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("O=Bambu Lab, C=CN")]
    [InlineData("CN=, O=Bambu Lab")]
    [InlineData("=0300AA000000001")]
    [InlineData("CN")]
    public void 没有CN时返回null(string? subject)
    {
        Assert.Null(BambuCertProbe.ExtractCommonName(subject));
    }

    [Fact]
    public void CN值为空时返回null()
    {
        Assert.Null(BambuCertProbe.ExtractCommonName("CN=\"\", O=Bambu Lab"));
    }

    [Fact]
    public void 引号内的逗号不切分()
    {
        Assert.Equal("X1, Y2", BambuCertProbe.ExtractCommonName("CN=\"X1, Y2\", O=Bambu Lab"));
    }

    [Theory]
    [InlineData(null)]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("not-an-ip")]
    [InlineData("192.0.2.123")]
    public async Task 读序列号失败时返回null且不抛异常(string? ip)
    {
        // 192.0.2.0/24 是保留的文档网段，必然连不上
        Assert.Null(await BambuCertProbe.ReadSerialAsync(ip!));
    }

    [Fact]
    public void 默认端口是8883()
    {
        Assert.Equal(8883, BambuCertProbe.BambuPort);
    }

    [Fact]
    public void 连接超时为2秒()
    {
        Assert.Equal(TimeSpan.FromSeconds(2), BambuCertProbe.ConnectTimeout);
    }
}
