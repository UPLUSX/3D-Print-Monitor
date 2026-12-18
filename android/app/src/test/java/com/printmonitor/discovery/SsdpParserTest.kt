// SSDP 报文解析与型号映射测试（对应 tests/PrintMonitor.Discovery.Tests/SsdpParserTests.cs）。
// 样本为真实抓包格式；纯 JVM 单元测试，不依赖 Android 运行时。
package com.printmonitor.discovery

import com.printmonitor.model.Brands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpParserTest {

    /** 真实 NOTIFY 广播样本（A1 mini，云模式）。 */
    private val notifyA1Mini =
        "NOTIFY * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "Server: UPnP/1.0\r\n" +
            "Location: 192.168.88.77\r\n" +
            "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
            "USN: 0300AA000000001\r\n" +
            "Cache-Control: max-age=1800\r\n" +
            "DevModel.bambu.com: N1\r\n" +
            "DevName.bambu.com: A1mini\r\n" +
            "DevSignal.bambu.com: -47\r\n" +
            "DevConnect.bambu.com: cloud\r\n" +
            "DevBind.bambu.com: occupied\r\n" +
            "DevSecLink.bambu.com: secure\r\n" +
            "DevVersion.bambu.com: 01.05.00.00\r\n" +
            "DevCap.bambu.com: 1\r\n\r\n"

    private val notifyA1 =
        "NOTIFY * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "Location: 192.168.88.102\r\n" +
            "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
            "USN: 03919D000000001\r\n" +
            "DevModel.bambu.com: N2S\r\n" +
            "DevName.bambu.com: A1-1\r\n" +
            "DevConnect.bambu.com: cloud\r\n\r\n"

    private val notifyP1S =
        "NOTIFY * HTTP/1.1\r\n" +
            "Location: 192.168.88.123\r\n" +
            "NT: urn:bambulab-com:device:3dprinter:1\r\n" +
            "USN: 01P00A000000002\r\n" +
            "DevModel.bambu.com: C12\r\n" +
            "DevName.bambu.com: P1-2\r\n" +
            "DevConnect.bambu.com: lan\r\n\r\n"

    @Test
    fun `解析真实报文_序列号型号连接模式都正确`() {
        val device = SsdpParser.toDevice(notifyA1Mini, "192.168.88.79")

        assertTrue(device != null)
        val d = device!!
        assertEquals("192.168.88.77", d.ip)
        assertEquals("0300AA000000001", d.serial)
        assertEquals("A1 mini", d.model)
        assertEquals("cloud", d.connectionMode)
        assertEquals(Brands.BAMBU, d.brand)
        assertEquals("A1mini", d.hostname)
        assertEquals("ssdp", d.source)
    }

    @Test
    fun `解析N2S与C12_型号映射正确`() {
        val a1 = SsdpParser.toDevice(notifyA1, "192.168.88.79")!!
        val p1s = SsdpParser.toDevice(notifyP1S, "192.168.88.79")!!

        assertEquals("A1", a1.model)
        assertEquals("03919D000000001", a1.serial)
        assertEquals("cloud", a1.connectionMode)

        assertEquals("P1S", p1s.model)
        assertEquals("01P00A000000002", p1s.serial)
        assertEquals("lan", p1s.connectionMode)
    }

    @Test
    fun `未知型号代码保留原值`() {
        assertEquals("X1C", SsdpParser.mapModel("X1C"))
        assertEquals("H2D", SsdpParser.mapModel("H2D"))
        // 型号代码大小写不敏感（对应 C# OrdinalIgnoreCase 的 ModelMap）
        assertEquals("A1 mini", SsdpParser.mapModel("n1"))
        assertNull(SsdpParser.mapModel(null))
        assertNull(SsdpParser.mapModel("  "))
    }

    @Test
    fun `本机发出的MSEARCH回环被过滤`() {
        val packet = SsdpParser.buildSearchPacket(1990)
        val text = String(packet, Charsets.US_ASCII)

        assertTrue(SsdpParser.parse(text).isSearchRequest)
        assertNull(SsdpParser.toDevice(text, "192.168.88.79"))
    }

    @Test
    fun `MSEARCH报文格式正确`() {
        val text = String(SsdpParser.buildSearchPacket(2021), Charsets.US_ASCII)
        assertEquals(
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:2021\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 3\r\n" +
                "ST: urn:bambulab-com:device:3dprinter:1\r\n\r\n",
            text,
        )
    }

    @Test
    fun `SSDP组播地址与端口符合契约`() {
        assertEquals("239.255.255.250", SsdpParser.MULTICAST_ADDRESS)
        assertEquals(listOf(1990, 2021), SsdpParser.PORTS)
        assertEquals("urn:bambulab-com:device:3dprinter:1", SsdpParser.SEARCH_TARGET)
    }

    @Test
    fun `非拓竹设备被忽略`() {
        val other =
            "NOTIFY * HTTP/1.1\r\n" +
                "Location: 192.168.88.50\r\n" +
                "NT: upnp:rootdevice\r\n" +
                "USN: uuid:12345678-1234-1234-1234-123456789012::upnp:rootdevice\r\n\r\n"

        assertNull(SsdpParser.toDevice(other, "192.168.88.50"))
    }

    @Test
    fun `Location缺失时回退到来源IP`() {
        val noLocation =
            "NOTIFY * HTTP/1.1\r\n" +
                "USN: 0300AA000000001\r\n" +
                "DevModel.bambu.com: N1\r\n\r\n"

        val device = SsdpParser.toDevice(noLocation, "192.168.88.135")
        assertEquals("192.168.88.135", device?.ip)
    }

    @Test
    fun `USN各种写法都能取出序列号`() {
        val cases = listOf(
            "uuid:0300AA000000001::urn:bambulab-com:device:3dprinter:1" to "0300AA000000001",
            "0300AA000000001::urn:bambulab-com:device:3dprinter:1" to "0300AA000000001",
            "0300AA000000001" to "0300AA000000001",
        )

        for ((usn, expected) in cases) {
            val headers = mapOf("usn" to usn)
            assertEquals("USN=$usn", expected, SsdpParser.extractSerial(headers))
        }
    }

    @Test
    fun `DevSerial优先于USN`() {
        val headers = mapOf(
            "devserial.bambu.com" to "ABC123",
            "usn" to "uuid:ZZZ::urn:bambulab-com:device:3dprinter:1",
        )

        assertEquals("ABC123", SsdpParser.extractSerial(headers))
    }

    @Test
    fun `头部键大小写不敏感`() {
        val mixedCase =
            "NOTIFY * HTTP/1.1\r\n" +
                "LOCATION: 192.168.88.124\r\n" +
                "usn: 01P00A000000001\r\n" +
                "DEVMODEL.BAMBU.COM: C12\r\n" +
                "DEVCONNECT.BAMBU.COM: CLOUD\r\n\r\n"

        val device = SsdpParser.toDevice(mixedCase, "192.168.88.79")
        assertEquals("192.168.88.124", device?.ip)
        assertEquals("P1S", device?.model)
        assertEquals("cloud", device?.connectionMode)
    }

    @Test
    fun `空报文返回null`() {
        assertNull(SsdpParser.toDevice("", "192.168.88.79"))
        assertNull(SsdpParser.toDevice("   \r\n", "192.168.88.79"))
    }

    @Test
    fun `首行直接是头部时仍能解析`() {
        // 个别设备不带状态行，首行就是 DevModel 头部（C# 版同样兼容）
        val headerOnly =
            "DevModel.bambu.com: N2S\r\n" +
                "USN: 03919D000000001\r\n" +
                "Location: 192.168.88.102\r\n\r\n"

        val device = SsdpParser.toDevice(headerOnly, "192.168.88.79")
        assertEquals("192.168.88.102", device?.ip)
        assertEquals("A1", device?.model)
        assertEquals("03919D000000001", device?.serial)
    }
}
