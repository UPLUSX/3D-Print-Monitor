// 拓竹序列号兜底识别：8883 端口是自签证书，证书 Subject 的 CN 就是序列号。
// 严格只读：只做 TCP 连接 + TLS 握手读取对端证书，握手一完成立刻关闭连接，
// 绝不发送任何 MQTT 报文（不 CONNECT、不 SUBSCRIBE），不会触发打印机的任何行为。
// 对应 C# 版 src/PrintMonitor.Discovery/BambuCertProbe.cs（逐行对照）。
//
// Android 实现说明：
//  - 用 SSLSocket 完成握手；自签证书为 X.509 v1，无法做证书链/主机名校验，
//    因此使用放行全部证书的 X509TrustManager，并且不设置 endpoint identification。
//  - 只从 certificate.subjectX500Principal.name 读取 CN；不读写任何应用层字节。
//  - 只接受 IPv4 字面量（发现流程传入的都是 IP），不做 DNS 解析；任何失败返回 null，绝不抛异常。
//  - 网络操作在 Dispatchers.IO 上执行。
package com.printmonitor.discovery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** 通过 8883 端口的自签证书 CN 读取拓竹打印机序列号。 */
object BambuCertProbe {
    /** 拓竹本地 MQTT 端口。 */
    const val BAMBU_PORT = 8883

    /** TCP 连接超时（毫秒）。 */
    const val CONNECT_TIMEOUT_MS = 2_000L

    /** TLS 握手超时（毫秒，连接成功之后）。 */
    const val HANDSHAKE_TIMEOUT_MS = 3_000L

    /** 目的只是读证书，不是建立可信连接：放行全部证书（不校验链与主机名）。 */
    private val TRUST_ALL = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            // 只读证书，客户端证书不参与
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            // 放行自签证书
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val SSL_CONTEXT: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(TRUST_ALL), SecureRandom())
        }
    }

    /**
     * 连到 `ip:port` 做 TLS 握手，读证书 Subject 的 CN 作为序列号。
     *
     * 任何失败（非法 IP、连不上、握手失败、没有证书、没有 CN）都返回 null，绝不抛异常。
     * 握手完成后立即关闭连接，不发送任何应用层数据。
     * 取消除外：协程取消时抛出 CancellationException，以便上层及时停止。
     */
    suspend fun readSerial(ip: String?, port: Int = BAMBU_PORT): String? {
        if (ip.isNullOrBlank()) {
            return null
        }

        // 发现流程只传 IPv4 字面量；不做 DNS，避免 "not-an-ip" 之类输入阻塞在域名解析上。
        val bytes = PortScanner.parseIpv4(ip) ?: return null

        return withContext(Dispatchers.IO) {
            var raw: Socket? = null
            var ssl: SSLSocket? = null
            try {
                val address = InetAddress.getByAddress(bytes)
                val baseSocket = Socket()
                raw = baseSocket
                baseSocket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS.toInt())
                if (!baseSocket.isConnected) {
                    return@withContext null
                }

                val socket = SSL_CONTEXT.socketFactory.createSocket(
                    baseSocket,
                    address.hostAddress,
                    port,
                    true,
                ) as SSLSocket
                ssl = socket
                socket.useClientMode = true
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS.toInt()
                socket.startHandshake()

                // 只取证书，不读写任何应用层字节；finally 里立即关闭连接。
                val certificate = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                extractCommonName(certificate?.subjectX500Principal?.name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 连不上、握手失败（协议不匹配、被重置、超时）都返回 null
                null
            } finally {
                runCatching { ssl?.close() }
                runCatching { raw?.close() }
            }
        }
    }

    /**
     * 从证书 Subject 字符串（如 "CN=0300AA000000001, O=Bambu Lab"）解析出 CN 的值。
     * 解析不到返回 null。
     */
    fun extractCommonName(subject: String?): String? {
        if (subject.isNullOrBlank()) {
            return null
        }

        for (part in splitRdns(subject)) {
            val idx = part.indexOf('=')
            if (idx <= 0) {
                continue
            }

            val key = part.substring(0, idx).trim()
            if (!key.equals("CN", ignoreCase = true)) {
                continue
            }

            val value = part.substring(idx + 1).trim().trim('"').trim()
            return if (value.isEmpty()) null else value
        }

        return null
    }

    /**
     * 按逗号切分 RDN，但跳过引号内与被反斜杠转义的逗号。
     * 与 C# 版 `SplitRdns` 行为一致（保留反斜杠与引号，由 [extractCommonName] 去引号）。
     */
    private fun splitRdns(subject: String): List<String> {
        val parts = ArrayList<String>()
        val buffer = StringBuilder()
        var inQuotes = false
        var escaped = false

        for (c in subject) {
            if (escaped) {
                buffer.append(c)
                escaped = false
                continue
            }

            if (c == '\\') {
                buffer.append(c)
                escaped = true
                continue
            }

            if (c == '"') {
                inQuotes = !inQuotes
                buffer.append(c)
                continue
            }

            if (c == ',' && !inQuotes) {
                parts += buffer.toString()
                buffer.setLength(0)
                continue
            }

            buffer.append(c)
        }

        if (buffer.isNotEmpty()) {
            parts += buffer.toString()
        }

        return parts
    }
}
