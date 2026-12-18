// 从 C# src/PrintMonitor.Adapters/Creality/CrealityWsAdapter.cs 移植。
// 创想三维 K2 Pro 本地 WebSocket 适配器（ws://host:9999，无需认证），传输层用 OkHttp。
// 严格只读：只会发送心跳报文和对打印机心跳的纯文本 "ok"，都经过 ReadOnlyGuard 校验。
// 网络 IO 全部跑在基类创建的 Dispatchers.IO 协程里；状态经 Flow 发出。
package com.printmonitor.adapters

import com.printmonitor.model.Device
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * 创想三维 K2 Pro 本地 WebSocket 适配器（ws://host:9999，无需认证）。
 * 严格只读：只会发送心跳报文和对打印机心跳的纯文本 "ok"，都经过 [ReadOnlyGuard] 校验。
 */
class CrealityWsAdapter(device: Device) : PrinterAdapterBase(device) {

    private val host: String
    private val port: Int
    private val tracker = CrealityStateTracker()
    private var client: OkHttpClient? = null

    init {
        require(!device.host.isNullOrBlank()) { "创想适配器需要 Host" }
        host = device.host!!
        port = device.port ?: DEFAULT_PORT
    }

    override val minBackoffMs: Long get() = 5_000L
    override val maxBackoffMs: Long get() = 2 * 60_000L

    override fun resetSessionState() = tracker.reset()

    override suspend fun releaseResources() {
        client?.let { shutdownOkHttpClient(it) }
        client = null
    }

    private fun okHttpClient(): OkHttpClient =
        client ?: OkHttpClient.Builder()
            // 10 秒：连接 + WebSocket 升级握手（对应 C# 的 connectCts.CancelAfter(10s)）。
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            // 注意：C# ClientWebSocket.KeepAliveInterval 在 .NET 8 及更早发送的是 unsolicited PONG
            // （不要求对端回包）；OkHttp 的 pingInterval 发送 PING 且要求 PONG，而创想固件未必响应
            // PING（探测脚本特意关闭了库级 ping，改用应用层心跳）。所以这里不启用 OkHttp ping，
            // 由应用层 10 秒心跳 + 20 秒空闲看门狗负责保活与判死，行为更贴近 C#。
            .build()
            .also { client = it }

    override suspend fun runSession() {
        val opened = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Result<Unit>>()
        val lastMessage = AtomicLong(System.currentTimeMillis())

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastMessage.set(System.currentTimeMillis())
                handleMessage(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // C# 收到 Binary 帧也是按 UTF-8 当文本处理，这里保持一致。
                lastMessage.set(System.currentTimeMillis())
                handleMessage(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // 对端发起关闭：回一个 close 帧完成挥手；C# 收到 Close 消息即视为会话正常结束。
                runCatching { webSocket.close(1000, null) }
                closed.complete(Result.success(Unit))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(Result.success(Unit))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.completeExceptionally(t)
                closed.complete(Result.failure(t))
            }
        }

        val webSocket = okHttpClient().newWebSocket(
            Request.Builder().url("ws://$host:$port/").build(),
            listener,
        )

        var heartbeatJob: Job? = null
        try {
            try {
                withTimeout(CONNECT_TIMEOUT_MS) { opened.await() }
            } catch (e: TimeoutCancellationException) {
                throw TimeoutException("WebSocket 连接超时（10 秒）")
            } catch (e: SocketTimeoutException) {
                // OkHttp 自己的 connectTimeout 先触发时也是 SocketTimeoutException，按 C# 的 10 秒超时文案处理。
                throw TimeoutException("WebSocket 连接超时（10 秒）")
            }

            isConnected = true
            lastMessage.set(System.currentTimeMillis())

            heartbeatJob = CoroutineScope(coroutineContext).launch {
                heartbeatLoop(webSocket, closed)
            }

            while (currentCoroutineContext()[Job]?.isActive == true) {
                val ended = withTimeoutOrNull(POLL_SLICE_MS) { closed.await() }
                if (ended != null) {
                    // 对端正常关闭：runSession 正常返回，由基类发 Offline 后重连。
                    ended.getOrThrow()
                    return
                }

                // 对应 C# 的 ReceiveAsync(20 秒) 空闲超时：20 秒没收到任何消息判定断线。
                if (System.currentTimeMillis() - lastMessage.get() > IDLE_TIMEOUT_MS) {
                    throw TimeoutException("20 秒内没有收到任何消息，判定为断线")
                }
            }
        } finally {
            withContext(NonCancellable) {
                val established = heartbeatJob != null
                heartbeatJob?.cancel()
                heartbeatJob?.join()
                if (established) {
                    // C# 在 finally 里对 Open 状态发 CloseAsync(NormalClosure, "结束")；给 1 秒完成挥手，否则强制取消。
                    runCatching { webSocket.close(1000, "结束") }
                    val finished = withTimeoutOrNull(CLOSE_WAIT_MS) { closed.await() }
                    if (finished == null) {
                        runCatching { webSocket.cancel() }
                    }
                } else {
                    // 连接/握手还没建立就被取消或超时：直接取消，不必等关闭挥手。
                    runCatching { webSocket.cancel() }
                }
            }
        }
    }

