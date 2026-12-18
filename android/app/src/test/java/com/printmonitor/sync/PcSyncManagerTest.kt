// PcSyncManager 集成测试（注入假同步 API / 假直连监控 / 内存设备与凭证存储）：
// §2 配对、§3 快照落盘（访问码只进凭证存储、不进日志/状态）、§5 重连补交、
// §6 WS 事件、§8 令牌撤销、§9 模式切换（2 次心跳失败 → 直连；PC 恢复 → PC 并停止直连）。
package com.printmonitor.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PcSyncManagerTest {

    private val device = DeviceDto(
        id = "AA:BB:CC:DD:EE:FF",
        brand = "bambu",
        displayName = "书房 P1S",
        host = "192.168.1.50",
        port = 8883,
        state = "Printing",
    )
    private val accessCode = "bambu-access-code-9f3a"
    private val token = "token-256bit-very-secret"

    private class Harness(scope: CoroutineScope) {
        val api = FakePcSyncApi()
        val tokenStore = FakePcTokenStore()
        val modeController = SyncModeController()
        val notifier = FakeSyncAlertNotifier()
        val pendingStore = InMemoryPendingAckStore()
        val direct = FakeDirectMonitor()
        val registry = RecordingDeviceRegistry()
        val credentials = RecordingCredentialStore()
        val holder = SyncSessionHolder()
        lateinit var coordinator: AlertSyncCoordinator
        lateinit var manager: PcSyncManager

        init {
            coordinator = AlertSyncCoordinator(
                scope = scope,
                client = api,
                notifier = notifier,
                pendingStore = pendingStore,
                sessionProvider = { holder.session },
                onUnauthorized = { expected -> scope.launch { manager.onUnauthorizedFromAck(expected) } },
                onLog = { message -> manager.appendLog(message) },
            )
            manager = PcSyncManager(
                client = api,
                tokenStore = tokenStore,
                modeController = modeController,
                alertCoordinator = coordinator,
                directMonitor = direct,
                deviceRegistry = registry,
                credentials = credentials,
                sessionHolder = holder,
                deviceId = "test-device",
                deviceName = "Pixel 8",
                appVersion = "1.0.0",
                scope = scope,
            )
        }

        fun logs(): String = manager.logs.replayCache.joinToString("\n")
    }

    private suspend fun TestScope.pairOnline(
        h: Harness,
        devices: List<DeviceDto> = listOf(device),
        accessCodes: Map<String, String> = emptyMap(),
        alerts: List<AlertDto> = emptyList(),
    ) {
        h.api.pairHandler = {
            PairResult.Success(PairResponse(token = token, pcName = "书房电脑", protocolVersion = 1))
        }
        h.api.snapshotHandler = {
            SnapshotResult.Success(
                SnapshotDto(
                    protocolVersion = 1,
                    generatedAt = "2026-12-15T12:00:00Z",
                    devices = devices,
                    accessCodes = accessCodes,
                    alerts = alerts,
                ),
            )
        }
        h.manager.start()
        runCurrent()
        h.manager.pair("192.168.1.10", 8765)
        runCurrent()
    }

    // ———————————————————————— 默认直连 / §2 配对 ————————————————————————

    @Test
    fun `未配对时默认直连_不建立任何PC连接`() = runTest {
        val h = Harness(backgroundScope)
        h.manager.start()
        runCurrent()

        val state = h.manager.state.value
        assertFalse(state.paired)
        assertEquals(SyncMode.Direct, state.mode)
        assertEquals(PcConnectionState.Unpaired, state.connection)
        assertTrue(h.direct.running)
        assertEquals(1, h.direct.startCount)
        assertTrue(h.api.pairCalls.isEmpty())
        assertTrue(h.api.connectCalls.isEmpty())
        assertTrue(h.api.syncCalls.isEmpty())
        h.manager.stop()
    }

    @Test
    fun `配对成功_访问码只写凭证存储_日志与状态不含访问码或令牌`() = runTest {
        val h = Harness(backgroundScope)
        h.api.pairHandler = {
            PairResult.Success(PairResponse(token = token, pcName = "书房电脑", protocolVersion = 1))
        }
        h.api.snapshotHandler = {
            SnapshotResult.Success(
                SnapshotDto(
                    protocolVersion = 1,
                    devices = listOf(device),
                    accessCodes = mapOf(device.id to accessCode),
                    alerts = emptyList(),
                ),
            )
        }
        h.manager.start()
        runCurrent()

        val outcome = h.manager.pair("192.168.1.10", 8765)
        assertTrue(outcome is PairOutcome.Success)
        assertEquals("书房电脑", (outcome as PairOutcome.Success).pcName)
        runCurrent()

        val state = h.manager.state.value
        assertTrue(state.paired)
        assertEquals(SyncMode.Pc, state.mode)
        assertEquals(PcConnectionState.Online, state.connection)
        assertEquals(listOf(device.id), state.devices.map { it.id })
        assertEquals("书房电脑", state.pcName)

        // §2：配对请求带 deviceName / deviceId；令牌保存到 PcTokenStore（生产实现为 Keystore 加密）。
        val pairCall = h.api.pairCalls.single()
        assertEquals("192.168.1.10", pairCall.host)
        assertEquals(8765, pairCall.port)
        assertEquals("Pixel 8", pairCall.deviceName)
        assertEquals("test-device", pairCall.deviceId)
        assertEquals(token, h.tokenStore.stored?.token)
        assertEquals("192.168.1.10", h.tokenStore.stored?.pcHost)
        assertEquals(8765, h.tokenStore.stored?.pcPort)

        // 本地设备清单同步（供直连回退复用）。
        assertEquals(listOf(device.id), h.registry.devices.map { it.id })
        // §9：PC 在线 → 停止直连；WS 已建立。
        assertFalse(h.direct.running)
        assertEquals(1, h.direct.stopCount)
        assertEquals(1, h.api.connectCalls.size)
        assertEquals(token, h.api.connectCalls.single().session.token)
        assertNotNull(h.api.connectCalls.single().session)
        h.manager.stop()
    }

    @Test
    fun `快照访问码只写凭证存储_不写日志不显示在状态`() = runTest {
        val h = Harness(backgroundScope)
        h.api.pairHandler = { PairResult.Success(PairResponse(token = token, pcName = "书房电脑", protocolVersion = 1)) }
        h.api.snapshotHandler = {
            SnapshotResult.Success(
                SnapshotDto(
                    protocolVersion = 1,
                    devices = listOf(device),
                    accessCodes = mapOf(device.id to accessCode),
                    alerts = emptyList(),
                ),
            )
        }
        h.manager.start()
        runCurrent()
        h.manager.pair("192.168.1.10", 8765)
        runCurrent()

        // 访问码以 deviceId 为键写入 CredentialStore（生产为 KeystoreCredentialStore）。
        assertEquals(accessCode, h.credentials.values[device.id.uppercase()])
        // 不出现在日志 / 状态 / 对外字符串里。
        val logs = h.logs()
        assertFalse(logs.contains(accessCode))
        assertFalse(logs.contains(token))
        val stateText = h.manager.state.value.toString()
        assertFalse(stateText.contains(accessCode))
        assertFalse(stateText.contains(token))
        assertFalse(stateText.contains("accessCode"))
        h.manager.stop()
    }

    @Test
    fun `配对被拒绝或超时保持未配对直连_不保存令牌`() = runTest {
        val h = Harness(backgroundScope)
        h.manager.start()
        runCurrent()

        h.api.pairHandler = { PairResult.Rejected("rejected") }
        assertEquals(PairOutcome.Rejected, h.manager.pair("192.168.1.10", 8765))
        assertFalse(h.manager.state.value.paired)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertEquals(0, h.api.connectCalls.size)

        h.api.pairHandler = { PairResult.TimedOut }
        assertEquals(PairOutcome.TimedOut, h.manager.pair("192.168.1.10", 8765))
        assertFalse(h.manager.state.value.paired)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertEquals(0, h.api.connectCalls.size)

        h.api.pairHandler = { PairResult.NetworkFailure("网络不可达") }
        assertTrue(h.manager.pair("192.168.1.10", 8765) is PairOutcome.Failed)
        assertFalse(h.manager.state.value.paired)
        assertTrue(h.direct.running)

        // 输入校验：非法 IP / 端口 / 带端口的 IP 都不发请求。
        assertTrue(h.manager.pair("", 8765) is PairOutcome.InvalidInput)
        assertTrue(h.manager.pair("192.168.1.10:8765", 8765) is PairOutcome.InvalidInput)
        assertTrue(h.manager.pair("192.168.1.10", 0) is PairOutcome.InvalidInput)
        assertEquals(3, h.api.pairCalls.size)
        h.manager.stop()
    }

    @Test
    fun `配对响应协议版本更高_不保存令牌并提示更新App`() = runTest {
        val h = Harness(backgroundScope)
        h.manager.start()
        runCurrent()
        h.api.pairHandler = { PairResult.Success(PairResponse(token = "t", pcName = "PC", protocolVersion = 2)) }

        assertEquals(PairOutcome.UnsupportedVersion, h.manager.pair("192.168.1.10", 8765))

        assertFalse(h.manager.state.value.paired)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertTrue(h.manager.state.value.lastError!!.contains("请更新 App"))
        assertTrue(h.api.connectCalls.isEmpty())
        h.manager.stop()
    }

    // ———————————————————————— §9 模式切换 ————————————————————————

    @Test
    fun `连续2次心跳失败切直连_第1次仍保留PC_PC恢复后切回PC并停止直连`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertFalse(h.direct.running)
        val call = h.api.connectCalls.single()

        // 第 1 次失败：仍 PC，不启动直连。
        call.heartbeatFailure()
        runCurrent()
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertEquals(PcConnectionState.Reconnecting, h.manager.state.value.connection)
        assertEquals(1, h.modeController.consecutiveFailures.value)
        assertFalse(h.direct.running)

        // 第 2 次失败：切直连（启动直连监控）。
        call.heartbeatFailure()
        runCurrent()
        assertEquals(SyncMode.Direct, h.manager.state.value.mode)
        assertEquals(PcConnectionState.DirectFallback, h.manager.state.value.connection)
        assertEquals(2, h.modeController.consecutiveFailures.value)
        assertTrue(h.direct.running)
        // 首次启动（未配对）已启动过 1 次直连；切回直连后再启动 1 次 = 2。
        assertEquals(2, h.direct.startCount)

        // PC 恢复（收到 pong）：切回 PC 数据源并停止直连。
        call.heartbeatSuccess()
        runCurrent()
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertEquals(PcConnectionState.Online, h.manager.state.value.connection)
        assertEquals(0, h.modeController.consecutiveFailures.value)
        assertFalse(h.direct.running)
        // 配对成功时停止 1 次直连 + 恢复 PC 时再停止 1 次 = 2。
        assertEquals(2, h.direct.stopCount)
        h.manager.stop()
    }

    @Test
    fun `直连回退后WS重连收到快照_切回PC并停止直连`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        val call = h.api.connectCalls.single()

        call.heartbeatFailure()
        call.heartbeatFailure()
        runCurrent()
        assertEquals(SyncMode.Direct, h.manager.state.value.mode)
        assertTrue(h.direct.running)

        // 重连后 PC 推送鉴权后快照（§6/§9 恢复路径）。
        call.event(
            PcWsEvent.Snapshot(
                SnapshotDto(
                    protocolVersion = 1,
                    devices = listOf(device.copy(state = "Idle", progressPercent = 0.0)),
                    accessCodes = mapOf(device.id to accessCode),
                    alerts = emptyList(),
                ),
            ),
        )
        runCurrent()

        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertEquals(PcConnectionState.Online, h.manager.state.value.connection)
        assertFalse(h.direct.running)
        assertEquals("Idle", h.manager.state.value.devices.single().state)
        // 重连快照同样只把访问码写入凭证存储。
        assertEquals(accessCode, h.credentials.values[device.id.uppercase()])
        assertFalse(h.logs().contains(accessCode))
        h.manager.stop()
    }

    @Test
    fun `启动时已配对但PC不可用_两次失败切直连_恢复后切回PC`() = runTest {
        val h = Harness(backgroundScope)
        h.tokenStore.stored = PcSyncSession("192.168.1.10", 8765, token, "test-device", "书房电脑")
        h.api.snapshotHandler = { SnapshotResult.Failure(null, "网络不可达") }

        h.manager.start()
        runCurrent()

        // 第 1 次失败：仍 PC（重连中），直连未启动。
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertEquals(PcConnectionState.Reconnecting, h.manager.state.value.connection)
        assertFalse(h.direct.running)

        // 第 2 次失败（1s 后重试）：切直连。
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(SyncMode.Direct, h.manager.state.value.mode)
        assertEquals(PcConnectionState.DirectFallback, h.manager.state.value.connection)
        assertTrue(h.direct.running)

        // 后台继续退避重试（2s 后）拿到快照 → 切回 PC 并停止直连。
        h.api.snapshotHandler = {
            SnapshotResult.Success(SnapshotDto(protocolVersion = 1, devices = listOf(device)))
        }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertEquals(PcConnectionState.Online, h.manager.state.value.connection)
        assertFalse(h.direct.running)
        assertEquals(1, h.api.connectCalls.size)
        assertEquals(1, h.direct.stopCount)
        h.manager.stop()
    }

    @Test
    fun `快照协议版本更高_提示更新App并切直连_保留令牌`() = runTest {
        val h = Harness(backgroundScope)
        h.tokenStore.stored = PcSyncSession("192.168.1.10", 8765, token, "test-device", "书房电脑")
        h.api.snapshotHandler = { SnapshotResult.Success(SnapshotDto(protocolVersion = 2, devices = listOf(device))) }

        h.manager.start()
        runCurrent()

        val state = h.manager.state.value
        assertTrue(state.paired)
        assertEquals(SyncMode.Direct, state.mode)
        assertEquals(PcConnectionState.UnsupportedVersion, state.connection)
        assertTrue(state.lastError!!.contains("请更新 App"))
        assertTrue(h.direct.running)
        // 保留令牌：升级 App 后无需重新配对；不建立 WS。
        assertEquals(token, h.tokenStore.stored?.token)
        assertTrue(h.api.connectCalls.isEmpty())
        h.manager.stop()
    }

    // ———————————————————————— §8 令牌撤销 ————————————————————————

    @Test
    fun `配对后快照401_清除令牌回未配对并切直连`() = runTest {
        val h = Harness(backgroundScope)
        h.api.pairHandler = { PairResult.Success(PairResponse(token = token, pcName = "书房电脑", protocolVersion = 1)) }
        h.api.snapshotHandler = { SnapshotResult.Unauthorized }
        h.manager.start()
        runCurrent()

        assertEquals(PairOutcome.Success("书房电脑"), h.manager.pair("192.168.1.10", 8765))
        runCurrent()

        val state = h.manager.state.value
        assertFalse(state.paired)
        assertEquals(PcConnectionState.Unpaired, state.connection)
        assertEquals(SyncMode.Direct, state.mode)
        assertNull(h.tokenStore.stored)
        assertTrue(h.tokenStore.clearCount >= 1)
        assertTrue(h.direct.running)
        assertEquals(PcSyncManager.TOKEN_REVOKED_MESSAGE, state.lastError)
        assertTrue(h.logs().contains("配对令牌已失效"))
        assertTrue(h.api.connectCalls.isEmpty())
        h.manager.stop()
    }

    @Test
    fun `WS鉴权失败4001_清除令牌回未配对并切直连`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        assertEquals(SyncMode.Pc, h.manager.state.value.mode)
        assertFalse(h.direct.running)

        h.api.connectCalls.single().tokenRevoked()
        runCurrent()

        val state = h.manager.state.value
        assertFalse(state.paired)
        assertEquals(PcConnectionState.Unpaired, state.connection)
        assertEquals(SyncMode.Direct, state.mode)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertTrue(h.tokenStore.clearCount >= 1)
        h.manager.stop()
    }

    @Test
    fun `本端ack返回401_清除令牌回未配对`() = runTest {
        val h = Harness(backgroundScope)
        val alert = AlertDto(
            alertId = "a1",
            deviceId = device.id,
            kind = "Offline",
            title = "设备离线",
            detail = "书房 P1S",
            createdAt = "2026-12-15T12:00:00Z",
        )
        pairOnline(h, alerts = listOf(alert))
        assertEquals(listOf("a1"), h.manager.alerts.value.map { it.alertId })
        h.api.ackHandler = { _, _ -> AckResult.Unauthorized }

        assertTrue(h.manager.acknowledgeAlert("a1"))
        runCurrent()

        assertFalse(h.manager.state.value.paired)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertTrue(h.manager.alerts.value.isEmpty())
        h.manager.stop()
    }

    // ———————————————————————— §5 重连补交 ————————————————————————

    @Test
    fun `重连后自动补交离线已读_快照旧警报不回弹不重响`() = runTest {
        val h = Harness(backgroundScope)
        val oldAlert = AlertDto(
            alertId = "old-alert",
            deviceId = device.id,
            kind = "Offline",
            title = "设备离线",
            detail = "书房 P1S · 连接超时",
            createdAt = "2026-12-15T12:00:00Z",
        )
        h.pendingStore.save(listOf(PendingAck("old-alert", Instant.parse("2026-12-15T11:59:00Z"))))
        h.tokenStore.stored = PcSyncSession("192.168.1.10", 8765, token, "test-device", "书房电脑")
        h.api.snapshotHandler = {
            SnapshotResult.Success(SnapshotDto(protocolVersion = 1, devices = listOf(device), alerts = listOf(oldAlert)))
        }

        h.manager.start()
        runCurrent()

        // 快照里的旧警报已在本端确认过：不显示、不响铃；§5 自动补交。
        assertTrue(h.manager.alerts.value.isEmpty())
        assertTrue(h.notifier.shown.isEmpty())
        assertEquals(1, h.api.syncCalls.size)
        assertEquals(listOf("old-alert"), h.api.syncCalls.single().map { it.alertId })
        assertTrue(h.coordinator.pending.value.isEmpty())
        h.manager.stop()
    }

    // ———————————————————————— §6 WS 事件 ————————————————————————

    @Test
    fun `WS事件_设备更新与移除_警报响铃与已读广播_访问码更新`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        val call = h.api.connectCalls.single()

        // device.state：原地更新设备。
        call.event(PcWsEvent.DeviceState(device.copy(state = "Finished", progressPercent = 100.0)))
        runCurrent()
        assertEquals("Finished", h.manager.state.value.devices.single().state)
        assertEquals(100.0, h.manager.state.value.devices.single().progressPercent!!, 0.001)

        // alert.raised（新）：加入列表并响铃。
        val a1 = AlertDto(
            alertId = "c1",
            deviceId = device.id,
            kind = "Offline",
            title = "设备离线",
            detail = "书房 P1S · 连接超时",
            createdAt = "2026-12-15T12:00:00Z",
        )
        call.event(PcWsEvent.AlertRaised(a1))
        runCurrent()
        assertEquals(listOf("c1"), h.manager.alerts.value.map { it.alertId })
        assertEquals(listOf("c1"), h.notifier.shown.map { it.alertId })

        // 本端确认：ack 成功 → 本地移除 + 停音。
        assertTrue(h.manager.acknowledgeAlert("c1"))
        runCurrent()
        assertTrue(h.manager.alerts.value.isEmpty())
        assertTrue(h.notifier.stopped.contains("c1"))
        assertEquals(listOf("c1"), h.api.ackCalls.map { it.second })

        // 新警报 c2 → PC 广播 alert.acked（另一端确认）→ 移除并停音。
        val a2 = a1.copy(alertId = "c2", detail = "另一条警报")
        call.event(PcWsEvent.AlertRaised(a2))
        runCurrent()
        assertEquals(listOf("c2"), h.manager.alerts.value.map { it.alertId })
        call.event(PcWsEvent.AlertAcked("c2", SyncProtocol.ACK_SOURCE_PC, "2026-12-15T12:00:05Z"))
        runCurrent()
        assertTrue(h.manager.alerts.value.isEmpty())
        assertTrue(h.notifier.stopped.contains("c2"))

        // accessCodes 帧：只写凭证存储，不进日志。
        val wsCode = "ws-access-code-77"
        call.event(PcWsEvent.AccessCodes(mapOf(device.id to wsCode)))
        runCurrent()
        assertEquals(wsCode, h.credentials.values[device.id.uppercase()])
        assertFalse(h.logs().contains(wsCode))

        // device.removed：从状态与本地设备清单移除。
        call.event(PcWsEvent.DeviceRemoved(device.id))
        runCurrent()
        assertTrue(h.manager.state.value.devices.isEmpty())
        assertTrue(h.registry.devices.isEmpty())

        h.manager.stop()
    }

    @Test
    fun `PC模式下设备进入Finished触发完成提醒_首次或重复Finished不提醒`() = runTest {
        val h = Harness(backgroundScope)
        // 首次快照就是 Finished：视为打开 App 时已处于完成状态，不误响。
        pairOnline(h, devices = listOf(device.copy(state = "Finished")))
        assertTrue(h.notifier.completions.isEmpty())

        val call = h.api.connectCalls.single()
        call.event(PcWsEvent.DeviceState(device.copy(state = "Printing")))
        runCurrent()
        assertTrue(h.notifier.completions.isEmpty())

        // Printing → Finished：触发一次完成提醒。
        call.event(PcWsEvent.DeviceState(device.copy(state = "Finished", progressPercent = 100.0)))
        runCurrent()
        assertEquals(listOf(device.id), h.notifier.completions.map { it.id })

        // 同一 Finished 状态重复推送不重复响铃。
        call.event(PcWsEvent.DeviceState(device.copy(state = "Finished", progressPercent = 100.0)))
        runCurrent()
        assertEquals(1, h.notifier.completions.size)

        h.manager.stop()
    }

    @Test
    fun `重连快照中设备从Printing变Finished也触发完成提醒`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        val call = h.api.connectCalls.single()

        call.event(
            PcWsEvent.Snapshot(
                SnapshotDto(
                    protocolVersion = 1,
                    generatedAt = "2026-12-15T12:00:10Z",
                    devices = listOf(device.copy(state = "Finished", progressPercent = 100.0)),
                )
            )
        )
        runCurrent()

        assertEquals(1, h.notifier.completions.size)
        assertEquals(device.id, h.notifier.completions.single().id)

        h.manager.stop()
    }

    @Test
    fun `主动断开电脑_清令牌切回直连`() = runTest {
        val h = Harness(backgroundScope)
        pairOnline(h)
        assertFalse(h.direct.running)

        h.manager.unpair()
        runCurrent()

        val state = h.manager.state.value
        assertFalse(state.paired)
        assertEquals(SyncMode.Direct, state.mode)
        assertEquals(PcConnectionState.Unpaired, state.connection)
        assertNull(h.tokenStore.stored)
        assertTrue(h.direct.running)
        assertTrue(h.api.connectCalls.single().closed)
        h.manager.stop()
    }
}
