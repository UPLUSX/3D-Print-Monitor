// 局域网设备发现服务：SSDP（拓竹）+ 可选端口扫描（创想/快造）+ ARP 解析 MAC + 读取 Bambu Studio 访问码。
// 全程只读：不向任何设备发送控制指令，也不向设备发送任何业务数据。
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using PrintMonitor.Contracts;

namespace PrintMonitor.Discovery;

/// <summary><see cref="IDiscoveryService"/> 的默认实现。</summary>
public sealed class DiscoveryService : IDiscoveryService
{
    /// <summary>默认 SSDP 监听时长。</summary>
    public static readonly TimeSpan DefaultSsdpTimeout = TimeSpan.FromSeconds(15);

    /// <summary>M-SEARCH 重发间隔。</summary>
    private static readonly TimeSpan SearchInterval = TimeSpan.FromSeconds(3);

    private readonly string _bambuStudioConfigPath;

    /// <summary>诊断信息（不含任何凭证）。</summary>
    public event EventHandler<string>? Diagnostic;

    public DiscoveryService() : this(null)
    {
    }

    /// <param name="bambuStudioConfigPath">BambuStudio.conf 路径；传 null 使用默认路径。</param>
    public DiscoveryService(string? bambuStudioConfigPath)
    {
        _bambuStudioConfigPath = string.IsNullOrWhiteSpace(bambuStudioConfigPath)
            ? BambuStudioConfigParser.DefaultPath
            : bambuStudioConfigPath;
    }

    /// <summary>当前使用的 Bambu Studio 配置路径。</summary>
    public string BambuStudioConfigPath => _bambuStudioConfigPath;

    /// <inheritdoc />
    public async Task<IReadOnlyList<DiscoveredDevice>> ScanAsync(
        string? cidr = null,
        TimeSpan? ssdpTimeout = null,
        CancellationToken ct = default)
    {
        var timeout = ssdpTimeout ?? DefaultSsdpTimeout;

        // SSDP 监听与端口扫描并行跑，总耗时约等于 SSDP 时长
        var ssdpTask = timeout > TimeSpan.Zero
            ? RunSsdpAsync(timeout, ct)
            : Task.FromResult<IReadOnlyList<DiscoveredDevice>>(Array.Empty<DiscoveredDevice>());

        var scanTask = string.IsNullOrWhiteSpace(cidr)
            ? Task.FromResult<IReadOnlyList<PortScanHit>>(Array.Empty<PortScanHit>())
            : PortScanner.ScanAsync(cidr!, ct: ct);

        IReadOnlyList<DiscoveredDevice> ssdpDevices;
        IReadOnlyList<PortScanHit> hits;

        try
        {
            ssdpDevices = await ssdpTask.ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            Log($"SSDP 监听失败：{ex.GetType().Name}");
            ssdpDevices = Array.Empty<DiscoveredDevice>();
        }

        try
        {
            hits = await scanTask.ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            Log($"端口扫描失败：{ex.GetType().Name}");
            hits = Array.Empty<PortScanHit>();
        }

        var merged = DeviceMerger.Merge(ssdpDevices, hits);
        Log($"SSDP 发现 {ssdpDevices.Count} 台，端口扫描命中 {hits.Count} 个，合并后 {merged.Count} 台。");

        if (ssdpDevices.Count == 0)
        {
            Log("未收到任何 SSDP 组播，可能被 Windows 防火墙拦截；已改用证书 CN 兜底识别拓竹序列号。");
        }

        merged = await FillBambuSerialAsync(merged, ct).ConfigureAwait(false);

        return await FillMacAsync(merged, ct).ConfigureAwait(false);
    }

    /// <summary>
    /// 拓竹序列号兜底：SSDP 被防火墙拦截时 Model/Serial 全空，这里改读 8883 端口自签证书的 CN。
    /// 只做 TLS 握手读证书，握手后立即断开，不发送任何 MQTT 报文。
    /// </summary>
    private async Task<IReadOnlyList<DiscoveredDevice>> FillBambuSerialAsync(
        IReadOnlyList<DiscoveredDevice> devices,
        CancellationToken ct)
    {
        if (devices.Count == 0)
        {
            return devices;
        }

        var serials = new string?[devices.Count];
        await Task.WhenAll(devices.Select(async (device, index) =>
        {
            if (!string.IsNullOrWhiteSpace(device.Serial))
            {
                serials[index] = device.Serial;
                return;
            }

            if (string.IsNullOrWhiteSpace(device.Ip) ||
                !string.Equals(device.Brand, Brands.Bambu, StringComparison.OrdinalIgnoreCase))
            {
                return;
            }

            // 序列号只在拓竹的 8883 自签证书里，所以固定探这个端口
            serials[index] = await BambuCertProbe
                .ReadSerialAsync(device.Ip, BambuCertProbe.BambuPort, ct)
                .ConfigureAwait(false);
        })).ConfigureAwait(false);

        var result = new List<DiscoveredDevice>(devices.Count);
        var filled = 0;
        for (var i = 0; i < devices.Count; i++)
        {
            if (!string.IsNullOrWhiteSpace(serials[i]) && string.IsNullOrWhiteSpace(devices[i].Serial))
            {
                filled++;
            }

            result.Add(devices[i] with { Serial = serials[i] ?? devices[i].Serial });
        }

        if (filled > 0)
        {
            Log($"证书 CN 兜底补全了 {filled} 台拓竹的序列号。");
        }

        return result;
    }

