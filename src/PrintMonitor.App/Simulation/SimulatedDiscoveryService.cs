using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>模拟的设备发现：不发任何网络包，直接返回一组假设备。</summary>
public sealed class SimulatedDiscoveryService : IDiscoveryService
{
    private static readonly Dictionary<string, string> MacByIp = new(StringComparer.OrdinalIgnoreCase)
    {
        ["192.168.88.201"] = "AA:BB:CC:00:00:01",
        ["192.168.88.202"] = "AA:BB:CC:00:00:02",
        ["192.168.88.203"] = "AA:BB:CC:00:00:03",
        ["192.168.88.204"] = "AA:BB:CC:00:00:04",
    };

    public async Task<IReadOnlyList<DiscoveredDevice>> ScanAsync(
        string? cidr = null,
        TimeSpan? ssdpTimeout = null,
        CancellationToken ct = default)
    {
        // 模拟扫描耗时，界面上能看到"正在扫描"。
        await Task.Delay(TimeSpan.FromSeconds(1.5), ct);

        IReadOnlyList<DiscoveredDevice> result = new List<DiscoveredDevice>
        {
            new()
            {
                Ip = "192.168.88.201",
                Mac = "AA:BB:CC:00:00:01",
                Brand = Brands.Bambu,
                Model = "X1 Carbon",
                Serial = "01P00A000000001",
                Hostname = "bambu-x1c",
                Port = 8883,
                ConnectionMode = "lan",
                Source = "ssdp",
            },
            new()
            {
                Ip = "192.168.88.202",
                Mac = "AA:BB:CC:00:00:02",
                Brand = Brands.Bambu,
                Model = "P1S",
                Serial = "01P00A000000002",
                Hostname = "bambu-p1s",
                Port = 8883,
                ConnectionMode = "lan",
                Source = "ssdp",
            },
            new()
            {
                Ip = "192.168.88.203",
                Mac = "AA:BB:CC:00:00:03",
                Brand = Brands.Creality,
                Model = "K2 Pro",
                Hostname = "k2pro",
                Port = 9999,
                Source = "portscan",
            },
            new()
            {
                Ip = "192.168.88.204",
                Mac = "AA:BB:CC:00:00:04",
                Brand = Brands.Snapmaker,
                Model = "U1",
                Hostname = "snapmaker-u1",
                Port = 7125,
                Source = "portscan",
            },
        };

        return result;
    }

    public Task<string?> ResolveMacAsync(string ip, CancellationToken ct = default)
        => Task.FromResult(MacByIp.TryGetValue(ip, out var mac) ? mac : null);

    public Task<IReadOnlyDictionary<string, string>> ReadBambuStudioAccessCodesAsync(CancellationToken ct = default)
    {
        IReadOnlyDictionary<string, string> codes = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["01P00A000000001"] = "12345678",
            ["01P00A000000002"] = "87654321",
        };

        return Task.FromResult(codes);
    }
}
