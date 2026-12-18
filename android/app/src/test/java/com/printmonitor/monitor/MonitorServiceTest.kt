// 对应 C# tests/PrintMonitor.Monitoring.Tests/MonitorServiceTests.cs。
// MonitorServiceImpl 的冻结签名没有 dispatcher 注入，内部用 Dispatchers.Default；测试用
// runBlocking + 真实时间轮询（waitUntil），与 C# 的 WaitUntilAsync 语义一致。
//
// 注意：statusUpdated/eventRaised/diagnostic 是无限热流，收集协程本身不会结束；
// runServiceTest 在测试体结束后取消这些收集协程（否则 runBlocking 会一直等它们），
// 并用 withTimeout 兜底，避免任何挂起拖垮整个测试类。
package com.printmonitor.monitor

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.NotificationKind
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_TIMEOUT_MS = 15_000L

class MonitorServiceTest {

    private val A = "AA:BB:CC:DD:EE:01"
    private val B = "AA:BB:CC:DD:EE:02"

    private fun dev(id: String, brand: String = Brands.CREALITY, enabled: Boolean = true, name: String? = null): Device =
        Device(id = id, brand = brand, host = "192.168.1.10", displayName = name, enabled = enabled)

    private fun st(id: String, state: JobState, at: Instant? = null, jobKey: String? = "job-1"): PrinterStatus =
        PrinterStatus(deviceId = id, online = true, state = state, jobKey = jobKey, timestamp = at ?: Instant.now())

