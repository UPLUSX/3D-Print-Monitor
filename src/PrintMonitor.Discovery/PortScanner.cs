// 网段端口扫描：只做 TCP 连接探测（只读），并发上限 200，单次超时 0.5 秒。
using System.Net;
using System.Net.Sockets;
using PrintMonitor.Contracts;

namespace PrintMonitor.Discovery;

/// <summary>一个开放的端口。</summary>
public sealed record PortScanHit
{
    public required string Ip { get; init; }

    public required int Port { get; init; }
}

/// <summary>CIDR 网段扫描。</summary>
public static class PortScanner
{
    /// <summary>并发上限，避免把网络打满。</summary>
    public const int MaxConcurrency = 200;

    /// <summary>单次连接超时。</summary>
    public static readonly TimeSpan ConnectTimeout = TimeSpan.FromMilliseconds(500);

    /// <summary>端口 -> 品牌推断，按优先级从高到低排列。</summary>
    public static readonly IReadOnlyList<(int Port, string Brand)> BrandPorts = new[]
    {
        (9999, Brands.Creality),
        (7125, Brands.Snapmaker),
        (8883, Brands.Bambu),
    };

    /// <summary>扫描的端口集合。</summary>
    public static readonly IReadOnlyList<int> Ports = BrandPorts.Select(x => x.Port).ToArray();

    /// <summary>把 CIDR 展开成主机 IP 列表（去掉网络地址与广播地址）。仅支持 IPv4。</summary>
    public static IReadOnlyList<string> EnumerateHosts(string cidr)
    {
        if (string.IsNullOrWhiteSpace(cidr))
        {
            return Array.Empty<string>();
        }

        var text = cidr.Trim();
        var slash = text.IndexOf('/');
        var ipPart = slash >= 0 ? text[..slash] : text;
        var prefix = slash >= 0 && int.TryParse(text[(slash + 1)..], out var p) ? p : 32;

        if (!IPAddress.TryParse(ipPart, out var ip) || ip.AddressFamily != AddressFamily.InterNetwork)
        {
            return Array.Empty<string>();
        }

        if (prefix is < 0 or > 32)
        {
            return Array.Empty<string>();
        }

        var bytes = ip.GetAddressBytes();
        var value = ((uint)bytes[0] << 24) | ((uint)bytes[1] << 16) | ((uint)bytes[2] << 8) | bytes[3];
        var mask = prefix == 0 ? 0u : uint.MaxValue << (32 - prefix);
        var network = value & mask;
        var broadcast = network | ~mask;

        var hosts = new List<string>();
        // /31 与 /32 没有可用主机范围
        if (prefix >= 31)
        {
            if (prefix == 32)
            {
                hosts.Add(Format(value));
            }

            return hosts;
        }

        for (var current = network + 1; current < broadcast; current++)
        {
            hosts.Add(Format(current));
        }

        return hosts;
    }

    private static string Format(uint value) =>
        $"{(value >> 24) & 0xFF}.{(value >> 16) & 0xFF}.{(value >> 8) & 0xFF}.{value & 0xFF}";

    /// <summary>单个端口探测：能连上即视为开放。只做 TCP 握手，不发任何数据。</summary>
    public static async Task<bool> ProbeAsync(string ip, int port, TimeSpan? timeout = null, CancellationToken ct = default)
    {
        using var client = new TcpClient();
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeout ?? ConnectTimeout);

        try
        {
            await client.ConnectAsync(IPAddress.Parse(ip), port, cts.Token).ConfigureAwait(false);
            return client.Connected;
        }
        catch (Exception)
        {
            // 超时、拒绝连接、路由不可达都视为未开放
            return false;
        }
    }

    /// <summary>扫描整个网段，返回所有开放端口。</summary>
    public static async Task<IReadOnlyList<PortScanHit>> ScanAsync(
        string cidr,
        IReadOnlyList<int>? ports = null,
        CancellationToken ct = default)
    {
        var hosts = EnumerateHosts(cidr);
        if (hosts.Count == 0)
        {
            return Array.Empty<PortScanHit>();
        }

        var targetPorts = ports ?? Ports;
        var hits = new List<PortScanHit>();
        using var gate = new SemaphoreSlim(MaxConcurrency, MaxConcurrency);

        var tasks = new List<Task>(hosts.Count * targetPorts.Count);
        foreach (var host in hosts)
        {
            foreach (var port in targetPorts)
            {
                var ip = host;
                var p = port;
                tasks.Add(Task.Run(async () =>
                {
                    await gate.WaitAsync(ct).ConfigureAwait(false);
                    try
                    {
                        if (await ProbeAsync(ip, p, ConnectTimeout, ct).ConfigureAwait(false))
                        {
                            lock (hits)
                            {
                                hits.Add(new PortScanHit { Ip = ip, Port = p });
                            }
                        }
                    }
                    finally
                    {
                        gate.Release();
                    }
                }, ct));
            }
        }

        try
        {
            await Task.WhenAll(tasks).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // 取消时返回已经发现的部分结果
        }

        return hits
            .OrderBy(h => SortKey(h.Ip))
            .ThenBy(h => h.Port)
            .ToArray();
    }

    internal static (uint, int) SortKey(string ip)
    {
        if (!IPAddress.TryParse(ip, out var addr) || addr.AddressFamily != AddressFamily.InterNetwork)
        {
            return (0u, 0);
        }

        var b = addr.GetAddressBytes();
        return (((uint)b[0] << 24) | ((uint)b[1] << 16) | ((uint)b[2] << 8) | b[3], 0);
    }
}
