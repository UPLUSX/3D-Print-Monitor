// 合并逻辑：同一 IP 的 SSDP 结果与端口扫描结果合并成一条，SSDP 信息优先。
using PrintMonitor.Contracts;

namespace PrintMonitor.Discovery;

/// <summary>发现结果合并。</summary>
public static class DeviceMerger
{
    /// <summary>
    /// 合并 SSDP 设备与端口扫描命中。同一 IP 只保留一条：
    /// 品牌/型号/序列号/连接模式以 SSDP 为准，端口与品牌推断由扫描结果补充。
    /// </summary>
    public static IReadOnlyList<DiscoveredDevice> Merge(
        IEnumerable<DiscoveredDevice> ssdpDevices,
        IEnumerable<PortScanHit> scanHits)
    {
        var ssdpByIp = new Dictionary<string, DiscoveredDevice>(StringComparer.OrdinalIgnoreCase);
        var orphanSsdp = new List<DiscoveredDevice>();

        foreach (var device in ssdpDevices ?? Enumerable.Empty<DiscoveredDevice>())
        {
            if (string.IsNullOrWhiteSpace(device.Ip))
            {
                orphanSsdp.Add(device);
                continue;
            }

            var ip = device.Ip.Trim();
            if (!ssdpByIp.TryGetValue(ip, out var existing))
            {
                ssdpByIp[ip] = device;
                continue;
            }

            // 同一 IP 多条 SSDP 报文：补全缺失字段，SSDP 已有值优先
            ssdpByIp[ip] = Combine(existing, device);
        }

        var portsByIp = new Dictionary<string, SortedSet<int>>(StringComparer.OrdinalIgnoreCase);
        foreach (var hit in scanHits ?? Enumerable.Empty<PortScanHit>())
        {
            if (string.IsNullOrWhiteSpace(hit.Ip))
            {
                continue;
            }

            var ip = hit.Ip.Trim();
            if (!portsByIp.TryGetValue(ip, out var set))
            {
                set = new SortedSet<int>();
                portsByIp[ip] = set;
            }

            set.Add(hit.Port);
        }

        var allIps = ssdpByIp.Keys
            .Union(portsByIp.Keys, StringComparer.OrdinalIgnoreCase)
            .OrderBy(ip => PortScanner.SortKey(ip))
            .ThenBy(ip => ip, StringComparer.OrdinalIgnoreCase)
            .ToList();

        var result = new List<DiscoveredDevice>(allIps.Count + orphanSsdp.Count);

        foreach (var ip in allIps)
        {
            ssdpByIp.TryGetValue(ip, out var ssdp);
            var ports = portsByIp.TryGetValue(ip, out var set) ? set.ToArray() : Array.Empty<int>();

            var inferred = InferBrand(ports);
            var brand = !string.IsNullOrWhiteSpace(ssdp?.Brand) ? ssdp!.Brand : inferred?.Brand;
            var port = PickPort(brand, ports, inferred?.Port);

            result.Add(new DiscoveredDevice
            {
                Ip = ip,
                Mac = ssdp?.Mac,
                Brand = brand,
                Model = ssdp?.Model,
                Serial = ssdp?.Serial,
                Hostname = ssdp?.Hostname,
                Port = port,
                ConnectionMode = ssdp?.ConnectionMode,
                Source = ssdp is null ? "portscan" : "ssdp",
            });
        }

        result.AddRange(orphanSsdp);
        return result;
    }

    /// <summary>用补充信息填补缺失字段，已有值不覆盖。</summary>
    public static DiscoveredDevice Combine(DiscoveredDevice primary, DiscoveredDevice extra) => primary with
    {
        Mac = primary.Mac ?? extra.Mac,
        Brand = primary.Brand ?? extra.Brand,
        Model = primary.Model ?? extra.Model,
        Serial = primary.Serial ?? extra.Serial,
        Hostname = primary.Hostname ?? extra.Hostname,
        Port = primary.Port ?? extra.Port,
        ConnectionMode = primary.ConnectionMode ?? extra.ConnectionMode,
    };

    /// <summary>按端口优先级推断品牌：9999 创想 &gt; 7125 快造 &gt; 8883 拓竹。</summary>
    public static (string Brand, int Port)? InferBrand(IReadOnlyCollection<int> openPorts)
    {
        if (openPorts is null || openPorts.Count == 0)
        {
            return null;
        }

        foreach (var (port, brand) in PortScanner.BrandPorts)
        {
            if (openPorts.Contains(port))
            {
                return (brand, port);
            }
        }

        return null;
    }

    /// <summary>挑一个代表端口：优先与品牌对应的端口，其次按推断优先级取第一个开放端口。</summary>
    public static int? PickPort(string? brand, IReadOnlyCollection<int> openPorts, int? inferredPort)
    {
        if (openPorts is null || openPorts.Count == 0)
        {
            return null;
        }

        if (!string.IsNullOrWhiteSpace(brand))
        {
            foreach (var (port, portBrand) in PortScanner.BrandPorts)
            {
                if (string.Equals(portBrand, brand, StringComparison.OrdinalIgnoreCase) && openPorts.Contains(port))
                {
                    return port;
                }
            }
        }

        return inferredPort ?? openPorts.First();
    }
}
