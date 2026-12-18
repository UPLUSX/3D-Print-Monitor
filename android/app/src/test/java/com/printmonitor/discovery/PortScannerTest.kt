// CIDR 展开与端口扫描测试（对应 tests/PrintMonitor.Discovery.Tests/DeviceMergerTests.cs 里的 PortScannerTests）。
package com.printmonitor.discovery

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortScannerTest {

    @Test
    fun `展开24位网段_254个主机`() {
        val hosts = PortScanner.enumerateHosts("192.168.88.0/24")
        assertEquals(254, hosts.size)
        assertEquals("192.168.88.1", hosts[0])
        assertEquals("192.168.88.254", hosts[hosts.size - 1])
        assertFalse(hosts.contains("192.168.88.0"))
        assertFalse(hosts.contains("192.168.88.255"))
    }

    @Test
    fun `非标准前缀_网络地址被正确归一`() {
        val hosts = PortScanner.enumerateHosts("192.168.88.130/26")
        assertEquals("192.168.88.129", hosts[0])
        assertEquals("192.168.88.190", hosts[hosts.size - 1])
        assertEquals(62, hosts.size)
    }

    @Test
    fun `单个IP视为32位`() {
        assertEquals(listOf("192.168.88.77"), PortScanner.enumerateHosts("192.168.88.77"))
    }

    @Test
    fun `非法网段返回空列表`() {
        val cases = listOf("", "   ", "not-an-ip", "192.168.88.0/33", "::1/64")
        for (cidr in cases) {
            assertTrue("cidr=$cidr", PortScanner.enumerateHosts(cidr).isEmpty())
        }
        assertTrue(PortScanner.enumerateHosts(null).isEmpty())
    }

    @Test
    fun `超过主机上限的网段被拒绝_Android资源保护`() {
        // C# 版无此上限；Android 上 /8 会生成上亿地址，直接 OOM，因此超过 MAX_HOSTS=4096 返回空。
        assertTrue(PortScanner.enumerateHosts("10.0.0.0/8").isEmpty())
        assertTrue(PortScanner.enumerateHosts("192.168.0.0/16").isEmpty())
        // /20 恰好 4094 台，允许
        assertEquals(4094, PortScanner.enumerateHosts("10.0.0.0/20").size)
    }

    @Test
    fun `扫描端口集合为8883_9999_7125`() {
        assertEquals(listOf(9999, 7125, 8883), PortScanner.PORTS)
        assertEquals(
            listOf(9999 to "creality", 7125 to "snapmaker", 8883 to "bambu"),
            PortScanner.BRAND_PORTS,
        )
    }

    @Test
    fun `并发上限与超时符合约定`() {
        assertEquals(200, PortScanner.MAX_CONCURRENCY)
        assertEquals(500L, PortScanner.CONNECT_TIMEOUT_MS)
    }

    @Test
    fun `IPv4解析严格且不做DNS`() {
        assertNotNull(PortScanner.parseIpv4("192.168.88.77"))
        // 允许前后空白（ResolveMac 会 trim）
        assertNotNull(PortScanner.parseIpv4(" 192.168.88.77 "))
        assertNull(PortScanner.parseIpv4("192.168.31"))
        assertNull(PortScanner.parseIpv4("192.168.88.256"))
        assertNull(PortScanner.parseIpv4("999.999.999.999"))
        assertNull(PortScanner.parseIpv4("not-an-ip"))
        assertNull(PortScanner.parseIpv4("::1"))
        assertNull(PortScanner.parseIpv4(null))
    }

    @Test
    fun `排序键按IPv4数值而非字符串`() {
        assertTrue(PortScanner.sortKey("192.168.88.77") < PortScanner.sortKey("192.168.88.102"))
        assertTrue(PortScanner.sortKey("192.168.88.218") < PortScanner.sortKey("192.168.89.1"))
        assertEquals(0L, PortScanner.sortKey("not-an-ip"))
    }

    @Test
    fun `探测不可达IP_返回未开放`() = runBlocking {
        // 192.0.2.0/24 是保留的文档网段，必然超时或失败
        assertFalse(PortScanner.probe("192.0.2.1", 9999, 300L))
        // 非法 IP 直接返回 false，不发网络请求
        assertFalse(PortScanner.probe("not-an-ip", 9999, 300L))
    }

    @Test
    fun `扫描非法网段_返回空结果`() = runBlocking {
        assertTrue(PortScanner.scan("not-a-cidr").isEmpty())
        assertTrue(PortScanner.scan(null).isEmpty())
        // 空端口列表也返回空
        assertTrue(PortScanner.scan("192.168.88.0/24", emptyList()).isEmpty())
    }
}
