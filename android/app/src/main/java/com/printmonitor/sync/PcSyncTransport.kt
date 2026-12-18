// 同步层的网络传输抽象：把 OkHttp 隔离在 [OkHttpPcSyncTransport] 里，
// 这样 PcSyncClient / AlertSyncCoordinator / PcSyncManager 可以用注入的假传输在 JVM 上测试。
//
// 安全约定：token 只通过 Authorization 头或 WebSocket auth 帧传递；任何异常消息都不含 token、
// 访问码或请求体。
package com.printmonitor.sync

/** 传输层返回的原始 HTTP 响应（UTF-8 文本）。 */
data class RawHttpResponse(
    val status: Int,
    val body: String,
)

/** HTTP 传输接口；网络错误统一抛 [PcSyncNetworkException]。 */
interface PcHttpTransport {
    suspend fun postJson(
        url: String,
        body: String,
        bearer: String? = null,
        timeoutMs: Long? = null,
    ): RawHttpResponse

    suspend fun getJson(
        url: String,
        bearer: String? = null,
        timeoutMs: Long? = null,
    ): RawHttpResponse
}

/** WebSocket 句柄：发送文本帧 / 主动关闭。 */
interface PcWebSocketHandle {
    fun send(text: String)

    fun close(code: Int, reason: String)
}

/** WebSocket 回调（OkHttp 回调线程触发；实现方负责投递到自己的串行队列）。 */
interface PcWebSocketListener {
    fun onOpen()

    fun onMessage(text: String)

    fun onClosed(code: Int, reason: String)

    fun onFailure(message: String)
}

/** WebSocket 传输接口。 */
interface PcWebSocketTransport {
    fun openWebSocket(url: String, listener: PcWebSocketListener): PcWebSocketHandle
}

/**
 * 网络层失败。消息只含异常类型名这类安全信息（不含 URL 查询串、token、访问码、请求/响应体）。
 */
class PcSyncNetworkException(message: String) : Exception(message)
