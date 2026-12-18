// ARP 表解析：把 IP 映射成大写带冒号的 MAC。
// 对应 C# 版 src/PrintMonitor.Discovery/ArpTableParser.cs（Windows: `arp -a` + GBK 解码）。
//
// ============================ Android 已知限制（重要） ============================
// 1. Android 10+ 对 /proc/net/arp 的读取做了限制（SELinux / hidepid 等），普通应用经常遇到
//    EACCES 或只能读到表头；`arp` 命令在 Android 上也基本不存在。因此本实现是“尽力读取”：
//        a) 先读 /proc/net/arp（Linux/Android 格式）；
//        b) 读不到或没有条目时，再尝试执行 `arp -a`（部分定制 ROM / 桌面环境可用）；
//        c) 两个来源都不可读时返回 null（表示“这台设备上读不到 ARP 表”，不是空表）。
//    读得到但没有可用条目时返回空 Map（调用方可以刷新后重试）。
// 2. 因此 MAC 解析在 Android 上可能失败（resolveMac 返回 null）。发现流程不能因为缺 MAC 就丢弃设备：
//    DeviceMerger 保留 IP/序列号/品牌等信息，最终由用户在添加设备时手动填写 MAC 或稍后重试。
//    绝不能把 IP 当作设备永久主键（IP 会变）。
// 3. Android 上不再需要 C# 版的 GBK（代码页 936）解码：/proc/net/arp 与 `arp -a` 的 IP/MAC 都是 ASCII；
//    [parse] 按 UTF-8 解码字节，非 ASCII 的中文列（如“动态”）不会影响正则匹配。
// =================================================================================
package com.printmonitor.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/** arp 表解析的纯函数集合；与 Android 平台相关的“尽力读取”在 [read] 里。 */
object ArpTableParser {
    /** Android/Linux 内核邻居表路径。 */
    const val PROC_NET_ARP_PATH = "/proc/net/arp"

    /** 兜底命令（`arp -a`）。Android 多数机型没有 arp 可执行文件，失败后返回 null。 */
    val ARP_COMMAND: List<String> = listOf("arp", "-a")

    private const val COMMAND_TIMEOUT_MS = 1_500L

    // 形如 "192.168.88.77    1c-db-d4-44-d5-fc    动态"（Windows arp -a / 英文系统 dynamic 均可）
    private val LINE_REGEX = Regex(
        """^\s*(\d{1,3}(?:\.\d{1,3}){3})\s+((?:[0-9A-Fa-f]{2}[-:]){5}[0-9A-Fa-f]{2})\b""",
    )

    private val IPV4_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    private val MAC_SEPARATOR_REGEX = Regex("[-:]+")

    /**
     * 解析 Windows / 桌面 `arp -a` 的文本输出，返回 IP -> 大写带冒号 MAC。
     * 空输入返回空字典；识别不了的行走忽略。
     */
    fun parse(text: String?): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        if (text.isNullOrBlank()) {
            return result
        }

        for (line in text.lineSequence()) {
            val match = LINE_REGEX.find(line) ?: continue
            val mac = normalize(match.groupValues[2]) ?: continue
            result[match.groupValues[1]] = mac
        }

        return result
    }

    /**
     * 解析 Android/Linux `/proc/net/arp` 的文本输出。
     *
     * 格式：`IP address  HW type  Flags  HW address  Mask  Device`
     * 例：`192.168.88.77  0x1  0x2  1c:db:d4:44:d5:fc  *  wlan0`
     * 未完成解析的条目（Flags 0x0 且 MAC 为 00:00:00:00:00:00）会被 [normalize] 过滤掉。
     */
    fun parseProcArp(text: String?): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        if (text.isNullOrBlank()) {
            return result
        }

        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("IP address")) {
                continue
            }

            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size < 4) {
                continue
            }

            val ip = parts[0]
            if (!IPV4_REGEX.matches(ip)) {
                continue
            }

            val mac = normalize(parts[3]) ?: continue
            result[ip] = mac
        }

        return result
    }

    /** 从已解析的表里查某个 IP 的 MAC；查不到或输入非法返回 null。 */
    fun lookup(table: Map<String, String>?, ip: String?): String? {
        if (table == null || ip.isNullOrBlank()) {
            return null
        }

        val key = ip.trim()
        table[key]?.let { return it }
        for ((k, v) in table) {
            if (k.equals(key, ignoreCase = true)) {
                return v
            }
        }
        return null
    }

    /** 归一化为大写带冒号格式；全 0 与全 F 的无效项、格式错误返回 null。 */
    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            return null
        }

        val parts = raw.trim().split(MAC_SEPARATOR_REGEX).filter { it.isNotEmpty() }
        if (parts.size != 6) {
            return null
        }

        val builder = StringBuilder(17)
        for (part in parts) {
            if (part.length != 2 || !part.all { isHexDigit(it) }) {
                return null
            }

            if (builder.isNotEmpty()) {
                builder.append(':')
            }
            builder.append(part.uppercase())
        }

        val mac = builder.toString()
        if (mac == "00:00:00:00:00:00" || mac == "FF:FF:FF:FF:FF:FF") {
            return null
        }

        return mac
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    /**
     * 按 UTF-8 解码原始字节后再解析（对应 C# 的 `Parse(byte[])`）。
     * Android 上不再有 GBK 控制台输出；Windows 中文 GBK 样本由单元测试以文本形式覆盖。
     */
    fun parse(raw: ByteArray?): Map<String, String> {
        if (raw == null || raw.isEmpty()) {
            return emptyMap()
        }
        return parse(String(raw, Charsets.UTF_8))
    }

    /**
     * 尽力读取本机 ARP 表：先 `/proc/net/arp`，再兜底 `arp -a`。
     *
     * @return 读到表（可能为空 Map，表示可读但暂无条目）；两个来源都不可读时返回 null。
     *         Android 10+ 多数设备会命中 null 分支，调用方必须容忍。
     */
    suspend fun read(): Map<String, String>? = withContext(Dispatchers.IO) {
        try {
            readFrom()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * [read] 的可测试实现：可指定 proc 路径与兜底命令。
     *
     * 返回 null 的条件：proc 文件读不到/不可读，并且兜底命令也不存在或执行失败。
     * 只要某一个来源能正常读取（即使结果为空），就返回 Map（可能为空）。
     */
    internal fun readFrom(
        procPath: String = PROC_NET_ARP_PATH,
        command: List<String> = ARP_COMMAND,
    ): Map<String, String>? {
        var readable = false

        val procText = try {
            File(procPath).readText()
        } catch (e: Exception) {
            null
        }
        if (procText != null) {
            readable = true
            val fromProc = parseProcArp(procText)
            if (fromProc.isNotEmpty()) {
                return fromProc
            }
        }

        if (command.isNotEmpty()) {
            val output = runCommand(command)
            if (output != null) {
                readable = true
                val fromArp = parse(output)
                if (fromArp.isNotEmpty()) {
                    return fromArp
                }
            }
        }

        return if (readable) emptyMap() else null
    }

    /** 执行兜底命令并取输出；进程不存在、超时、非 0 退出都返回 null，绝不抛异常。 */
    private fun runCommand(command: List<String>): String? {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return null
        }

        try {
            if (!process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return null
            }
            if (process.exitValue() != 0) {
                return null
            }
            return process.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            runCatching { process.destroyForcibly() }
            return null
        }
    }
}
