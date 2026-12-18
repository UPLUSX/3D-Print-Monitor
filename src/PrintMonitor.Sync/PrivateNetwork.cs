using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace PrintMonitor.Sync;

/// <summary>
/// 局域网同步协议 §1 / §8：只接受私有网段来源，也只监听私有网段地址。
/// 私有网段严格按协议列举的 IPv4 范围判定：10/8、172.16/12、192.168/16。
/// IPv6（含 ULA fc00::/7）不在协议列举范围内，一律视为非私有来源。
/// </summary>
public static class PrivateNetwork
{
    /// <summary>判断地址是否属于协议允许的私有 IPv4 网段。IPv4-mapped IPv6（::ffff:a.b.c.d）按 IPv4 判定。</summary>
    public static bool IsPrivateAddress(IPAddress? address)
    {
        if (address is null)
        {
            return false;
        }

        if (address.IsIPv4MappedToIPv6)
        {
            address = address.MapToIPv4();
        }

        if (address.AddressFamily != AddressFamily.InterNetwork)
        {
            return false;
        }

        var bytes = address.GetAddressBytes();
        return bytes[0] == 10
               || (bytes[0] == 172 && bytes[1] >= 16 && bytes[1] <= 31)
               || (bytes[0] == 192 && bytes[1] == 168);
    }

    /// <summary>来源是否被接受：默认只接受私有网段；<paramref name="allowLoopback"/> 只给自动化测试用（绑定 127.0.0.1）。</summary>
    public static bool IsAllowedSource(IPAddress? address, bool allowLoopback)
    {
        if (address is null)
        {
            return false;
        }

        if (IsPrivateAddress(address))
        {
            return true;
        }

        if (!allowLoopback)
        {
            return false;
        }

        if (address.IsIPv4MappedToIPv6)
        {
            address = address.MapToIPv4();
        }

        return IPAddress.IsLoopback(address);
    }

    /// <summary>
    /// 枚举本机所有处于 Up 状态、非回环网卡上的私有 IPv4 地址。
    /// 服务只绑定这些地址（而不是 0.0.0.0），从监听层面就不暴露给公网。
    /// </summary>
    public static IReadOnlyList<IPAddress> GetPrivateIPv4Addresses()
    {
        var result = new List<IPAddress>();
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up
                    || nic.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                IPInterfaceProperties properties;
                try
                {
                    properties = nic.GetIPProperties();
                }
                catch (Exception)
                {
                    continue;
                }

                foreach (var unicast in properties.UnicastAddresses)
                {
                    var address = unicast.Address;
                    if (address.AddressFamily != AddressFamily.InterNetwork)
                    {
                        continue;
                    }

                    if (IsPrivateAddress(address) && !result.Contains(address))
                    {
                        result.Add(address);
                    }
                }
            }
        }
        catch (Exception)
        {
            // 网卡枚举失败时返回空列表，由调用方提示"没有可用的局域网地址"。
        }

        return result;
    }

    /// <summary>把远程地址转成展示/比较用的字符串（IPv4-mapped 归一回 IPv4）。</summary>
    public static string Describe(IPAddress? address)
    {
        if (address is null)
        {
            return "未知";
        }

        if (address.IsIPv4MappedToIPv6)
        {
            address = address.MapToIPv4();
        }

        return address.ToString();
    }
}
