// 从 C# src/PrintMonitor.Monitoring/NotificationAggregator.cs 移植。
// 通知聚合器：把同一 NotificationKind 的事件在窗口内合并成一条 Notification 再交给 Notifier。
package com.printmonitor.monitor

import com.printmonitor.model.Notification
import com.printmonitor.model.NotificationKind
import com.printmonitor.model.Notifier
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

/**
 * 窗口从该 Kind 的第一条事件开始计时；也可以随时调用 [flush] 立即发出去。
 * [handle] 是非挂起、线程安全的（对应 C# 的 lock）；[flush] / [dispose] 是挂起函数。
 */
class NotificationAggregator(
    private val notifier: Notifier,
    window: Duration = DEFAULT_WINDOW,
    private val displayNameResolver: (String) -> String = { it },
    private val onError: ((String) -> Unit)? = null,
    scope: CoroutineScope? = null,
) {
    private val window: Duration = if (window.isNegative) Duration.ZERO else window

    private val ownedScope: Boolean = scope == null
    private val scope: CoroutineScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val lock = Any()
    private val buckets = mutableMapOf<NotificationKind, Bucket>()
    private var disposed = false

    /** 当前还在窗口里等待合并的通知种类数。 */
    val pendingCount: Int
        get() = synchronized(lock) { buckets.size }

    /** 喂入一条状态机事件；不属于通知范围的直接忽略。 */
    fun handle(event: PrinterEvent) {
        if (disposed) {
            return
        }

        val kind = mapKind(event.kind) ?: return

        synchronized(lock) {
            if (disposed) {
                return
            }

            val bucket = buckets.getOrPut(kind) {
                val captured = kind
                Bucket().also { b ->
                    b.timerJob = scope.launch {
                        delay(window.toMillis())
                        flushKind(captured, cancelTimer = false)
                    }
                }
            }
            bucket.add(event)
        }
    }

    /** 立即把所有还在窗口里的通知发出去。 */
    suspend fun flush() {
        val kinds = synchronized(lock) { buckets.keys.toList() }
        for (kind in kinds) {
            flushKind(kind, cancelTimer = true)
        }
    }

    /** 停止计时器并把剩余通知发出去。 */
    suspend fun dispose() {
        synchronized(lock) {
            if (disposed) {
                return
            }
            disposed = true
        }

        flush()

        synchronized(lock) {
            for (bucket in buckets.values) {
                bucket.cancelTimer()
            }
            buckets.clear()
        }

        if (ownedScope) {
            // 拥有自己的作用域时，dispose 负责把它关掉。
            scope.coroutineContext[Job]?.cancel()
        }
    }

    private suspend fun flushKind(kind: NotificationKind, cancelTimer: Boolean) {
        val bucket: Bucket = synchronized(lock) {
            val b = buckets.remove(kind) ?: return@synchronized null
            if (cancelTimer) {
                b.cancelTimer()
            }
            b
        } ?: return

        if (bucket.items.isEmpty()) {
            return
        }

        try {
            notifier.show(build(kind, bucket.items))
        } catch (ex: Exception) {
            // 通知层出错不能影响监控主流程。
            try {
                onError?.invoke("发送${kind.name}通知失败：${ex.message}")
            } catch (_: Exception) {
                // 忽略。
            }
        }
    }

    private fun build(kind: NotificationKind, items: List<Item>): Notification {
        val ids = items.map { it.deviceId }
        val names = items.map { displayNameResolver(it.deviceId) }

        val body = if (items.size == 1) {
            items[0].describe(names[0])
        } else {
            val lines = items.mapIndexed { index, item -> item.describe(names[index]) }
            "${items.size} 台设备：${lines.joinToString("；")}"
        }

        return Notification(
            kind = kind,
            title = titleOf(kind),
            body = body,
            deviceIds = ids,
            timestamp = Instant.now(),
        )
    }

    private fun titleOf(kind: NotificationKind): String = when (kind) {
        NotificationKind.Finished -> "打印完成"
        NotificationKind.Failed -> "打印失败"
        NotificationKind.Cancelled -> "打印已取消"
        NotificationKind.Offline -> "设备离线"
        NotificationKind.Test -> "连接测试"
    }

    private fun mapKind(kind: PrinterEventKind): NotificationKind? = when (kind) {
        PrinterEventKind.Finished -> NotificationKind.Finished
        PrinterEventKind.Failed -> NotificationKind.Failed
        PrinterEventKind.Cancelled -> NotificationKind.Cancelled
        PrinterEventKind.Offline -> NotificationKind.Offline
        else -> null
    }

    private class Bucket {
        val items = mutableListOf<Item>()
        var timerJob: Job? = null

        fun add(event: PrinterEvent) {
            // 同一台设备在窗口内只保留第一条，避免重复弹。
            if (items.none { it.deviceId.equals(event.deviceId, ignoreCase = true) }) {
                items.add(Item(event))
            }
        }

        fun cancelTimer() {
            timerJob?.cancel()
            timerJob = null
        }
    }

    private class Item(private val event: PrinterEvent) {
        val deviceId: String get() = event.deviceId

        fun describe(displayName: String): String {
            val suffix = if (event.inferred) "（根据上次状态推断）" else ""
            return when (event.kind) {
                PrinterEventKind.Finished -> "$displayName 已完成打印$suffix"
                PrinterEventKind.Failed -> "$displayName 打印失败$suffix" +
                    (event.status?.errorCode?.let { "（错误码 $it）" } ?: "")

                PrinterEventKind.Cancelled -> "$displayName 打印已取消$suffix"
                PrinterEventKind.Offline -> "$displayName 已离线"
                else -> "$displayName 状态变化"
            }
        }
    }

    companion object {
        /** 默认聚合窗口：3 秒。 */
        val DEFAULT_WINDOW: Duration = Duration.ofSeconds(3)
    }
}
