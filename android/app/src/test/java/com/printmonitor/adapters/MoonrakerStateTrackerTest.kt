// 对应 C# tests/PrintMonitor.Adapters.Tests/MoonrakerStateTrackerTests.cs。
// 输入输出逐条保持一致（测试方法名也沿用 C# 的名字）。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MoonrakerStateTrackerTest {

    private val deviceId = "AA:BB:CC:DD:EE:03"

    private val subscribeResult = """
        {"id":1,"result":{"status":{
          "print_stats":{"filename":"吊坠C.gcode","total_duration":2645.7,"print_duration":2568.5,
            "state":"printing","message":"","info":{"total_layer":33,"current_layer":12}},
          "virtual_sdcard":{"file_path":"/mnt/UDISK/吊坠C.gcode","progress":0.25,"is_active":true},
          "heater_bed":{"temperature":70.0,"target":70.0},
          "extruder":{"temperature":250.0,"target":250.0},
          "toolhead":{"extruder":"extruder"}}}}
        """

    @Test
    fun `状态映射`() {
        val cases: List<Pair<String?, JobState>> = listOf(
            "standby" to JobState.Idle,
            "printing" to JobState.Printing,
            "paused" to JobState.Paused,
            "complete" to JobState.Finished,
            "error" to JobState.Failed,
            "cancelled" to JobState.Cancelled,
            "weird" to JobState.Unknown,
            null to JobState.Unknown,
        )
        for ((state, expected) in cases) {
            assertEquals("state=$state", expected, MoonrakerStateTracker.mapState(state))
        }
    }

    @Test
    fun `订阅响应_归一化`() {
        val tracker = MoonrakerStateTracker()
        assertTrue(tracker.apply(subscribeResult))

        val status = tracker.build(deviceId)

        assertEquals(JobState.Printing, status.state)
        assertEquals(25.0, status.progressPercent!!, 0.0)
        // 2568.5 按 AwayFromZero 四舍五入 → 2569（与 C# Math.Round(..., AwayFromZero) 一致）。
        assertEquals(2569L, status.elapsedSeconds!!.toLong())
        assertEquals(12L, status.layer!!.toLong())
        assertEquals(33L, status.totalLayers!!.toLong())
        assertEquals("吊坠C.gcode", status.fileName)
        assertEquals(250.0, status.nozzleTemp!!, 0.0)
        assertEquals(70.0, status.bedTemp!!, 0.0)
        assertNotNull(status.jobKey)
        assertTrue(status.jobKey!!.startsWith("吊坠C.gcode|"))
    }

    @Test
    fun `一次下发_JSON_数组_逐条处理`() {
        val tracker = MoonrakerStateTracker()
        val payload = """
            [{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"printing","filename":"a.gcode"}},1]},
             {"jsonrpc":"2.0","method":"notify_status_update","params":[{"virtual_sdcard":{"progress":0.5}}]},
             {"jsonrpc":"2.0","method":"notify_proc_stat_update","params":[{"cpu_temp":35.5}]}]
            """

        assertTrue(tracker.apply(payload))

        val status = tracker.build(deviceId)
        assertEquals(JobState.Printing, status.state)
        assertEquals(50.0, status.progressPercent!!, 0.0)
    }

    @Test
    fun `notify_status_update_params_是数组时逐条合并`() {
        val tracker = MoonrakerStateTracker()
        val payload = """
            {"jsonrpc":"2.0","method":"notify_status_update","params":[
              {"print_stats":{"state":"printing","filename":"a.gcode"}},
              {"heater_bed":{"temperature":65.0}},
              {"extruder1":{"temperature":210.0}}]}
            """

        assertTrue(tracker.apply(payload))

        val status = tracker.build(deviceId)
        assertEquals(JobState.Printing, status.state)
        assertEquals(65.0, status.bedTemp!!, 0.0)
        // 未指定 toolhead 时退回第一个存在的挤出机。
        assertEquals(210.0, status.nozzleTemp!!, 0.0)
    }

    @Test
    fun `分支固件把对象表直接放在_params_里`() {
        val tracker = MoonrakerStateTracker()
        val payload = """
            {"jsonrpc":"2.0","method":"notify_status_update","params":{"print_stats":{"state":"complete"},"virtual_sdcard":{"progress":1.0}}}
            """

        assertTrue(tracker.apply(payload))
        assertEquals(JobState.Finished, tracker.build(deviceId).state)
    }

    @Test
    fun `缺失的挤出机对象不崩`() {
        val tracker = MoonrakerStateTracker()
        tracker.apply("""{"id":1,"result":{"status":{"print_stats":{"state":"standby"},"heater_bed":{"temperature":20.0}}}}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Idle, status.state)
        assertNull(status.nozzleTemp)
        assertEquals(20.0, status.bedTemp!!, 0.0)
    }

    @Test
    fun `活动挤出机缺失时退回第一个存在的挤出机`() {
        val tracker = MoonrakerStateTracker()
        tracker.apply("""{"id":1,"result":{"status":{"print_stats":{"state":"printing"},"extruder2":{"temperature":215.0},"toolhead":{"extruder":"extruder3"}}}}""")

        assertEquals(215.0, tracker.build(deviceId).nozzleTemp!!, 0.0)
    }

    @Test
    fun `info_层数为_null_时退回_virtual_sdcard`() {
        val tracker = MoonrakerStateTracker()
        tracker.apply(
            """
            {"id":1,"result":{"status":{
              "print_stats":{"state":"printing","filename":"a.gcode","info":{"total_layer":null,"current_layer":null}},
              "virtual_sdcard":{"progress":0.12,"layer":4,"layer_count":33}}}}
            """
        )

        val status = tracker.build(deviceId)
        assertEquals(4L, status.layer!!.toLong())
        assertEquals(33L, status.totalLayers!!.toLong())
    }

    @Test
    fun `完成态_complete_保持时状态不变`() {
        val tracker = MoonrakerStateTracker()
        tracker.apply("""{"id":1,"result":{"status":{"print_stats":{"state":"complete","filename":"a.gcode"},"virtual_sdcard":{"progress":1.0}}}}""")
        tracker.apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"complete"}}]}""")

        assertEquals(JobState.Finished, tracker.build(deviceId).state)
    }

    @Test
    fun `换文件时_JobKey_变化`() {
        val tracker = MoonrakerStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)

        tracker.apply("""{"id":1,"result":{"status":{"print_stats":{"state":"printing","filename":"a.gcode","print_duration":100}}}}""")
        val first = tracker.build(deviceId, t0).jobKey

        tracker.apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"complete"}}]}""")
        tracker.apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"printing","filename":"b.gcode","print_duration":0}}]}""")
        val second = tracker.build(deviceId, t0.plusSeconds(600)).jobKey

        assertNotNull(first)
        assertNotNull(second)
        assertNotEquals(first, second)
        // 没有固件起始时间时回退到 now - print_duration。
        assertEquals("a.gcode|1797093900", first)
        assertEquals("b.gcode|1797094600", second)
    }

    @Test
    fun `非_JSON_报文不崩`() {
        val tracker = MoonrakerStateTracker()
        assertFalse(tracker.apply("不是 JSON"))
        assertFalse(tracker.apply("[]"))
        assertEquals(JobState.Unknown, tracker.build(deviceId).state)
    }

    @Test
    fun `HTTP_轮询响应形状与订阅响应一致`() {
        // 降级轮询的响应本身是 {"result":{"status":{...}}}，和订阅响应同形，走同一条解析路径。
        val tracker = MoonrakerStateTracker()
        val body = """
            {"result":{"eventtime":523560.4,"status":{
              "print_stats":{"filename":"a.gcode","state":"printing","print_duration":600.0,"info":{"total_layer":33,"current_layer":5}},
              "virtual_sdcard":{"progress":0.2},
              "heater_bed":{"temperature":60.0},
              "extruder":{"temperature":210.0}}}}
            """
        assertTrue(tracker.apply(body))
        val status = tracker.build(deviceId)
        assertEquals(JobState.Printing, status.state)
        assertEquals(20.0, status.progressPercent!!, 0.0)
        assertEquals(600L, status.elapsedSeconds!!.toLong())
        assertEquals(5L, status.layer!!.toLong())
        assertEquals(33L, status.totalLayers!!.toLong())
        assertEquals(210.0, status.nozzleTemp!!, 0.0)
        assertEquals(60.0, status.bedTemp!!, 0.0)
    }

    @Test
    fun `elapsedSeconds_按远离零舍入`() {
        // C# 源码是 (int)Math.Round(elapsed.Value, MidpointRounding.AwayFromZero)：0.5 → 1。
        val tracker = MoonrakerStateTracker()
        tracker.apply("""{"id":1,"result":{"status":{"print_stats":{"state":"printing","print_duration":0.5}}}}""")
        assertEquals(1L, tracker.build(deviceId).elapsedSeconds!!.toLong())
    }

    @Test
    fun `cur_print_data_start_time_按_CSharp_现状回退_now_减_print_duration`() {
        // C# 源码多套了一层 ReadObject，数字型 start_time 读不到 → 回退 now - print_duration。
        // 这里锁定该行为（见移植报告“疑似上游 bug”一节），防止无意中改变 C# 兼容行为。
        val tracker = MoonrakerStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)
        tracker.apply(
            """
            {"id":1,"result":{"status":{
              "print_stats":{"state":"printing","filename":"a.gcode","print_duration":50.0},
              "virtual_sdcard":{"progress":0.1,"cur_print_data":{"start_time":1797093500.0}}}}}
            """
        )

        assertEquals("a.gcode|1797093950", tracker.build(deviceId, t0).jobKey)
    }
}
