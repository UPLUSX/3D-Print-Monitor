// SSDP 报文解析：把 UDP 收到的原始文本解析成拓竹设备信息。
// 对应 C# 版 src/PrintMonitor.Discovery/SsdpParser.cs（逐行对照）。
// 本文件是纯逻辑，不依赖 Android API，可直接用 JVM 单元测试覆盖。
package com.printmonitor.discovery

import com.printmonitor.model.Brands
import com.printmonitor.model.DiscoveredDevice

/** 解析后的 SSDP 报文。 */
data class SsdpPacket(
    /** 首行，例如 "NOTIFY * HTTP/1.1" 或 "M-SEARCH * HTTP/1.1"。 */
    val firstLine: String = "",
    /**
     * 头部字典。解析产出的键统一小写（C# 用 OrdinalIgnoreCase 字典，这里转成小写后等价）；
     * 本类所有查找都做了大小写不敏感处理，外部传入混合大小写的 Map 也能正确工作。
     */
    val headers: Map<String, String> = emptyMap(),
    /** 是否是 M-SEARCH 请求（本机自己发出的组播回环需要过滤掉）。 */
    val isSearchRequest: Boolean = false,
)

/** SSDP 解析与型号映射的纯函数集合，便于单元测试。 */
object SsdpParser {
    /** 组播地址。 */
    const val MULTICAST_ADDRESS = "239.255.255.250"

    /** 拓竹使用的两个 UDP 端口。 */
    val PORTS: List<Int> = listOf(1990, 2021)

    /** 拓竹的 ST / NT 取值。 */
    const val SEARCH_TARGET = "urn:bambulab-com:device:3dprinter:1"

    /** 型号代码 -> 友好名称。实测映射，未知代码保留原值。键用小写，查找时对大小写不敏感。 */
    private val MODEL_MAP: Map<String, String> = mapOf(
        "n1" to "A1 mini",
        "n2s" to "A1",
        "c12" to "P1S",
    )

