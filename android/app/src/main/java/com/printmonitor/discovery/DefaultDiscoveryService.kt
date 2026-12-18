// 局域网设备发现服务：SSDP（拓竹）+ 可选端口扫描（创想/快造）+ ARP 解析 MAC
// + 拓竹 8883 证书 CN 序列号兜底 + 读取 Bambu Studio 访问码（Android 上恒为空）。
// 对应 C# 版 src/PrintMonitor.Discovery/DiscoveryService.cs（逐行对照）。
// 全程只读：不向任何设备发送控制指令，也不向设备发送任何业务数据（只有 SSDP M-SEARCH、TCP 握手、TLS 握手）。
//
// ============================ Android 移植要点 ============================
// 1) SSDP 多播：Android 默认过滤 Wi-Fi 多播包，必须持有 WifiManager.MulticastLock 才能稳定收到
//    NOTIFY 广播 / M-SEARCH 响应。本类在 [runSsdp] 开始时申请 MulticastLock（setReferenceCounted(false)），
//    并在 finally 中释放（无论超时、异常还是协程取消都会释放）。需要清单权限
//    CHANGE_WIFI_MULTICAST_STATE（AndroidManifest.xml 已声明）与 ACCESS_WIFI_STATE；
//    构造函数必须传 Context（内部取 applicationContext，避免泄漏 Activity）。
// 2) ARP / MAC：Android 10+ 限制读取 /proc/net/arp，且一般没有 arp 命令，
//    ArpTableParser.read() 失败返回 null。resolveMac() 因此可能返回 null；扫描结果仍会保留设备
//    （DiscoveryService 不丢设备），MAC 留空由添加设备界面提示用户手动填写。详见 ArpTableParser 类注释。
// 3) Bambu Studio 访问码：Windows 的 %APPDATA%\BambuStudio\BambuStudio.conf 在 Android 上不存在，
//    应用沙箱也读不到其他应用数据，故 readBambuStudioAccessCodes() 直接返回空 Map；
//    访问码需由用户手动输入（或未来的导入配置功能）。
// 4) 线程：所有网络操作（SSDP 套接字、TCP 探测、TLS 握手、ARP 读取）都放在 Dispatchers.IO；
//    scan() 整体在 Dispatchers.IO 上执行，不阻塞主线程。
// 5) 取消：协程取消时清理套接字、释放 MulticastLock 并抛出 CancellationException（遵循 Kotlin 协程约定）。
// ==========================================================================
package com.printmonitor.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.printmonitor.model.Brands
import com.printmonitor.model.DiscoveredDevice
import com.printmonitor.model.DiscoveryService as DiscoveryServiceContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * [com.printmonitor.model.DiscoveryService] 的默认实现（冻结类名与构造签名：
 * `com.printmonitor.discovery.DefaultDiscoveryService(context: Context)`）。
 *
 * @param context Android Context；内部只保存 `applicationContext`，用于申请 [WifiManager.MulticastLock]
 *   与获取 WifiManager。SSDP 多播接收依赖它；请从 Activity/Service 传入 `applicationContext`。
 *
 * 诊断日志通过 [diagnostics] 暴露（SharedFlow，不含任何凭证/访问码），界面或日志模块可按需收集。
 */
class DefaultDiscoveryService(context: Context) : DiscoveryServiceContract {

    private val appContext: Context = context.applicationContext ?: context

    private val _diagnostics = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** 诊断信息（不含任何凭证）。与 C# 版的 Diagnostic 事件对应，改用 SharedFlow。 */
    val diagnostics: SharedFlow<String> = _diagnostics.asSharedFlow()

    /**
     * ARP 表是否可读：
     * null = 尚未探测；true = 可读（可能暂时为空）；false = 读不到（Android 10+ 常见）。
     * 读不到的结果只缓存 [ARP_UNAVAILABLE_CACHE_NANOS]（本次扫描内足够），过期后会重新尝试，
     * 避免用户稍后手动解析 MAC / 换网络后永久失效；每次 [scan] 开始也会重置。
     */
    @Volatile
    private var arpReadAvailable: Boolean? = null

    @Volatile
    private var arpReadCheckedAtNanos: Long = 0L

    /** 串行化 ARP 表读取，避免多设备并发时重复执行兜底命令。 */
    private val arpReadMutex = Mutex()

