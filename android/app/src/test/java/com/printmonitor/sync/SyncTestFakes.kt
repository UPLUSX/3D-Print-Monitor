// 同步层测试用假实现：全部纯 JVM / 内存实现，不依赖 Android、OkHttp 或 MockWebServer。
package com.printmonitor.sync

import com.printmonitor.model.CredentialStore
import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 假 HTTP 传输：记录每次请求（方法 / URL / 请求体 / Bearer / 超时），由 handler 决定响应。 */
class FakePcHttpTransport : PcHttpTransport {
    data class Recorded(
        val method: String,
        val url: String,
        val body: String,
        val bearer: String?,
        val timeoutMs: Long?,
    )

    val requests = CopyOnWriteArrayList<Recorded>()

    /** 抛出 [PcSyncNetworkException] 可模拟断网。 */
    var handler: (Recorded) -> RawHttpResponse = { RawHttpResponse(500, """{"error":"unexpected"}""") }

    override suspend fun postJson(
        url: String,
        body: String,
        bearer: String?,
        timeoutMs: Long?,
    ): RawHttpResponse {
        val recorded = Recorded("POST", url, body, bearer, timeoutMs)
        requests.add(recorded)
        return handler(recorded)
    }

    override suspend fun getJson(
        url: String,
        bearer: String?,
        timeoutMs: Long?,
    ): RawHttpResponse {
        val recorded = Recorded("GET", url, "", bearer, timeoutMs)
        requests.add(recorded)
        return handler(recorded)
    }
}

/** 假 WebSocket 传输：记录连接与客户端发送的帧，测试可手动触发开/消息/关闭/失败。 */
class FakePcWebSocketTransport : PcWebSocketTransport {
    class Connection(val url: String, val listener: PcWebSocketListener) : PcWebSocketHandle {
        val sent = CopyOnWriteArrayList<String>()

        @Volatile
        var closed: Boolean = false

        @Volatile
        var closeCode: Int? = null

        override fun send(text: String) {
            sent.add(text)
        }

        override fun close(code: Int, reason: String) {
            closeCode = code
            closed = true
        }

        fun open() = listener.onOpen()

        fun message(text: String) = listener.onMessage(text)

        fun serverClose(code: Int, reason: String = "") = listener.onClosed(code, reason)

        fun fail(message: String = "io") = listener.onFailure(message)
    }

    val connections = CopyOnWriteArrayList<Connection>()

    override fun openWebSocket(url: String, listener: PcWebSocketListener): PcWebSocketHandle {
        val connection = Connection(url, listener)
        connections.add(connection)
        return connection
    }
}

/** 假同步客户端（供 AlertSyncCoordinator / PcSyncManager 测试）：可注入每个调用的结果并记录调用。 */
class FakePcSyncApi : PcSyncApi {
    data class PairCall(val host: String, val port: Int, val deviceName: String, val deviceId: String, val appVersion: String)

    val pairCalls = CopyOnWriteArrayList<PairCall>()
    val ackCalls = CopyOnWriteArrayList<Pair<String, String>>()
    val syncCalls = CopyOnWriteArrayList<List<PendingAck>>()
    val connectCalls = CopyOnWriteArrayList<SocketCall>()

    var pairHandler: suspend (PairCall) -> PairResult = { call ->
        PairResult.Success(PairResponse(token = "test-token", pcName = "书房电脑", protocolVersion = 1))
    }
    var snapshotHandler: suspend (PcSyncSession) -> SnapshotResult = { SnapshotResult.Success(SnapshotDto()) }
    var ackHandler: suspend (PcSyncSession, String) -> AckResult = { _, alertId ->
        AckResult.Acked(AckResponse(alertId = alertId, acknowledged = true, acknowledgedBy = "android"))
    }
    var syncHandler: suspend (PcSyncSession, List<PendingAck>) -> AlertSyncResult = { _, batch ->
        AlertSyncResult.Success(AlertSyncResponse(applied = batch.map { it.alertId }))
    }

    override suspend fun pair(
        host: String,
        port: Int,
        deviceName: String,
        deviceId: String,
        appVersion: String,
    ): PairResult {
        val call = PairCall(host, port, deviceName, deviceId, appVersion)
        pairCalls.add(call)
        return pairHandler(call)
    }

    override suspend fun snapshot(session: PcSyncSession): SnapshotResult = snapshotHandler(session)

    override suspend fun ack(session: PcSyncSession, alertId: String): AckResult {
        ackCalls.add(session.token to alertId)
        return ackHandler(session, alertId)
    }

