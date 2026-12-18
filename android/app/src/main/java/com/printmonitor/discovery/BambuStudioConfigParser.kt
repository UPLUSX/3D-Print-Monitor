// Bambu Studio 配置解析：只提取 access_code 段，值不得出现在任何日志或异常里。
// 对应 C# 版 src/PrintMonitor.Discovery/BambuStudioConfigParser.cs（逐行对照）。
//
// ============================ Android 说明（重要） ============================
// C# 版读取的是 Windows 上的 %APPDATA%\BambuStudio\BambuStudio.conf，文件由桌面版 Bambu Studio 维护。
// Android 上：
//   1. 没有 %APPDATA%，也不存在这个配置文件；
//   2. 应用沙箱读不到其他应用（包括 Bambu Studio 手机版，如果有）的私有数据；
//   3. 因此 DefaultDiscoveryService.readBambuStudioAccessCodes() 直接返回空 Map，不抛异常。
// 访问码必须由用户在“添加设备”界面手动输入（或由未来的“导入配置文件”功能显式导入）。
// 这里保留纯解析函数（[parse] / [read]），供未来导入或单元测试使用；解析函数绝不记录访问码值。
// =============================================================================
package com.printmonitor.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.TreeMap

/** BambuStudio.conf 里 access_code 段的解析。 */
object BambuStudioConfigParser {
    // 精确匹配 "access_code": { ... }，前导负向断言避免误命中 "user_access_code"
    private val SECTION_REGEX = Regex(
        """(?<![A-Za-z0-9_])"access_code"\s*:\s*\{(?<body>[^{}]*)\}""",
    )

    private val ENTRY_REGEX = Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"")

    /**
     * 从配置文本里提取 序列号 -> 访问码。找不到该段时返回空字典。
     * 返回的 Map 对键大小写不敏感（与 C# 的 StringComparer.OrdinalIgnoreCase 一致）。
     * 空输入、非 JSON、结构不符都返回空字典，绝不抛异常，也不把访问码写进日志/异常。
     */
    fun parse(text: String?): Map<String, String> {
        val result = TreeMap<String, String>(java.lang.String.CASE_INSENSITIVE_ORDER)
        if (text.isNullOrBlank()) {
            return result
        }

        val section = SECTION_REGEX.find(text) ?: return result
        val body = section.groupValues[1]

        for (entry in ENTRY_REGEX.findAll(body)) {
            val key = entry.groupValues[1].trim()
            val value = entry.groupValues[2]
            if (key.isEmpty()) {
                continue
            }

            result[key] = value
        }

        return result
    }

    /**
     * 读取配置文件并解析；文件不存在、读不到或格式不对都返回空字典，绝不抛异常。
     * Android 上一般不会调用（没有默认路径）；保留给“导入配置文件”场景。
     */
    suspend fun read(path: String?): Map<String, String> = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) {
            return@withContext emptyMap()
        }

        try {
            val file = File(path)
            if (!file.isFile) {
                return@withContext emptyMap()
            }

            parse(file.readText())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 吞掉异常：配置读取失败不应影响主流程；也避免访问码随异常消息泄漏
            emptyMap()
        }
    }
}