    private suspend fun waitUntil(timeoutMs: Int = 5000, predicate: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!predicate()) {
            if (System.currentTimeMillis() - start > timeoutMs) {
                throw TimeoutException("等待超时")
            }
            delay(10)
        }
    }

    private class Harness(vararg devices: Device) {
        val registry = FakeDeviceRegistry(*devices)
        val notifier = FakeNotifier()
        val credentials = FakeCredentialStore()
        val states = FakeStateStore()
        val factory = FakeAdapterFactory()
        val history = FakeTaskHistoryStore()
        val transitions = FakeStateTransitionLog()

        val service = MonitorServiceImpl(
            adapterFactory = factory,
            registry = registry,
            credentials = credentials,
            stateStore = states,
            history = history,
            transitionLog = transitions,
            notifier = notifier,
        )

        val events = CopyOnWriteArrayList<PrinterEvent>()
        val statuses = CopyOnWriteArrayList<PrinterStatus>()
        val diagnostics = CopyOnWriteArrayList<String>()

        private val collectorJobs = mutableListOf<Job>()

        /** 启动三条热流的收集，并阻塞到三个收集者都已订阅（否则 start() 期间同步发出的事件会丢）。 */
        suspend fun launchCollectors(scope: CoroutineScope) {
            val ready = CompletableDeferred<Unit>()
            val remaining = AtomicInteger(3)
            val onSubscribed = {
                if (remaining.decrementAndGet() == 0) ready.complete(Unit)
            }
            collectorJobs += scope.launch { service.statusUpdated.onStart { onSubscribed() }.collect { statuses.add(it) } }
            collectorJobs += scope.launch { service.eventRaised.onStart { onSubscribed() }.collect { events.add(it) } }
            collectorJobs += scope.launch { service.diagnostic.onStart { onSubscribed() }.collect { diagnostics.add(it) } }
            ready.await()
        }

        fun cancelCollectors() {
            collectorJobs.forEach { it.cancel() }
            collectorJobs.clear()
        }

        fun hasEvent(deviceId: String, kind: PrinterEventKind): Boolean =
            events.any { it.deviceId == deviceId && it.kind == kind }

        fun hasDiagnostic(fragment: String): Boolean =
            diagnostics.any { it.contains(fragment) }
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

    // ———————————————— 启动与隔离 ————————————————

    @Test
    fun `一台设备连接失败不影响另一台`() = runServiceTest(Harness(dev(A), dev(B))) { harness ->
        harness.factory.configure[B] = { adapter -> adapter.startException = IllegalStateException("连不上") }
        harness.service.start()

        waitUntil { harness.hasEvent(B, PrinterEventKind.Offline) }

        val adapterA = harness.factory.last(A)
        assertNotNull(adapterA)

        val t0 = Instant.now()
        adapterA!!.push(st(A, JobState.Printing, t0))
        adapterA.push(st(A, JobState.Finished, t0.plusSeconds(1)))
        adapterA.push(st(A, JobState.Finished, t0.plusSeconds(3)))

        waitUntil { harness.hasEvent(A, PrinterEventKind.Finished) }
        harness.service.aggregatorForTests.flush()

        assertTrue(harness.notifier.items.any { it.kind == NotificationKind.Finished && it.deviceIds.contains(A) })
        assertTrue(harness.notifier.items.any { it.kind == NotificationKind.Offline && it.deviceIds.contains(B) })
        assertTrue(harness.hasDiagnostic("连不上"))

        harness.service.stop()
    }

    @Test
    fun `适配器工厂抛异常时只影响该设备`() = runServiceTest(Harness(dev(A), dev(B))) { harness ->
        harness.factory.throwOnCreate.add(B)
        harness.service.start()

        waitUntil { harness.hasEvent(B, PrinterEventKind.Offline) }
        waitUntil { harness.factory.last(A)?.started == true }

        assertNotNull(harness.factory.last(A))

        harness.service.stop()
    }

    @Test
    fun `拓竹没有访问码时跳过连接并给出提示`() = runServiceTest(Harness(dev(A, brand = Brands.BAMBU))) { harness ->
        harness.service.start()
        delay(100)

        assertTrue(harness.factory.created.isEmpty())
        assertTrue(harness.hasDiagnostic("访问码"))
        assertFalse(harness.hasEvent(A, PrinterEventKind.Offline))

        harness.service.stop()
    }

    @Test
    fun `拓竹有访问码时正常连接`() = runServiceTest(Harness(dev(A, brand = Brands.BAMBU))) { harness ->
        harness.credentials.set(A, "12345678")
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val adapter = harness.factory.last(A)!!
        assertEquals("12345678", adapter.secret)

        harness.service.stop()
    }

    @Test
    fun `停用的设备不连接`() = runServiceTest(Harness(dev(A, enabled = false))) { harness ->
        harness.service.start()
        delay(100)

        assertTrue(harness.factory.created.isEmpty())
        assertEquals(1, harness.service.devices.size)

        harness.service.stop()
    }

    // ———————————————— 状态、事件与持久化 ————————————————

    @Test
    fun `状态更新与事件都会对外抛出`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val adapter = harness.factory.last(A)!!
        adapter.push(st(A, JobState.Idle))
        adapter.push(st(A, JobState.Printing))

        waitUntil { harness.hasEvent(A, PrinterEventKind.Started) }
        assertEquals(2, harness.statuses.size)

        harness.service.stop()
    }

    @Test
    fun `状态机会把最新状态写进状态存储`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val adapter = harness.factory.last(A)!!
        val t0 = Instant.now()
        adapter.push(st(A, JobState.Printing, t0))
        adapter.push(st(A, JobState.Finished, t0.plusSeconds(1)))
        adapter.push(st(A, JobState.Finished, t0.plusSeconds(3)))

        waitUntil { harness.hasEvent(A, PrinterEventKind.Finished) }
        waitUntil { harness.states.peek(A)?.state == JobState.Finished }

        harness.service.stop()
    }

    @Test
    fun `重启后不会重复通知已经完成的任务`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.states.save(PersistedJobState(deviceId = A, state = JobState.Finished, jobKey = "job-1"))
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val adapter = harness.factory.last(A)!!
        adapter.push(st(A, JobState.Finished, Instant.now(), "job-1"))
        adapter.push(st(A, JobState.Finished, Instant.now().plusSeconds(5), "job-1"))

        delay(200)
        harness.service.aggregatorForTests.flush()

        assertFalse(harness.notifier.items.any { it.kind == NotificationKind.Finished })

        harness.service.stop()
    }

    @Test
    fun `漏报兜底会补发一次完成通知`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.states.save(PersistedJobState(deviceId = A, state = JobState.Printing, jobKey = "job-1"))
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        harness.factory.last(A)!!.push(st(A, JobState.Finished, Instant.now(), "job-1"))

        waitUntil { harness.hasEvent(A, PrinterEventKind.Finished) }
        harness.service.aggregatorForTests.flush()

        assertEquals(1, harness.notifier.items.size)
        assertEquals(NotificationKind.Finished, harness.notifier.items[0].kind)

        harness.service.stop()
    }

    @Test
    fun `适配器断线时产出离线状态`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val adapter = harness.factory.last(A)!!
        adapter.push(st(A, JobState.Printing))
        adapter.push(PrinterStatus(deviceId = A, online = false, state = JobState.Offline, timestamp = Instant.now()))

        waitUntil { harness.hasEvent(A, PrinterEventKind.Offline) }

        harness.service.stop()
    }

    @Test
    fun `适配器报错只记日志不崩溃`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        harness.factory.last(A)!!.raiseError("重连中")

        waitUntil { harness.hasDiagnostic("重连中") }

        harness.service.stop()
    }

    @Test
    fun `停止后适配器被释放`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }
        val adapter = harness.factory.last(A)!!

        harness.service.stop()

        assertTrue(adapter.stopped)
    }

    // ———————————————— 增删改 ————————————————

    @Test
    fun `新增设备后立刻开始监控`() = runServiceTest(Harness()) { harness ->
        harness.service.start()
        assertTrue(harness.service.devices.isEmpty())

        harness.service.addOrUpdateDevice(dev(A, name = "新设备"))

        assertEquals(1, harness.service.devices.size)
        assertEquals(1, harness.registry.snapshot.size)
        waitUntil { harness.factory.last(A)?.started == true }

        harness.service.stop()
    }

    @Test
    fun `新增设备时会保存凭证`() = runServiceTest(Harness()) { harness ->
        harness.service.start()

        harness.service.addOrUpdateDevice(dev(A, brand = Brands.BAMBU), "abcd1234")

        assertEquals("abcd1234", harness.credentials.get(A))
        waitUntil { harness.factory.last(A)?.started == true }

        harness.service.stop()
    }

    @Test
    fun `修改设备会重启该设备的连接`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        val first = harness.factory.last(A)!!
        harness.service.addOrUpdateDevice(dev(A, name = "改名了"))

        waitUntil { harness.factory.last(A)?.started == true && harness.factory.last(A) !== first }
        assertTrue(first.stopped)

        harness.service.stop()
    }

    @Test
    fun `移除设备会停掉连接并删除凭证`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.credentials.set(A, "secret")
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }
        val adapter = harness.factory.last(A)!!

        harness.service.removeDevice(A)

        assertTrue(harness.service.devices.isEmpty())
        assertTrue(adapter.stopped)
        assertNull(harness.credentials.get(A))

        harness.service.stop()
    }

    @Test
    fun `重新加载会应用清单变化`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }

        harness.registry.save(listOf(dev(A), dev(B)))
        harness.service.reload()

        assertEquals(2, harness.service.devices.size)
        waitUntil { harness.factory.last(B)?.started == true }

        harness.service.stop()
    }

    @Test
    fun `重新加载会停掉被移除的设备`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }
        val adapter = harness.factory.last(A)!!

        harness.registry.save(emptyList())
        harness.service.reload()

        assertTrue(adapter.stopped)

        harness.service.stop()
    }

    // ———————————————— 测试连接 ————————————————

    @Test
    fun `测试连接返回首帧状态并释放适配器`() = runServiceTest(Harness()) { harness ->
        val device = dev(A)
        harness.factory.configure[A] = { adapter -> adapter.firstStatus = st(A, JobState.Printing) }

        val status = harness.service.testDevice(device, null, 3000)

        assertNotNull(status)
        assertEquals(JobState.Printing, status!!.state)

        val adapter = harness.factory.last(A)!!
        assertTrue(adapter.stopped)
    }

    @Test
    fun `测试连接超时返回null并释放适配器`() = runServiceTest(Harness()) { harness ->
        val device = dev(A)
        harness.factory.configure[A] = { adapter -> adapter.blockOnStart = true }

        val status = harness.service.testDevice(device, null, 150)

        assertNull(status)

        val adapter = harness.factory.last(A)!!
        assertTrue(adapter.stopped)
    }

    @Test
    fun `测试连接连不上时返回null不抛异常`() = runServiceTest(Harness()) { harness ->
        val device = dev(A)
        harness.factory.configure[A] = { adapter -> adapter.startException = IllegalStateException("拒绝连接") }

        val status = harness.service.testDevice(device, null, 2000)

        assertNull(status)
        assertTrue(harness.factory.last(A)!!.stopped)
    }

    @Test
    fun `测试连接会用已保存的凭证`() = runServiceTest(Harness()) { harness ->
        harness.credentials.set(A, "saved-code")
        harness.factory.configure[A] = { adapter -> adapter.firstStatus = st(A, JobState.Idle) }

        harness.service.testDevice(dev(A, brand = Brands.BAMBU), null, 3000)

        assertEquals("saved-code", harness.factory.last(A)!!.secret)
    }

    // ———————————————— 安全 ————————————————

    @Test
    fun `诊断日志里不会出现明文凭证`() = runServiceTest(Harness(dev(A, brand = Brands.BAMBU))) { harness ->
        harness.credentials.set(A, "top-secret-code")
        harness.factory.configure[A] = { adapter ->
            adapter.firstStatus = st(A, JobState.Idle)
            adapter.startException = IllegalStateException("握手失败，访问码 top-secret-code")
        }
        harness.service.start()
        waitUntil { harness.hasEvent(A, PrinterEventKind.Offline) }

        assertTrue(harness.diagnostics.isNotEmpty())
        assertFalse(harness.diagnostics.any { it.contains("top-secret-code") })

        harness.service.stop()
    }

    @Test
    fun `重复启动不会重复连接`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }
        harness.service.start()

        assertEquals(1, harness.factory.created.size)

        harness.service.stop()
    }

    @Test
    fun `释放服务会停掉所有连接`() = runServiceTest(Harness(dev(A))) { harness ->
        harness.service.start()
        waitUntil { harness.factory.last(A)?.started == true }
        val adapter = harness.factory.last(A)!!

        harness.service.dispose()

        assertTrue(adapter.stopped)
    }

    // 注意：C# 的「构造参数为空时抛异常」用例无法等价复现——Kotlin 构造参数全为非空类型，
    // 空安全在编译期就禁止传 null，无需运行时 null 检查。
}