    override suspend fun syncAcks(session: PcSyncSession, acked: List<PendingAck>): AlertSyncResult {
        syncCalls.add(acked.toList())
        return syncHandler(session, acked)
    }

    override fun connect(
        session: PcSyncSession,
        scope: CoroutineScope,
        onEvent: suspend (PcWsEvent) -> Unit,
        onHeartbeatSuccess: () -> Unit,
        onHeartbeatFailure: () -> Unit,
        onTokenRevoked: () -> Unit,
    ): PcSocketConnection {
        val call = SocketCall(session, onEvent, onHeartbeatSuccess, onHeartbeatFailure, onTokenRevoked)
        connectCalls.add(call)
        val job = Job()
        return PcSocketConnection(job) {
            call.closed = true
            job.cancel()
        }
    }

    class SocketCall(
        val session: PcSyncSession,
        val onEvent: suspend (PcWsEvent) -> Unit,
        val onHeartbeatSuccess: () -> Unit,
        val onHeartbeatFailure: () -> Unit,
        val onTokenRevoked: () -> Unit,
    ) {
        @Volatile
        var closed: Boolean = false

        suspend fun event(event: PcWsEvent) = onEvent(event)

        fun heartbeatSuccess() = onHeartbeatSuccess()

        fun heartbeatFailure() = onHeartbeatFailure()

        fun tokenRevoked() = onTokenRevoked()
    }
}

/** 假 PC 警报通知器：记录通知 / 停止 / 全停，并支持模拟「通知知道了」。 */
class FakeSyncAlertNotifier : SyncAlertNotifier {
    val shown = CopyOnWriteArrayList<AlertDto>()
    val completions = CopyOnWriteArrayList<DeviceDto>()
    val stopped = CopyOnWriteArrayList<String>()
    val stopAllCount = AtomicInteger(0)

    @Volatile
    var ackListener: ((String) -> Unit)? = null

    override suspend fun showAlert(alert: AlertDto) {
        shown.add(alert)
    }

    override suspend fun showCompletion(device: DeviceDto) {
        completions.add(device)
    }

    override fun stopAlert(alertId: String) {
        stopped.add(alertId)
    }

    override fun stopAllAlerts() {
        stopAllCount.incrementAndGet()
    }

    override fun setAlertAckListener(listener: ((String) -> Unit)?) {
        ackListener = listener
    }

    fun simulateNotificationAck(alertId: String) {
        ackListener?.invoke(alertId)
    }
}

/** 假配对会话存储（真实实现是 Keystore 加密；JVM 单测用内存版）。 */
class FakePcTokenStore(var stored: PcSyncSession? = null) : PcTokenStore {
    var saveCount: Int = 0
        private set
    var clearCount: Int = 0
        private set

    override suspend fun load(): PcSyncSession? = stored

    override suspend fun save(session: PcSyncSession) {
        stored = session
        saveCount++
    }

    override suspend fun clear() {
        stored = null
        clearCount++
    }
}

/** 记录保存内容的假设备清单。 */
class RecordingDeviceRegistry(initial: List<Device> = emptyList()) : DeviceRegistry {
    var devices: List<Device> = initial.toList()
        private set
    val saves = CopyOnWriteArrayList<List<Device>>()

    override suspend fun load(): List<Device> = devices

    override suspend fun save(devices: List<Device>) {
        this.devices = devices.toList()
        saves.add(devices.toList())
    }
}

/** 记录写入内容的假凭证存储（模拟 KeystoreCredentialStore；大小写不敏感）。 */
class RecordingCredentialStore : CredentialStore {
    val values = LinkedHashMap<String, String>()

    override suspend fun get(deviceId: String): String? = values[deviceId.uppercase()]

    override suspend fun set(deviceId: String, secret: String?) {
        if (secret == null) {
            values.remove(deviceId.uppercase())
        } else {
            values[deviceId.uppercase()] = secret
        }
    }

    override suspend fun delete(deviceId: String) {
        values.remove(deviceId.uppercase())
    }
}

/** 记录 start/stop 的假直连监控（对应 MonitorService.start()/stop()）。 */
class FakeDirectMonitor : DirectMonitorControl {
    var running: Boolean = false
        private set
    var startCount: Int = 0
        private set
    var stopCount: Int = 0
        private set

    override suspend fun start() {
        running = true
        startCount++
    }

    override suspend fun stop() {
        running = false
        stopCount++
    }
}