    private val IP_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3})""")

    // 对应 C# StringReader.ReadLine：兼容 \r\n、\n、\r 三种换行。
    private val LINE_BREAK_REGEX = Regex("\\r\\n|\\n|\\r")

    /** 解析原始报文文本。 */
    fun parse(payload: String?): SsdpPacket {
        val headers = LinkedHashMap<String, String>()
        var firstLine = ""

        if (payload.isNullOrBlank()) {
            return SsdpPacket(headers = headers)
        }

        var isFirst = true
        for (rawLine in payload.split(LINE_BREAK_REGEX)) {
            val trimmed = rawLine.trim()
            if (isFirst) {
                if (trimmed.isNotEmpty()) {
                    firstLine = trimmed
                }

                // 首行若是头部行（个别设备不带状态行），仍继续按头部解析
                if (trimmed.contains(':') &&
                    !trimmed.startsWith("M-SEARCH", ignoreCase = true) &&
                    !trimmed.startsWith("NOTIFY", ignoreCase = true) &&
                    !trimmed.startsWith("HTTP/", ignoreCase = true)
                ) {
                    addHeader(headers, trimmed)
                }

                isFirst = false
                continue
            }

            if (trimmed.isEmpty()) {
                continue
            }

            addHeader(headers, trimmed)
        }

        val isSearch = firstLine.startsWith("M-SEARCH", ignoreCase = true)
        return SsdpPacket(
            firstLine = firstLine,
            headers = headers,
            isSearchRequest = isSearch,
        )
    }

    private fun addHeader(headers: MutableMap<String, String>, line: String) {
        val idx = line.indexOf(':')
        if (idx <= 0) {
            return
        }

        val key = line.substring(0, idx).trim()
        val value = line.substring(idx + 1).trim()
        if (key.isEmpty()) {
            return
        }

        headers[key.lowercase()] = value
    }

    /** 大小写不敏感地取头部值；兼容外部直接构造的混合大小写 Map。 */
    private fun header(headers: Map<String, String>, key: String): String? {
        headers[key]?.let { return it }
        for ((k, v) in headers) {
            if (k.equals(key, ignoreCase = true)) {
                return v
            }
        }
        return null
    }

    private fun hasHeader(headers: Map<String, String>, key: String): Boolean {
        if (headers.containsKey(key)) {
            return true
        }
        return headers.keys.any { it.equals(key, ignoreCase = true) }
    }

    /** 判断报文是否来自拓竹打印机。 */
    fun isBambuDevice(headers: Map<String, String>): Boolean {
        if (headers.isEmpty()) {
            return false
        }

        if (hasHeader(headers, "devmodel.bambu.com") || hasHeader(headers, "devserial.bambu.com")) {
            return true
        }

        for (key in listOf("usn", "st", "nt")) {
            val value = header(headers, key)
            if (value != null && value.contains("bambu", ignoreCase = true)) {
                return true
            }
        }

        return false
    }

    /** 从 DevSerial / USN 头部提取序列号。 */
    fun extractSerial(headers: Map<String, String>): String? {
        for (key in listOf("devserial.bambu.com", "usn")) {
            val raw = header(headers, key)
            if (raw.isNullOrBlank()) {
                continue
            }

            var token = raw.substringBefore("::").trim()
            if (token.startsWith("uuid:", ignoreCase = true)) {
                token = token.substring(5).trim()
            }

            // 兼容 USN 形如 "uuid:xxx::urn:bambulab-com:device:3dprinter:1" 的写法
            if (token.isNotEmpty()) {
                return token
            }
        }

        return null
    }

    /** 优先从 Location 取 IP，取不到则用报文来源地址。 */
    fun extractIp(headers: Map<String, String>, sourceIp: String?): String? {
        for (key in listOf("location", "alocation")) {
            val location = header(headers, key)
            if (location.isNullOrBlank()) {
                continue
            }

            val match = IP_REGEX.find(location)
            if (match != null) {
                return match.groupValues[1]
            }
        }

        return if (sourceIp.isNullOrBlank()) null else sourceIp
    }

    /** 型号代码映射：N1→A1 mini，N2S→A1，C12→P1S，其余保留原值。 */
    fun mapModel(modelCode: String?): String? {
        if (modelCode.isNullOrBlank()) {
            return null
        }

        val code = modelCode.trim()
        return MODEL_MAP[code.lowercase()] ?: code
    }

    /**
     * 把一条原始报文转成发现结果；不是拓竹设备、或是本机发出的 M-SEARCH 回环时返回 null。
     */
    fun toDevice(payload: String?, sourceIp: String?): DiscoveredDevice? =
        toDevice(parse(payload), sourceIp)

    /** 把已解析的报文转成发现结果。 */
    fun toDevice(packet: SsdpPacket, sourceIp: String?): DiscoveredDevice? {
        // 过滤自己发出的 M-SEARCH 组播回环
        if (packet.isSearchRequest || packet.headers.isEmpty()) {
            return null
        }

        if (!isBambuDevice(packet.headers)) {
            return null
        }

        val modelCode = header(packet.headers, "devmodel.bambu.com")
        val name = header(packet.headers, "devname.bambu.com")
        val connectMode = header(packet.headers, "devconnect.bambu.com")

        return DiscoveredDevice(
            ip = extractIp(packet.headers, sourceIp),
            brand = Brands.BAMBU,
            model = mapModel(modelCode),
            serial = extractSerial(packet.headers),
            hostname = if (name.isNullOrBlank()) null else name.trim(),
            connectionMode = if (connectMode.isNullOrBlank()) null else connectMode.trim().lowercase(),
            source = "ssdp",
        )
    }

    /** 构造 M-SEARCH 请求报文（以空行结尾，与 C# 版字节一致）。 */
    fun buildSearchPacket(targetPort: Int, searchTarget: String = SEARCH_TARGET): ByteArray {
        val text = listOf(
            "M-SEARCH * HTTP/1.1",
            "HOST: $MULTICAST_ADDRESS:$targetPort",
            "MAN: \"ssdp:discover\"",
            "MX: 3",
            "ST: $searchTarget",
            "",
            "",
        ).joinToString("\r\n")

        return text.toByteArray(Charsets.US_ASCII)
    }
}
