// OkHttp 实现：HTTP/1.1 JSON + WebSocket（§1/§6）。依赖已在 app/build.gradle.kts：
// com.squareup.okhttp3:okhttp:4.12.0（未新增任何依赖）。
//
// 安全：token 只放进 `Authorization: Bearer` 头；WebSocket 的 token 只在首帧 auth 里。
// 异常消息只保留异常类型名，不带 URL 查询串、token、访问码或请求/响应体。
package com.printmonitor.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpPcSyncTransport(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val webSocketClient: OkHttpClient = defaultWebSocketClient(),
) : PcHttpTransport, PcWebSocketTransport {

    override suspend fun postJson(
        url: String,
        body: String,
        bearer: String?,
        timeoutMs: Long?,
    ): RawHttpResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        execute(request, timeoutMs)
    }

    override suspend fun getJson(
        url: String,
        bearer: String?,
        timeoutMs: Long?,
    ): RawHttpResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .get()
            .apply { if (bearer != null) header("Authorization", "Bearer $bearer") }
            .build()
        execute(request, timeoutMs)
    }

    override fun openWebSocket(url: String, listener: PcWebSocketListener): PcWebSocketHandle {
        val request = Request.Builder().url(url).build()
        val webSocket: WebSocket = webSocketClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    listener.onOpen()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    listener.onMessage(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // 回一个正常关闭帧，随后 OkHttp 会回调 onClosed。
                    webSocket.close(NORMAL_CLOSURE, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosed(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                    // 只回传异常类型名，避免底层异常文本里带出 URL 信息。
                    listener.onFailure(t.javaClass.simpleName)
                }
            },
        )
        return object : PcWebSocketHandle {
            override fun send(text: String) {
                webSocket.send(text)
            }

            override fun close(code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
    }

    private fun execute(request: Request, timeoutMs: Long?): RawHttpResponse {
        val client = if (timeoutMs != null && timeoutMs > 0) {
            httpClient.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        } else {
            httpClient
        }
        return try {
            client.newCall(request).execute().use { response ->
                RawHttpResponse(
                    status = response.code,
                    body = response.body?.string().orEmpty(),
                )
            }
        } catch (e: IOException) {
            throw PcSyncNetworkException("网络不可达（${e.javaClass.simpleName}）")
        } catch (e: RuntimeException) {
            throw PcSyncNetworkException("请求失败（${e.javaClass.simpleName}）")
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val NORMAL_CLOSURE = 1000

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        fun defaultWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            // 长连接：读超时交给应用层心跳（20s ping / 60s 无 pong 断开），不设 callTimeout。
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
