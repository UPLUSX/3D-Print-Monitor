// 真实 OkHttp 传输 + PcSyncClient 的端到端 HTTP 测试（本机回环 Socket，不引入新依赖）：
// 验证 §8：token 只在 `Authorization: Bearer` 头，绝不出现在 URL / 请求体；
// 同时回归 §4 ack 请求体必须带 `{"source":"android"}`（避免 encodeDefaults 省略默认值）。
package com.printmonitor.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class OkHttpPcSyncTransportTest {

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    /** 极简 HTTP/1.1 回环服务器：读一个请求、回一个 JSON 响应、关闭连接。 */
    private class RawHttpServer(private val responder: (RecordedRequest) -> Pair<Int, String>) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val requests = CopyOnWriteArrayList<RecordedRequest>()

        private val worker = thread(start = true, isDaemon = true, name = "raw-http-test") {
            try {
                while (!server.isClosed) {
                    server.accept().use { socket ->
                        socket.soTimeout = 10_000
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(" ")
                        if (parts.size < 2) return@use
                        val headers = LinkedHashMap<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        val length = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyChars = CharArray(length)
                        var read = 0
                        while (read < length) {
                            val n = reader.read(bodyChars, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                        val body = String(bodyChars, 0, read)
                        val recorded = RecordedRequest(parts[0], parts[1], headers, body)
                        requests.add(recorded)

                        val (status, responseBody) = responder(recorded)
                        val bytes = responseBody.toByteArray(Charsets.UTF_8)
                        val reason = if (status == 200) "OK" else "Error"
                        val out = socket.getOutputStream()
                        out.write(
                            ("HTTP/1.1 $status $reason\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                // 测试结束关闭 ServerSocket 时的正常退出。
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    @Test
    fun `真实OkHttp传输_令牌只在Authorization头_不在URL与请求体_ack带source`() = runBlocking {
        val server = RawHttpServer { req ->
            when {
                req.method == "POST" && req.path == "/pair" ->
                    200 to """{"token":"tok-abc","pcName":"书房电脑","protocolVersion":1}"""

                req.method == "GET" && req.path == "/snapshot" ->
                    200 to """{"protocolVersion":1,"generatedAt":"2026-12-15T12:00:00Z","devices":[],"accessCodes":{},"alerts":[]}"""

                req.method == "POST" && req.path == "/alerts/a1/ack" ->
                    200 to """{"alertId":"a1","acknowledged":true,"acknowledgedBy":"android","acknowledgedAt":"2026-12-15T12:00:00Z"}"""

                req.method == "POST" && req.path == "/alerts/sync" ->
                    200 to """{"applied":["a1"],"alreadyAcked":[],"unknown":[]}"""

                else -> 404 to """{"error":"not_found"}"""
            }
        }

        try {
            val transport = OkHttpPcSyncTransport()
            val client = PcSyncClient(http = transport, sockets = transport)

            val pair = client.pair("127.0.0.1", server.port, "Pixel 8", "dev-uuid", "1.0.0")
            assertTrue(pair is PairResult.Success)
            val token = (pair as PairResult.Success).response.token
            assertEquals("tok-abc", token)

            val session = PcSyncSession("127.0.0.1", server.port, token, "dev-uuid", "书房电脑")
            assertTrue(client.snapshot(session) is SnapshotResult.Success)
            assertTrue(client.ack(session, "a1") is AckResult.Acked)
            assertTrue(
                client.syncAcks(session, listOf(PendingAck("a1", Instant.parse("2026-12-15T11:59:00Z"))))
                    is AlertSyncResult.Success,
            )

            val requests = server.requests.toList()
            assertEquals(4, requests.size)

            // §2 /pair：不带 Authorization；请求体只有 deviceName/deviceId/appVersion。
            val pairRequest = requests[0]
            assertEquals("POST", pairRequest.method)
            assertEquals("/pair", pairRequest.path)
            assertFalse(pairRequest.headers.containsKey("authorization"))
            assertFalse(pairRequest.path.contains(token))
            assertFalse(pairRequest.body.contains(token))
            assertTrue(pairRequest.body.contains("\"deviceName\":\"Pixel 8\""))
            assertTrue(pairRequest.body.contains("\"deviceId\":\"dev-uuid\""))
            assertTrue(pairRequest.body.contains("\"appVersion\":\"1.0.0\""))

            // §3/§4/§5：Bearer 头带令牌；URL 与请求体都不含令牌（§8）。
            val authed = requests.drop(1)
            assertEquals(listOf("/snapshot", "/alerts/a1/ack", "/alerts/sync"), authed.map { it.path })
            for (req in authed) {
                assertEquals("Bearer tok-abc", req.headers["authorization"])
                assertFalse("token 不应出现在 URL", req.path.contains(token))
                assertFalse("token 不应出现在请求体", req.body.contains(token))
            }

            // §4 ack：请求体必须显式带 source=android（不能因默认值被序列化省略）。
            assertEquals("""{"source":"android"}""", authed[1].body)

            // §5 补交：ackedAt 为 ISO-8601 UTC 秒精度。
            assertTrue(authed[2].body.contains("\"alertId\":\"a1\""))
            assertTrue(authed[2].body.contains("\"ackedAt\":\"2026-12-15T11:59:00Z\""))
        } finally {
            server.close()
        }
    }
}
