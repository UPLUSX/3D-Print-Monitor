// PcSyncClient 测试：§2/§3/§4/§5 的路径 / 状态码 / 报文语义，§6 心跳（20s/40s/60s）与退避重连。
// 网络用注入的假 HTTP / 假 WebSocket 传输；时间用 kotlinx-coroutines-test 虚拟时钟。
package com.printmonitor.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PcSyncClientTest {

    private val session = PcSyncSession(
        pcHost = "192.168.1.10",
        pcPort = 8765,
        token = "token-256bit-secret",
        deviceId = "device-uuid",
        pcName = "书房电脑",
    )

    private fun newClient(
        http: FakePcHttpTransport,
        ws: FakePcWebSocketTransport,
        scheduler: TestCoroutineScheduler,
    ): PcSyncClient = PcSyncClient(
        http = http,
        sockets = ws,
        clock = { scheduler.currentTime },
        delayFn = { delay(it) },
    )

    private fun jsonBody(text: String): JsonObject = SyncJson.parseToJsonElement(text) as JsonObject

    // ———————————————————————— §2 配对 ————————————————————————

    @Test
    fun `配对成功_POST_pair_带设备信息_返回令牌`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(200, """{"token":"tok-256","pcName":"书房电脑","protocolVersion":1}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)

        val result = client.pair("192.168.1.10", 8765, "Pixel 8", "dev-uuid", "1.0.0")

        assertTrue(result is PairResult.Success)
        val success = result as PairResult.Success
        assertEquals("tok-256", success.response.token)
        assertEquals("书房电脑", success.response.pcName)
        assertEquals(1, success.response.protocolVersion)

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://192.168.1.10:8765/pair", request.url)
        assertNull(request.bearer)
        assertEquals(SyncProtocol.PAIR_CALL_TIMEOUT_MS, request.timeoutMs)
        val body = jsonBody(request.body)
        assertEquals("Pixel 8", body["deviceName"]!!.jsonPrimitive.content)
        assertEquals("dev-uuid", body["deviceId"]!!.jsonPrimitive.content)
        assertEquals("1.0.0", body["appVersion"]!!.jsonPrimitive.content)
        // 令牌不在 URL / 请求体 / Bearer 里。
        assertFalse(request.url.contains("tok-256"))
        assertFalse(request.body.contains("tok-256"))
    }

    @Test
    fun `配对被拒绝返回403_rejected`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(403, """{"error":"rejected"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.pair("192.168.1.10", 8765, "Pixel 8", "dev", "1.0.0")
        assertTrue(result is PairResult.Rejected)
        assertEquals("rejected", (result as PairResult.Rejected).error)
    }

    @Test
    fun `PC 60秒未确认返回408_timeout`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(408, """{"error":"timeout"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.pair("192.168.1.10", 8765, "Pixel 8", "dev", "1.0.0")
        assertEquals(PairResult.TimedOut, result)
    }

    @Test
    fun `PC协议版本更高时配对返回不兼容_不崩溃`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(200, """{"token":"tok","pcName":"PC","protocolVersion":2}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.pair("192.168.1.10", 8765, "Pixel 8", "dev", "1.0.0")
        assertEquals(PairResult.UnsupportedVersion(2), result)
    }

    @Test
    fun `配对网络失败不含敏感信息`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { throw PcSyncNetworkException("网络不可达（UnknownHostException）") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.pair("192.168.1.10", 8765, "Pixel 8", "dev", "1.0.0")
        assertTrue(result is PairResult.NetworkFailure)
        val reason = (result as PairResult.NetworkFailure).reason
        assertFalse(reason.contains("token"))
        assertFalse(reason.contains("192.168.1.10"))
    }

    // ———————————————————————— §3 快照 ————————————————————————

    @Test
    fun `快照_GET_snapshot_带Bearer令牌_解析设备与访问码`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = {
            RawHttpResponse(
                200,
                """{"protocolVersion":1,"generatedAt":"2026-12-15T12:00:00Z","devices":[{"id":"AA:BB:CC:DD:EE:FF","brand":"bambu","displayName":"书房 P1S","host":"192.168.1.50","port":8883,"state":"Printing","progressPercent":45.2}],"accessCodes":{"AA:BB:CC:DD:EE:FF":"code-123"},"alerts":[]}""",
            )
        }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.snapshot(session)
        assertTrue(result is SnapshotResult.Success)
        val snapshot = (result as SnapshotResult.Success).snapshot
        assertEquals(1, snapshot.devices.size)
        assertEquals("AA:BB:CC:DD:EE:FF", snapshot.devices[0].id)
        assertEquals("code-123", snapshot.accessCodes["AA:BB:CC:DD:EE:FF"])

        val request = http.requests.single()
        assertEquals("GET", request.method)
        assertEquals("http://192.168.1.10:8765/snapshot", request.url)
        assertEquals("token-256bit-secret", request.bearer) // 传输层负责拼 "Bearer " 头；URL/body 不含令牌
        // 令牌只在 Authorization 头里，不在 URL。
        assertFalse(request.url.contains("token-256bit-secret"))
    }

    @Test
    fun `快照401表示令牌失效_401不重试`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(401, """{"error":"unauthorized"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        assertEquals(SnapshotResult.Unauthorized, client.snapshot(session))
        assertEquals(1, http.requests.size)
    }

    @Test
    fun `快照协议版本更高返回不兼容`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(200, """{"protocolVersion":9,"devices":[],"accessCodes":{},"alerts":[]}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        assertEquals(SnapshotResult.UnsupportedVersion(9), client.snapshot(session))
    }

    @Test
    fun `快照网络失败返回Failure且原因安全`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { throw PcSyncNetworkException("网络不可达（SocketTimeoutException）") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.snapshot(session)
        assertTrue(result is SnapshotResult.Failure)
        val failure = result as SnapshotResult.Failure
        assertNull(failure.httpStatus)
        assertFalse(failure.reason.contains("token"))
        assertFalse(failure.reason.contains("192.168.1.10"))
    }

    // ———————————————————————— §4 已读 ————————————————————————

    @Test
    fun `ack_200成功_路径与Bearer与source正确`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(200, """{"alertId":"a1","acknowledged":true,"acknowledgedBy":"android","acknowledgedAt":"2026-12-15T12:00:01Z"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)

        val result = client.ack(session, "a1")
        assertTrue(result is AckResult.Acked)
        val response = (result as AckResult.Acked).response
        assertEquals("a1", response.alertId)
        assertTrue(response.acknowledged)
        assertEquals("android", response.acknowledgedBy)

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://192.168.1.10:8765/alerts/a1/ack", request.url)
        assertEquals("token-256bit-secret", request.bearer) // 传输层负责拼 "Bearer " 头；URL/body 不含令牌
        assertEquals("""{"source":"android"}""", request.body)
        assertFalse(request.url.contains("token-256bit-secret"))
        assertFalse(request.body.contains("token-256bit-secret"))
    }

    @Test
    fun `ack_409_already_acked视为幂等成功`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(409, """{"error":"already_acked"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        assertEquals(AckResult.AlreadyAcked, client.ack(session, "a1"))
    }

    @Test
    fun `ack_404_not_found视为已处理`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(404, """{"error":"not_found"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        assertEquals(AckResult.NotFound, client.ack(session, "a1"))
    }

    @Test
    fun `ack_401返回Unauthorized_500返回Failure_断网返回Failure`() = runTest {
        val http = FakePcHttpTransport()
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)

        http.handler = { RawHttpResponse(401, """{"error":"unauthorized"}""") }
        assertEquals(AckResult.Unauthorized, client.ack(session, "a1"))

        http.handler = { RawHttpResponse(500, """{"error":"boom"}""") }
        val failure = client.ack(session, "a1")
        assertTrue(failure is AckResult.Failure)
        assertEquals(500, (failure as AckResult.Failure).httpStatus)

        http.handler = { throw PcSyncNetworkException("网络不可达（IOException）") }
        val network = client.ack(session, "a1")
        assertTrue(network is AckResult.Failure)
        assertNull((network as AckResult.Failure).httpStatus)
        assertFalse(network.reason.contains("token-256bit-secret"))
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    @Test
    fun `离线补交_POST_alerts_sync_按协议发送acked并解析结果`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = {
            RawHttpResponse(200, """{"applied":["a1"],"alreadyAcked":["a2"],"unknown":["a3"]}""")
        }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val ackedAt = java.time.Instant.parse("2026-12-15T11:59:00Z")
        val result = client.syncAcks(
            session,
            listOf(PendingAck("a1", ackedAt), PendingAck("a2", ackedAt), PendingAck("a3", ackedAt)),
        )
        assertTrue(result is AlertSyncResult.Success)
        val response = (result as AlertSyncResult.Success).response
        assertEquals(listOf("a1"), response.applied)
        assertEquals(listOf("a2"), response.alreadyAcked)
        assertEquals(listOf("a3"), response.unknown)

        val request = http.requests.single()
        assertEquals("POST", request.method)
        assertEquals("http://192.168.1.10:8765/alerts/sync", request.url)
        assertEquals("token-256bit-secret", request.bearer) // 传输层负责拼 "Bearer " 头；URL/body 不含令牌
        val body = jsonBody(request.body)
        val acked = body["acked"]!!.let { it as kotlinx.serialization.json.JsonArray }
        assertEquals(3, acked.size)
        val first = acked[0] as JsonObject
        assertEquals("a1", first["alertId"]!!.jsonPrimitive.content)
        assertEquals("2026-12-15T11:59:00Z", first["ackedAt"]!!.jsonPrimitive.content)
    }

    @Test
    fun `离线补交空队列不发请求`() = runTest {
        val http = FakePcHttpTransport()
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        val result = client.syncAcks(session, emptyList())
        assertTrue(result is AlertSyncResult.Success)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `离线补交401返回Unauthorized`() = runTest {
        val http = FakePcHttpTransport()
        http.handler = { RawHttpResponse(401, """{"error":"unauthorized"}""") }
        val client = newClient(http, FakePcWebSocketTransport(), testScheduler)
        assertEquals(
            AlertSyncResult.Unauthorized,
            client.syncAcks(session, listOf(PendingAck("a1", java.time.Instant.parse("2026-12-15T11:59:00Z")))),
        )
    }

    // ———————————————————————— §6 WebSocket ————————————————————————

    @Test
    fun `WebSocket_首帧鉴权_20秒ping_约40秒两次心跳失败_60秒断开并退避重连`() = runTest {
        val ws = FakePcWebSocketTransport()
        val client = newClient(FakePcHttpTransport(), ws, testScheduler)
        val failures = AtomicInteger(0)
        val successes = AtomicInteger(0)
        val revoked = AtomicInteger(0)

        val connection = client.connect(
            session = session,
            scope = backgroundScope,
            onEvent = { },
            onHeartbeatSuccess = { successes.incrementAndGet() },
            onHeartbeatFailure = { failures.incrementAndGet() },
            onTokenRevoked = { revoked.incrementAndGet() },
        )
        runCurrent()
        assertEquals(1, ws.connections.size)
        val first = ws.connections[0]
        assertEquals("ws://192.168.1.10:8765/ws", first.url)
        // token 只在首帧，不在 URL。
        assertFalse(first.url.contains("token-256bit-secret"))

        first.open()
        runCurrent()
        val auth = jsonBody(first.sent.first())
        assertEquals("auth", auth["type"]!!.jsonPrimitive.content)
        assertEquals("token-256bit-secret", auth["token"]!!.jsonPrimitive.content)

        // 下一个 tick（约 1s）发第一个 ping；20s 内没有 pong → 第 1 次失败。
        advanceTimeBy(1_500)
        runCurrent()
        assertTrue(first.sent.contains(pingFrame()))
        assertEquals(0, failures.get())

        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(1, failures.get())
        assertEquals(0, revoked.get())

        // 第二个 ping 再 20s 无 pong → 第 2 次失败（约 40s，§9 阈值）。
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(2, failures.get())

        // 60s 无 pong → 断开（§6），退避 1s 后重连（首次重连等待 1s）。
        advanceTimeBy(19_500)
        runCurrent()
        assertTrue(first.closed)
        advanceTimeBy(500)
        runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, ws.connections.size)
        // 断开心跳重连不额外记失败（2 次心跳失败已计入）。
        assertEquals(2, failures.get())

        // 新连接 pong → 心跳成功，恢复计数。
        val second = ws.connections[1]
        second.open()
        runCurrent()
        second.message("""{"type":"pong"}""")
        runCurrent()
        assertEquals(1, successes.get())

        connection.close()
        runCurrent()
        assertTrue(second.closed)
    }

    @Test
    fun `WebSocket_鉴权失败关闭码4001触发令牌撤销且不再重连`() = runTest {
        val ws = FakePcWebSocketTransport()
        val client = newClient(FakePcHttpTransport(), ws, testScheduler)
        val revoked = AtomicInteger(0)
        val failures = AtomicInteger(0)

        val connection = client.connect(
            session = session,
            scope = backgroundScope,
            onEvent = { },
            onHeartbeatSuccess = { },
            onHeartbeatFailure = { failures.incrementAndGet() },
            onTokenRevoked = { revoked.incrementAndGet() },
        )
        runCurrent()
        ws.connections[0].open()
        runCurrent()
        ws.connections[0].serverClose(4001, "unauthorized")
        runCurrent()

        assertEquals(1, revoked.get())
        assertEquals(0, failures.get())

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, ws.connections.size)

        connection.close()
    }

    @Test
    fun `WebSocket_连接失败按1秒2秒退避重连`() = runTest {
        val ws = FakePcWebSocketTransport()
        val client = newClient(FakePcHttpTransport(), ws, testScheduler)
        val failures = AtomicInteger(0)

        val connection = client.connect(
            session = session,
            scope = backgroundScope,
            onEvent = { },
            onHeartbeatSuccess = { },
            onHeartbeatFailure = { failures.incrementAndGet() },
            onTokenRevoked = { },
        )
        runCurrent()
        assertEquals(1, ws.connections.size)
        ws.connections[0].open()
        runCurrent()

        // 首次断开：记 1 次失败，退避 1s 后重连。
        ws.connections[0].fail("io")
        runCurrent()
        assertEquals(1, failures.get())
        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, ws.connections.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, ws.connections.size)

        // 第二次断开：记 2 次失败，退避 2s 后重连。
        ws.connections[1].open()
        runCurrent()
        ws.connections[1].fail("io")
        runCurrent()
        assertEquals(2, failures.get())
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(2, ws.connections.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, ws.connections.size)

        connection.close()
    }

    @Test
    fun `WebSocket_收到事件按协议解析并转发_不把pong当事件`() = runTest {
        val ws = FakePcWebSocketTransport()
        val client = newClient(FakePcHttpTransport(), ws, testScheduler)
        val events = mutableListOf<PcWsEvent>()
        val successes = AtomicInteger(0)

        val connection = client.connect(
            session = session,
            scope = backgroundScope,
            onEvent = { events.add(it) },
            onHeartbeatSuccess = { successes.incrementAndGet() },
            onHeartbeatFailure = { },
            onTokenRevoked = { },
        )
        runCurrent()
        val c = ws.connections[0]
        c.open()
        runCurrent()

        c.message("""{"type":"pong"}""")
        c.message("""{"type":"alert.raised","alert":{"alertId":"c1","kind":"Offline","title":"设备离线","detail":"P1S"}}""")
        c.message("""{"type":"alert.acked","alertId":"c1","acknowledgedBy":"pc","acknowledgedAt":"2026-12-15T12:00:01Z"}""")
        c.message("""{"type":"device.state","device":{"id":"AA:BB","brand":"bambu","state":"Idle"}}""")
        c.message("""{"type":"device.removed","deviceId":"AA:BB"}""")
        c.message("""{"type":"snapshot","protocolVersion":1,"devices":[],"accessCodes":{},"alerts":[]}""")
        runCurrent()

        // pong 只触发心跳成功，不转发；其余 5 个事件按到达顺序转发。
        assertEquals(5, events.size)
        assertTrue(events[0] is PcWsEvent.AlertRaised)
        assertTrue(events[1] is PcWsEvent.AlertAcked)
        assertTrue(events[2] is PcWsEvent.DeviceState)
        assertTrue(events[3] is PcWsEvent.DeviceRemoved)
        assertTrue(events[4] is PcWsEvent.Snapshot)
        assertTrue(successes.get() >= 2) // pong + snapshot

        connection.close()
    }
}
