// 网段端口扫描：只做 TCP 连接探测（只读），并发上限 200，单次超时 0.5 秒。
// 对应 C# 版 src/PrintMonitor.Discovery/PortScanner.cs（逐行对照）。
//
// Android 移植说明：
//  - 网络操作全部在 Dispatchers.IO 上执行；并发上限仍为 200，但 Dispatchers.IO 默认线程池为 64 线程，
//    因此实际同时在飞的 TCP 连接数不超过 64（移动端更稳妥，/24 网段耗时略高于桌面版）。
//  - 只接受 IPv4 字面量，不做 DNS 解析（避免把主机名当 IP 传入时阻塞在 DNS 上）。
//  - enumerateHosts 增加 MAX_HOSTS=4096（约 /20）保护：C# 版对 /8 之类的大网段会生成上亿主机，
//    在手机上会直接 OOM；超过上限的网段按非法输入返回空列表。
package com.printmonitor.discovery

import com.printmonitor.model.Brands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections

/** 一个开放的端口。 */
data class PortScanHit(
    val ip: String,
    val port: Int,
)

/** CIDR 网段扫描。 */
object PortScanner {
    /** 并发上限，避免把网络打满。 */
    const val MAX_CONCURRENCY = 200

    /** 单次连接超时（毫秒）。 */
    const val CONNECT_TIMEOUT_MS = 500L

    /** 端口 -> 品牌推断，按优先级从高到低排列。 */
    val BRAND_PORTS: List<Pair<Int, String>> = listOf(
        9999 to Brands.CREALITY,
        7125 to Brands.SNAPMAKER,
        8883 to Brands.BAMBU,
    )

    /** 扫描的端口集合。 */
    val PORTS: List<Int> = BRAND_PORTS.map { it.first }

    /**
     * 单次扫描允许的最大主机数（4096，约 /20 及更小网段）。
     * Android 资源保护：超过此上限的 CIDR 由 [enumerateHosts] 返回空列表。
     */
    const val MAX_HOSTS = 4096

    /**
     * 把 CIDR 展开成主机 IP 列表（去掉网络地址与广播地址）。仅支持 IPv4。
     *
     * 与 C# 版一致：不带前缀视为 /32；/31 没有可用主机（返回空）；/32 返回该 IP 本身。
     * 额外保护：主机数超过 [MAX_HOSTS] 时返回空列表。
     */
    fun enumerateHosts(cidr: String?): List<String> {
        if (cidr.isNullOrBlank()) {
            return emptyList()
        }

        val text = cidr.trim()
        val slash = text.indexOf('/')
        val ipPart = if (slash >= 0) text.substring(0, slash) else text
        val prefix = if (slash >= 0) {
            text.substring(slash + 1).trim().toIntOrNull() ?: 32
        } else {
            32
        }

        val bytes = parseIpv4(ipPart) ?: return emptyList()
        if (prefix !in 0..32) {
            return emptyList()
        }

        val value = ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = value and mask
        val broadcast = network or (mask.inv() and 0xFFFFFFFFL)

        // /31 与 /32 没有可用主机范围
        if (prefix >= 31) {
            return if (prefix == 32) listOf(formatIpv4(value)) else emptyList()
        }

        val hostCount = broadcast - network - 1
        if (hostCount > MAX_HOSTS) {
            return emptyList()
        }

        val hosts = ArrayList<String>(hostCount.toInt())
        var current = network + 1
        while (current < broadcast) {
            hosts += formatIpv4(current)
            current++
        }
        return hosts
    }

    private fun formatIpv4(value: Long): String =
        "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}.${(value shr 8) and 0xFF}.${value and 0xFF}"

    /**
     * 严格的 IPv4 字面量解析（不做 DNS）。非法返回 null；合法返回 4 字节地址。
     *
     * 不用 InetAddress.getByName：它会解析主机名并可能阻塞在 DNS 上，也会接受 IPv6。
     */
    internal fun parseIpv4(ip: String?): ByteArray? {
        val text = ip?.trim() ?: return null
        if (text.isEmpty()) {
            return null
        }

        val parts = text.split('.')
        if (parts.size != 4) {
            return null
        }

        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) {
                return null
            }
            if (!part.all { it in '0'..'9' }) {
                return null
            }
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) {
                return null
            }
            bytes[i] = octet.toByte()
        }
        return bytes
    }

    /**
     * 单个端口探测：能连上即视为开放。只做 TCP 握手，不发任何数据。
     * 超时、拒绝连接、路由不可达、非法 IP 都返回 false，绝不抛异常（取消除外）。
     */
    suspend fun probe(ip: String, port: Int, timeoutMs: Long = CONNECT_TIMEOUT_MS): Boolean {
        val bytes = parseIpv4(ip) ?: return false
        val connectTimeout = timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        return withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(InetAddress.getByAddress(bytes), port), connectTimeout)
                    socket.isConnected
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 超时、拒绝连接、路由不可达都视为未开放
                false
            }
        }
    }

    /**
     * 扫描整个网段，返回所有开放端口。
     *
     * 与 C# 版差异：协程取消时抛出 CancellationException（C# 版会吞掉取消并返回已发现的部分结果）。
     * 并发受 [MAX_CONCURRENCY] 信号量与 Dispatchers.IO 线程池共同约束。
     */
    suspend fun scan(cidr: String?, ports: List<Int>? = null): List<PortScanHit> =
        withContext(Dispatchers.IO) {
            val hosts = enumerateHosts(cidr)
            if (hosts.isEmpty()) {
                return@withContext emptyList()
            }

            val targetPorts = ports ?: PORTS
            if (targetPorts.isEmpty()) {
                return@withContext emptyList()
            }

            val hits = Collections.synchronizedList(mutableListOf<PortScanHit>())
            val gate = Semaphore(MAX_CONCURRENCY)

            coroutineScope {
                for (host in hosts) {
                    for (port in targetPorts) {
                        launch {
                            gate.withPermit {
                                if (probe(host, port, CONNECT_TIMEOUT_MS)) {
                                    hits.add(PortScanHit(host, port))
                                }
                            }
                        }
                    }
                }
            }

            hits.sortedWith(compareBy<PortScanHit> { sortKey(it.ip) }.thenBy { it.port })
        }

    /** IP 的数值排序键（IPv4 无符号 32 位）；非法 IP 返回 0，与 C# 版 SortKey 语义一致。 */
    internal fun sortKey(ip: String): Long {
        val bytes = parseIpv4(ip) ?: return 0L
        return ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)
    }
}
