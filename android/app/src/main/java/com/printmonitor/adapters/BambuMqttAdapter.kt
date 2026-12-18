// 从 C# src/PrintMonitor.Adapters/Bambu/BambuMqttAdapter.cs 移植。
// 拓竹 Bambu Lab 本地 MQTT 适配器（mqtts://host:8883，Paho）。
// 严格只读：只会发布 pushall 与 pushing.start 两种报文，且都经过 ReadOnlyGuard 校验。
// 网络 IO 全部跑在基类创建的 Dispatchers.IO 协程里；状态经 Flow 发出。
package com.printmonitor.adapters

import com.printmonitor.model.Device
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.MqttSecurityException
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 拓竹 Bambu Lab 本地 MQTT 适配器（ssl://host:8883）。
 * 严格只读：只会发布 pushall 与 pushing.start 两种报文，且都经过 [ReadOnlyGuard] 校验。
 */
class BambuMqttAdapter(
    device: Device,
    secret: String?,
) : PrinterAdapterBase(device) {

    private val host: String
    private val port: Int
    private val serial: String
    private val secretValue: String
    private val tracker = BambuStateTracker()

    /** pushall 每台每分钟最多一次（-1 表示从未发过，对应 C# DateTimeOffset.MinValue）。 */
    private val lastPushAll = AtomicLong(-1L)

    /** pushing.start 每 5 分钟最多一次。 */
    private val lastPushingStart = AtomicLong(-1L)

    init {
        require(!device.host.isNullOrBlank()) { "拓竹适配器需要 Host" }
        require(!device.serial.isNullOrBlank()) { "拓竹适配器需要 Serial" }
        require(!secret.isNullOrBlank()) { "拓竹适配器需要局域网访问码" }

        host = device.host!!
        port = device.port ?: DEFAULT_PORT
        serial = device.serial!!
        secretValue = secret!!
    }

    private val reportTopic: String get() = "device/$serial/report"
    private val requestTopic: String get() = "device/$serial/request"

    override fun resetSessionState() = tracker.reset()

    override suspend fun runSession() {
        val client = MqttClient(
            "ssl://$host:$port",
            "printmonitor-" + UUID.randomUUID().toString().replace("-", ""),
            MemoryPersistence(),
        )
        // C# 的 connect 有 15 秒 CTS；Paho 的 waitForCompletion 默认无限等待，这里显式设 15 秒。
        client.setTimeToWait(CONNECT_TIMEOUT_MS)

        val job = currentCoroutineContext()[Job]
        val disconnected = CompletableDeferred<Unit>()
        val lastMessage = AtomicLong(System.currentTimeMillis())

        client.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {
                // 主动停止时不算故障，只在非预期断开时报告原因。
                if (job?.isActive == true) {
                    reportError(describeDisconnect(cause))
                }
                disconnected.complete(Unit)
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {
                lastMessage.set(System.currentTimeMillis())

                if (!topic.equals(reportTopic, ignoreCase = true)) {
                    return
                }

                val payload: String = try {
                    String(message?.payload ?: return, Charsets.UTF_8)
                } catch (e: Exception) {
                    return
                }

                handleReportPayload(payload)
            }

            override fun deliveryComplete(token: IMqttDeliveryToken?) {
                // 只读适配器不关心投递完成回调。
            }
        })

        try {
            val options = buildConnectOptions()
            try {
                blocking { client.connect(options) }
            } catch (e: MqttException) {
                currentCoroutineContext().ensureActive()
                if (isConnectTimeout(e)) {
                    throw TimeoutException("连接超时（15 秒内没有完成 MQTT 握手）")
                }
                throw e
            }

            isConnected = true

            try {
                blocking { client.subscribe(reportTopic, 0) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException("订阅 $reportTopic 失败：${e.message}", e)
            }

            tryPushAll(client)

            // 会话主循环：等断线，同时做“长时间没消息”的看门狗。
            while (currentCoroutineContext()[Job]?.isActive == true && !disconnected.isCompleted) {
                val completed = withTimeoutOrNull(WATCHDOG_TICK_MS) { disconnected.await() }
                if (completed != null) {
                    break
                }

                if (System.currentTimeMillis() - lastMessage.get() > IDLE_THRESHOLD_MS) {
                    tryPushingStart(client)
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    if (client.isConnected) {
                        client.disconnect()
                    }
                } catch (_: Exception) {
                    // 断开失败不影响重连
                }
                try {
                    client.close()
                } catch (_: Exception) {
                    // Paho 1.2.5 在 connect 还处于进行中时 close() 会抛 32110（Connect already in progress）。
                    // 先强制断开再关一次，避免残留连接线程；仍失败则忽略（后台连接会在超时后自行结束）。
                    try {
                        client.disconnectForcibly(0, 0)
                    } catch (_: Exception) {
                    }
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun handleReportPayload(payload: String) {
        if (tracker.apply(payload)) {
            publish(tracker.build(deviceId))
        }
    }

    /** 在 Dispatchers.IO 线程上执行 Paho 的阻塞调用；协程取消时中断线程并转成 CancellationException。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> blocking(block: () -> T): T {
        try {
            return runInterruptible { block() }
        } catch (e: Throwable) {
            // 若是外部 stop() 导致的取消，统一转成 CancellationException（对应 C# 的 OperationCanceledException）。
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    private fun buildConnectOptions(): MqttConnectOptions = MqttConnectOptions().apply {
        setUserName(USER_NAME)
        setPassword(secretValue.toCharArray())
        setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1)
        setKeepAliveInterval(30)
        setCleanSession(true)
        setConnectionTimeout(15)
        setSocketFactory(trustAllSocketFactory())
    }

    /**
     * 打印机证书是自签 X.509 v1，必须跳过校验，否则握手失败（对应 C# WithAllowUntrustedCertificates 等）。
     * 与 C# 一样只用于局域网直连打印机，不做任何身份校验。
     *
     * 协议版本：C# 显式 SslProtocols.Tls12 | Tls13。这里用 SSLContext("TLS") + 系统默认协议：
     * 本项目 targetSdk 35，Android 7+ 默认已禁用 TLS 1.0/1.1，API 29+ 默认启用 TLS 1.3，
     * 实际协商范围与 C# 一致；未额外做协议收窄。
     */
    private fun trustAllSocketFactory(): SSLSocketFactory {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        return context.socketFactory
    }

    private suspend fun tryPushAll(client: MqttClient) {
        val now = System.currentTimeMillis()
        val last = lastPushAll.get()
        if (last >= 0L && now - last < PUSH_ALL_INTERVAL_MS) {
            return
        }

        lastPushAll.set(now)
        publishSafe(client, ReadOnlyGuard.BambuPushAll)
    }

    private suspend fun tryPushingStart(client: MqttClient) {
        val now = System.currentTimeMillis()
        val last = lastPushingStart.get()
        if (last >= 0L && now - last < PUSHING_START_INTERVAL_MS) {
            return
        }

        lastPushingStart.set(now)
        publishSafe(client, ReadOnlyGuard.BambuPushingStart)
    }

    private suspend fun publishSafe(client: MqttClient, payload: String) {
        // 白名单闸门：不在白名单里的报文在这里就会被拦下，根本发不出去。
        ReadOnlyGuard.ensureBambuPayload(payload)

        // 注意：Paho 的 MqttMessage 默认 QoS 是 1（不是 0），C# MQTTnet 的 Builder 默认是 AtMostOnce(0)。
        // 这里必须显式设成 0：否则 pushall 会等 PUBACK，Paho 的 MqttClient.publish 会阻塞，
        // 打印机若不回 PUBACK 会卡到 timeToWait（15 秒）后把整个会话判失败。
        val message = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
            setQos(0)
            setRetained(false)
        }
        blocking { client.publish(requestTopic, message) }
    }

    private fun isConnectTimeout(ex: MqttException): Boolean {
        if (ex.reasonCode == MqttException.REASON_CODE_CLIENT_TIMEOUT.toInt()) {
            return true
        }
        var current: Throwable? = ex
        while (current != null) {
            if (current is SocketTimeoutException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun describeDisconnect(cause: Throwable?): String {
        // C#: "MQTT 连接断开：" + e.Reason + 可选（e.Exception.Message）。
        // Paho 只给 cause（或 null），这里用 cause.message / 类名代替 MQTTnet 的 Reason 枚举。
        val reason = cause?.message ?: cause?.javaClass?.simpleName ?: "连接已关闭"
        return "MQTT 连接断开：$reason"
    }

    override fun describeError(ex: Throwable): String {
        val chain = generateSequence<Throwable>(ex) { it.cause }.toList()

        // C#: 先按类型名识别 ConnectingFailed（握手被拒绝），再区分通信/TLS/网络错误。
        val isAuth = ex is MqttSecurityException ||
            chain.any { it is MqttSecurityException } ||
            (ex is MqttException && ex.reasonCode in AUTH_REASON_CODES)
        if (isAuth) {
            return "MQTT 握手被拒绝（访问码或序列号可能不正确）：" + (ex.message ?: "")
        }

        chain.firstOrNull { it is SSLException }?.let { ssl ->
            return "TLS 握手失败：" + (ssl.message ?: "")
        }

        describeSocketError(ex, host, port)?.let { return it }

        if (ex is MqttException) {
            return "MQTT 通信失败：" + (ex.message ?: "")
        }

        if (ex is TimeoutException) {
            return ex.message ?: ""
        }

        return super.describeError(ex)
    }

    companion object {
        private const val DEFAULT_PORT = 8883
        private const val USER_NAME = "bblp"
        private const val CONNECT_TIMEOUT_MS = 15_000L

        /** pushall 每台每分钟最多一次。 */
        private const val PUSH_ALL_INTERVAL_MS = 60_000L

        /** pushing.start 每 5 分钟最多一次。 */
        private const val PUSHING_START_INTERVAL_MS = 5 * 60_000L

        /** 2 分钟没消息就发一次 pushing.start。 */
        private const val IDLE_THRESHOLD_MS = 2 * 60_000L

        /** 看门狗轮询间隔（对应 C# Task.Delay(5s)）。 */
        private const val WATCHDOG_TICK_MS = 5_000L

        private val AUTH_REASON_CODES = setOf(
            MqttException.REASON_CODE_FAILED_AUTHENTICATION.toInt(),
            MqttException.REASON_CODE_NOT_AUTHORIZED.toInt(),
            134, // MQTT 5: Bad User Name or Password
            135, // MQTT 5: Not authorized
        )
    }
}
