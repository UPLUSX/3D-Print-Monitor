// 基类行为测试（C# 没有对应测试，但契约明确要求：断线先发 Offline、状态去重）。
// 用可编排的假会话验证 PrinterAdapterBase 的 Flow 分发、去重与 stop 行为。
package com.printmonitor.adapters

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

class PrinterAdapterBaseTest {

    private val deviceId = "AA:BB:CC:DD:EE:04"

    private fun device() = Device(id = deviceId, brand = Brands.BAMBU)

    private class ScriptedAdapter(
        device: Device,
        private val backoffMs: Long,
        private val session: suspend (ScriptedAdapter) -> Unit,
    ) : PrinterAdapterBase(device) {
        override val minBackoffMs: Long get() = backoffMs
        override val maxBackoffMs: Long get() = backoffMs

        override suspend fun runSession() {
            session(this)
        }

        fun emitStatus(status: PrinterStatus) {
            publish(status)
        }

        fun markConnected() {
            isConnected = true
        }
    }

    @Test
    fun `会话异常时先发出_Offline_状态并上报错误`() = runBlocking {
        val adapter = ScriptedAdapter(device(), 60_000L) { throw IllegalStateException("boom") }
        val statuses = CopyOnWriteArrayList<PrinterStatus>()
        val errors = CopyOnWriteArrayList<String>()
        val statusCollector = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            adapter.statusChanged.collect { statuses.add(it) }
        }
        val errorCollector = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            adapter.errors.collect { errors.add(it) }
        }

        try {
            adapter.start()
            withTimeout(5_000L) {
                while (statuses.isEmpty() || errors.isEmpty()) {
                    delay(10)
                }
            }
            adapter.stop()
        } finally {
            statusCollector.cancel()
            errorCollector.cancel()
        }

        assertEquals(1, statuses.size)
        assertEquals(JobState.Offline, statuses[0].state)
        assertFalse(statuses[0].online)
        assertEquals(deviceId, statuses[0].deviceId)
        assertEquals("连接异常：IllegalStateException boom", errors[0])
    }

    @Test
    fun `相同状态不重复发出`() = runBlocking {
        val printing = PrinterStatus(
            deviceId = deviceId,
            online = true,
            state = JobState.Printing,
            progressPercent = 10.0,
            nozzleTemp = 200.0,
            bedTemp = 60.0,
        )
        val adapter = ScriptedAdapter(device(), 60_000L) {
            it.emitStatus(printing)
            // 只有 timestamp 不同、实质字段完全相同 → 应被签名去重。
            it.emitStatus(printing.copy(timestamp = Instant.now()))
            throw IllegalStateException("boom")
        }
        val statuses = CopyOnWriteArrayList<PrinterStatus>()
        val collector = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            adapter.statusChanged.collect { statuses.add(it) }
        }

        try {
            adapter.start()
            withTimeout(5_000L) {
                while (statuses.size < 2) {
                    delay(10)
                }
            }
            adapter.stop()
        } finally {
            collector.cancel()
        }

        assertEquals(2, statuses.size)
        assertEquals(JobState.Printing, statuses[0].state)
        assertEquals(JobState.Offline, statuses[1].state)
        assertFalse(statuses[1].online)
    }

    @Test
    fun `stop_时_已连接会话先发_Offline`() = runBlocking {
        val adapter = ScriptedAdapter(device(), 60_000L) {
            it.markConnected()
            it.emitStatus(
                PrinterStatus(
                    deviceId = deviceId,
                    online = true,
                    state = JobState.Printing,
                    progressPercent = 10.0,
                )
            )
            awaitCancellation()
        }
        val statuses = CopyOnWriteArrayList<PrinterStatus>()
        val collector = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            adapter.statusChanged.collect { statuses.add(it) }
        }

        try {
            adapter.start()
            withTimeout(5_000L) {
                while (statuses.isEmpty()) {
                    delay(10)
                }
            }
            assertEquals(JobState.Printing, statuses[0].state)
            assertTrue(adapter.isConnected)

            adapter.stop()

            withTimeout(5_000L) {
                while (statuses.size < 2) {
                    delay(10)
                }
            }
        } finally {
            collector.cancel()
        }

        assertEquals(JobState.Offline, statuses.last().state)
        assertFalse(statuses.last().online)
        assertFalse(adapter.isConnected)
    }
}