    /** 最近一次探测确认 ARP 表读不到（且还在缓存有效期内）。 */
    private fun isArpKnownUnavailable(): Boolean {
        if (arpReadAvailable != false) {
            return false
        }
        return (System.nanoTime() - arpReadCheckedAtNanos) < ARP_UNAVAILABLE_CACHE_NANOS
    }

    // ------------------------------------------------------------------
    // 扫描入口
    // ------------------------------------------------------------------

    /**
     * SSDP 监听 + 可选网段端口扫描，返回合并后的结果。
     *
     * 与 C# 版一致：SSDP 与端口扫描并行，总耗时约等于 SSDP 时长。
     * 合并后再做两件事：拓竹证书 CN 补序列号、ARP 表补 MAC（Android 可能补不到，MAC 为 null）。
     *
     * @param cidr 为 null/空白时不做端口扫描
     * @param ssdpTimeoutMs <= 0 时跳过 SSDP 监听
     */
    override suspend fun scan(cidr: String?, ssdpTimeoutMs: Long): List<DiscoveredDevice> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                arpReadAvailable = null
                arpReadCheckedAtNanos = 0L

                val ssdpDeferred = async<List<DiscoveredDevice>> {
                    if (ssdpTimeoutMs <= 0L) {
                        emptyList()
                    } else {
                        try {
                            runSsdp(ssdpTimeoutMs)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("SSDP 监听失败：${e.javaClass.simpleName}")
                            emptyList()
                        }
                    }
                }

                val scanDeferred = async<List<PortScanHit>> {
                    if (cidr.isNullOrBlank()) {
                        emptyList()
                    } else {
                        try {
                            PortScanner.scan(cidr)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("端口扫描失败：${e.javaClass.simpleName}")
                            emptyList()
                        }
                    }
                }

                val ssdpDevices = ssdpDeferred.await()
                val hits = scanDeferred.await()

                var merged = DeviceMerger.merge(ssdpDevices, hits)
                log("SSDP 发现 ${ssdpDevices.size} 台，端口扫描命中 ${hits.size} 个，合并后 ${merged.size} 台。")

                if (ssdpDevices.isEmpty()) {
                    log("未收到任何 SSDP 组播，可能被路由器隔离或系统拦截；已改用证书 CN 兜底识别拓竹序列号。")
                }

