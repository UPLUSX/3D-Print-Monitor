// PC 局域网同步客户端（协议 v1）：§2 配对、§3 快照、§4 ack、§5 离线补交、§6 WebSocket。
//
// - HTTP：路径与状态码严格按协议；token 只放 `Authorization: Bearer` 头，绝不进 URL/日志。
// - WebSocket：首帧 `{"type":"auth","token":...}`；每 20s 发 `{"type":"ping"}`；
//   20s 内无 pong 记一次心跳失败，连续 2 次（约 40s）由 SyncModeController 切直连；
//   60s 无 pong 视为断开，退避重连 1s→2s→4s…上限 30s；收到 4001 视为令牌失效。
// - 所有结果都是密封类，调用方（AlertSyncCoordinator / PcSyncManager）不接触原始响应，
//   避免把 token / 访问码带进日志或异常文本。
package com.printmonitor.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean

// ============================================================================
// 结果类型
// ============================================================================

sealed interface PairResult {
    data class Success(val response: PairResponse) : PairResult

    data class Rejected(val error: String? = null) : PairResult

    data object TimedOut : PairResult

    data class UnsupportedVersion(val protocolVersion: Int) : PairResult

    data class HttpError(val status: Int, val error: String? = null) : PairResult

    data class NetworkFailure(val reason: String) : PairResult
}

sealed interface SnapshotResult {
    data class Success(val snapshot: SnapshotDto) : SnapshotResult

    data object Unauthorized : SnapshotResult

    data class UnsupportedVersion(val protocolVersion: Int) : SnapshotResult

    data class Failure(val httpStatus: Int? = null, val reason: String = "") : SnapshotResult
}

sealed interface AckResult {
    data class Acked(val response: AckResponse) : AckResult

    /** 409 already_acked：幂等，按成功处理（§4）。 */
    data object AlreadyAcked : AckResult

    /** 404 not_found：警报已不存在（可能已被另一端清理），按成功处理。 */
    data object NotFound : AckResult

    data object Unauthorized : AckResult

    data class Failure(val httpStatus: Int? = null, val reason: String = "") : AckResult
}

sealed interface AlertSyncResult {
    data class Success(val response: AlertSyncResponse) : AlertSyncResult

    data object Unauthorized : AlertSyncResult

    data class Failure(val httpStatus: Int? = null, val reason: String = "") : AlertSyncResult
}

/** 同步客户端接口：真实实现 [PcSyncClient] 走 OkHttp；测试用假实现。 */
interface PcSyncApi {
    suspend fun pair(host: String, port: Int, deviceName: String, deviceId: String, appVersion: String): PairResult

    suspend fun snapshot(session: PcSyncSession): SnapshotResult

    suspend fun ack(session: PcSyncSession, alertId: String): AckResult

    suspend fun syncAcks(session: PcSyncSession, acked: List<PendingAck>): AlertSyncResult

    fun connect(
        session: PcSyncSession,
        scope: CoroutineScope,
        onEvent: suspend (PcWsEvent) -> Unit,
        onHeartbeatSuccess: () -> Unit,
        onHeartbeatFailure: () -> Unit,
        onTokenRevoked: () -> Unit,
    ): PcSocketConnection
}

/** WebSocket 连接句柄：close() 停止重连循环并关闭底层连接。 */
class PcSocketConnection internal constructor(
    private val job: Job,
    private val closeAction: () -> Unit,
) {
    val isActive: Boolean get() = job.isActive

    fun close() {
        closeAction()
    }
}

/**
 * 协议 v1 客户端。构造参数都可注入，便于 JVM 测试：
 *  - [http]/[sockets]：网络传输（生产用 [OkHttpPcSyncTransport]，测试用假实现）；
 *  - [clock]/[delayFn]：时间与延迟（测试用虚拟时间验证 20s/40s/60s 与退避）。
 */
