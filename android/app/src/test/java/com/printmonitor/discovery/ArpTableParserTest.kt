// ARP 表解析测试（对应 tests/PrintMonitor.Discovery.Tests/ArpTableParserTests.cs）。
// 覆盖：Windows arp -a 文本、Android /proc/net/arp 格式、MAC 归一化、以及 Android 上“尽力读取”的 null 语义。
package com.printmonitor.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ArpTableParserTest {

    private val chineseArpText = """
接口: 192.168.88.79 --- 0xa
  Internet 地址         物理地址              类型
  192.168.88.1          a4-39-b3-c8-e7-a0     动态
  192.168.88.77         1c-db-d4-44-d5-fc     动态
  192.168.88.95         40-d9-5a-7c-47-a8     动态
  192.168.88.102        94-a9-90-2c-32-3c     动态
  192.168.88.123        44-bd-8d-fc-14-0c     动态
  192.168.88.124        9c-13-9e-25-b8-a0     动态
  192.168.88.135        20-6e-f1-92-51-ec     动态
  192.168.88.218        b8-41-d9-fa-ea-b7     动态
  192.168.88.255        ff-ff-ff-ff-ff-ff     静态

接口: 100.69.233.112 --- 0x21
  Internet 地址         物理地址              类型
  198.51.100.87                                动态
""".trimIndent()

    /** Android 10 之前可读的 /proc/net/arp 典型内容；最后一行是未完成解析（Flags 0x0）的条目。 */
    private val procNetArpSample = """
IP address       HW type     Flags       HW address            Mask     Device
192.168.88.77    0x1         0x2         1c:db:d4:44:d5:fc     *        wlan0
192.168.88.102   0x1         0x81        94:a9:90:2c:32:3c     *        wlan0
192.168.88.135   0x1         0x0         00:00:00:00:00:00     *        wlan0
""".trimIndent()

    @Test
    fun `解析中文arp文本_能正确取出MAC`() {
        val table = ArpTableParser.parse(chineseArpText)

        assertEquals("1C:DB:D4:44:D5:FC", ArpTableParser.lookup(table, "192.168.88.77"))
        assertEquals("40:D9:5A:7C:47:A8", ArpTableParser.lookup(table, "192.168.88.95"))
        assertEquals("94:A9:90:2C:32:3C", ArpTableParser.lookup(table, "192.168.88.102"))
        assertEquals("44:BD:8D:FC:14:0C", ArpTableParser.lookup(table, "192.168.88.123"))
        assertEquals("9C:13:9E:25:B8:A0", ArpTableParser.lookup(table, "192.168.88.124"))
        assertEquals("20:6E:F1:92:51:EC", ArpTableParser.lookup(table, "192.168.88.135"))
        assertEquals("B8:41:D9:FA:EA:B7", ArpTableParser.lookup(table, "192.168.88.218"))
    }

    @Test
    fun `解析Android_proc_net_arp格式`() {
        val table = ArpTableParser.parseProcArp(procNetArpSample)

        assertEquals("1C:DB:D4:44:D5:FC", ArpTableParser.lookup(table, "192.168.88.77"))
        assertEquals("94:A9:90:2C:32:3C", ArpTableParser.lookup(table, "192.168.88.102"))
        // Flags 0x0 + 全 0 MAC 的未完成条目应被忽略
        assertNull(ArpTableParser.lookup(table, "192.168.88.135"))
        assertEquals(2, table.size)
    }

    @Test
    fun `广播地址与缺失物理地址的条目被忽略`() {
        val table = ArpTableParser.parse(chineseArpText)

        assertTrue(!table.containsKey("192.168.88.255"))
        assertNull(ArpTableParser.lookup(table, "198.51.100.87"))
    }

    @Test
    fun `查不到返回null`() {
        val table = ArpTableParser.parse(chineseArpText)
        assertNull(ArpTableParser.lookup(table, "192.168.88.200"))
        assertNull(ArpTableParser.lookup(table, ""))
        assertNull(ArpTableParser.lookup(table, null))
        assertNull(ArpTableParser.lookup(null, "192.168.88.77"))
    }

    @Test
    fun `英文系统输出同样可解析`() {
        val english = """
Interface: 192.168.1.10 --- 0xc
  Internet Address      Physical Address      Type
  192.168.1.20          aa-bb-cc-dd-ee-ff     dynamic
""".trimIndent()
        val table = ArpTableParser.parse(english)
        assertEquals("AA:BB:CC:DD:EE:FF", ArpTableParser.lookup(table, "192.168.1.20"))
    }

    @Test
    fun `MAC归一化为大写带冒号`() {
        val cases = listOf<Pair<String, String?>>(
            "aa-bb-cc-dd-ee-ff" to "AA:BB:CC:DD:EE:FF",
            "AA:BB:CC:DD:EE:FF" to "AA:BB:CC:DD:EE:FF",
            "00-00-00-00-00-00" to null,
            "ff-ff-ff-ff-ff-ff" to null,
            "aa-bb-cc" to null,
            "zz-bb-cc-dd-ee-ff" to null,
            "" to null,
        )

        for ((raw, expected) in cases) {
            assertEquals("raw=$raw", expected, ArpTableParser.normalize(raw))
        }
    }

    @Test
    fun `空输入返回空字典`() {
        assertTrue(ArpTableParser.parse(ByteArray(0)).isEmpty())
        assertTrue(ArpTableParser.parse("").isEmpty())
        assertTrue(ArpTableParser.parse(null as String?).isEmpty())
        assertTrue(ArpTableParser.parseProcArp("").isEmpty())
        assertTrue(ArpTableParser.parseProcArp(null).isEmpty())
    }

    @Test
    fun `字节重载按UTF8解析`() {
        val table = ArpTableParser.parse(chineseArpText.toByteArray(Charsets.UTF_8))
        assertEquals("1C:DB:D4:44:D5:FC", ArpTableParser.lookup(table, "192.168.88.77"))
    }

    // ------------------------------------------------------------------
    // “尽力读取”语义（Android 已知限制）：失败返回 null，可读但空返回空 Map
    // ------------------------------------------------------------------

    @Test
    fun `proc可读时返回解析结果`() {
        val file = File.createTempFile("pm-arp-", ".txt")
        try {
            file.writeText(procNetArpSample)
            val table = ArpTableParser.readFrom(procPath = file.absolutePath, command = emptyList())

            assertNotNull(table)
            assertEquals("1C:DB:D4:44:D5:FC", ArpTableParser.lookup(table, "192.168.88.77"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `proc可读但只有表头时返回空Map而不是null`() {
        val file = File.createTempFile("pm-arp-", ".txt")
        try {
            file.writeText("IP address       HW type     Flags       HW address            Mask     Device\n")
            val table = ArpTableParser.readFrom(procPath = file.absolutePath, command = emptyList())

            assertNotNull(table)
            assertTrue(table!!.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `两个来源都不可读时返回null`() {
        val missing = File(System.getProperty("java.io.tmpdir") ?: "/tmp", "pm-no-such-arp-${System.nanoTime()}.txt")

        // 没有 arp 命令（或命令不存在）：文件不存在 + 空命令
        assertNull(ArpTableParser.readFrom(procPath = missing.absolutePath, command = emptyList()))
        // 文件不存在 + 不存在的可执行文件：模拟 Android 上没有 arp 命令
        assertNull(
            ArpTableParser.readFrom(
                procPath = missing.absolutePath,
                command = listOf("pm-no-such-arp-binary-xyz"),
            ),
        )
    }
}
