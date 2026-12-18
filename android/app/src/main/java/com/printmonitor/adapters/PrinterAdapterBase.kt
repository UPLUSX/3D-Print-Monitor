// 从 C# src/PrintMonitor.Adapters/PrinterAdapterBase.cs 逐行移植。
// 公共部分：事件分发（Flow）、断线先发 Offline、指数退避重连。
// 子类只需要实现一次连接会话 runSession()，抛异常即视为本次会话结束并进入重连；
// 网络 IO 由子类在 Dispatchers.IO 上完成（runLoop 整体跑在 Dispatchers.IO）。
package com.printmonitor.adapters

import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterAdapter
import com.printmonitor.model.PrinterStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.pow
import kotlin.math.round
import kotlin.random.Random

/**
 * 适配器公共部分：Flow 分发、断线 Offline 状态、指数退避重连。
 * 子类只需要实现“一次连接会话”，抛异常即视为本次会话结束并进入重连。
 */
abstract class PrinterAdapterBase(protected val device: Device) : PrinterAdapter {

    /** start()/stop() 串行化：避免 stop 在 join 后释放资源时，并发 start 刚创建的新 OkHttpClient 被误关。 */
    private val lifecycle = Mutex()
    private val publishGate = Any()

    private var loopJob: Job? = null
    private var loopScope: CoroutineScope? = null

    /** 上一条状态去重签名（对应 C# _lastSignature）。 */
    private var lastSignature: String? = null

    @Volatile
    private var connected = false

    // SharedFlow 语义对应 C# 事件：不重放历史；订阅者慢时最多缓存 64 条并丢弃最旧。
    private val _statusChanged = MutableSharedFlow<PrinterStatus>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _errors = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val deviceId: String get() = device.id

    override var isConnected: Boolean
        get() = connected
        protected set(value) {
            connected = value
        }

    override val statusChanged: Flow<PrinterStatus> get() = _statusChanged.asSharedFlow()

    override val errors: Flow<String> get() = _errors.asSharedFlow()

    /** 退避起始值（对应 C# MinBackoff）。 */
    protected open val minBackoffMs: Long get() = 5_000L

    /** 退避上限（对应 C# MaxBackoff）。 */
    protected open val maxBackoffMs: Long get() = 5 * 60_000L

    override suspend fun start() {
        lifecycle.withLock {
            if (loopJob != null) {
                return
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            loopScope = scope
            loopJob = scope.launch { runLoop() }
        }
    }

    override suspend fun stop() {
        lifecycle.withLock {
            val job = loopJob ?: return
            val scope = loopScope
            loopJob = null
            loopScope = null

            job.cancel()
            // 与 C# StopAsync 一样等循环彻底结束；用 NonCancellable 保证调用方自身被取消时也能清理干净。
            withContext(NonCancellable) {
                job.join()
                releaseResources()
            }
            scope?.cancel()
        }
    }

    /** 一次连接会话：连上、订阅、持续收报文。抛出异常表示本次会话结束。 */
    protected abstract suspend fun runSession()

    /** 会话结束（断线）时清空合并镜像，避免旧值残留。 */
    protected open fun resetSessionState() {}

    /** stop() 时释放连接池/客户端等资源；下次 start() 会重新创建。 */
    protected open suspend fun releaseResources() {}

    /** 把连接异常翻译成中文原因。 */
    protected open fun describeError(ex: Throwable): String =
        "连接异常：" + ex.javaClass.simpleName + " " + (ex.message ?: "")

    private suspend fun runLoop() {
        val self = currentCoroutineContext()[Job]
        var attempt = 0

        while (self?.isActive == true) {
            try {
                runSession()
                // 会话正常结束（例如主动关闭），同样按断线处理。
                attempt = 0
            } catch (e: CancellationException) {
                if (self?.isActive != true) {
                    break
                }
                reportError(describeError(e))
                attempt++
            } catch (e: Exception) {
                reportError(describeError(e))
                attempt++
            } finally {
                if (isConnected) {
                    isConnected = false
                    resetSessionState()
                }
                // 无论本次会话是否连上过，结束后都先发一条 Offline 再重连。
                // 首次连接失败时也发，调用方才能知道机器当前不可达（相同内容不会重复触发）。
                publishOffline()
            }

            if (self?.isActive != true) {
                break
            }

            try {
                delay(computeBackoff(attempt))
            } catch (e: CancellationException) {
                break
            }
        }

        if (isConnected) {
            isConnected = false
            publishOffline()
        }
    }

    private fun computeBackoff(attempt: Int): Long {
        val minMs = minBackoffMs.toDouble()
        val maxMs = maxBackoffMs.toDouble()
        val a = if (attempt < 1) 1 else attempt
        val exponent = minOf(a - 1, 20)
        val exp = minMs * 2.0.pow(exponent.toDouble())
        val baseMs = minOf(exp, maxMs)

        // 抖动：±20%，避免多台设备同时重连。
        val jitter = 1.0 + (Random.nextDouble() * 0.4 - 0.2)
        val ms = maxOf(minMs, minOf(maxMs, baseMs * jitter))
        return ms.toLong()
    }

    /** 上报一条状态；与上一条实质相同时不重复触发（对应 C# Publish / BuildSignature）。 */
    protected fun publish(status: PrinterStatus) {
        synchronized(publishGate) {
            val signature = buildSignature(status)
            if (signature == lastSignature) {
                return
            }
            lastSignature = signature
            _statusChanged.tryEmit(status)
        }
    }

    /** 断线时先发一条 Offline 状态，再进入重连。 */
    protected fun publishOffline() {
        publish(
            PrinterStatus(
                deviceId = deviceId,
                online = false,
                state = JobState.Offline,
            )
        )
    }

    protected fun reportError(message: String) {
        _errors.tryEmit(message)
    }

    private fun buildSignature(s: PrinterStatus): String {
        // 进度按 0.1、温度按 1 度取整后比较，避免高频抖动刷屏。
        val progress = s.progressPercent?.let { formatRounded(it, 1) } ?: "-"
        val nozzle = s.nozzleTemp?.let { formatRounded(it, 0) } ?: "-"
        val bed = s.bedTemp?.let { formatRounded(it, 0) } ?: "-"

        return listOf(
            if (s.online) "1" else "0",
            s.state.name,
            s.jobKey ?: "-",
            s.fileName ?: "-",
            s.errorCode ?: "-",
            progress,
            s.remainingMinutes?.toString() ?: "-",
            s.elapsedSeconds?.toString() ?: "-",
            s.layer?.toString() ?: "-",
            s.totalLayers?.toString() ?: "-",
            nozzle,
            bed,
        ).joinToString("|")
    }

    /**
     * C# 是 Math.Round(value, digits).ToString("0.0"/"0")，默认银行家舍入 + 当前区域设置。
     * 这里用 Math.rint（银行家舍入）并固定 Locale.ROOT，避免不同设备语言把小数点变成逗号。
     */
    private fun formatRounded(value: Double, digits: Int): String {
        val factor = if (digits == 1) 10.0 else 1.0
        val rounded = round(value * factor) / factor
        return String.format(Locale.ROOT, if (digits == 1) "%.1f" else "%.0f", rounded)
    }
}
