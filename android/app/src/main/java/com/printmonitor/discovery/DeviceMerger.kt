// 合并逻辑：同一 IP 的 SSDP 结果与端口扫描结果合并成一条，SSDP 信息优先。
// 对应 C# 版 src/PrintMonitor.Discovery/DeviceMerger.cs（逐行对照）。
//
// Android 降级说明：
//  Android 10+ 上 ARP 表读取受限（见 ArpTableParser），所以 [DiscoveredDevice.mac] 允许为 null。
//  [merge] 不会因为缺 MAC 丢弃设备：仍保留 IP、序列号、品牌、型号、主机名、端口、连接模式与来源。
//  调用方（添加设备界面）需要把 MAC 视为“可缺失字段”：MAC 为空时提示用户手动填写或稍后重试，
//  并且绝不能把 IP 当作设备永久主键（DHCP 会变）。SSDP 与端口扫描都不会产生 MAC，MAC 由
//  DiscoveryService 在合并后统一补全。
package com.printmonitor.discovery

import com.printmonitor.model.DiscoveredDevice
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet

/** 发现结果合并。 */
object DeviceMerger {
    /**
     * 合并 SSDP 设备与端口扫描命中。同一 IP 只保留一条：
     * 品牌/型号/序列号/连接模式以 SSDP 为准，端口与品牌推断由扫描结果补充。
     *
     * @param ssdpDevices SSDP 发现结果（允许为 null，等价于空列表）
     * @param scanHits 端口扫描命中（允许为 null，等价于空列表）
     * @return 按 IPv4 数值升序排列；无 IP 的 SSDP 结果原样追加在末尾。
     *         `mac` 可能为 null（Android ARP 限制），设备不会被丢弃。
     */
    fun merge(
        ssdpDevices: List<DiscoveredDevice>?,
        scanHits: List<PortScanHit>?,
    ): List<DiscoveredDevice> {
        // TreeMap + CASE_INSENSITIVE_ORDER 对应 C# 的 StringComparer.OrdinalIgnoreCase 字典
        val ssdpByIp = TreeMap<String, DiscoveredDevice>(java.lang.String.CASE_INSENSITIVE_ORDER)
        val orphanSsdp = mutableListOf<DiscoveredDevice>()

        for (device in ssdpDevices.orEmpty()) {
            val rawIp = device.ip
            if (rawIp.isNullOrBlank()) {
                orphanSsdp += device
                continue
            }

            val ip = rawIp.trim()
            val existing = ssdpByIp[ip]
            // 同一 IP 多条 SSDP 报文：补全缺失字段，SSDP 已有值优先
            ssdpByIp[ip] = if (existing == null) device else combine(existing, device)
        }

        val portsByIp = TreeMap<String, SortedSet<Int>>(java.lang.String.CASE_INSENSITIVE_ORDER)
        for (hit in scanHits.orEmpty()) {
            val rawIp = hit.ip
            if (rawIp.isNullOrBlank()) {
                continue
            }

            val ip = rawIp.trim()
            portsByIp.getOrPut(ip) { TreeSet() }.add(hit.port)
        }

        val allIps = (ssdpByIp.keys + portsByIp.keys)
            .distinctBy { it.lowercase() }
            .sortedWith(compareBy<String> { PortScanner.sortKey(it) }.thenBy { it.lowercase() })

        val result = ArrayList<DiscoveredDevice>(allIps.size + orphanSsdp.size)

        for (ip in allIps) {
            val ssdp = ssdpByIp[ip]
            val ports: List<Int> = portsByIp[ip]?.toList() ?: emptyList()

            val inferred = inferBrand(ports)
            val ssdpBrand = ssdp?.brand
            val brand = if (!ssdpBrand.isNullOrBlank()) ssdpBrand else inferred?.first
            val port = pickPort(brand, ports, inferred?.second)

            result += DiscoveredDevice(
                ip = ip,
                mac = ssdp?.mac,
                brand = brand,
                model = ssdp?.model,
                serial = ssdp?.serial,
                hostname = ssdp?.hostname,
                port = port,
                connectionMode = ssdp?.connectionMode,
                source = if (ssdp == null) "portscan" else "ssdp",
            )
        }

        result += orphanSsdp
        return result
    }

    /** 用补充信息填补缺失字段，已有值不覆盖。 */
    fun combine(primary: DiscoveredDevice, extra: DiscoveredDevice): DiscoveredDevice = primary.copy(
        mac = primary.mac ?: extra.mac,
        brand = primary.brand ?: extra.brand,
        model = primary.model ?: extra.model,
        serial = primary.serial ?: extra.serial,
        hostname = primary.hostname ?: extra.hostname,
        port = primary.port ?: extra.port,
        connectionMode = primary.connectionMode ?: extra.connectionMode,
    )

    /**
     * 按端口优先级推断品牌：9999 创想 > 7125 快造 > 8883 拓竹。
     * 返回 `Pair(品牌, 命中端口)`；无命中返回 null。
     */
    fun inferBrand(openPorts: Collection<Int>?): Pair<String, Int>? {
        if (openPorts.isNullOrEmpty()) {
            return null
        }

        for ((port, brand) in PortScanner.BRAND_PORTS) {
            if (openPorts.contains(port)) {
                return brand to port
            }
        }

        return null
    }

    /** 挑一个代表端口：优先与品牌对应的端口，其次按推断优先级取第一个开放端口。 */
    fun pickPort(brand: String?, openPorts: Collection<Int>?, inferredPort: Int?): Int? {
        if (openPorts.isNullOrEmpty()) {
            return null
        }

        if (!brand.isNullOrBlank()) {
            for ((port, portBrand) in PortScanner.BRAND_PORTS) {
                if (portBrand.equals(brand, ignoreCase = true) && openPorts.contains(port)) {
                    return port
                }
            }
        }

        return inferredPort ?: openPorts.first()
    }
}
