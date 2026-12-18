// 对应 C# tests/PrintMonitor.Monitoring.Tests/TaskHistoryAndTransitionTests.cs。
// 用内存假存储验证：写入内容正确、顺序正确、失败不影响监控主流程、以及 Running 收敛。
package com.printmonitor.monitor

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import com.printmonitor.model.StateTransitionLog
import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_TIMEOUT_MS = 15_000L

class TaskHistoryAndTransitionTest {

    private val A = "AA:BB:CC:DD:EE:01"

    private val T0: Instant = StatusFactory.T0

    private fun st(
        state: JobState,
        seconds: Int,
        jobKey: String? = "job-1",
        progress: Double? = null,
        layer: Int? = null,
        totalLayers: Int? = null,
        errorCode: String? = null,
    ): PrinterStatus = PrinterStatus(
        deviceId = A,
        online = true,
        state = state,
        jobKey = jobKey,
        fileName = "cube.gcode",
        progressPercent = progress,
        layer = layer,
        totalLayers = totalLayers,
        errorCode = errorCode,
        timestamp = T0.plusSeconds(seconds.toLong()),
    )

    private fun <T> single(items: List<T>): T {
        assertEquals(1, items.size)
        return items[0]
    }

    private fun runningRecord(taskKey: String, startedSeconds: Int): TaskRecord = TaskRecord(
        deviceId = A,
        taskKey = taskKey,
        fileName = "old.gcode",
        startedAt = T0.plusSeconds(startedSeconds.toLong()),
        outcome = TaskOutcome.Running,
    )

    private class Harness(
        val history: TaskHistoryStore = FakeTaskHistoryStore(),
        val transitions: StateTransitionLog = FakeStateTransitionLog(),
        persisted: PersistedJobState? = null,
    ) {
        val registry = FakeDeviceRegistry(
            Device(id = "AA:BB:CC:DD:EE:01", brand = Brands.CREALITY, host = "192.168.1.10", enabled = true),
        )
        val states = if (persisted == null) FakeStateStore() else FakeStateStore(persisted)
        val factory = FakeAdapterFactory()

        val service = MonitorServiceImpl(
            adapterFactory = factory,
            registry = registry,
            credentials = FakeCredentialStore(),
            stateStore = states,
            history = history,
            transitionLog = transitions,
            notifier = FakeNotifier(),
        )

        val events = CopyOnWriteArrayList<PrinterEvent>()
        val diagnostics = CopyOnWriteArrayList<String>()

        private val collectorJobs = mutableListOf<Job>()

        val adapter: FakeAdapter get() = factory.last("AA:BB:CC:DD:EE:01") ?: error("适配器还没创建。")

        suspend fun launchCollectors(scope: CoroutineScope) {
            val ready = CompletableDeferred<Unit>()
            val remaining = AtomicInteger(2)
            val onSubscribed = {
                if (remaining.decrementAndGet() == 0) ready.complete(Unit)
            }
            collectorJobs += scope.launch { service.eventRaised.onStart { onSubscribed() }.collect { events.add(it) } }
            collectorJobs += scope.launch { service.diagnostic.onStart { onSubscribed() }.collect { diagnostics.add(it) } }
            ready.await()
        }

        fun cancelCollectors() {
            collectorJobs.forEach { it.cancel() }
            collectorJobs.clear()
        }

        suspend fun start() {
            service.start()
        }

        suspend fun push(vararg statuses: PrinterStatus) {
            for (s in statuses) {
                adapter.push(s)
            }
            drainWrites()
        }

        /** 设备收集协程在 Dispatchers.Default 上异步处理状态并排入写入链；循环排空直到稳定。 */
        private suspend fun drainWrites() {
            repeat(20) {
                service.flushHistoryWrites()
                delay(5)
            }
            service.flushHistoryWrites()
        }

        fun hasEvent(kind: PrinterEventKind): Boolean = events.any { it.kind == kind }

        fun hasDiagnostic(fragment: String): Boolean = diagnostics.any { it.contains(fragment) }
    }

    private fun runServiceTest(harness: Harness, block: suspend (Harness) -> Unit) {
        runBlocking {
            withTimeout(TEST_TIMEOUT_MS) {
                harness.launchCollectors(this)
                try {
                    block(harness)
                } finally {
                    harness.cancelCollectors()
                    try {
                        harness.service.dispose()
                    } catch (_: Throwable) {
                        // 清理失败不影响测试结论。
                    }
                }
            }
        }
    }

    // ———————————————— 状态时间线 ————————————————

    @Test
    fun `首个状态的持续秒数为null`() {
        val transitions = FakeStateTransitionLog()
        runServiceTest(Harness(transitions = transitions)) { harness ->
            harness.start()

            harness.push(st(JobState.Idle, 0))

            val item = single(transitions.items)
            assertEquals(A, item.deviceId)
            assertEquals(JobState.Unknown, item.fromState)
            assertEquals(JobState.Idle, item.toState)
            assertEquals(T0, item.at)
            assertNull(item.previousStateSeconds)
            assertEquals("cube.gcode", item.fileName)
        }
    }

