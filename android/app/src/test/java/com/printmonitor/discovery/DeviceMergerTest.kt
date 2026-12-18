// 端口扫描与结果合并测试（对应 tests/PrintMonitor.Discovery.Tests/DeviceMergerTests.cs）。
package com.printmonitor.discovery

import com.printmonitor.model.Brands
import com.printmonitor.model.DiscoveredDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceMergerTest {

    private fun bambu(ip: String, model: String? = "A1 mini"): DiscoveredDevice = DiscoveredDevice(
        ip = ip,
        brand = Brands.BAMBU,
        model = model,
        serial = "SN-$ip",
        hostname = "printer",
        connectionMode = "cloud",
        source = "ssdp",
    )

    @Test
    fun `同一IP的SSDP与扫描结果合并成一条_SSDP优先`() {
        val ssdp = listOf(bambu("192.168.88.77"))
        val hits = listOf(PortScanHit(ip = "192.168.88.77", port = 8883))

        val merged = DeviceMerger.merge(ssdp, hits)

        assertEquals(1, merged.size)
        val d = merged[0]
        assertEquals("192.168.88.77", d.ip)
        assertEquals(Brands.BAMBU, d.brand)
        assertEquals("A1 mini", d.model)
        assertEquals("SN-192.168.88.77", d.serial)
        assertEquals("cloud", d.connectionMode)
        assertEquals(8883, d.port)
        assertEquals("ssdp", d.source)
    }

    @Test
    fun `只有扫描结果时按端口推断品牌`() {
        val hits = listOf(
            PortScanHit(ip = "192.168.88.218", port = 9999),
            PortScanHit(ip = "192.168.88.218", port = 7125),
            PortScanHit(ip = "192.168.88.95", port = 7125),
            PortScanHit(ip = "192.168.88.95", port = 8883),
        )

        val merged = DeviceMerger.merge(emptyList(), hits)

        assertEquals(2, merged.size)

        val creality = merged.single { it.ip == "192.168.88.218" }
        assertEquals(Brands.CREALITY, creality.brand)
        assertEquals(9999, creality.port)
        assertEquals("portscan", creality.source)

        val snapmaker = merged.single { it.ip == "192.168.88.95" }
        assertEquals(Brands.SNAPMAKER, snapmaker.brand)
        assertEquals(7125, snapmaker.port)
    }

    @Test
    fun `创想优先于快造优先于拓竹`() {
        assertEquals(Pair(Brands.CREALITY, 9999), DeviceMerger.inferBrand(listOf(8883, 7125, 9999)))
        assertEquals(Pair(Brands.SNAPMAKER, 7125), DeviceMerger.inferBrand(listOf(8883, 7125)))
        assertEquals(Pair(Brands.BAMBU, 8883), DeviceMerger.inferBrand(listOf(8883)))
        assertNull(DeviceMerger.inferBrand(emptyList()))
        assertNull(DeviceMerger.inferBrand(listOf(22)))
        assertNull(DeviceMerger.inferBrand(null))
    }

    @Test
    fun `SSDP品牌不被端口推断覆盖`() {
        // 拓竹 SSDP 设备同时开了 7125，仍应识别为拓竹并优先选 8883
        val ssdp = listOf(bambu("192.168.88.102", "A1"))
        val hits = listOf(
            PortScanHit(ip = "192.168.88.102", port = 7125),
            PortScanHit(ip = "192.168.88.102", port = 8883),
        )

        val merged = DeviceMerger.merge(ssdp, hits)
        assertEquals(1, merged.size)
        assertEquals(Brands.BAMBU, merged[0].brand)
        assertEquals(8883, merged[0].port)
    }

    @Test
    fun `云模式拓竹未开8883时端口为空`() {
        val merged = DeviceMerger.merge(listOf(bambu("192.168.88.77")), emptyList())
        assertEquals(1, merged.size)
        assertNull(merged[0].port)
        assertEquals("ssdp", merged[0].source)
    }

    @Test
    fun `同一IP多条SSDP报文补全缺失字段`() {
        val first = DiscoveredDevice(ip = "192.168.88.135", brand = Brands.BAMBU, source = "ssdp")
        val second = DiscoveredDevice(
            ip = "192.168.88.135",
            brand = Brands.BAMBU,
            model = "A1",
            serial = "03900D000000001",
            connectionMode = "cloud",
            source = "ssdp",
        )

        val merged = DeviceMerger.merge(listOf(first, second), emptyList())
        assertEquals(1, merged.size)
        val d = merged[0]
        assertEquals("A1", d.model)
        assertEquals("03900D000000001", d.serial)
        assertEquals("cloud", d.connectionMode)
    }

    @Test
    fun `结果按IP升序排列`() {
        val hits = listOf(
            PortScanHit(ip = "192.168.88.218", port = 9999),
            PortScanHit(ip = "192.168.88.77", port = 8883),
            PortScanHit(ip = "192.168.88.102", port = 8883),
        )

        val merged = DeviceMerger.merge(emptyList(), hits)
        assertEquals(
            listOf("192.168.88.77", "192.168.88.102", "192.168.88.218"),
            merged.map { it.ip },
        )
    }

    @Test
    fun `空输入返回空列表`() {
        assertTrue(DeviceMerger.merge(emptyList(), emptyList()).isEmpty())
        assertTrue(DeviceMerger.merge(null, null).isEmpty())
    }

    @Test
    fun `无IP的SSDP条目原样保留在末尾`() {
        val orphan = DiscoveredDevice(serial = "SN-ORPHAN", brand = Brands.BAMBU, source = "ssdp")
        val hits = listOf(PortScanHit(ip = "192.168.88.77", port = 8883))

        val merged = DeviceMerger.merge(listOf(orphan), hits)
        assertEquals(2, merged.size)
        assertEquals("192.168.88.77", merged[0].ip)
        assertEquals("SN-ORPHAN", merged[1].serial)
        assertNull(merged[1].ip)
    }

    // ------------------------------------------------------------------
    // Android 降级：ARP 读不到时 MAC 为 null，合并不能丢设备
    // ------------------------------------------------------------------

    @Test
    fun `MAC缺失时保留设备不丢弃`() {
        val ssdp = listOf(
            DiscoveredDevice(
                ip = "192.168.88.77",
                brand = Brands.BAMBU,
                model = "A1 mini",
                serial = "0300AA000000001",
                connectionMode = "cloud",
                source = "ssdp",
                mac = null, // Android 10+ 上 ARP 读不到时的典型结果
            ),
        )
        val hits = listOf(PortScanHit(ip = "192.168.88.77", port = 8883))

        val merged = DeviceMerger.merge(ssdp, hits)
        assertEquals(1, merged.size)
        val d = merged[0]
        assertNull(d.mac)
        assertEquals("192.168.88.77", d.ip)
        assertEquals("0300AA000000001", d.serial)
        assertEquals(8883, d.port)
    }

    @Test
    fun `combine能补全缺失MAC且不覆盖已有字段`() {
        val first = DiscoveredDevice(
            ip = "192.168.88.77",
            brand = Brands.BAMBU,
            model = "A1 mini",
            serial = null,
            mac = null,
        )
        val second = DiscoveredDevice(
            ip = "192.168.88.77",
            brand = Brands.CREALITY,
            model = "P1S",
            serial = "0300AA000000001",
            mac = "1C:DB:D4:44:D5:FC",
        )

        val combined = DeviceMerger.combine(first, second)
        assertEquals("1C:DB:D4:44:D5:FC", combined.mac)
        assertEquals("0300AA000000001", combined.serial)
        // 已有值不覆盖
        assertEquals(Brands.BAMBU, combined.brand)
        assertEquals("A1 mini", combined.model)
    }
}
