// 心跳 / 退避 / 协议工具 / 离线队列持久化的纯逻辑测试（合成时间，不 sleep）。
package com.printmonitor.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SyncTimingTest {

    @Test
    fun `心跳_20秒未回pong记一次失败_约40秒两次失败_60秒断开`() {
        val monitor = HeartbeatMonitor()

        monitor.onConnected(now = 0)
        // 连接后立即发第一个 ping。
        assertTrue(monitor.shouldPing(0))
        monitor.onPingSent(0)

        // 19.999s：尚未超时。
        assertFalse(monitor.consumePingTimeout(19_999))
        assertFalse(monitor.shouldDisconnect(19_999))

        // 20s：第 1 次心跳失败（每个 ping 只计一次）。
        assertTrue(monitor.consumePingTimeout(20_000))
        assertFalse(monitor.consumePingTimeout(20_000))
        assertFalse(monitor.shouldDisconnect(20_000))
        // 立刻发下一个 ping。
        assertTrue(monitor.shouldPing(20_000))
        monitor.onPingSent(20_000)

        // 40s：第 2 次心跳失败（§9 切直连阈值）。
        assertFalse(monitor.consumePingTimeout(39_999))
        assertTrue(monitor.consumePingTimeout(40_000))
        monitor.onPingSent(40_000)

        // 59.999s 仍不断开；60s 无 pong → 断开（§6）。
        assertFalse(monitor.shouldDisconnect(59_999))
        assertTrue(monitor.shouldDisconnect(60_000))
    }

    @Test
    fun `收到pong会刷新存活时间并清除挂起`() {
        val monitor = HeartbeatMonitor()
        monitor.onConnected(0)
        monitor.onPingSent(0)

        monitor.onPong(15_000)
        // 原 ping 已被 pong 应答：不再算超时。
        assertFalse(monitor.consumePingTimeout(20_000))
        // 下次 ping 仍按上次 ping 时间（0s）起算 20s。
        assertFalse(monitor.shouldPing(19_999))
        assertTrue(monitor.shouldPing(20_000))
        // 存活基准也刷新了：60s 从 15s 起算。
        assertFalse(monitor.shouldDisconnect(60_000))
        assertTrue(monitor.shouldDisconnect(75_000))
    }

    @Test
    fun `退避重连_1到2到4到上限30秒`() {
        assertEquals(1_000L, ReconnectBackoff.delayMs(0))
        assertEquals(2_000L, ReconnectBackoff.delayMs(1))
        assertEquals(4_000L, ReconnectBackoff.delayMs(2))
        assertEquals(8_000L, ReconnectBackoff.delayMs(3))
        assertEquals(16_000L, ReconnectBackoff.delayMs(4))
        assertEquals(30_000L, ReconnectBackoff.delayMs(5))
        assertEquals(30_000L, ReconnectBackoff.delayMs(6))
        assertEquals(30_000L, ReconnectBackoff.delayMs(100))
    }

    @Test
    fun `协议路径与WebSocket事件解析`() {
        assertEquals("/pair", SyncProtocol.PAIR_PATH)
        assertEquals("/snapshot", SyncProtocol.SNAPSHOT_PATH)
        assertEquals("/alerts/sync", SyncProtocol.ALERTS_SYNC_PATH)
        assertEquals("/ws", SyncProtocol.WS_PATH)
        assertEquals("/alerts/abc-123/ack", SyncProtocol.ackPath("abc-123"))
        assertEquals("/alerts/a%2Fb/ack", SyncProtocol.ackPath("a/b"))
        assertEquals("http://192.168.1.10:8765/snapshot", SyncProtocol.httpUrl("192.168.1.10", 8765, SyncProtocol.SNAPSHOT_PATH))
        assertEquals("ws://192.168.1.10:8765/ws", SyncProtocol.webSocketUrl("192.168.1.10", 8765))

        // §2 auth 帧 / §6 ping 帧。
        assertEquals("""{"type":"auth","token":"t-123"}""", authFrame("t-123"))
        assertEquals("""{"type":"ping"}""", pingFrame())

        // §6 服务端事件 + 与 PC 端对齐的 snapshot / accessCodes 帧。
        val snapshot = parseWsEvent(
            """{"type":"snapshot","protocolVersion":1,"generatedAt":"2026-12-15T12:00:00Z","devices":[],"accessCodes":{"AA:BB":"secret"},"alerts":[]}""",
        )
        assertTrue(snapshot is PcWsEvent.Snapshot)
        assertEquals("secret", (snapshot as PcWsEvent.Snapshot).snapshot.accessCodes["AA:BB"])

        val device = parseWsEvent(
            """{"type":"device.state","device":{"id":"AA:BB:CC:DD:EE:FF","brand":"bambu","displayName":"书房 P1S","state":"Printing","progressPercent":45.2}}""",
        )
        assertTrue(device is PcWsEvent.DeviceState)
        assertEquals("Printing", (device as PcWsEvent.DeviceState).device.state)

        val raised = parseWsEvent(
            """{"type":"alert.raised","alert":{"alertId":"c1","deviceId":"AA:BB","kind":"Offline","title":"设备离线","detail":"书房 P1S · 连接超时","acknowledged":false}}""",
        )
        assertTrue(raised is PcWsEvent.AlertRaised)
        assertEquals("c1", (raised as PcWsEvent.AlertRaised).alert.alertId)
        assertFalse(raised.alert.acknowledged)

        val acked = parseWsEvent(
            """{"type":"alert.acked","alertId":"c1","acknowledgedBy":"pc","acknowledgedAt":"2026-12-15T12:00:01Z"}""",
        )
        assertTrue(acked is PcWsEvent.AlertAcked)
        assertEquals("pc", (acked as PcWsEvent.AlertAcked).acknowledgedBy)

        val removed = parseWsEvent("""{"type":"device.removed","deviceId":"AA:BB"}""")
        assertTrue(removed is PcWsEvent.DeviceRemoved)

        val codes = parseWsEvent("""{"type":"accessCodes","accessCodes":{"AA:BB":"secret"}}""")
        assertTrue(codes is PcWsEvent.AccessCodes)

        assertEquals(PcWsEvent.PcShutdown, parseWsEvent("""{"type":"pc.shutdown"}"""))
        assertEquals(PcWsEvent.Pong, parseWsEvent("""{"type":"pong"}"""))
        assertTrue(parseWsEvent("""{"type":"future.event","x":1}""") is PcWsEvent.Unknown)
        // 坏报文不抛异常，也不回显原文。
        assertTrue(parseWsEvent("not-json") is PcWsEvent.Unknown)
        assertTrue(parseWsEvent("""{"type":"alert.raised","alert":"oops"}""") is PcWsEvent.Unknown)
    }

    @Test
    fun `ISO时间统一为秒精度UTC`() {
        val instant = Instant.parse("2026-12-15T11:59:00.987Z")
        assertEquals("2026-12-15T11:59:00Z", SyncTime.format(instant))
        assertEquals(Instant.parse("2026-12-15T11:59:00Z"), SyncTime.parse("2026-12-15T11:59:00Z"))
        assertNull(SyncTime.parse(""))
        assertNull(SyncTime.parse("not-a-time"))
    }

    @Test
    fun `配对会话toString不泄露令牌`() {
        val session = PcSyncSession(pcHost = "192.168.1.10", token = "super-secret-token", deviceId = "dev-1", pcName = "书房电脑")
        val text = session.toString()
        assertFalse(text.contains("super-secret-token"))
        assertTrue(text.contains("<redacted>"))
    }

    @Test
    fun `离线已读队列落盘与重读_损坏文件按空处理`() = runBlocking {
        val dir = Files.createTempDirectory("sync-ack-queue").toFile()
        try {
            val file = File(dir, "sync_pending_acks.json")
            val store = JsonPendingAckStore(file)
            val t1 = Instant.parse("2026-12-15T11:59:00Z")
            val t2 = Instant.parse("2026-12-15T11:58:30Z")
            store.save(listOf(PendingAck("a1", t1), PendingAck("a2", t2)))

            val loaded = store.load()
            assertEquals(listOf("a1", "a2"), loaded.map { it.alertId })
            assertEquals(t1, loaded[0].ackedAt)
            assertEquals(t2, loaded[1].ackedAt)
            // 落盘内容只有 alertId 与 ackedAt，不含其他敏感信息。
            val text = file.readText(Charsets.UTF_8)
            assertTrue(text.contains("\"alertId\":\"a1\""))
            assertTrue(text.contains("2026-12-15T11:59:00Z"))

            // 重复 alertId 保留更早的确认时间（§5 取较早者）。
            store.save(listOf(PendingAck("a1", t2), PendingAck("a1", t1)))
            assertEquals(t2, store.load().single().ackedAt)

            // 损坏文件：备份为 .bak 并按空队列处理，不抛异常。
            file.writeText("{broken", Charsets.UTF_8)
            assertTrue(store.load().isEmpty())
            assertTrue(File(file.path + ".bak").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `内存队列实现`() = runBlocking {
        val store = InMemoryPendingAckStore(listOf(PendingAck("x", Instant.EPOCH)))
        assertNotNull(store.load().firstOrNull())
        store.save(emptyList())
        assertTrue(store.load().isEmpty())
    }
}