class PcSyncClient(
    private val http: PcHttpTransport,
    private val sockets: PcWebSocketTransport,
    private val json: kotlinx.serialization.json.Json = SyncJson,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val pingIntervalMs: Long = SyncProtocol.PING_INTERVAL_MS,
    private val pongTimeoutMs: Long = SyncProtocol.PONG_TIMEOUT_MS,
    private val noPongTimeoutMs: Long = SyncProtocol.NO_PONG_TIMEOUT_MS,
    private val maxBackoffMs: Long = SyncProtocol.MAX_RECONNECT_BACKOFF_MS,
    private val tickMs: Long = 1_000L,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) : PcSyncApi {

    // ———————————————————————— §2 配对 ————————————————————————

    override suspend fun pair(
        host: String,
        port: Int,
        deviceName: String,
        deviceId: String,
        appVersion: String,
    ): PairResult {
        val url = SyncProtocol.httpUrl(host, port, SyncProtocol.PAIR_PATH)
        val body = json.encodeToString(
            PairRequest.serializer(),
            PairRequest(deviceName = deviceName, deviceId = deviceId, appVersion = appVersion),
        )
        val response = try {
            http.postJson(url, body, bearer = null, timeoutMs = SyncProtocol.PAIR_CALL_TIMEOUT_MS)
        } catch (e: PcSyncNetworkException) {
            return PairResult.NetworkFailure(safeReason(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return PairResult.NetworkFailure(e.javaClass.simpleName)
        }

        return when (response.status) {
            200 -> {
                val parsed = try {
                    json.decodeFromString(PairResponse.serializer(), response.body)
                } catch (_: Exception) {
                    null
                } ?: return PairResult.HttpError(200, "invalid_response")
                when {
                    parsed.token.isBlank() -> PairResult.HttpError(200, "invalid_response")
                    parsed.protocolVersion > SyncProtocol.VERSION ->
                        PairResult.UnsupportedVersion(parsed.protocolVersion)
                    else -> PairResult.Success(parsed)
                }
            }

            403 -> PairResult.Rejected(errorCode(response.body))
            408 -> PairResult.TimedOut
            else -> PairResult.HttpError(response.status, errorCode(response.body))
        }
    }

    // ———————————————————————— §3 快照 ————————————————————————

    override suspend fun snapshot(session: PcSyncSession): SnapshotResult {
        val url = SyncProtocol.httpUrl(session.pcHost, session.pcPort, SyncProtocol.SNAPSHOT_PATH)
        val response = try {
            http.getJson(url, bearer = session.token, timeoutMs = SyncProtocol.DEFAULT_CALL_TIMEOUT_MS)
        } catch (e: PcSyncNetworkException) {
            return SnapshotResult.Failure(null, safeReason(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SnapshotResult.Failure(null, e.javaClass.simpleName)
        }

        return when (response.status) {
            200 -> {
                val parsed = try {
                    json.decodeFromString(SnapshotDto.serializer(), response.body)
                } catch (_: Exception) {
                    null
                } ?: return SnapshotResult.Failure(200, "invalid_response")
                if (parsed.protocolVersion > SyncProtocol.VERSION) {
                    SnapshotResult.UnsupportedVersion(parsed.protocolVersion)
                } else {
                    SnapshotResult.Success(parsed)
                }
            }

            401 -> SnapshotResult.Unauthorized
            else -> SnapshotResult.Failure(response.status, errorCode(response.body).orEmpty())
        }
    }

    // ———————————————————————— §4 已读 ————————————————————————

    override suspend fun ack(session: PcSyncSession, alertId: String): AckResult {
        val url = SyncProtocol.httpUrl(session.pcHost, session.pcPort, SyncProtocol.ackPath(alertId))
        val body = json.encodeToString(AckRequest.serializer(), AckRequest(source = SyncProtocol.ACK_SOURCE_ANDROID))
        val response = try {
            http.postJson(url, body, bearer = session.token, timeoutMs = SyncProtocol.DEFAULT_CALL_TIMEOUT_MS)
        } catch (e: PcSyncNetworkException) {
            return AckResult.Failure(null, safeReason(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return AckResult.Failure(null, e.javaClass.simpleName)
        }

        return when (response.status) {
            200 -> {
                val parsed = try {
                    json.decodeFromString(AckResponse.serializer(), response.body)
                } catch (_: Exception) {
                    null
                }
                AckResult.Acked(parsed ?: AckResponse(alertId = alertId, acknowledged = true, acknowledgedBy = SyncProtocol.ACK_SOURCE_ANDROID))
            }

            409 -> AckResult.AlreadyAcked
            404 -> AckResult.NotFound
            401 -> AckResult.Unauthorized
            else -> AckResult.Failure(response.status, errorCode(response.body).orEmpty())
        }
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    override suspend fun syncAcks(session: PcSyncSession, acked: List<PendingAck>): AlertSyncResult {
        if (acked.isEmpty()) {
            return AlertSyncResult.Success(AlertSyncResponse())
        }
        val url = SyncProtocol.httpUrl(session.pcHost, session.pcPort, SyncProtocol.ALERTS_SYNC_PATH)
        val request = AlertSyncRequest(
            acked = acked.map { AckedAlertDto(alertId = it.alertId, ackedAt = SyncTime.format(it.ackedAt)) },
        )
        val body = json.encodeToString(AlertSyncRequest.serializer(), request)
        val response = try {
            http.postJson(url, body, bearer = session.token, timeoutMs = SyncProtocol.DEFAULT_CALL_TIMEOUT_MS)
        } catch (e: PcSyncNetworkException) {
            return AlertSyncResult.Failure(null, safeReason(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return AlertSyncResult.Failure(null, e.javaClass.simpleName)
        }

        return when (response.status) {
            200 -> {
                val parsed = try {
                    json.decodeFromString(AlertSyncResponse.serializer(), response.body)
                } catch (_: Exception) {
                    null
                } ?: return AlertSyncResult.Failure(200, "invalid_response")
                AlertSyncResult.Success(parsed)
            }

            401 -> AlertSyncResult.Unauthorized
            else -> AlertSyncResult.Failure(response.status, errorCode(response.body).orEmpty())
        }
    }

    // ———————————————————————— §6 WebSocket ————————————————————————

    override fun connect(
        session: PcSyncSession,
        scope: CoroutineScope,
        onEvent: suspend (PcWsEvent) -> Unit,
        onHeartbeatSuccess: () -> Unit,
        onHeartbeatFailure: () -> Unit,
        onTokenRevoked: () -> Unit,
    ): PcSocketConnection {
        val stopped = AtomicBoolean(false)

        val job = scope.launch {
            try {
                var attempt = 0
                while (isActive && !stopped.get()) {
                    val inbox = Channel<PcInbound>(Channel.UNLIMITED)
                    val wsUrl = SyncProtocol.webSocketUrl(session.pcHost, session.pcPort)
                    val listener = object : PcWebSocketListener {
                        override fun onOpen() {
                            inbox.trySend(PcInbound.Opened)
                        }

                        override fun onMessage(text: String) {
                            inbox.trySend(PcInbound.Message(text))
                        }

                        override fun onClosed(code: Int, reason: String) {
                            inbox.trySend(PcInbound.Closed(code, reason))
                        }

                        override fun onFailure(message: String) {
                            inbox.trySend(PcInbound.Failed(message))
                        }
                    }

                    val socket: PcWebSocketHandle? = try {
                        sockets.openWebSocket(wsUrl, listener)
                    } catch (_: Exception) {
                        null
                    }

                    if (socket == null) {
                        inbox.close()
                        if (!stopped.get()) onHeartbeatFailure()
                        val wait = ReconnectBackoff.delayMs(attempt, maxBackoffMs)
                        attempt += 1
                        delayFn(wait)
                        continue
                    }

                    val tracker = HeartbeatMonitor(pingIntervalMs, pongTimeoutMs, noPongTimeoutMs)
                    var opened = false
                    var authRejected = false
                    var heartbeatClosed = false

                    val ticker = launch {
                        while (isActive) {
                            delayFn(tickMs)
                            inbox.trySend(PcInbound.Tick(clock()))
                        }
                    }

                    try {
                        loop@ while (isActive && !stopped.get()) {
                            when (val msg = inbox.receive()) {
                                is PcInbound.Opened -> {
                                    if (!opened) {
                                        opened = true
                                        // 首帧鉴权：token 只出现在这一帧里，不进 URL / 日志。
                                        socket.send(authFrame(session.token))
                                        tracker.onConnected(clock())
                                    }
                                }

                                is PcInbound.Message -> {
                                    when (val event = parseWsEvent(msg.text, json)) {
                                        PcWsEvent.Pong -> {
                                            tracker.onPong(clock())
                                            attempt = 0
                                            onHeartbeatSuccess()
                                        }

                                        is PcWsEvent.Snapshot -> {
                                            // 鉴权通过后服务端主动推快照，视为存活 + 连接成功。
                                            tracker.onPong(clock())
                                            attempt = 0
                                            onHeartbeatSuccess()
                                            onEvent(event)
                                        }

                                        is PcWsEvent.Unknown -> Unit

                                        else -> onEvent(event)
                                    }
                                }

                                is PcInbound.Tick -> {
                                    if (!opened) continue
                                    val now = msg.now
                                    if (tracker.consumePingTimeout(now)) {
                                        // 一次心跳失败（20s 内没等到 pong）。
                                        onHeartbeatFailure()
                                    }
                                    if (tracker.shouldDisconnect(now)) {
                                        heartbeatClosed = true
                                        break@loop
                                    }
                                    if (tracker.shouldPing(now)) {
                                        tracker.onPingSent(now)
                                        socket.send(pingFrame())
                                    }
                                }

                                is PcInbound.Closed -> {
                                    if (msg.code == SyncProtocol.WS_CLOSE_UNAUTHORIZED) {
                                        authRejected = true
                                    }
                                    break@loop
                                }

                                is PcInbound.Failed -> break@loop
                            }
                        }
                    } finally {
                        ticker.cancel()
                        try {
                            socket.close(1000, "bye")
                        } catch (_: Exception) {
                            // 关闭失败不影响重连。
                        }
                        inbox.close()
                    }

                    if (stopped.get() || !isActive) break
                    if (authRejected) {
                        // 令牌被撤销 / 鉴权失败（4001）：停止重连，交给上层清令牌回到未配对。
                        onTokenRevoked()
                        break
                    }
                    if (!heartbeatClosed) {
                        // 连接意外断开也计入一次失败（与心跳失败共用阈值，便于快速切直连）。
                        onHeartbeatFailure()
                    }
                    val wait = ReconnectBackoff.delayMs(attempt, maxBackoffMs)
                    attempt += 1
                    delayFn(wait)
                }
            } catch (_: CancellationException) {
                // 正常停止（close()）。
            }
        }

        return PcSocketConnection(job) {
            stopped.set(true)
            job.cancel()
        }
    }

    // ———————————————————————— 内部 ————————————————————————

    /** 只保留异常自带的安全描述（[PcSyncNetworkException] 由传输层构造，不含敏感信息）。 */
    private fun safeReason(e: PcSyncNetworkException): String =
        e.message?.takeIf { it.isNotBlank() && it.length <= 80 } ?: e.javaClass.simpleName

    /** 从错误响应体里取 `error` 字段（如 rejected / timeout / unauthorized），截断并过滤，绝不含敏感数据。 */
    private fun errorCode(body: String): String? {
        if (body.isBlank()) return null
        return try {
            val obj = json.parseToJsonElement(body) as? JsonObject
            (obj?.get("error") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.take(64)
        } catch (_: Exception) {
            null
        }
    }

    private sealed interface PcInbound {
        data object Opened : PcInbound
        data class Message(val text: String) : PcInbound
        data class Tick(val now: Long) : PcInbound
        data class Closed(val code: Int, val reason: String) : PcInbound
        data class Failed(val message: String) : PcInbound
    }
}
