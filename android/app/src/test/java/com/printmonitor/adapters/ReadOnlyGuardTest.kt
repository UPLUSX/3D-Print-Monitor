// 对应 C# tests/PrintMonitor.Adapters.Tests/ReadOnlyGuardTests.cs（含 AdapterFactoryTests）。
// 差异：C# 抛 InvalidOperationException，Kotlin 对应 IllegalStateException；
// C# 的 NotSupportedException / ArgumentException 分别对应 UnsupportedOperationException / IllegalArgumentException。
package com.printmonitor.adapters

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ReadOnlyGuardTest {

    @Test
    fun `允许_pushall`() {
        ReadOnlyGuard.ensureBambuPayload(ReadOnlyGuard.BambuPushAll)
    }

    @Test
    fun `允许_pushing_start`() {
        ReadOnlyGuard.ensureBambuPayload(ReadOnlyGuard.BambuPushingStart)
    }

    @Test
    fun `拒绝拓竹白名单以外的报文`() {
        val payloads = listOf(
            """{"print":{"command":"pause"}}""",
            """{"pushing":{"command":"pause"}}""",
            """{"pushing":{"command":"stop","sequence_id":"0"}}""",
            """{"system":{"command":"led","mode":"on"}}""",
            """{"pushing":{"command":"pushall","version":1},"print":{"command":"stop"}}""",
            """{"pushing":{"command":"pushall","sequence_id":"0","extra":"x"}}""",
            "不是 JSON",
        )
        for (payload in payloads) {
            val error = assertThrows(IllegalStateException::class.java) {
                ReadOnlyGuard.ensureBambuPayload(payload)
            }
            assertTrue(
                "应命中只读闸门: $payload",
                error.message!!.startsWith("只读保护：拒绝发送未列入白名单的报文（"),
            )
        }
    }

    @Test
    fun `允许创想心跳与_ok`() {
        ReadOnlyGuard.ensureCrealityPayload(ReadOnlyGuard.crealityHeartbeat())
        ReadOnlyGuard.ensureCrealityPayload(ReadOnlyGuard.crealityHeartbeat(Instant.now()))
        ReadOnlyGuard.ensureCrealityPayload(ReadOnlyGuard.CrealityOk)
    }

    @Test
    fun `拒绝创想白名单以外的报文`() {
        val payloads = listOf(
            """{"ModeCode":"pause","msg":"x"}""",
            """{"ModeCode":"stop"}""",
            """{"cmd":"gcode","data":"M104 S0"}""",
            """{"ModeCode":"heart_beat","msg":"x","extra":1}""",
            "ok!",
        )
        for (payload in payloads) {
            assertThrows(IllegalStateException::class.java) {
                ReadOnlyGuard.ensureCrealityPayload(payload)
            }
        }
    }

    @Test
    fun `创想心跳时间格式为本地时钟加字面_Z`() {
        val heartbeat = ReadOnlyGuard.crealityHeartbeat(Instant.ofEpochSecond(1_797_094_000L))
        // 沿用 C# DateTimeOffset.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")：本地时钟 + 字面 Z。
        assertTrue(
            "实际=$heartbeat",
            Regex("""^\{"ModeCode":"heart_beat","msg":"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z"\}$""")
                .matches(heartbeat),
        )
        ReadOnlyGuard.ensureCrealityPayload(heartbeat)
    }

    @Test
    fun `允许_Moonraker_订阅`() {
        ReadOnlyGuard.ensureMoonrakerPayload(ReadOnlyGuard.MoonrakerSubscribe)
        // C# 白名单只校验顶层键与 method，params 内容不限（保持同样语义）。
        ReadOnlyGuard.ensureMoonrakerPayload("""{"method":"printer.objects.subscribe","params":{}}""")
    }

    @Test
    fun `拒绝_Moonraker_白名单以外的报文`() {
        val payloads = listOf(
            """{"jsonrpc":"2.0","method":"printer.print.pause","params":{},"id":2}""",
            """{"jsonrpc":"2.0","method":"printer.gcode.script","params":{"script":"M104 S0"},"id":2}""",
            """{"jsonrpc":"2.0","method":"printer.objects.subscribe","params":{},"id":1,"extra":1}""",
        )
        for (payload in payloads) {
            assertThrows(IllegalStateException::class.java) {
                ReadOnlyGuard.ensureMoonrakerPayload(payload)
            }
        }
    }
}

class DefaultAdapterFactoryTest {

    private fun make(brand: String) = Device(
        id = "AA:BB:CC:DD:EE:FF",
        brand = brand,
        host = "192.168.88.10",
        serial = "0300AA000000001",
    )

    @Test
    fun `按品牌创建对应适配器`() {
        assertTrue(DefaultAdapterFactory.createAdapter(make(Brands.BAMBU), "12345678") is BambuMqttAdapter)
        assertTrue(DefaultAdapterFactory.createAdapter(make(Brands.CREALITY), null) is CrealityWsAdapter)
        assertTrue(DefaultAdapterFactory.createAdapter(make(Brands.SNAPMAKER), null) is MoonrakerAdapter)
    }

    @Test
    fun `拓竹缺少访问码时抛异常`() {
        assertThrows(IllegalArgumentException::class.java) {
            DefaultAdapterFactory.createAdapter(make(Brands.BAMBU), null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DefaultAdapterFactory.createAdapter(make(Brands.BAMBU), "   ")
        }
    }

    @Test
    fun `未知品牌抛异常`() {
        val error = assertThrows(UnsupportedOperationException::class.java) {
            DefaultAdapterFactory.createAdapter(make("prusa"), null)
        }
        assertEquals("不支持的品牌：prusa", error.message)
    }

    @Test
    fun `品牌大小写与空白不敏感`() {
        assertTrue(DefaultAdapterFactory.createAdapter(make("  BAMBU "), "12345678") is BambuMqttAdapter)
        assertTrue(DefaultAdapterFactory.createAdapter(make("Creality"), null) is CrealityWsAdapter)
    }

    @Test
    fun `拓竹缺_Host_或_Serial_时抛异常`() {
        assertThrows(IllegalArgumentException::class.java) {
            DefaultAdapterFactory.createAdapter(
                Device(id = "AA:BB:CC:DD:EE:FF", brand = Brands.BAMBU, host = null, serial = "SERIAL"),
                "12345678",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            DefaultAdapterFactory.createAdapter(
                Device(id = "AA:BB:CC:DD:EE:FF", brand = Brands.BAMBU, host = "192.168.1.5", serial = null),
                "12345678",
            )
        }
    }
}
