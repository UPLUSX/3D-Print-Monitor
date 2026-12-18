using System.Net;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>§1 / §8：只接受 10/8、172.16/12、192.168/16 私有网段来源。</summary>
public class PrivateNetworkTests
{
    [Theory]
    [InlineData("10.0.0.1")]
    [InlineData("10.255.255.255")]
    [InlineData("172.16.0.1")]
    [InlineData("172.31.255.254")]
    [InlineData("192.168.0.1")]
    [InlineData("192.168.88.20")]
    [InlineData("192.168.255.255")]
    public void 私有网段地址返回true(string ip)
        => Assert.True(PrivateNetwork.IsPrivateAddress(IPAddress.Parse(ip)));

    [Theory]
    [InlineData("172.15.255.255")]
    [InlineData("172.32.0.1")]
    [InlineData("192.169.0.1")]
    [InlineData("11.0.0.1")]
    [InlineData("127.0.0.1")]      // 回环不是 LAN 来源
    [InlineData("0.0.0.0")]
    [InlineData("169.254.1.1")]    // 链路本地（APIPA）
    [InlineData("100.64.0.1")]     // CGNAT / Tailscale 不是协议列举的私有网段
    [InlineData("8.8.8.8")]
    [InlineData("203.0.113.9")]
    public void 非私有网段地址返回false(string ip)
        => Assert.False(PrivateNetwork.IsPrivateAddress(IPAddress.Parse(ip)));

    [Fact]
    public void IPv6与IPv4映射地址按协议处理()
    {
        Assert.False(PrivateNetwork.IsPrivateAddress(IPAddress.Parse("::1")));
        Assert.False(PrivateNetwork.IsPrivateAddress(IPAddress.Parse("fe80::1")));
        Assert.False(PrivateNetwork.IsPrivateAddress(IPAddress.Parse("fc00::1"))); // ULA 不在协议列举范围
        Assert.False(PrivateNetwork.IsPrivateAddress(IPAddress.Parse("2001:db8::1")));
        Assert.False(PrivateNetwork.IsPrivateAddress(null));

        // IPv4-mapped IPv6 按 IPv4 判定
        var mapped = IPAddress.Parse("192.168.1.50").MapToIPv6();
        Assert.True(PrivateNetwork.IsPrivateAddress(mapped));
    }

    [Fact]
    public void 回环只在测试开关打开时被接受()
    {
        var loopback = IPAddress.Loopback;
        Assert.False(PrivateNetwork.IsAllowedSource(loopback, allowLoopback: false));
        Assert.True(PrivateNetwork.IsAllowedSource(loopback, allowLoopback: true));
        Assert.True(PrivateNetwork.IsAllowedSource(IPAddress.Parse("192.168.1.5"), allowLoopback: false));
        Assert.False(PrivateNetwork.IsAllowedSource(IPAddress.Parse("8.8.8.8"), allowLoopback: true));
        Assert.False(PrivateNetwork.IsAllowedSource(null, allowLoopback: true));
    }

    [Fact]
    public void 本机枚举到的监听地址全部是私有网段()
    {
        var addresses = PrivateNetwork.GetPrivateIPv4Addresses();
        foreach (var address in addresses)
        {
            Assert.Equal(System.Net.Sockets.AddressFamily.InterNetwork, address.AddressFamily);
            Assert.True(PrivateNetwork.IsPrivateAddress(address));
            Assert.False(IPAddress.IsLoopback(address));
        }
    }
}
