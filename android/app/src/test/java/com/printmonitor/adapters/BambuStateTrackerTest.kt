// 对应 C# tests/PrintMonitor.Adapters.Tests/BambuStateTrackerTests.cs。
// 输入输出逐条保持一致（测试方法名也沿用 C# 的名字）。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class BambuStateTrackerTest {

    private val deviceId = "AA:BB:CC:DD:EE:01"

    // 实测全量报文（A1 mini 打印中）里的关键字段
    private val fullRunning = """
        {"print":{"nozzle_temper":239.90625,"bed_temper":70.09375,"chamber_temper":5,
        "mc_print_stage":"2","mc_percent":28,"mc_remaining_time":78,
        "gcode_state":"RUNNING","task_id":"0","subtask_id":"0",
        "subtask_name":"吊坠D定制7x7A1mini.swap.3mf","gcode_file":"吊坠D定制7x7A1mini.swap.3mf",
        "print_type":"local","layer_num":33,"total_layer_num":0,"hms":[],"print_error":0}}
        """

    @Test
    fun `MapState_按_gcode_state_映射`() {
        val cases: List<Pair<String?, JobState>> = listOf(
            "IDLE" to JobState.Idle,
            "PREPARE" to JobState.Preparing,
            "RUNNING" to JobState.Printing,
            "PAUSE" to JobState.Paused,
            "FINISH" to JobState.Finished,
            "FAILED" to JobState.Failed,
            "running" to JobState.Printing,
            "SOMETHING_ELSE" to JobState.Unknown,
            null to JobState.Unknown,
        )
        for ((input, expected) in cases) {
            assertEquals("gcode_state=$input", expected, BambuStateTracker.mapState(input))
        }
    }

    @Test
    fun `状态判定只看_gcode_state_不看_mc_print_stage`() {
        val tracker = BambuStateTracker()

        // 实测：FINISH 时 mc_print_stage 会从 "2" 变成 "1"，print_type 从 local 变成 idle。
        tracker.apply("""{"print":{"gcode_state":"RUNNING","mc_print_stage":"2","print_type":"local","subtask_name":"a.3mf"}}""")
        tracker.apply("""{"print":{"gcode_state":"FINISH","mc_print_stage":"1","print_type":"idle"}}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Finished, status.state)
    }

    @Test
    fun `全量报文_归一化出状态进度温度文件名`() {
        val tracker = BambuStateTracker()
        assertTrue(tracker.apply(fullRunning))

        val status = tracker.build(deviceId)

        assertTrue(status.online)
        assertEquals(JobState.Printing, status.state)
        assertEquals(28.0, status.progressPercent!!, 0.0)
        assertEquals(78L, status.remainingMinutes!!.toLong())
        assertEquals("吊坠D定制7x7A1mini.swap.3mf", status.fileName)
        assertEquals(239.90625, status.nozzleTemp!!, 0.0)
        assertEquals(70.09375, status.bedTemp!!, 0.0)
        assertEquals(33L, status.layer!!.toLong())

        // total_layer_num 为 0 时要容错成 null，而不是 0。
        assertNull(status.totalLayers)
        assertNull(status.errorCode)
    }

    @Test
    fun `增量报文_只带一个字段时_其余字段沿用合并镜像`() {
        val tracker = BambuStateTracker()
        tracker.apply(fullRunning)

        // 实测增量报文经常只带一两个字段。
        tracker.apply("""{"print":{"nozzle_temper":240.5,"command":"push_status","msg":1,"sequence_id":"51372"}}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Printing, status.state)
        assertEquals(28.0, status.progressPercent!!, 0.0)
        assertEquals(78L, status.remainingMinutes!!.toLong())
        assertEquals(240.5, status.nozzleTemp!!, 0.0)
        assertEquals("吊坠D定制7x7A1mini.swap.3mf", status.fileName)
    }

    @Test
    fun `增量报文_缺失关键字段时不崩`() {
        val tracker = BambuStateTracker()
        tracker.apply("""{"print":{"sequence_id":"1"}}""")
        tracker.apply("""{"print":{}}""")
        tracker.apply("not json")
        tracker.apply("""{"info":{"foo":1}}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Unknown, status.state)
        assertNull(status.progressPercent)
        assertNull(status.fileName)
        assertNull(status.jobKey)
    }

    @Test
    fun `列表整体替换_字典递归合并`() {
        val target = LinkedHashMap<String, JsonElement>()
        JsonTool.merge(target, JsonTool.tryParseObject("""{"a":{"b":1,"c":2},"list":[1,2,3]}""")!!)
        JsonTool.merge(target, JsonTool.tryParseObject("""{"a":{"c":9,"d":4},"list":[7]}""")!!)

        val a = target["a"] as JsonObject
        assertEquals(1L, JsonTool.readInt(a["b"])!!.toLong())
        assertEquals(9L, JsonTool.readInt(a["c"])!!.toLong())
        assertEquals(4L, JsonTool.readInt(a["d"])!!.toLong())
        val list = target["list"] as JsonArray
        assertEquals(1, list.size)
        assertEquals(7L, JsonTool.readInt(list[0])!!.toLong())
    }

    @Test
    fun `JobKey_同一任务内保持不变`() {
        val tracker = BambuStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)

        tracker.apply("""{"print":{"gcode_state":"PREPARE","subtask_name":"a.3mf"}}""", t0)
        val first = tracker.build(deviceId)

        tracker.apply("""{"print":{"gcode_state":"RUNNING","mc_percent":10}}""", t0.plusSeconds(5))
        val second = tracker.build(deviceId)

        tracker.apply("""{"print":{"gcode_state":"RUNNING","mc_percent":50}}""", t0.plusSeconds(600))
        val third = tracker.build(deviceId)

        assertEquals("a.3mf|1797094000", first.jobKey)
        assertEquals(first.jobKey, second.jobKey)
        assertEquals(first.jobKey, third.jobKey)
    }

    @Test
    fun `JobKey_重打同一文件时必然变化`() {
        // 实测：本地打印 task_id 恒为 0，同一文件连打两次旧的 JobKey 方案完全一样。
        val tracker = BambuStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)

        tracker.apply("""{"print":{"gcode_state":"PREPARE","task_id":"0","subtask_name":"吊坠D定制7x7P1.3mf"}}""", t0)
        tracker.apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.plusSeconds(4))
        val firstJob = tracker.build(deviceId).jobKey

        tracker.apply("""{"print":{"gcode_state":"FINISH","mc_print_stage":"1","print_type":"idle"}}""", t0.plusSeconds(3600))
        tracker.apply("""{"print":{"gcode_state":"PREPARE","task_id":"0","subtask_name":"吊坠D定制7x7P1.3mf"}}""", t0.plusSeconds(5400))
        tracker.apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.plusSeconds(5404))
        val secondJob = tracker.build(deviceId).jobKey

        assertNotNull(firstJob)
        assertNotNull(secondJob)
        assertNotEquals(firstJob, secondJob)
        assertEquals("吊坠D定制7x7P1.3mf|1797099400", secondJob)
    }

    @Test
    fun `JobKey_暂停后恢复不重新生成`() {
        val tracker = BambuStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)

        tracker.apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf"}}""", t0)
        val running = tracker.build(deviceId).jobKey

        tracker.apply("""{"print":{"gcode_state":"PAUSE"}}""", t0.plusSeconds(100))
        tracker.apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.plusSeconds(500))

        assertEquals(running, tracker.build(deviceId).jobKey)
    }

    @Test
    fun `JobKey_重连后仍在同一任务时沿用断线前的起点`() {
        val tracker = BambuStateTracker()
        val t0 = Instant.ofEpochSecond(1_797_094_000L)

        tracker.apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf","mc_percent":20}}""", t0)
        val before = tracker.build(deviceId).jobKey

        // 断线：清空合并镜像，但任务起点必须保留。
        tracker.reset()
        tracker.apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf","mc_percent":35}}""", t0.plusSeconds(300))

        val after = tracker.build(deviceId).jobKey
        assertEquals(before, after)
    }

    @Test
    fun `JobKey_未识别到任务起点时为_null`() {
        val tracker = BambuStateTracker()
        tracker.apply("""{"print":{"gcode_state":"IDLE","subtask_name":"a.3mf"}}""")

        assertNull(tracker.build(deviceId).jobKey)
    }

    @Test
    fun `错误码_hms_数组与_print_error`() {
        val tracker = BambuStateTracker()
        tracker.apply("""{"print":{"gcode_state":"FAILED","hms":[{"attr":3,"code":117441536}],"print_error":117441536}}""")

        val status = tracker.build(deviceId)
        assertEquals(JobState.Failed, status.state)
        assertEquals("HMS_07000400_00000003;print_error=117441536", status.errorCode)
    }

    @Test
    fun `非法报文_返回_false_且不影响已有镜像`() {
        val tracker = BambuStateTracker()
        assertFalse(tracker.apply("not json"))
        assertFalse(tracker.apply("""{"info":{"foo":1}}"""))
        assertTrue(tracker.apply("""{"gcode_state":"IDLE"}"""))

        val status = tracker.build(deviceId)
        assertEquals(JobState.Idle, status.state)
        assertNull(status.progressPercent)
    }
}