                merged = fillBambuSerial(merged)
                fillMac(merged)
            }
        }

    /**
     * 拓竹序列号兜底：SSDP 被拦截时 Serial 为空，这里改读 8883 端口自签证书的 CN。
     * 只做 TLS 握手读证书，握手后立即断开，不发送任何 MQTT 报文。
     */
    private suspend fun fillBambuSerial(devices: List<DiscoveredDevice>): List<DiscoveredDevice> {
        if (devices.isEmpty()) {
            return devices
        }

        val serials = arrayOfNulls<String>(devices.size)
        coroutineScope {
            devices.forEachIndexed { index, device ->
                launch {
                    if (!device.serial.isNullOrBlank()) {
                        serials[index] = device.serial
                        return@launch
                    }

                    val ip = device.ip
                    if (ip.isNullOrBlank() || !Brands.BAMBU.equals(device.brand, ignoreCase = true)) {
                        return@launch
                    }

                    // 序列号只在拓竹的 8883 自签证书里，所以固定探这个端口
                    serials[index] = BambuCertProbe.readSerial(ip, BambuCertProbe.BAMBU_PORT)
                }
            }
        }

        var filled = 0
        val result = ArrayList<DiscoveredDevice>(devices.size)
        for (i in devices.indices) {
            val probed = serials[i]
            val device = devices[i]
            if (!probed.isNullOrBlank() && device.serial.isNullOrBlank()) {
                filled++
            }
            result += device.copy(serial = probed ?: device.serial)
        }

        if (filled > 0) {
            log("证书 CN 兜底补全了 $filled 台拓竹的序列号。")
        }

        return result
    }

    // ------------------------------------------------------------------
    // MAC 补全 / ARP
    // ------------------------------------------------------------------

    /**
     * 通过 ARP 表把 IP 解析成 MAC（大写带冒号）。
     *
     * Android 降级：先刷新 ARP 缓存（TCP 探测 + 尽力 ping），再尽力读表（/proc/net/arp，兜底 arp -a）。
     * 读不到表时返回 null，不抛异常；调用方需允许 MAC 缺失。详见 [ArpTableParser] 的类注释。
     */
    override suspend fun resolveMac(ip: String): String? = withContext(Dispatchers.IO) {
        val target = ip.trim()
        if (PortScanner.parseIpv4(target) == null) {
            return@withContext null
        }

        // 刚确认过本机读不到 ARP 表：短期内重试没有意义，直接返回 null，避免每台设备都探测一遍。
        if (isArpKnownUnavailable()) {
            return@withContext null
        }

        // arp 表只在设备最近和本机通信过才有记录，所以先探测把 ARP 表刷新出来。
        // 即使探测全部失败也要继续尝试解析，不能提前返回 null。
        refreshArp(target)

        var table = readArpTable()
        var mac = ArpTableParser.lookup(table, target)
        if (mac != null) {
            return@withContext mac
        }

        // Android 上两个来源都读不到（table == null）：重试也读不到，直接返回 null。
        // （C# 版这里会再刷新一次；Android 读不到 ARP 表时重试没有意义，见类注释。）
        if (table == null) {
            return@withContext null
        }

        // 首次探测可能被防火墙丢弃或 ARP 尚未写入，再探一次
        refreshArp(target)
        table = readArpTable()
        ArpTableParser.lookup(table, target)
    }

    /**
     * 通过 ICMP ping（尽力）与 TCP 连接尝试触发本机对该 IP 的 ARP 解析。
     * 只做连通性探测（只读），即使端口关闭或 ping 不通，只要发出报文就可能让系统解析出对方 MAC。
     *
     * Android 上应用通常没有 ICMP 权限，[InetAddress.isReachable] 可能直接失败或退化为 TCP echo，
     * 这里只当尽力而为；TCP 探测（8883/9999/7125）是主要手段。
     */
    private suspend fun refreshArp(ip: String) {
        coroutineScope {
            for (port in PortScanner.PORTS) {
                launch { probeQuietly(ip, port) }
            }
            launch { pingQuietly(ip) }
        }
    }

    private suspend fun probeQuietly(ip: String, port: Int) {
        try {
            PortScanner.probe(ip, port, PortScanner.CONNECT_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 探测失败不影响后续 arp 解析
        }
    }

    private suspend fun pingQuietly(ip: String) {
        val bytes = PortScanner.parseIpv4(ip) ?: return
        try {
            withContext(Dispatchers.IO) {
                InetAddress.getByAddress(bytes).isReachable(ARP_REFRESH_PING_TIMEOUT_MS)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Android 上 ICMP 常被禁止；失败忽略
        }
    }

    /** 读 ARP 表；确认读不到时缓存 false（短期），避免每台设备都重复探测/执行命令。 */
    private suspend fun readArpTable(): Map<String, String>? = arpReadMutex.withLock {
        if (isArpKnownUnavailable()) {
            return@withLock null
        }

        val table = try {
            ArpTableParser.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

        arpReadAvailable = table != null
        arpReadCheckedAtNanos = System.nanoTime()
        table
    }

    /**
     * 给扫描结果补 MAC。设备主键依赖 MAC，所以对每个 IP 都走一遍加固版解析；
     * 实在拿不到就留空，绝不伪造（Android 上这是常见结果，不能因此丢弃设备）。
     */
    private suspend fun fillMac(devices: List<DiscoveredDevice>): List<DiscoveredDevice> {
        if (devices.isEmpty()) {
            return devices
        }

        val macs = arrayOfNulls<String>(devices.size)
        coroutineScope {
            devices.forEachIndexed { index, device ->
                launch {
                    if (!device.mac.isNullOrBlank()) {
                        macs[index] = device.mac
                        return@launch
                    }

                    val ip = device.ip
                    if (ip.isNullOrBlank()) {
                        return@launch
                    }

                    macs[index] = resolveMac(ip)
                }
            }
        }

        val result = devices.mapIndexed { index, device -> device.copy(mac = macs[index]) }

        val missing = result.count { it.mac.isNullOrEmpty() }
        if (missing > 0) {
            log("有 $missing 台设备未能解析出 MAC，需在添加设备时手动填写。")
        }

        // 与 C# 版一致：按 IPv4 数值排序；无 IP 的条目排序键为 0，稳定排序保持原相对顺序。
        return result.sortedBy { PortScanner.sortKey(it.ip.orEmpty()) }
    }

    // ------------------------------------------------------------------
    // Bambu Studio 访问码
    // ------------------------------------------------------------------

    /**
     * 读取 Bambu Studio 配置里的 access_code 段，返回 序列号 -> 访问码。
     *
     * Android 上直接返回空 Map：Windows 的 `%APPDATA%\BambuStudio\BambuStudio.conf` 在 Android 上不存在，
     * 应用沙箱也无法读取其他应用的数据。访问码需由用户在添加设备界面手动输入。
     * 不抛异常、不记录访问码；`BambuStudioConfigParser` 仅保留解析能力（供导入配置/测试）。
     */
    override suspend fun readBambuStudioAccessCodes(): Map<String, String> = emptyMap()

    // ------------------------------------------------------------------
    // SSDP
    // ------------------------------------------------------------------

    /**
     * 监听 1990 / 2021 两个 UDP 端口接收设备 NOTIFY，并每 3 秒向组播发一次 M-SEARCH。
     * 整个方法在 Dispatchers.IO 上运行（由 [scan] 的 withContext 提供）。
     *
     * MulticastLock：进入时申请，finally 释放；见类注释。
     */
    private suspend fun runSsdp(timeoutMs: Long): List<DiscoveredDevice> {
        val found = ConcurrentHashMap<String, DiscoveredDevice>()
        val sockets = ArrayList<DatagramSocket>()
        val receivers = ArrayList<Job>()
        val multicastLock = acquireMulticastLock()

        try {
            coroutineScope {
                // 接收协程是 coroutineScope 的子协程：必须在离开 coroutineScope 之前主动
                // 关套接字 + 取消 + join，否则 coroutineScope 会一直等待长期阻塞在 receive 的
                // 接收协程（正常超时退出时尤其如此），finally 里的清理也就永远不会执行。
                try {
                    val multicast = InetAddress.getByName(SsdpParser.MULTICAST_ADDRESS)
                    val interfaces = localMulticastInterfaces()

                    // 监听 1990 / 2021，接收设备的 NOTIFY 广播
                    for (port in SsdpParser.PORTS) {
                        val listener = tryCreateListener(port, multicast, interfaces)
                        if (listener == null) {
                            log("无法监听 UDP $port（可能已被其他程序占用）。")
                            continue
                        }

                        sockets += listener
                        receivers += launch(Dispatchers.IO) { receiveLoop(listener, found) }
                    }

                    // 独立的发送套接字：M-SEARCH 的单播回应会回到它的临时端口上
                    var sender: MulticastSocket? = null
                    try {
                        val created = createSender()
                        sender = created
                        sockets += created
                        receivers += launch(Dispatchers.IO) { receiveLoop(created, found) }
                    } catch (e: Exception) {
                        log("无法创建 M-SEARCH 发送套接字：${e.javaClass.simpleName}")
                        sender = null
                    }

                    if (sockets.isEmpty()) {
                        log("未能创建任何 SSDP 套接字，跳过本次 SSDP 监听。")
                        return@coroutineScope
                    }

                    val startedAtNanos = System.nanoTime()
                    var nextSearchMs = 0L

                    while (currentCoroutineContext().isActive) {
                        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                        if (elapsedMs >= timeoutMs) {
                            break
                        }

                        val currentSender = sender
                        if (currentSender != null && elapsedMs >= nextSearchMs) {
                            sendSearch(currentSender, multicast)
                            nextSearchMs += SSDP_SEARCH_INTERVAL_MS
                        }

                        delay(SSDP_POLL_INTERVAL_MS)
                    }
                } finally {
                    // 先关套接字唤醒阻塞的 receive，再取消/等待接收协程；无论成功、异常还是取消都执行。
                    for (socket in sockets) {
                        runCatching { socket.close() }
                    }
                    for (receiver in receivers) {
                        receiver.cancel()
                    }
                    withContext(NonCancellable) {
                        withTimeoutOrNull(SSDP_CLEANUP_TIMEOUT_MS) {
                            receivers.joinAll()
                        }
                    }
                }
            }
        } finally {
            // 兜底：coroutineScope 之前（如枚举组播接口）抛异常时也确保资源释放；
            // close/cancel 幂等，重复执行无副作用。
            for (socket in sockets) {
                runCatching { socket.close() }
            }
            for (receiver in receivers) {
                receiver.cancel()
            }
            releaseMulticastLock(multicastLock)
        }

        return found.values.toList()
    }

    /**
     * 申请 WifiManager.MulticastLock。
     *
     * Android 默认过滤多播；不持有该锁时，Wi-Fi 上的 SSDP NOTIFY / 组播响应会被内核丢弃，
     * 只能收到 M-SEARCH 的单播回应（甚至也收不到）。锁用 setReferenceCounted(false)，
     * 由 runSsdp 的 finally 成对释放。需要 CHANGE_WIFI_MULTICAST_STATE 权限（清单已声明）。
     */
    private fun acquireMulticastLock(): WifiManager.MulticastLock? {
        return try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi == null) {
                log("获取 WifiManager 失败，无法申请 MulticastLock；SSDP 组播接收可能失败。")
                null
            } else {
                val lock = wifi.createMulticastLock(MULTICAST_LOCK_TAG)
                lock.setReferenceCounted(false)
                lock.acquire()
                log("已申请 WifiManager.MulticastLock（SSDP 组播接收需要）。")
                lock
            }
        } catch (e: Exception) {
            // 缺权限（SecurityException）或系统限制：记录诊断，继续尝试（单播响应仍可能可用）
            log("申请 WifiManager.MulticastLock 失败：${e.javaClass.simpleName}")
            null
        }
    }

    private fun releaseMulticastLock(lock: WifiManager.MulticastLock?) {
        if (lock == null) {
            return
        }
        try {
            if (lock.isHeld) {
                lock.release()
            }
        } catch (e: Exception) {
            log("释放 WifiManager.MulticastLock 失败：${e.javaClass.simpleName}")
        }
    }

    /** 创建监听套接字：绑定端口、加入组播组。失败返回 null，由调用方记录并跳过该端口。 */
    private fun tryCreateListener(
        port: Int,
        multicast: InetAddress,
        interfaces: List<NetworkInterface>,
    ): MulticastSocket? {
        val socket = try {
            // 传 null 得到未绑定套接字，先设 reuseAddress 再 bind（与 C# 顺序一致）
            MulticastSocket(null)
        } catch (e: Exception) {
            return null
        }

        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(INADDR_ANY, port))
            // 用 500ms 读超时让 receive 周期性返回，从而及时响应取消/关闭
            socket.soTimeout = SSDP_RECEIVE_SO_TIMEOUT_MS

            var joined = 0
            if (interfaces.isEmpty()) {
                // 枚举不到网卡时交给系统默认组播接口（C# 版此时会退化为 DNS 枚举本机地址）
                if (runCatching { socket.joinGroup(InetSocketAddress(multicast, port), null) }.isSuccess) {
                    joined++
                }
            } else {
                for (nif in interfaces) {
                    // 个别网卡不支持组播，忽略该网卡的失败
                    if (runCatching { socket.joinGroup(InetSocketAddress(multicast, port), nif) }.isSuccess) {
                        joined++
                    }
                }
            }

            if (joined == 0) {
                log("UDP $port 未能加入组播组 ${SsdpParser.MULTICAST_ADDRESS}，可能收不到 SSDP 广播。")
            }
            socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            null
        }
    }

    /** 创建 M-SEARCH 发送套接字：绑定临时端口、TTL=4、关闭组播回环。 */
    @Suppress("DEPRECATION")
    private fun createSender(): MulticastSocket {
        val sender = MulticastSocket(null)
        try {
            sender.reuseAddress = true
            // 必须先显式绑定临时端口，否则在其上启动接收会阻塞（对应 C# 的 Bind(Any, 0)）
            sender.bind(InetSocketAddress(INADDR_ANY, 0))
            sender.timeToLive = SSDP_MULTICAST_TTL
            // 注意：setLoopbackMode(disable) 的参数语义是反的：true = 禁用回环
            // （对应 C# 的 MulticastLoopback = false，过滤本机自己发出的 M-SEARCH）。
            sender.setLoopbackMode(true)
            sender.soTimeout = SSDP_RECEIVE_SO_TIMEOUT_MS
            return sender
        } catch (e: Exception) {
            runCatching { sender.close() }
            throw e
        }
    }

    /** 列出所有“已启用、非回环、带 IPv4 地址”的网卡，用于逐个加入组播组。 */
    private fun localMulticastInterfaces(): List<NetworkInterface> {
        return try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { nif ->
                    try {
                        nif.isUp && !nif.isLoopback &&
                            nif.interfaceAddresses.any { it.address is Inet4Address }
                    } catch (e: Exception) {
                        false
                    }
                }
        } catch (e: Exception) {
            // 枚举网卡失败时返回空列表，调用方会退回默认组播接口
            emptyList()
        }
    }

    private fun sendSearch(sender: MulticastSocket, multicast: InetAddress) {
        for (port in SsdpParser.PORTS) {
            try {
                val packet = SsdpParser.buildSearchPacket(port)
                sender.send(DatagramPacket(packet, packet.size, multicast, port))
            } catch (e: Exception) {
                // 单个端口发送失败不影响其他端口
            }
        }
    }

    /**
     * 接收循环。在 Dispatchers.IO 上阻塞于 [DatagramSocket.receive]；
     * 套接字关闭或读超时后退出/继续，由 runSsdp 的 finally 统一收尾。
     *
     * 收到的报文按 "ip|serial" 去重，并用 [DeviceMerger.combine] 补全字段（SSDP 已有值优先）。
     */
    private suspend fun receiveLoop(
        socket: DatagramSocket,
        sink: ConcurrentHashMap<String, DiscoveredDevice>,
    ) {
        val buffer = ByteArray(MAX_SSDP_PACKET_SIZE)

        while (currentCoroutineContext().isActive) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val device = SsdpParser.toDevice(text, packet.address?.hostAddress) ?: continue

                val key = "${device.ip.orEmpty()}|${device.serial.orEmpty()}".lowercase()
                // 对应 C# 的 ConcurrentDictionary.AddOrUpdate：同一 IP/序列号的多条报文补全字段
                synchronized(sink) {
                    val existing = sink[key]
                    sink[key] = if (existing == null) device else DeviceMerger.combine(existing, device)
                }
            } catch (e: SocketTimeoutException) {
                // 周期性超时：回到循环条件检查取消/关闭
                continue
            } catch (e: CancellationException) {
                break
            } catch (e: IOException) {
                // 套接字已关闭 / 网络不可用：退出接收循环
                break
            } catch (e: Exception) {
                // 畸形报文忽略，继续收
            }
        }
    }

    private fun log(message: String) {
        _diagnostics.tryEmit(message)
    }

    companion object {
        /** M-SEARCH 重发间隔（毫秒）。 */
        const val SSDP_SEARCH_INTERVAL_MS = 3_000L

        /** SSDP 轮询间隔（毫秒）。 */
        const val SSDP_POLL_INTERVAL_MS = 200L

        /** 接收套接字读超时（毫秒）：让阻塞的 receive 周期性醒来响应取消。 */
        const val SSDP_RECEIVE_SO_TIMEOUT_MS = 500

        /** 组播 TTL，与 C# 版 MulticastTimeToLive = 4 一致。 */
        const val SSDP_MULTICAST_TTL = 4

        /** 收尾等待接收协程退出的上限（毫秒）。 */
        const val SSDP_CLEANUP_TIMEOUT_MS = 2_000L

        /** 单个 SSDP UDP 报文最大字节数。 */
        const val MAX_SSDP_PACKET_SIZE = 8192

        /** MulticastLock 标签（不超过系统限制）。 */
        const val MULTICAST_LOCK_TAG = "PrintMonitor:SSDP"

        /** 尽力 ping 的超时（毫秒）。 */
        const val ARP_REFRESH_PING_TIMEOUT_MS = 300

        /** “ARP 表读不到”这一结论的缓存时长（纳秒）：覆盖单次扫描，过期后重新尝试。 */
        private const val ARP_UNAVAILABLE_CACHE_NANOS = 10_000_000_000L

        /** 绑定通配地址 0.0.0.0 用；显式使用 IPv4，避免系统选到 IPv6。 */
        private val INADDR_ANY: InetAddress = InetAddress.getByAddress(ByteArray(4))
    }
}
