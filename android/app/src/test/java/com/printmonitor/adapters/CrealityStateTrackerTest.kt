// 对应 C# tests/PrintMonitor.Adapters.Tests/CrealityStateTrackerTests.cs。
// 输入输出逐条保持一致（测试方法名也沿用 C# 的名字）。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrealityStateTrackerTest {

    private val deviceId = "AA:BB:CC:DD:EE:02"

    // 实测完整快照里的关键字段（温度是字符串）
    private val fullSnapshot = """
        { "TotalLayer": 33, "bedTemp0": "69.620000", "boxTemp": 28, "deviceState": 1,
          "err": { "errcode": 0, "key": 0, "value": "" },
          "hostname": "K2 Pro-3A94", "layer": 4, "model": "F012",
          "nozzleTemp": "250.050000", "targetNozzleTemp": 250,
          "printFileName": "/mnt/UDISK/printer_data/gcodes/吊坠C.stl_PETG_2h59m7s.gcode",
          "printJobTime": 2570, "printLeftTime": 8177, "printProgress": 12,
          "printStartTime": 1797094565, "state": 1 }
        """

    @Test
    fun `状态码映射`() {
        val cases: List<Pair<Int?, JobState>> = listOf(
            0 to JobState.Idle,
            1 to JobState.Printing,
            2 to JobState.Finished,
            3 to JobState.Failed,
            4 to JobState.Cancelled,
            5 to JobState.Paused,
            6 to JobState.Paused,
            7 to JobState.Paused,
            8 to JobState.Printing,
            9 to JobState.Preparing,
            99 to JobState.Unknown,
            null to JobState.Unknown,
        )
        for ((code, expected) in cases) {
            assertEquals("state=$code", expected, CrealityStateTracker.mapState(code))
        }
    }

    @Test
    fun `完整快照_归一化`() {
        val tracker = CrealityStateTracker()
        assertTrue(tracker.apply(fullSnapshot))

        val status = tracker.build(deviceId)

        assertEquals(JobState.Printing, status.state)
        assertEquals(2570.0 / (2570.0 + 8177.0) * 100.0, status.progressPercent!!, 0.0)
        assertEquals(137L, status.remainingMinutes!!.toLong())
        assertEquals(2570L, status.elapsedSeconds!!.toLong())
        assertEquals(4L, status.layer!!.toLong())
        assertEquals(33L, status.totalLayers!!.toLong())
        assertEquals(250.05, status.nozzleTemp!!, 0.0)
        assertEquals(69.62, status.bedTemp!!, 0.0)
        assertEquals("吊坠C.stl_PETG_2h59m7s.gcode", status.fileName)
        assertEquals(
            "1797094565|/mnt/UDISK/printer_data/gcodes/吊坠C.stl_PETG_2h59m7s.gcode",
            status.jobKey,
        )
        assertNull(status.errorCode)
    }

    @Test
    fun `进度不用_printProgress`() {
        // printProgress 是 G-code 文件位置，实测明显滞后（这里只有 12）。
        val tracker = CrealityStateTracker()
        tracker.apply(fullSnapshot)

        val status = tracker.build(deviceId)
        assertNotEquals(12.0, status.progressPercent!!, 0.0)
        assertEquals(23.9, Math.rint(status.progressPercent!! * 10.0) / 10.0, 0.0)
    }

    @Test
    fun `增量报文_只带温度时其余字段沿用`() {
        val tracker = CrealityStateTracker()
        tracker.apply(fullSnapshot)

        tracker.apply("""{"nozzleTemp":"251.000000","layer":5}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Printing, status.state)
        assertEquals(5L, status.layer!!.toLong())
        assertEquals(251.0, status.nozzleTemp!!, 0.0)
        assertEquals(2570L, status.elapsedSeconds!!.toLong())
    }

    @Test
    fun `子对象做浅合并`() {
        val tracker = CrealityStateTracker()
        tracker.apply("""{"err":{"errcode":0,"key":0,"value":""},"state":1}""")
        tracker.apply("""{"err":{"errcode":402}}""")

        val status = tracker.build(deviceId)
        assertEquals("errcode=402", status.errorCode)
    }

    @Test
    fun `纯文本与数组不参与合并`() {
        val tracker = CrealityStateTracker()
        assertFalse(tracker.apply("ok"))
        assertFalse(tracker.apply("[1,2,3]"))
        assertFalse(tracker.apply("not json"))

        assertEquals(JobState.Unknown, tracker.build(deviceId).state)
    }

    @Test
    fun `完成态_状态码2`() {
        val tracker = CrealityStateTracker()
        tracker.apply(fullSnapshot)
        tracker.apply("""{"state":2,"printJobTime":10747,"printLeftTime":0}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Finished, status.state)
        assertEquals(100.0, status.progressPercent!!, 0.0)
        assertEquals(0L, status.remainingMinutes!!.toLong())
    }

    @Test
    fun `printStartTime_按整数读`() {
        val tracker = CrealityStateTracker()
        tracker.apply("""{"state":1,"printStartTime":1797094565.0,"printFileName":"a.gcode"}""")

        assertEquals("1797094565|a.gcode", tracker.build(deviceId).jobKey)
    }

    @Test
    fun `进度分母为0时返回null`() {
        assertNull(CrealityStateTracker.computeProgress(0.0, 0.0))
        assertNull(CrealityStateTracker.computeProgress(null, 10.0))
        assertNull(CrealityStateTracker.computeProgress(10.0, null))
    }

    @Test
    fun `elapsedSeconds_按银行家舍入_ToEven`() {
        // C# 源码是 (int)Math.Round(seconds.Value)，即默认的 ToEven（不是 AwayFromZero）。
        val tracker = CrealityStateTracker()
        tracker.apply("""{"state":1,"printJobTime":2570.5,"printLeftTime":100}""")
        assertEquals(2570L, tracker.build(deviceId).elapsedSeconds!!.toLong())

        tracker.apply("""{"printJobTime":2571.5}""")
        assertEquals(2572L, tracker.build(deviceId).elapsedSeconds!!.toLong())
    }
}
