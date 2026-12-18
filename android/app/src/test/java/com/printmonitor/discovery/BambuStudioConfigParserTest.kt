// BambuStudio.conf 里 access_code 段的解析测试（对应 tests/PrintMonitor.Discovery.Tests/BambuStudioConfigParserTests.cs）。
// 样本里的访问码全是假的。
// 注意：Android 上没有 Bambu Studio 配置文件，DefaultDiscoveryService.readBambuStudioAccessCodes() 恒返回空 Map；
// 这里只测试保留的纯解析函数（未来“导入配置文件”或测试用）。
package com.printmonitor.discovery

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BambuStudioConfigParserTest {

    private val sample = """
{
    "C12": {
        "bed_leveling": "on"
    },
    "access_code": {
        "01P00A000000001": "00000001",
        "01P00A000000002": "00000002",
        "0300AA000000001": "00000003",
        "03900D000000001": "00000004",
        "03919D000000001": "00000005"
    },
    "ams_filament_ids": {
        "01P00A000000001": "GFG99,GFG99,"
    },
    "app": {
        "language": "zh_CN"
    },
    "user_access_code": {
        "01P00A000000001": "99999999"
    }
}
# MD5 checksum 0123456789ABCDEF0123456789ABCDEF
""".trimIndent()

    @Test
    fun `解析access_code段_序列号与访问码对应正确`() {
        val codes = BambuStudioConfigParser.parse(sample)

        assertEquals(5, codes.size)
        assertEquals("00000001", codes["01P00A000000001"])
        assertEquals("00000002", codes["01P00A000000002"])
        assertEquals("00000003", codes["0300AA000000001"])
        assertEquals("00000004", codes["03900D000000001"])
        assertEquals("00000005", codes["03919D000000001"])
    }

    @Test
    fun `不会误命中user_access_code段`() {
        val codes = BambuStudioConfigParser.parse(sample)
        assertFalse(codes.containsValue("99999999"))
    }

    @Test
    fun `没有access_code段时返回空字典`() {
        val codes = BambuStudioConfigParser.parse("""{ "app": { "language": "zh_CN" } }""")
        assertTrue(codes.isEmpty())
    }

    @Test
    fun `异常输入不抛异常并返回空字典`() {
        val cases = listOf(
            "",
            "   ",
            "not json at all",
            "\"access_code\": \"oops\"",
            "\"user_access_code\": { \"A\": \"B\" }",
        )
        for (text in cases) {
            assertTrue("text=$text", BambuStudioConfigParser.parse(text).isEmpty())
        }
        assertTrue(BambuStudioConfigParser.parse(null).isEmpty())
    }

    @Test
    fun `序列号键大小写不敏感`() {
        val codes = BambuStudioConfigParser.parse(sample)
        assertEquals("00000003", codes["0300aa000000001"])
    }

    @Test
    fun `文件不存在返回空字典且不抛异常`() = runBlocking {
        val path = File(
            System.getProperty("java.io.tmpdir") ?: "/tmp",
            "pm-no-such-${System.nanoTime()}.conf",
        ).absolutePath
        assertTrue(BambuStudioConfigParser.read(path).isEmpty())
        assertTrue(BambuStudioConfigParser.read(null).isEmpty())
        assertTrue(BambuStudioConfigParser.read("   ").isEmpty())
    }

    @Test
    fun `读取真实格式文件`() = runBlocking {
        val file = File.createTempFile("pm-studio-", ".conf")
        try {
            file.writeText(sample)
            val codes = BambuStudioConfigParser.read(file.absolutePath)
            assertEquals(5, codes.size)
            assertEquals("00000005", codes["03919D000000001"])
        } finally {
            file.delete()
        }
    }

    @Test
    fun `路径为目录时不抛异常`() = runBlocking {
        val dir = System.getProperty("java.io.tmpdir") ?: "/tmp"
        assertTrue(BambuStudioConfigParser.read(dir).isEmpty())
    }
}
