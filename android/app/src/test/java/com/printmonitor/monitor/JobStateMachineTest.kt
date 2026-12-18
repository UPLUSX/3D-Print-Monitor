// 对应 C# tests/PrintMonitor.Monitoring.Tests/JobStateMachineTests.cs。
// 用 JUnit4 逐条移植；状态机是纯同步逻辑，无需协程。
package com.printmonitor.monitor

import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.monitor.StatusFactory.DEVICE_ID
import com.printmonitor.monitor.StatusFactory.T0
import com.printmonitor.monitor.StatusFactory.make
import com.printmonitor.monitor.StatusFactory.persisted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

class JobStateMachineTest {

    private fun single(events: List<PrinterEvent>): PrinterEvent {
        assertEquals(1, events.size)
        return events[0]
    }

    // ———————————————— 正常边沿 ————————————————

    @Test
    fun `首帧只建立基线_不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)

        assertTrue(machine.update(make(JobState.Printing)).isEmpty())
        assertEquals(JobState.Printing, machine.currentState)
    }

    @Test
    fun `完整任务流程产出正确的事件序列`() {
        val machine = JobStateMachine(DEVICE_ID, null)

        assertTrue(machine.update(make(JobState.Idle, 0)).isEmpty())
        assertEquals(PrinterEventKind.Started, single(machine.update(make(JobState.Preparing, 1))).kind)
        // Preparing → Printing：前后都是"进行中"，不产出事件。
        assertTrue(machine.update(make(JobState.Printing, 2)).isEmpty())
        assertEquals(PrinterEventKind.Paused, single(machine.update(make(JobState.Paused, 3))).kind)
        assertEquals(PrinterEventKind.Resumed, single(machine.update(make(JobState.Printing, 4))).kind)

        assertTrue(machine.update(make(JobState.Finished, 5)).isEmpty())
        val finished = single(machine.update(make(JobState.Finished, 7)))

        assertEquals(PrinterEventKind.Finished, finished.kind)
        assertFalse(finished.inferred)
        assertEquals(JobState.Printing, finished.fromState)
        assertEquals(JobState.Finished, finished.toState)
        assertEquals(DEVICE_ID, finished.deviceId)
    }

    @Test
    fun `重复状态不重复产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))

        assertEquals(PrinterEventKind.Started, single(machine.update(make(JobState.Printing, 1))).kind)
        assertTrue(machine.update(make(JobState.Printing, 2)).isEmpty())
        assertTrue(machine.update(make(JobState.Printing, 3)).isEmpty())
        assertTrue(machine.update(make(JobState.Idle, 4)).isEmpty())
        assertTrue(machine.update(make(JobState.Idle, 5)).isEmpty())
    }

    @Test
    fun `进度变化但状态不变时不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Printing, 1))

        val later = make(JobState.Printing, 2).copy(progressPercent = 42.0, layer = 100)

        assertTrue(machine.update(later).isEmpty())
    }

    // ———————————————— 规则 3：防误报 ————————————————

    @Test
    fun `从Idle直接跳到Finished不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))

        assertTrue(machine.update(make(JobState.Finished, 1)).isEmpty())
        assertTrue(machine.update(make(JobState.Finished, 5)).isEmpty())
        assertEquals(JobState.Finished, machine.currentState)
    }

    @Test
    fun `从Unknown直接跳到Finished不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Unknown, 0))

        assertTrue(machine.update(make(JobState.Finished, 1)).isEmpty())
    }

    @Test
    fun `从Idle直接跳到Failed或Cancelled不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))

        assertTrue(machine.update(make(JobState.Failed, 1)).isEmpty())
    }

    @Test
    fun `从Printing到Finished才产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        machine.update(make(JobState.Finished, 1))
        assertEquals(PrinterEventKind.Finished, single(machine.update(make(JobState.Finished, 2))).kind)
    }

    @Test
    fun `从Paused到Finished也产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Paused, 1))

        machine.update(make(JobState.Finished, 2))
        assertEquals(PrinterEventKind.Finished, single(machine.update(make(JobState.Finished, 3))).kind)
    }

    // ———————————————— 规则 4：去抖 ————————————————

    @Test
    fun `Finished第一次只进入去抖等待`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertTrue(machine.update(make(JobState.Finished, 1)).isEmpty())
        assertTrue(machine.isFinishPending)
        assertEquals(JobState.Printing, machine.currentState)
    }

    @Test
    fun `Finished第二次间隔不足一秒时不产出`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertTrue(machine.update(make(JobState.Finished, 10)).isEmpty())
        val events = machine.update(make(JobState.Finished, 10).copy(timestamp = T0.plusSeconds(10).plusMillis(500)))

        assertTrue(events.isEmpty())
        assertTrue(machine.isFinishPending)
    }

    @Test
    fun `Finished第二次间隔满一秒后产出`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertTrue(machine.update(make(JobState.Finished, 10)).isEmpty())
        val events = machine.update(make(JobState.Finished, 10).copy(timestamp = T0.plusSeconds(11)))

        assertEquals(PrinterEventKind.Finished, single(events).kind)
        assertFalse(machine.isFinishPending)
    }

    @Test
    fun `去抖等待期间Snapshot仍保持旧状态_确认后才更新`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        machine.update(make(JobState.Finished, 1))
        assertEquals(JobState.Printing, machine.snapshot().state)

        machine.update(make(JobState.Finished, 3))
        assertEquals(JobState.Finished, machine.snapshot().state)
    }

    @Test
    fun `去抖期间状态又变回去则取消Finished`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertTrue(machine.update(make(JobState.Finished, 1)).isEmpty())
        assertTrue(machine.update(make(JobState.Printing, 2)).isEmpty())
        assertFalse(machine.isFinishPending)

        // 之后就算再看到 Finished，也必须重新走两次确认。
        assertTrue(machine.update(make(JobState.Finished, 10)).isEmpty())
        assertTrue(machine.update(make(JobState.Finished, 10)).isEmpty())
    }

    @Test
    fun `Failed立即产出_不需要二次确认`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        val events = machine.update(make(JobState.Failed, 1, errorCode = "E001"))

        val ev = single(events)
        assertEquals(PrinterEventKind.Failed, ev.kind)
        assertTrue(ev.reason!!.contains("E001"))
    }

    @Test
    fun `Cancelled立即产出`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertEquals(PrinterEventKind.Cancelled, single(machine.update(make(JobState.Cancelled, 1))).kind)
    }

    @Test
    fun `去抖间隔可以通过构造函数调整`() {
        val machine = JobStateMachine(DEVICE_ID, null, Duration.ofMillis(10))
        machine.update(make(JobState.Printing, 0))

        machine.update(make(JobState.Finished, 0))
        assertEquals(
            PrinterEventKind.Finished,
            single(machine.update(make(JobState.Finished, 0).copy(timestamp = T0.plusMillis(20)))).kind,
        )
    }

    // ———————————————— 规则 5：漏报兜底 ————————————————

    @Test
    fun `重启后首帧就是Finished_推断产出完成事件`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing))

        val ev = single(machine.update(make(JobState.Finished, 0)))

        assertEquals(PrinterEventKind.Finished, ev.kind)
        assertTrue(ev.inferred)
        assertEquals(JobState.Printing, ev.fromState)
        assertEquals(JobState.Finished, ev.toState)
        assertFalse(ev.reason.isNullOrBlank())
        assertTrue(ev.reason!!.contains("推断"))
    }

    @Test
    fun `持久化为进行中_首帧Finished都推断`() {
        for (state in listOf(JobState.Printing, JobState.Preparing, JobState.Paused)) {
            val machine = JobStateMachine(DEVICE_ID, persisted(state))

            val ev = single(machine.update(make(JobState.Finished, 0)))

            assertEquals(PrinterEventKind.Finished, ev.kind)
            assertTrue(ev.inferred)
        }
    }

    @Test
    fun `持久化为打印中_首帧Idle且任务变了_推断产出完成事件`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing, "job-old"))

        val ev = single(machine.update(make(JobState.Idle, 0, jobKey = "job-new")))

        assertEquals(PrinterEventKind.Finished, ev.kind)
        assertTrue(ev.inferred)
        assertEquals(JobState.Printing, ev.fromState)
        assertEquals(JobState.Idle, ev.toState)
        assertTrue(ev.reason!!.contains("推断"))
    }

    @Test
    fun `持久化为打印中_首帧Idle但任务没变_不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing, "job-1"))

        assertTrue(machine.update(make(JobState.Idle, 0, jobKey = "job-1")).isEmpty())
    }

    @Test
    fun `持久化为打印中_首帧是Printing_不补发完成`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing, "job-1"))

        assertTrue(machine.update(make(JobState.Printing, 0, jobKey = "job-1")).isEmpty())
    }

    // ———————————————— 规则 6：重启不补发 ————————————————

    @Test
    fun `持久化已经是Finished且任务相同_首帧Finished不补发`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Finished, "job-1"))

        assertTrue(machine.update(make(JobState.Finished, 0, jobKey = "job-1")).isEmpty())
        assertTrue(machine.update(make(JobState.Finished, 5, jobKey = "job-1")).isEmpty())
        assertEquals(JobState.Finished, machine.currentState)
    }

    @Test
    fun `没有持久化状态时首帧Finished不产出事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)

        assertTrue(machine.update(make(JobState.Finished, 0)).isEmpty())
    }

    // ———————————————— 离线 / 在线 ————————————————

    @Test
    fun `Online为false时产出Offline`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))

        val ev = single(machine.update(make(JobState.Idle, 1, online = false)))

        assertEquals(PrinterEventKind.Offline, ev.kind)
        assertEquals(JobState.Offline, ev.toState)
    }

    @Test
    fun `State为Offline时产出Offline`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))

        assertEquals(PrinterEventKind.Offline, single(machine.update(make(JobState.Offline, 1))).kind)
    }

    @Test
    fun `从Offline恢复产出Online`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Idle, 2))

        assertEquals(PrinterEventKind.Online, single(events).kind)
    }

    @Test
    fun `断线后恢复同一个任务不会重复报Started`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        assertEquals(PrinterEventKind.Started, single(machine.update(make(JobState.Printing, 1))).kind)

        machine.update(make(JobState.Offline, 2))
        val events = machine.update(make(JobState.Printing, 3))

        assertEquals(PrinterEventKind.Online, single(events).kind)
    }

    @Test
    fun `断线后恢复的是新任务则补报Started`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Printing, 1, jobKey = "job-1"))
        machine.update(make(JobState.Offline, 2))

        val events = machine.update(make(JobState.Printing, 3, jobKey = "job-2"))

        assertEquals(2, events.size)
        assertTrue(events.any { it.kind == PrinterEventKind.Online })
        assertTrue(events.any { it.kind == PrinterEventKind.Started })
    }

    // ———————————————— 规则 3 扩展：断线期间结束的任务补报 ————————————————

    @Test
    fun `断线期间完成_恢复连接时补报Finished并标记为推断`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Finished, 2))

        assertTrue(events.any { it.kind == PrinterEventKind.Online })
        val finished = single(events.filter { it.kind == PrinterEventKind.Finished })
        assertTrue(finished.inferred)
        assertEquals(JobState.Printing, finished.fromState)
        assertEquals(JobState.Finished, finished.toState)
        assertTrue(finished.reason!!.contains("断线期间完成"))
    }

    @Test
    fun `断线期间失败_恢复连接时补报Failed并标记为推断`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Failed, 2, errorCode = "E001"))

        val failed = single(events.filter { it.kind == PrinterEventKind.Failed })
        assertTrue(failed.inferred)
        assertEquals(JobState.Printing, failed.fromState)
        assertEquals(JobState.Failed, failed.toState)
        assertTrue(failed.reason!!.contains("断线期间失败"))
        assertTrue(failed.reason!!.contains("E001"))
    }

    @Test
    fun `断线期间取消_恢复连接时补报Cancelled并标记为推断`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Cancelled, 2))

        val cancelled = single(events.filter { it.kind == PrinterEventKind.Cancelled })
        assertTrue(cancelled.inferred)
        assertEquals(JobState.Printing, cancelled.fromState)
        assertEquals(JobState.Cancelled, cancelled.toState)
        assertTrue(cancelled.reason!!.contains("断线期间取消"))
    }

    @Test
    fun `断线期间任务被清掉_恢复后Idle且任务标识变了_补报Finished`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0, jobKey = "job-1"))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Idle, 2, jobKey = "job-2"))

        val finished = single(events.filter { it.kind == PrinterEventKind.Finished })
        assertTrue(finished.inferred)
        assertEquals(JobState.Printing, finished.fromState)
        assertEquals(JobState.Idle, finished.toState)
        assertTrue(finished.reason!!.contains("断线期间结束"))
    }

    @Test
    fun `断线期间任务被清掉_恢复后Idle且任务标识没变_保守不补报`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0, jobKey = "job-1"))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Idle, 2, jobKey = "job-1"))

        assertFalse(events.any { it.kind == PrinterEventKind.Finished })
        assertTrue(events.any { it.kind == PrinterEventKind.Online })
    }

    @Test
    fun `断线前是空闲_恢复后Finished_不补报`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Finished, 2))

        assertFalse(events.any { it.kind == PrinterEventKind.Finished })
        assertTrue(events.any { it.kind == PrinterEventKind.Online })
    }

    @Test
    fun `断线前是空闲锁存态_恢复后仍是Finished_不补报`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Finished, 1))
        machine.update(make(JobState.Finished, 2))
        machine.update(make(JobState.Offline, 3))

        val events = machine.update(make(JobState.Finished, 4))

        assertFalse(events.any { it.kind == PrinterEventKind.Finished })
        assertFalse(events.any { it.kind == PrinterEventKind.Failed })
        assertFalse(events.any { it.kind == PrinterEventKind.Cancelled })
    }

    @Test
    fun `断线前是空闲_恢复后Failed或Cancelled_不补报`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Idle, 0))
        machine.update(make(JobState.Offline, 1))

        assertFalse(machine.update(make(JobState.Failed, 2)).any { it.kind == PrinterEventKind.Failed })
    }

    @Test
    fun `断线前是进行中的任意一种_恢复后Finished都补报`() {
        for (stateBeforeOffline in listOf(JobState.Printing, JobState.Preparing, JobState.Paused)) {
            val machine = JobStateMachine(DEVICE_ID, null)
            machine.update(make(stateBeforeOffline, 0))
            machine.update(make(JobState.Offline, 1))

            val events = machine.update(make(JobState.Finished, 2))

            val finished = single(events.filter { it.kind == PrinterEventKind.Finished })
            assertTrue(finished.inferred)
            assertEquals(stateBeforeOffline, finished.fromState)
        }
    }

    @Test
    fun `断线期间完成后不再重复补报`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))
        machine.update(make(JobState.Finished, 2))

        assertTrue(machine.update(make(JobState.Finished, 5)).isEmpty())
    }

    @Test
    fun `断线期间补报后Snapshot反映新状态`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))
        machine.update(make(JobState.Finished, 2))

        assertEquals(JobState.Finished, machine.snapshot().state)
    }

    @Test
    fun `持久化为打印中且首帧就离线_恢复后Finished补报`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing, "job-1"))
        machine.update(make(JobState.Offline, 0))

        val events = machine.update(make(JobState.Finished, 1))

        val finished = single(events.filter { it.kind == PrinterEventKind.Finished })
        assertTrue(finished.inferred)
        assertEquals(JobState.Printing, finished.fromState)
    }

    @Test
    fun `断线恢复后仍在打印_不补报任何结束事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Offline, 1))

        val events = machine.update(make(JobState.Printing, 2))

        assertFalse(events.any { it.kind == PrinterEventKind.Finished })
        assertFalse(events.any { it.kind == PrinterEventKind.Failed })
        assertFalse(events.any { it.kind == PrinterEventKind.Cancelled })
    }

    @Test
    fun `首帧就是Offline时也产出离线事件`() {
        val machine = JobStateMachine(DEVICE_ID, null)

        val ev = single(machine.update(make(JobState.Offline, 0)))

        assertEquals(PrinterEventKind.Offline, ev.kind)
        assertEquals(JobState.Unknown, ev.fromState)
        assertEquals(JobState.Offline, ev.toState)
    }

    @Test
    fun `持久化为打印中但首帧Offline_不推断完成`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Printing))

        val ev = single(machine.update(make(JobState.Offline, 0)))

        assertEquals(PrinterEventKind.Offline, ev.kind)
        assertFalse(ev.inferred)
    }

    // ———————————————— Snapshot ————————————————

    @Test
    fun `Snapshot反映最新确认的状态`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0, jobKey = "job-9"))

        val snapshot = machine.snapshot()

        assertEquals(DEVICE_ID, snapshot.deviceId)
        assertEquals(JobState.Printing, snapshot.state)
        assertEquals("job-9", snapshot.jobKey)
        assertEquals("cube.gcode", snapshot.fileName)
    }

    @Test
    fun `Snapshot在状态变化后立即更新`() {
        val machine = JobStateMachine(DEVICE_ID, null)
        machine.update(make(JobState.Printing, 0))
        machine.update(make(JobState.Paused, 1))

        assertEquals(JobState.Paused, machine.snapshot().state)
    }

    @Test
    fun `构造时没有持久化状态则Snapshot为Unknown`() {
        val machine = JobStateMachine(DEVICE_ID, null)

        assertEquals(JobState.Unknown, machine.snapshot().state)
        assertEquals(DEVICE_ID, machine.snapshot().deviceId)
    }

    @Test
    fun `持久化状态会被Snapshot继承`() {
        val machine = JobStateMachine(DEVICE_ID, persisted(JobState.Paused, "job-7"))

        val snapshot = machine.snapshot()

        assertEquals(JobState.Paused, snapshot.state)
        assertEquals("job-7", snapshot.jobKey)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `设备主键为空时抛异常`() {
        JobStateMachine(" ", null)
    }

    // 注意：C# 的「状态为 null 时抛异常」用例（Update(null)）在 Kotlin 里无法等价复现——
    // update 的参数是非空 PrinterStatus，Kotlin 空安全在编译期就禁止传 null，故省略。
}