    @Test
    fun `状态变化时记录上一状态持续秒数`() {
        val transitions = FakeStateTransitionLog()
        runServiceTest(Harness(transitions = transitions)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 0),
                st(JobState.Printing, 10),
                st(JobState.Finished, 25),
            )

            val items = transitions.items
            assertEquals(3, items.size)
            assertNull(items[0].previousStateSeconds)

            assertEquals(JobState.Idle, items[1].fromState)
            assertEquals(JobState.Printing, items[1].toState)
            assertEquals(10.0, items[1].previousStateSeconds!!, 0.0001)

            assertEquals(JobState.Printing, items[2].fromState)
            assertEquals(JobState.Finished, items[2].toState)
            assertEquals(15.0, items[2].previousStateSeconds!!, 0.0001)
            assertEquals(T0.plusSeconds(25), items[2].at)
        }
    }

    @Test
    fun `状态没变不追加`() {
        val transitions = FakeStateTransitionLog()
        runServiceTest(Harness(transitions = transitions)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Printing, 0),
                st(JobState.Printing, 10),
                st(JobState.Printing, 20),
            )

            assertEquals(1, transitions.items.size)
        }
    }

    @Test
    fun `时间戳倒退时不填持续秒数`() {
        val transitions = FakeStateTransitionLog()
        runServiceTest(Harness(transitions = transitions)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 100),
                st(JobState.Printing, 10),
            )

            val items = transitions.items
            assertEquals(2, items.size)
            assertNull(items[1].previousStateSeconds)
        }
    }

    // ———————————————— 任务记录 ————————————————

    @Test
    fun `任务开始建记录_完成时覆盖更新`() {
        val history = FakeTaskHistoryStore()
        runServiceTest(Harness(history = history)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 0),
                st(JobState.Printing, 5),
                st(JobState.Finished, 30),
                st(JobState.Finished, 40, progress = 100.0, layer = 320, totalLayers = 320),
            )

            assertTrue(harness.hasEvent(PrinterEventKind.Started))
            assertTrue(harness.hasEvent(PrinterEventKind.Finished))

            val record = single(history.records)
            assertEquals(A, record.deviceId)
            assertEquals("job-1", record.taskKey)
            assertEquals("cube.gcode", record.fileName)
            assertEquals(T0.plusSeconds(5), record.startedAt)
            assertEquals(T0.plusSeconds(40), record.endedAt)
            assertEquals(TaskOutcome.Finished, record.outcome)
            assertEquals(100.0, record.progressPercent!!, 0.0001)
            assertEquals(320, record.layer)
            assertEquals(320, record.totalLayers)
            assertEquals(false, record.inferred)
        }
    }

    @Test
    fun `任务失败时覆盖更新并带上错误码`() {
        val history = FakeTaskHistoryStore()
        runServiceTest(Harness(history = history)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 0),
                st(JobState.Printing, 5),
                st(JobState.Failed, 20, progress = 42.0, errorCode = "E-17"),
            )

            val record = single(history.records)
            assertEquals(TaskOutcome.Failed, record.outcome)
            assertEquals(T0.plusSeconds(5), record.startedAt)
            assertEquals(T0.plusSeconds(20), record.endedAt)
            assertEquals("E-17", record.errorCode)
            assertEquals(42.0, record.progressPercent!!, 0.0001)
        }
    }

    @Test
    fun `找不到进行中记录时补一条`() {
        val history = FakeTaskHistoryStore()
        val persisted = PersistedJobState(
            deviceId = A,
            state = JobState.Printing,
            jobKey = "job-1",
            fileName = "cube.gcode",
            updatedAt = T0.minusSeconds(300),
        )
        runServiceTest(Harness(history = history, persisted = persisted)) { harness ->
            harness.start()

            // 程序在任务中途启动：首帧就是已完成，没有对应的 Running 记录。
            harness.push(st(JobState.Finished, 10, progress = 100.0))

            assertTrue(harness.hasEvent(PrinterEventKind.Finished))

            val record = single(history.records)
            assertEquals("job-1", record.taskKey)
            assertEquals(TaskOutcome.Finished, record.outcome)
            assertEquals(T0.plusSeconds(10), record.startedAt)
            assertEquals(T0.plusSeconds(10), record.endedAt)
            assertTrue(record.inferred)
        }
    }

    @Test
    fun `任务标识为null时只写状态时间线`() {
        val history = FakeTaskHistoryStore()
        val transitions = FakeStateTransitionLog()
        runServiceTest(Harness(history = history, transitions = transitions)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 0, jobKey = null),
                st(JobState.Printing, 5, jobKey = null),
                st(JobState.Failed, 20, jobKey = null),
            )

            assertTrue(history.records.isEmpty())
            assertEquals(0, history.appendCount)
            assertEquals(3, transitions.items.size)
        }
    }

    // ———————————————— 写入失败不影响主流程 ————————————————

    @Test
    fun `写入失败只记日志不影响监控`() {
        val history = FakeTaskHistoryStore().apply { throwOnWrite = IOException("磁盘已满") }
        val transitions = FakeStateTransitionLog().apply { throwOnWrite = IOException("磁盘已满") }
        runServiceTest(Harness(history = history, transitions = transitions)) { harness ->
            harness.start()

            harness.push(
                st(JobState.Idle, 0),
                st(JobState.Printing, 5),
                st(JobState.Finished, 30),
                st(JobState.Finished, 40),
            )

            assertTrue(harness.hasEvent(PrinterEventKind.Started))
            assertTrue(harness.hasEvent(PrinterEventKind.Finished))
            assertTrue(harness.hasDiagnostic("写入状态时间线 失败"))
            assertTrue(harness.hasDiagnostic("写入任务记录 失败"))
        }
    }

    @Test
    fun `写入失败后监控仍可继续`() {
        val history = FakeTaskHistoryStore().apply { throwOnWrite = IOException("磁盘已满") }
        runServiceTest(Harness(history = history)) { harness ->
            harness.start()

            harness.push(st(JobState.Idle, 0), st(JobState.Printing, 5))

            history.throwOnWrite = null
            harness.push(st(JobState.Cancelled, 20))

            val record = single(history.records)
            assertEquals(TaskOutcome.Cancelled, record.outcome)
        }
    }

    // ———————————————— 进行中记录的收敛（重启/断线遗留的幽灵记录） ————————————————

    @Test
    fun `重启后新任务的进行中记录会把旧记录标为未记录结束`() {
        val history = FakeTaskHistoryStore()
        runServiceTest(Harness(history = history)) { harness ->
            history.appendOrUpdate(runningRecord("old-job", -600))
            harness.start()

            harness.push(st(JobState.Printing, 0, "new-job"))

            val old = single(history.records.filter { it.taskKey == "old-job" })
            assertEquals(TaskOutcome.Interrupted, old.outcome)
            assertNotNull(old.endedAt)

            val current = single(history.records.filter { it.taskKey == "new-job" })
            assertEquals(TaskOutcome.Running, current.outcome)

            // 同一设备任何时候最多一条"进行中"。
            assertEquals(1, history.records.count { it.outcome == TaskOutcome.Running })
        }
    }

    @Test
    fun `结束事件对不上进行中记录时旧记录被收敛`() {
        val history = FakeTaskHistoryStore()
        val persisted = PersistedJobState(
            deviceId = A,
            state = JobState.Printing,
            jobKey = "old-job",
            fileName = "old.gcode",
            updatedAt = T0.minusSeconds(300),
        )
        runServiceTest(Harness(history = history, persisted = persisted)) { harness ->
            history.appendOrUpdate(runningRecord("old-job", -600))
            harness.start()

            // 重启后第一条状态就是完成（漏报兜底），此时 TaskKey 已经变了。
            harness.push(st(JobState.Finished, 5, "new-job"))

            val old = single(history.records.filter { it.taskKey == "old-job" })
            assertEquals(TaskOutcome.Interrupted, old.outcome)

            val finished = single(history.records.filter { it.taskKey == "new-job" })
            assertEquals(TaskOutcome.Finished, finished.outcome)
            assertTrue(finished.inferred)
        }
    }

    @Test
    fun `同一个任务不会被标记为未记录结束`() {
        val history = FakeTaskHistoryStore()
        runServiceTest(Harness(history = history)) { harness ->
            history.appendOrUpdate(runningRecord("job-1", -30))
            harness.start()

            harness.push(st(JobState.Printing, 0, "job-1"))

            val record = single(history.records)
            assertEquals(TaskOutcome.Running, record.outcome)
            assertNull(record.endedAt)
        }
    }

    @Test
    fun `当前任务已有记录时也会收敛更早的遗留记录`() {
        // 真实场景：程序重启后当前任务的记录还在（同 TaskKey），但更早几次重启留下的记录还挂着。
        val history = FakeTaskHistoryStore()
        runServiceTest(Harness(history = history)) { harness ->
            history.appendOrUpdate(runningRecord("older-job", -1200))
            history.appendOrUpdate(runningRecord("current-job", -60))
            harness.start()

            harness.push(st(JobState.Printing, 0, "current-job"))

            val older = single(history.records.filter { it.taskKey == "older-job" })
            assertEquals(TaskOutcome.Interrupted, older.outcome)

            val current = single(history.records.filter { it.taskKey == "current-job" })
            assertEquals(TaskOutcome.Running, current.outcome)
            assertEquals(1, history.records.count { it.outcome == TaskOutcome.Running })
        }
    }

    // 注意：C# 的「不传状态日志时照常监控」「不传任务记录存储时照常监控」两个用例无法等价复现——
    // Kotlin 冻结签名里 history / transitionLog 为必填非空参数，不存在"不传"场景（AppContainer 恒接线）。
}