    /// <inheritdoc />
    public async Task<string?> ResolveMacAsync(string ip, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(ip) || !IPAddress.TryParse(ip.Trim(), out _))
        {
            return null;
        }

        // arp -a 只在设备最近和本机通信过才有记录，所以先探测把 ARP 表刷新出来，再解析。
        // 即使探测全部失败也要继续尝试解析，不能提前返回 null。
        await RefreshArpAsync(ip, ct).ConfigureAwait(false);

        var table = await ReadArpTableAsync(ct).ConfigureAwait(false);
        var mac = ArpTableParser.Lookup(table, ip);
        if (mac is not null)
        {
            return mac;
        }

        // 首次探测可能被防火墙丢弃或 ARP 尚未写入，再探一次
        await RefreshArpAsync(ip, ct).ConfigureAwait(false);
        table = await ReadArpTableAsync(ct).ConfigureAwait(false);
        return ArpTableParser.Lookup(table, ip);
    }

    /// <summary>
    /// 通过 ICMP ping 与 TCP 连接尝试触发本机对该 IP 的 ARP 解析。
    /// 只做连通性探测（只读），即使端口关闭或 ping 不通，只要发出报文就会让系统解析出对方 MAC。
    /// </summary>
    private static async Task RefreshArpAsync(string ip, CancellationToken ct)
    {
        var tasks = new List<Task>(PortScanner.Ports.Count + 1) { PingAsync(ip, ct) };
        foreach (var port in PortScanner.Ports)
        {
            var p = port;
            tasks.Add(PortScanner.ProbeAsync(ip, p, PortScanner.ConnectTimeout, ct));
        }

        try
        {
            await Task.WhenAll(tasks).ConfigureAwait(false);
        }
        catch (Exception)
        {
            // 探测失败不影响后续 arp 解析
        }
    }

    /// <inheritdoc />
    public Task<IReadOnlyDictionary<string, string>> ReadBambuStudioAccessCodesAsync(CancellationToken ct = default)
        => BambuStudioConfigParser.ReadAsync(_bambuStudioConfigPath, ct);

    // ------------------------------------------------------------------
    // MAC 补全
    // ------------------------------------------------------------------

    /// <summary>
    /// 给扫描结果补 MAC。设备主键依赖 MAC，所以对每个 IP 都走一遍加固版解析；
    /// 实在拿不到就留空，绝不伪造。
    /// </summary>
    private async Task<IReadOnlyList<DiscoveredDevice>> FillMacAsync(
        IReadOnlyList<DiscoveredDevice> devices,
        CancellationToken ct)
    {
        if (devices.Count == 0)
        {
            return devices;
        }

        var macs = new string?[devices.Count];
        await Task.WhenAll(devices.Select(async (device, index) =>
        {
            if (!string.IsNullOrWhiteSpace(device.Mac))
            {
                macs[index] = device.Mac;
                return;
            }

            if (string.IsNullOrWhiteSpace(device.Ip))
            {
                return;
            }

            macs[index] = await ResolveMacAsync(device.Ip, ct).ConfigureAwait(false);
        })).ConfigureAwait(false);

        var result = new List<DiscoveredDevice>(devices.Count);
        for (var i = 0; i < devices.Count; i++)
        {
            result.Add(devices[i] with { Mac = macs[i] });
        }

        var missing = result.Count(d => string.IsNullOrEmpty(d.Mac));
        if (missing > 0)
        {
            Log($"有 {missing} 台设备未能解析出 MAC，需在添加设备时手动填写。");
        }

        result.Sort((a, b) => PortScanner.SortKey(a.Ip ?? string.Empty).CompareTo(PortScanner.SortKey(b.Ip ?? string.Empty)));
        return result;
    }

    private static async Task<IReadOnlyDictionary<string, string>> ReadArpTableAsync(CancellationToken ct)
    {
        try
        {
            var raw = await ArpTableParser.RunArpAsync(ct).ConfigureAwait(false);
            return ArpTableParser.Parse(raw);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception)
        {
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }
    }

    private static async Task<bool> PingAsync(string ip, CancellationToken ct)
    {
        try
        {
            if (!IPAddress.TryParse(ip, out var address))
            {
                return false;
            }

            using var ping = new Ping();
            var reply = await ping.SendPingAsync(address, 300).WaitAsync(ct).ConfigureAwait(false);
            return reply.Status == IPStatus.Success;
        }
        catch (Exception)
        {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // SSDP
    // ------------------------------------------------------------------

    private async Task<IReadOnlyList<DiscoveredDevice>> RunSsdpAsync(TimeSpan timeout, CancellationToken ct)
    {
        var found = new ConcurrentDictionary<string, DiscoveredDevice>(StringComparer.OrdinalIgnoreCase);
        using var loopCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var sockets = new List<UdpClient>();
        var receivers = new List<Task>();

        var multicast = IPAddress.Parse(SsdpParser.MulticastAddress);
        var locals = GetLocalIPv4();

        // 监听 1990 / 2021，接收设备的 NOTIFY 广播
        foreach (var port in SsdpParser.Ports)
        {
            var listener = TryCreateListener(port, multicast, locals);
            if (listener is null)
            {
                Log($"无法监听 UDP {port}（可能已被其他程序独占）。");
                continue;
            }

            sockets.Add(listener);
            // 用 Task.Run 启动：UdpClient.ReceiveAsync 首次调用可能同步阻塞，不能占住主流程
            receivers.Add(Task.Run(() => ReceiveLoopAsync(listener, found, loopCts.Token), CancellationToken.None));
        }

        // 独立的发送套接字：M-SEARCH 的单播回应会回到它的临时端口上
        UdpClient? sender = null;
        try
        {
            sender = new UdpClient(AddressFamily.InterNetwork);
            sender.MulticastLoopback = false;
            sender.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastTimeToLive, 4);
            // 必须先显式绑定临时端口，否则在其上启动接收会同步阻塞
            sender.Client.Bind(new IPEndPoint(IPAddress.Any, 0));
            sockets.Add(sender);
            receivers.Add(Task.Run(() => ReceiveLoopAsync(sender, found, loopCts.Token), CancellationToken.None));
        }
        catch (Exception ex)
        {
            Log($"无法创建 M-SEARCH 发送套接字：{ex.GetType().Name}");
            sender = null;
        }

        var stopwatch = Stopwatch.StartNew();
        var nextSearch = TimeSpan.Zero;
        try
        {
            while (stopwatch.Elapsed < timeout && !ct.IsCancellationRequested)
            {
                if (sender is not null && stopwatch.Elapsed >= nextSearch)
                {
                    SendSearch(sender, multicast);
                    nextSearch += SearchInterval;
                }

                try
                {
                    await Task.Delay(200, ct).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                    break;
                }
            }
        }
        finally
        {
            loopCts.Cancel();
            foreach (var socket in sockets)
            {
                try
                {
                    socket.Dispose();
                }
                catch (Exception)
                {
                    // 忽略关闭异常
                }
            }

            try
            {
                await Task.WhenAll(receivers).WaitAsync(TimeSpan.FromSeconds(2), CancellationToken.None).ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 接收循环随套接字关闭而结束，超时也无所谓
            }
        }

        return found.Values.ToArray();
    }

    private static UdpClient? TryCreateListener(int port, IPAddress multicast, IReadOnlyList<IPAddress> locals)
    {
        try
        {
            var client = new UdpClient(AddressFamily.InterNetwork);
            client.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            client.Client.Bind(new IPEndPoint(IPAddress.Any, port));

            foreach (var local in locals)
            {
                try
                {
                    client.JoinMulticastGroup(multicast, local);
                }
                catch (Exception)
                {
                    // 个别网卡不支持组播，忽略
                }
            }

            return client;
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static void SendSearch(UdpClient sender, IPAddress multicast)
    {
        foreach (var port in SsdpParser.Ports)
        {
            try
            {
                var packet = SsdpParser.BuildSearchPacket(port);
                sender.Send(packet, packet.Length, new IPEndPoint(multicast, port));
            }
            catch (Exception)
            {
                // 单个端口发送失败不影响其他端口
            }
        }
    }

    private static async Task ReceiveLoopAsync(
        UdpClient client,
        ConcurrentDictionary<string, DiscoveredDevice> sink,
        CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var result = await client.ReceiveAsync(ct).ConfigureAwait(false);
                var text = Encoding.UTF8.GetString(result.Buffer);
                var device = SsdpParser.ToDevice(text, result.RemoteEndPoint.Address.ToString());
                if (device is null)
                {
                    continue;
                }

                var key = $"{device.Ip}|{device.Serial}";
                sink.AddOrUpdate(key, device, (_, existing) => DeviceMerger.Combine(existing, device));
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException)
            {
                break;
            }
            catch (Exception)
            {
                // 畸形报文忽略，继续收
            }
        }
    }

    private static IReadOnlyList<IPAddress> GetLocalIPv4()
    {
        var list = new List<IPAddress>();
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up ||
                    nic.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                foreach (var unicast in nic.GetIPProperties().UnicastAddresses)
                {
                    if (unicast.Address.AddressFamily == AddressFamily.InterNetwork)
                    {
                        list.Add(unicast.Address);
                    }
                }
            }
        }
        catch (Exception)
        {
            // 枚举网卡失败时退化为 DNS 解析
        }

        if (list.Count == 0)
        {
            try
            {
                foreach (var address in Dns.GetHostAddresses(Dns.GetHostName()))
                {
                    if (address.AddressFamily == AddressFamily.InterNetwork)
                    {
                        list.Add(address);
                    }
                }
            }
            catch (Exception)
            {
                // 忽略
            }
        }

        return list.Distinct().ToArray();
    }

    private void Log(string message) => Diagnostic?.Invoke(this, message);
}
