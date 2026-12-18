// 从 C# src/PrintMonitor.Adapters/Snapmaker/MoonrakerAdapter.cs 移植。
// 快造 U1（Moonraker）适配器：优先 WebSocket（ws://host:7125/websocket），
// 连不上时降级为 HTTP 轮询（GET /printer/objects/query，间隔 2 秒）。
// 传输层统一用 OkHttp；网络 IO 全部跑在基类创建的 Dispatchers.IO 协程里；状态经 Flow 发出。
// 严格只读：只会发送一条订阅报文，经过 ReadOnlyGuard 校验。
package com.printmonitor.adapters

import com.printmonitor.model.Device
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** HTTP 响应非 2xx（对应 C# HttpRequestException，由 DescribeError 映射成“HTTP 请求失败：…”）。 */
internal class HttpRequestException(message: String) : Exception(message)

/**
 * 快造 U1（Moonraker）适配器：优先 WebSocket，失败降级 HTTP 轮询。
 */
class MoonrakerAdapter(device: Device) : PrinterAdapterBase(device) {

    private val host: String
    private val port: Int
    private val tracker = MoonrakerStateTracker()
    private var wsClientValue: OkHttpClient? = null
    private var httpClientValue: OkHttpClient? = null

    init {
        require(!device.host.isNullOrBlank()) { "快造适配器需要 Host" }
        host = device.host!!
        port = device.port ?: DEFAULT_PORT
    }

    override val minBackoffMs: Long get() = 5_000L
    override val maxBackoffMs: Long get() = 2 * 60_000L

    override fun resetSessionState() = tracker.reset()

    override suspend fun releaseResources() {
        wsClientValue?.let { shutdownOkHttpClient(it) }
        wsClientValue = null
        httpClientValue?.let { shutdownOkHttpClient(it) }
        httpClientValue = null
    }

    private fun wsClient(): OkHttpClient =
        wsClientValue ?: OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            // 同创想：不启用 OkHttp pingInterval（PING 要求 PONG）；C# 的 KeepAliveInterval 发的是
            // unsolicited PONG，不要求回包。这里用 60 秒空闲看门狗判死，行为更贴近 C#。
            .build()
            .also { wsClientValue = it }

    private fun httpClient(): OkHttpClient =
        httpClientValue ?: OkHttpClient.Builder()
            // C# HttpClient.Timeout = 5 秒（整体超时）；callTimeout 与之对应，connect/read 也设 5 秒。
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
            .also { httpClientValue = it }

    override suspend fun runSession() {
        try {
            runWebSocketSession()
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            reportError("WebSocket 不可用，降级为 HTTP 轮询：" + describeError(e))
        }

        runHttpPolling()
    }

