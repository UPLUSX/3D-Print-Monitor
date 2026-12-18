// §4 双端已读 / §5 离线补交 / §7 提示音：AlertSyncCoordinator 测试。
// 覆盖：ack 幂等（409 / 404 视为成功）、离线入队与重放、alert.acked 移除并停音、
// 新警报响铃（同 id 更新 / Recovered 不重复响）、快照对账、401 回调、通知确认。
package com.printmonitor.sync

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class AlertSyncCoordinatorTest {

    private val session = PcSyncSession(
        pcHost = "192.168.1.10",
        pcPort = 8765,
        token = "token-xyz",
        deviceId = "dev-1",
        pcName = "书房电脑",
    )
    private val ackTime: Instant = Instant.parse("2026-12-15T11:59:00Z")

    private fun alert(
        id: String,
        kind: String = SyncProtocol.ALERT_KIND_OFFLINE,
        title: String = "设备离线",
        detail: String = "书房 P1S · 连接超时",
        acknowledged: Boolean = false,
        createdAt: String = "2026-12-15T12:00:00Z",
    ): AlertDto = AlertDto(
        alertId = id,
        deviceId = "AA:BB:CC:DD:EE:FF",
        kind = kind,
        title = title,
        detail = detail,
        createdAt = createdAt,
        acknowledged = acknowledged,
    )

    private fun snapshot(vararg alerts: AlertDto): SnapshotDto = SnapshotDto(
        protocolVersion = 1,
        generatedAt = "2026-12-15T12:00:00Z",
        devices = emptyList(),
        accessCodes = emptyMap(),
        alerts = alerts.toList(),
    )

    // ———————————————————————— §7 提示音 ————————————————————————

    @Test
    fun `新警报响铃_同alertId更新不重复响_Recovered静默`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.load()

        // 新警报：加入列表 + 响铃。
        assertTrue(coordinator.onAlertRaised(alert("a1")))
        assertEquals(listOf("a1"), coordinator.alerts.value.map { it.alertId })
        assertEquals(listOf("a1"), notifier.shown.map { it.alertId })

        // 同 alertId 更新 detail：原地更新，不重复响铃。
        assertFalse(coordinator.onAlertRaised(alert("a1", detail = "书房 P1S · 连接超时（已补全）")))
        assertEquals(1, coordinator.alerts.value.size)
        assertEquals("书房 P1S · 连接超时（已补全）", coordinator.alerts.value.single().detail)
        assertEquals(1, notifier.shown.size)

        // 离线 → 已恢复（同 id，kind=Recovered）：原地更新，不新增、不响铃。
        assertFalse(
            coordinator.onAlertRaised(
                alert("a1", kind = SyncProtocol.ALERT_KIND_RECOVERED, title = "设备恢复在线"),
            )
        )
        assertEquals(1, coordinator.alerts.value.size)
        assertTrue(coordinator.alerts.value.single().isRecovered())
        assertEquals(1, notifier.shown.size)

        // 从未见过的 alertId 直接是 Recovered：静默加入（不响铃）。
        assertFalse(
            coordinator.onAlertRaised(
                alert("r1", kind = SyncProtocol.ALERT_KIND_RECOVERED, title = "设备恢复在线"),
            )
        )
        assertEquals(2, coordinator.alerts.value.size)
        assertEquals(1, notifier.shown.size)
    }

    @Test
    fun `收到alert_acked广播_移除警报并停止提示音`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        coordinator.onAlertRaised(alert("a2"))
        assertEquals(2, coordinator.alerts.value.size)

        coordinator.onAlertAcked("a1", SyncProtocol.ACK_SOURCE_PC)

        assertEquals(listOf("a2"), coordinator.alerts.value.map { it.alertId })
        assertTrue(notifier.stopped.contains("a1"))
        // 广播不需要本端再发 ack。
        assertTrue(api.ackCalls.isEmpty())
    }

    @Test
    fun `alert_raised带acknowledged为true时直接移除不回弹`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        assertEquals(1, notifier.shown.size)

        coordinator.onAlertRaised(alert("a1", acknowledged = true))

        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(1, notifier.shown.size)
    }

    // ———————————————————————— §4 ack（幂等） ————————————————————————

    @Test
    fun `本端确认_本地立即移除并停音_ack成功后移出队列`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, id ->
            AckResult.Acked(AckResponse(alertId = id, acknowledged = true, acknowledgedBy = "android"))
        }
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        assertTrue(notifier.shown.any { it.alertId == "a1" })

        assertTrue(coordinator.acknowledge("a1"))

        // 本地先标记：列表立即移除、提示音立即停止。
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))

        runCurrent()

        // 200 成功：队列清空；发过 ack（body source=android 由 PcSyncClient 测试覆盖）。
        assertEquals(1, api.ackCalls.size)
        assertEquals("a1", api.ackCalls.single().second)
        assertTrue(coordinator.pending.value.isEmpty())
    }

    @Test
    fun `ack_409_already_acked视为成功_清空队列`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.AlreadyAcked }
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))

        assertTrue(coordinator.acknowledge("a1"))
        runCurrent()

        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertTrue(coordinator.pending.value.isEmpty())
        assertEquals(1, api.ackCalls.size)
        assertTrue(api.syncCalls.isEmpty())
    }

    @Test
    fun `ack_404_not_found视为已处理_清空队列`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.NotFound }
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        assertTrue(coordinator.acknowledge("a1"))
        runCurrent()

        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(coordinator.pending.value.isEmpty())
    }

    @Test
    fun `确认不存在的警报不发送ack`() = runTest {
        val api = FakePcSyncApi()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        assertFalse(coordinator.acknowledge("missing"))
        runCurrent()
        assertTrue(api.ackCalls.isEmpty())
        assertTrue(coordinator.pending.value.isEmpty())
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    @Test
    fun `ack失败_本地先标记并入队_重连后批量补交_保留更早的ackedAt`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.Failure(null, "网络不可达") }
        val store = InMemoryPendingAckStore()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = store,
            sessionProvider = { session },
            clock = { ackTime },
        )
        coordinator.onAlertRaised(alert("a1"))

        assertTrue(coordinator.acknowledge("a1"))
        runCurrent()

        // ack 失败：本地仍已移除 + 停音，但保留在待补交队列（并已落盘）。
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })
        assertEquals(ackTime, coordinator.pending.value.single().ackedAt)
        assertEquals(listOf("a1"), store.load().map { it.alertId })

        // 重连后 §5 补交：POST /alerts/sync（由 FakePcSyncApi 记录），成功后移出队列。
        api.syncHandler = { _, batch -> AlertSyncResult.Success(AlertSyncResponse(applied = batch.map { it.alertId })) }
        coordinator.flushPending()

        assertEquals(1, api.syncCalls.size)
        assertEquals(listOf("a1"), api.syncCalls.single().map { it.alertId })
        assertEquals(ackTime, api.syncCalls.single().single().ackedAt)
        assertTrue(coordinator.pending.value.isEmpty())
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `未连接电脑时确认先入队_配对后补交`() = runTest {
        val api = FakePcSyncApi()
        var currentSession: PcSyncSession? = null
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { currentSession },
            clock = { ackTime },
        )
        coordinator.onAlertRaised(alert("a1"))

        assertTrue(coordinator.acknowledge("a1"))
        runCurrent()
        // 没有会话：不发 ack，只入队；本地已移除 + 停音。
        assertTrue(api.ackCalls.isEmpty())
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })

        // 未配对时 flush 不发请求。
        coordinator.flushPending()
        assertTrue(api.syncCalls.isEmpty())
        assertEquals(1, coordinator.pending.value.size)

        // 重新连上电脑后补交成功。
        currentSession = session
        api.syncHandler = { _, batch -> AlertSyncResult.Success(AlertSyncResponse(applied = batch.map { it.alertId })) }
        coordinator.flushPending()
        assertEquals(1, api.syncCalls.size)
        assertTrue(coordinator.pending.value.isEmpty())
    }

    @Test
    fun `离线确认后快照里仍有该警报_不回弹不重响_补交后清理`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.Failure(null, "网络不可达") }
        var currentSession: PcSyncSession? = null
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { currentSession },
            clock = { ackTime },
        )
        coordinator.onAlertRaised(alert("a1"))
        assertTrue(coordinator.acknowledge("a1"))
        runCurrent()
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })
        assertEquals(1, notifier.shown.size)

        // 重连快照仍带 a1（PC 尚未收到 ack）+ 一条新的 a2。
        currentSession = session
        coordinator.onSnapshot(snapshot(alert("a1"), alert("a2")))

        // a1 在待补交队列里：不回弹、不重响；a2 首次出现：加入并响铃。
        assertEquals(listOf("a2"), coordinator.alerts.value.map { it.alertId })
        assertEquals(listOf("a1", "a2"), notifier.shown.map { it.alertId })

        // 补交后队列清空。
        api.syncHandler = { _, batch -> AlertSyncResult.Success(AlertSyncResponse(applied = batch.map { it.alertId })) }
        coordinator.flushPending()
        assertTrue(coordinator.pending.value.isEmpty())
        assertEquals(listOf("a1", "a2"), notifier.shown.map { it.alertId })
    }

    @Test
    fun `收到广播alert_acked时同时清掉待补交队列`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.Failure(null, "网络不可达") }
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        coordinator.acknowledge("a1")
        runCurrent()
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })

        // 另一端（PC）已确认并广播：本端不再补交该条。
        coordinator.onAlertAcked("a1", SyncProtocol.ACK_SOURCE_PC)
        assertTrue(coordinator.pending.value.isEmpty())
    }

    @Test
    fun `补交结果unknown和alreadyAcked也移出队列`() = runTest {
        val api = FakePcSyncApi()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(
                listOf(
                    PendingAck("a1", ackTime),
                    PendingAck("a2", ackTime),
                    PendingAck("a3", ackTime),
                    PendingAck("a4", ackTime),
                ),
            ),
            sessionProvider = { session },
        )
        coordinator.load()
        api.syncHandler = { _, _ ->
            AlertSyncResult.Success(AlertSyncResponse(applied = listOf("a1"), alreadyAcked = listOf("a2"), unknown = listOf("a3")))
        }
        coordinator.flushPending()

        // a1/a2/a3 已处理；a4 未获确认，保留待重试。
        assertEquals(listOf("a4"), coordinator.pending.value.map { it.alertId })
    }

    @Test
    fun `补交网络失败保留队列_下次重试`() = runTest {
        val api = FakePcSyncApi()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(listOf(PendingAck("a1", ackTime))),
            sessionProvider = { session },
        )
        coordinator.load()
        api.syncHandler = { _, _ -> AlertSyncResult.Failure(null, "网络不可达") }
        coordinator.flushPending()
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })

        api.syncHandler = { _, batch -> AlertSyncResult.Success(AlertSyncResponse(applied = batch.map { it.alertId })) }
        coordinator.flushPending()
        assertTrue(coordinator.pending.value.isEmpty())
    }

    // ———————————————————————— §8 令牌撤销 / 401 ————————————————————————

    @Test
    fun `ack返回401回调令牌撤销`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.Unauthorized }
        var unauthorized: PcSyncSession? = null
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
            onUnauthorized = { unauthorized = it },
        )
        coordinator.onAlertRaised(alert("a1"))
        coordinator.acknowledge("a1")
        runCurrent()

        assertEquals(session, unauthorized)
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
    }

    @Test
    fun `补交返回401回调令牌撤销`() = runTest {
        val api = FakePcSyncApi()
        api.syncHandler = { _, _ -> AlertSyncResult.Unauthorized }
        var unauthorized: PcSyncSession? = null
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = FakeSyncAlertNotifier(),
            pendingStore = InMemoryPendingAckStore(listOf(PendingAck("a1", ackTime))),
            sessionProvider = { session },
            onUnauthorized = { unauthorized = it },
        )
        coordinator.load()
        coordinator.flushPending()
        assertEquals(session, unauthorized)
    }

    @Test
    fun `令牌撤销清空警报与提示音但保留待补交队列`() = runTest {
        val api = FakePcSyncApi()
        api.ackHandler = { _, _ -> AckResult.Failure(null, "网络不可达") }
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        coordinator.onAlertRaised(alert("a2"))
        coordinator.acknowledge("a1")
        runCurrent()

        coordinator.onTokenRevoked()

        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(1, notifier.stopAllCount.get())
        // 离线已读队列保留：重新配对后可补交。
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })
    }

    // ———————————————————————— 快照对账 / 通知入口 / 启动载入 ————————————————————————

    @Test
    fun `快照对账_移除已消失警报并停音_新增未确认警报响铃`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))
        coordinator.onAlertRaised(alert("a2"))
        assertEquals(2, notifier.shown.size)

        // PC 快照只剩 a2（a1 被另一端确认/清理）→ 移除 a1 并停音；a2 已知，不重响。
        coordinator.onSnapshot(snapshot(alert("a2")))
        assertEquals(listOf("a2"), coordinator.alerts.value.map { it.alertId })
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(2, notifier.shown.size)

        // 快照里出现新的未确认警报 a3 → 加入并响铃；a2 的已恢复更新不重响。
        coordinator.onSnapshot(
            snapshot(
                alert("a2", kind = SyncProtocol.ALERT_KIND_RECOVERED, title = "设备恢复在线"),
                alert("a3", kind = SyncProtocol.ALERT_KIND_FAILED, title = "打印失败"),
            ),
        )
        assertEquals(setOf("a2", "a3"), coordinator.alerts.value.map { it.alertId }.toSet())
        assertTrue(coordinator.alerts.value.first { it.alertId == "a2" }.isRecovered())
        assertEquals(3, notifier.shown.size)
        assertEquals("a3", notifier.shown.last().alertId)

        // 快照里没有的旧警报（a2/a3）被移除并停音；acknowledged=true 的条目不会被加入。
        coordinator.onSnapshot(snapshot(alert("a4", acknowledged = true)))
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a2"))
        assertTrue(notifier.stopped.contains("a3"))
        assertFalse(notifier.shown.any { it.alertId == "a4" })
    }

    @Test
    fun `通知知道了走本端确认`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(),
            sessionProvider = { session },
        )
        coordinator.onAlertRaised(alert("a1"))

        coordinator.acknowledgeFromNotification("a1")
        runCurrent()

        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.stopped.contains("a1"))
        assertEquals(1, api.ackCalls.size)
        assertTrue(coordinator.pending.value.isEmpty())
    }

    @Test
    fun `启动时载入持久化队列_快照不送回已离线确认的警报`() = runTest {
        val api = FakePcSyncApi()
        val notifier = FakeSyncAlertNotifier()
        val coordinator = AlertSyncCoordinator(
            scope = backgroundScope,
            client = api,
            notifier = notifier,
            pendingStore = InMemoryPendingAckStore(listOf(PendingAck("a1", ackTime))),
            sessionProvider = { session },
        )
        coordinator.load()
        assertEquals(listOf("a1"), coordinator.pending.value.map { it.alertId })

        coordinator.onSnapshot(snapshot(alert("a1")))
        assertTrue(coordinator.alerts.value.isEmpty())
        assertTrue(notifier.shown.isEmpty())

        coordinator.flushPending()
        assertTrue(coordinator.pending.value.isEmpty())
        assertEquals(1, api.syncCalls.size)
    }
}