    /** 处理一条完整文本消息（对应 C# HandleMessage）。 */
    private fun handleMessage(webSocket: WebSocket, payload: String) {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) {
            return
        }

        // 打印机主动发心跳时必须回纯文本 ok，否则它会断开连接。
        if (isPrinterHeartbeat(trimmed)) {
            // C# 是 fire-and-forget（_ = SendAsync(...)）；发送失败交给接收循环的空闲看门狗兜底。
            runCatching {
                ReadOnlyGuard.ensureCrealityPayload(ReadOnlyGuard.CrealityOk)
                webSocket.send(ReadOnlyGuard.CrealityOk)
            }
            return
        }

        if (tracker.apply(trimmed)) {
            publish(tracker.build(deviceId))
        }
    }

    private fun isPrinterHeartbeat(payload: String): Boolean {
        if (!payload.startsWith("{")) {
            return false
        }

        val obj = JsonTool.tryParseObject(payload)
        val mode = JsonTool.readString(obj?.get("ModeCode"))
        return mode != null &&
            (mode.equals("heart_beat", ignoreCase = true) || mode.equals("heartbeat", ignoreCase = true))
    }

    /** 每 10 秒发一次心跳（对应 C# HeartbeatLoopAsync）。 */
    private suspend fun heartbeatLoop(webSocket: WebSocket, closed: CompletableDeferred<Result<Unit>>) {
        while (!closed.isCompleted) {
            try {
                delay(HEARTBEAT_INTERVAL_MS)
            } catch (e: CancellationException) {
                return
            }

            if (closed.isCompleted) {
                return
            }

            try {
                val payload = ReadOnlyGuard.crealityHeartbeat(Instant.now())
                // 白名单闸门：心跳和 ok 之外的任何内容都会在这里被拦下。
                ReadOnlyGuard.ensureCrealityPayload(payload)
                if (!webSocket.send(payload)) {
                    return
                }
            } catch (e: Exception) {
                // 发送失败由接收循环的看门狗兜底
                return
            }
        }
    }

    override fun describeError(ex: Throwable): String {
        // OkHttp ping 超时（本适配器未启用 pingInterval，防御性保留）不当作 TCP 超时。
        if (ex is SocketTimeoutException && ex.message?.contains("ping", ignoreCase = true) == true) {
            return "WebSocket 连接失败：" + (ex.message ?: "")
        }

        describeSocketError(ex, host, port)?.let { return it }

        return when (ex) {
            // OkHttp 的 WebSocket 握手失败/读失败都是 IOException 子类（如 ProtocolException、EOFException），
            // 对应 C# 的 WebSocketException 文案。
            is IOException -> "WebSocket 连接失败：" + (ex.message ?: "")
            is TimeoutException -> ex.message ?: ""
            else -> super.describeError(ex)
        }
    }

    companion object {
        private const val DEFAULT_PORT = 9999

        /** 每 10 秒发一次心跳。 */
        private const val HEARTBEAT_INTERVAL_MS = 10_000L

        /** 20 秒没收到任何消息就重连。 */
        private const val IDLE_TIMEOUT_MS = 20_000L

        /** 连接 + 升级握手超时。 */
        private const val CONNECT_TIMEOUT_MS = 10_000L

        /** 空闲看门狗检查间隔。 */
        private const val POLL_SLICE_MS = 500L

        /** 关闭挥手等待上限。 */
        private const val CLOSE_WAIT_MS = 1_000L
    }
}