    private suspend fun runWebSocketSession() {
        val opened = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Result<Unit>>()
        val lastMessage = AtomicLong(System.currentTimeMillis())

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastMessage.set(System.currentTimeMillis())
                handleMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // C# 收到 Binary 帧也是按 UTF-8 当文本处理，这里保持一致。
                lastMessage.set(System.currentTimeMillis())
                handleMessage(bytes.utf8())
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

        val webSocket = wsClient().newWebSocket(
            Request.Builder().url("ws://$host:$port/websocket").build(),
            listener,
        )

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

            // 白名单闸门：只允许订阅这一种报文。
            ReadOnlyGuard.ensureMoonrakerPayload(ReadOnlyGuard.MoonrakerSubscribe)
            if (!webSocket.send(ReadOnlyGuard.MoonrakerSubscribe)) {
                throw IOException("WebSocket 订阅报文发送失败")
            }

            while (currentCoroutineContext()[Job]?.isActive == true) {
                val ended = withTimeoutOrNull(POLL_SLICE_MS) { closed.await() }
                if (ended != null) {
                    // 对端正常关闭：runSession 正常返回，由基类发 Offline 后重连（不降级 HTTP）。
                    ended.getOrThrow()
                    return
                }

                // 对应 C# 的 ReceiveAsync(60 秒) 空闲超时：60 秒没收到任何消息判定断线。
                if (System.currentTimeMillis() - lastMessage.get() > IDLE_TIMEOUT_MS) {
                    throw TimeoutException("60 秒内没有收到任何消息，判定为断线")
                }
            }
        } finally {
            withContext(NonCancellable) {
                // C# 里 Moonraker 的 ClientWebSocket 直接 using 释放（不主动发 close 帧），这里同样直接取消。
                runCatching { webSocket.cancel() }
            }
        }
    }

    private fun handleMessage(payload: String) {
        if (tracker.apply(payload)) {
            publish(tracker.build(deviceId))
        }
    }

    private suspend fun runHttpPolling() {
        val client = httpClient()
        while (currentCoroutineContext()[Job]?.isActive == true) {
            try {
                val body = httpGet(client, "http://$host:$port$QUERY_PATH")

                // 响应本身已经是 {"result":{"status":{...}}}，和订阅响应同形，直接喂给解析器。
                if (tracker.apply(body)) {
                    isConnected = true
                    publish(tracker.build(deviceId))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError("HTTP 轮询失败：" + describeError(e))

                // 轮询失败就退出本次会话，让外层退避重连（并重新尝试 WebSocket）。
                throw e
            }

            try {
                delay(POLL_INTERVAL_MS)
            } catch (e: CancellationException) {
                return
            }
        }
    }

    /** 异步 GET（OkHttp enqueue + 协程挂起），取消时 cancel Call；网络 IO 不阻塞协程线程。 */
    private suspend fun httpGet(client: OkHttpClient, url: String): String =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(Request.Builder().url(url).get().build())
            cont.invokeOnCancellation { runCatching { call.cancel() } }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(wrapHttpFailure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { r ->
                            if (!r.isSuccessful) {
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        HttpRequestException("HTTP ${r.code} ${r.message}")
                                    )
                                }
                                return
                            }

                            val body = r.body?.string() ?: ""
                            if (cont.isActive) {
                                cont.resume(body)
                            }
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) {
                            cont.resumeWithException(wrapHttpFailure(e))
                        }
                    }
                }
            })
        }

    /**
     * HTTP 路径的失败统一尽量归到 HttpRequestException（对应 C# HttpRequestException），
     * 但连接/超时类异常保留原样，交给 describeSocketError 给出更具体的中文原因。
     */
    private fun wrapHttpFailure(e: Throwable): Throwable = when (e) {
        is HttpRequestException,
        is SocketTimeoutException,
        is InterruptedIOException,
        is SocketException,
        is UnknownHostException -> e
        is IOException -> HttpRequestException(e.message ?: e.javaClass.simpleName)
        else -> e
    }

    override fun describeError(ex: Throwable): String {
        // OkHttp ping 超时（本适配器未启用 pingInterval，防御性保留）不当作 TCP 超时。
        if (ex is SocketTimeoutException && ex.message?.contains("ping", ignoreCase = true) == true) {
            return "WebSocket 连接失败：" + (ex.message ?: "")
        }

        describeSocketError(ex, host, port)?.let { return it }

        return when (ex) {
            is HttpRequestException -> "HTTP 请求失败：" + (ex.message ?: "")
            // OkHttp 的 callTimeout 触发时抛 InterruptedIOException("timeout")。
            is InterruptedIOException -> "HTTP 请求超时（5 秒）"
            // OkHttp 的 WebSocket 握手失败/读失败都是 IOException 子类，对应 C# WebSocketException 文案。
            is IOException -> "WebSocket 连接失败：" + (ex.message ?: "")
            is TimeoutException -> ex.message ?: ""
            else -> super.describeError(ex)
        }
    }

    companion object {
        private const val DEFAULT_PORT = 7125

        /** HTTP 轮询间隔。 */
        private const val POLL_INTERVAL_MS = 2_000L

        /** WebSocket 多久没消息就重连。 */
        private const val IDLE_TIMEOUT_MS = 60_000L

        /** 连接 + 升级握手超时。 */
        private const val CONNECT_TIMEOUT_MS = 10_000L

        /** 空闲看门狗检查间隔。 */
        private const val POLL_SLICE_MS = 500L

        private const val QUERY_PATH =
            "/printer/objects/query?print_stats&virtual_sdcard&heater_bed&extruder&extruder1&extruder2&extruder3&toolhead"
    }
}
