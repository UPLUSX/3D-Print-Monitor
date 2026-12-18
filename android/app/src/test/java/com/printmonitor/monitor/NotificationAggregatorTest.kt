// 对应 C# tests/PrintMonitor.Monitoring.Tests/NotificationAggregatorTests.cs。
// 用 kotlinx-coroutines-test 的 runTest + backgroundScope（虚拟时间）验证聚合窗口与 flush。
package com.printmonitor.monitor

import com.printmonitor.model.JobState
import com.printmonitor.model.Notification
import com.printmonitor.model.NotificationKind
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

class NotificationAggregatorTest {

    private fun event(
        kind: PrinterEventKind,
        deviceId: String = "AA:BB:CC:DD:EE:FF",
        inferred: Boolean = false,
        errorCode: String? = null,
    ): PrinterEvent = PrinterEvent(
        deviceId = deviceId,
        kind = kind,
        fromState = JobState.Printing,
        toState = JobState.Finished,
        inferred = inferred,
        status = errorCode?.let { PrinterStatus(deviceId = deviceId, errorCode = it) },
    )

    private fun single(items: List<Notification>): Notification {
        assertEquals(1, items.size)
        return items[0]
    }

    @Test
    fun `窗口内同种事件合并成一条通知`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:01"))
        aggregator.handle(event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:02"))
        aggregator.handle(event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:03"))

        assertTrue(notifier.items.isEmpty())
        assertEquals(1, aggregator.pendingCount)

        aggregator.flush()

        val notification = single(notifier.items)
        assertEquals(NotificationKind.Finished, notification.kind)
        assertEquals(3, notification.deviceIds.size)
        assertTrue(notification.body.contains("AA:BB:CC:DD:EE:01"))
        assertTrue(notification.body.contains("AA:BB:CC:DD:EE:02"))
        assertTrue(notification.body.contains("AA:BB:CC:DD:EE:03"))
    }

    @Test
    fun `不同种类的事件分别通知`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished))
        aggregator.handle(event(PrinterEventKind.Failed))
        aggregator.handle(event(PrinterEventKind.Cancelled))
        aggregator.handle(event(PrinterEventKind.Offline))

        aggregator.flush()

        assertEquals(4, notifier.items.size)
        assertTrue(notifier.items.any { it.kind == NotificationKind.Finished })
        assertTrue(notifier.items.any { it.kind == NotificationKind.Failed })
        assertTrue(notifier.items.any { it.kind == NotificationKind.Cancelled })
        assertTrue(notifier.items.any { it.kind == NotificationKind.Offline })
    }

    @Test
    fun `同一台设备在窗口内只算一次`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished))
        aggregator.handle(event(PrinterEventKind.Finished))

        aggregator.flush()

        val notification = single(notifier.items)
        assertEquals(1, notification.deviceIds.size)
    }

    @Test
    fun `不需要通知的事件被忽略`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Started))
        aggregator.handle(event(PrinterEventKind.Paused))
        aggregator.handle(event(PrinterEventKind.Resumed))
        aggregator.handle(event(PrinterEventKind.Online))

        aggregator.flush()

        assertTrue(notifier.items.isEmpty())
        assertEquals(0, aggregator.pendingCount)
    }

    @Test
    fun `单台设备的通知文案带设备名`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(
            notifier,
            Duration.ofSeconds(30),
            displayNameResolver = { id -> if (id == "AA:BB:CC:DD:EE:FF") "书房打印机" else id },
            scope = backgroundScope,
        )

        aggregator.handle(event(PrinterEventKind.Finished))
        aggregator.flush()

        val notification = single(notifier.items)
        assertEquals("打印完成", notification.title)
        assertTrue(notification.body.contains("书房打印机"))
    }

    @Test
    fun `推断出来的事件文案里会注明`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished, inferred = true))
        aggregator.flush()

        assertTrue(single(notifier.items).body.contains("推断"))
    }

    @Test
    fun `失败通知带错误码`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Failed, errorCode = "E001"))
        aggregator.flush()

        assertTrue(single(notifier.items).body.contains("E001"))
    }

    @Test
    fun `窗口到期后自动发送`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofMillis(80), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished))

        advanceTimeBy(80)
        runCurrent()

        assertEquals(1, notifier.items.size)
    }

    @Test
    fun `Flush之后新事件会开启新的窗口`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:01"))
        aggregator.flush()
        aggregator.handle(event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:02"))
        aggregator.flush()

        assertEquals(2, notifier.items.size)
        assertEquals(1, notifier.items[0].deviceIds.size)
        assertEquals(1, notifier.items[1].deviceIds.size)
    }

    @Test
    fun `通知层抛异常不会影响聚合器`() = runTest {
        val notifier = FakeNotifier().apply { throwOnShow = IllegalStateException("弹窗失败") }
        val errors = mutableListOf<String>()
        val aggregator = NotificationAggregator(
            notifier,
            Duration.ofSeconds(30),
            onError = { message -> errors.add(message) },
            scope = backgroundScope,
        )

        aggregator.handle(event(PrinterEventKind.Finished))
        aggregator.flush()

        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("弹窗失败"))
        assertEquals(0, aggregator.pendingCount)
    }

    @Test
    fun `释放时会把剩余通知发出去`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)

        aggregator.handle(event(PrinterEventKind.Offline))
        aggregator.dispose()

        assertEquals(1, notifier.items.size)
    }

    @Test
    fun `释放之后再喂事件不会抛异常`() = runTest {
        val notifier = FakeNotifier()
        val aggregator = NotificationAggregator(notifier, Duration.ofSeconds(30), scope = backgroundScope)
        aggregator.dispose()

        aggregator.handle(event(PrinterEventKind.Finished))
        aggregator.flush()

        assertTrue(notifier.items.isEmpty())
    }

    // 注意：C# 的「通知器为空时抛异常」用例（new NotificationAggregator(null!)）在 Kotlin 无法等价复现：
    // notifier 参数非空，Kotlin 空安全在编译期就禁止传 null。
}
