// 网络异常翻译 + OkHttp 客户端释放的公共小工具。
// 对应 C# 各适配器里的 DescribeError 分支（中文原因文案尽量逐字照搬）。
package com.printmonitor.adapters

import okhttp3.OkHttpClient
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 沿 cause 链找第一个可识别的网络异常并翻译成中文原因；没有则返回 null。
 * 注意：SocketTimeoutException 会命中“TCP 连接超时”；各适配器自己的空闲超时用
 * java.util.concurrent.TimeoutException，不会走到这里。
 */
internal fun describeSocketError(ex: Throwable, host: String, port: Int): String? {
    var current: Throwable? = ex
    while (current != null) {
        val message = describeSingleSocketError(current, host, port)
        if (message != null) {
            return message
        }
        current = current.cause
    }
    return null
}

private fun describeSingleSocketError(ex: Throwable, host: String, port: Int): String? = when (ex) {
    is UnknownHostException -> "主机名无法解析：$host"
    is ConnectException -> {
        val message = ex.message.orEmpty()
        if (message.contains("unreachable", ignoreCase = true)) {
            "网络不可达"
        } else {
            "TCP 连接被拒绝（$port 端口无服务或机器不在线）"
        }
    }
    is NoRouteToHostException -> "网络不可达"
    is SocketTimeoutException -> "TCP 连接超时（主机不可达或被防火墙丢弃）"
    is SocketException -> {
        val message = ex.message.orEmpty()
        if (message.contains("unreachable", ignoreCase = true)) {
            "网络不可达"
        } else {
            "网络错误：" + message.ifEmpty { ex.javaClass.simpleName }
        }
    }
    else -> null
}

/** 停掉一个 OkHttpClient 占用的线程与连接（适配器 stop() 时调用，下次 start() 会重建）。 */
internal fun shutdownOkHttpClient(client: OkHttpClient) {
    runCatching { client.dispatcher.cancelAll() }
    runCatching { client.dispatcher.executorService.shutdown() }
    runCatching { client.connectionPool.evictAll() }
}
