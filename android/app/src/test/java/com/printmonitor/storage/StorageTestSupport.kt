package com.printmonitor.storage

import com.printmonitor.model.JobState
import com.printmonitor.model.StateTransition
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertThrows
import java.io.File
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** 测试里共用的设备主键（与 C# 测试一致）。 */
internal const val DEVICE_A = "AA:BB:CC:DD:EE:01"
internal const val DEVICE_B = "AA:BB:CC:DD:EE:02"

/**
 * 测试辅助：
 * - [T0] 固定为 `2026-01-01T12:00:00+08:00`（与 C# 测试的 `T0` 相同）；
 * - `csharpTime` 按 C# `System.Text.Json` 的 `DateTimeOffset` 默认格式（带 +08:00 偏移）生成时间字符串，
 *   用来构造"C# 版写出来的文件"样本，验证 Android 端能读；
 * - `*Json` 辅助函数用 kotlinx `JsonElement` 手工拼出 C# 风格 JSON（camelCase、枚举文本、null 字段齐全）。
 */
internal object StorageTestSupport {
    /** 2026-01-01 12:00:00 +08:00。 */
    val T0: Instant = OffsetDateTime.parse("2026-01-01T12:00:00+08:00").toInstant()

    fun csharpTime(instant: Instant): String =
        OffsetDateTime.ofInstant(instant, ZoneOffset.ofHours(8)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /** 直接往目标路径写一段 JSON 文本（用来模拟磁盘上已有的 C# 产物/损坏文件）。 */
    fun writeJson(path: File, element: JsonElement) {
        path.parentFile?.mkdirs()
        path.writeText(element.toString(), Charsets.UTF_8)
    }

    /** 目录里残留的 `*.tmp` 临时文件（原子写入后应为空）。 */
    fun tmpFiles(dir: File): List<File> =
        dir.listFiles { file -> file.name.endsWith(".tmp") }?.toList() ?: emptyList()

    /** 断言挂起代码块抛 [IllegalArgumentException]（对应 C# 测试的 `Assert.ThrowsAsync<ArgumentException>`）。 */
    fun assertIllegalArgument(block: suspend () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { block() } }
    }

    // ---------------------------------------------------------------- 状态变化

    fun transitionModel(
        deviceId: String = DEVICE_A,
        from: JobState = JobState.Printing,
        to: JobState = JobState.Finished,
        seconds: Int = 0,
        previousSeconds: Double? = null,
        fileName: String? = "cube.gcode",
    ): StateTransition = StateTransition(
        deviceId = deviceId,
        fromState = from,
        toState = to,
        at = T0.plusSeconds(seconds.toLong()),
        previousStateSeconds = previousSeconds,
        fileName = fileName,
    )

    /** C# `StateTransition` 风格的 JSON：camelCase、枚举文本、时间为 +08:00 偏移、null 字段照写。 */
    fun transitionJson(
        deviceId: String = DEVICE_A,
        from: JobState = JobState.Printing,
        to: JobState = JobState.Finished,
        seconds: Int = 0,
        previousSeconds: Double? = null,
        fileName: String? = "cube.gcode",
    ): JsonObject = buildJsonObject {
        put("deviceId", deviceId)
        put("fromState", from.name)
        put("toState", to.name)
        put("at", csharpTime(T0.plusSeconds(seconds.toLong())))
        put("previousStateSeconds", previousSeconds?.let { JsonPrimitive(it) } ?: JsonNull)
        put("fileName", fileName?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    // ---------------------------------------------------------------- 任务记录

    fun taskRecordModel(
        deviceId: String = DEVICE_A,
        taskKey: String = "task-1",
        startSeconds: Int = 0,
        outcome: TaskOutcome = TaskOutcome.Running,
    ): TaskRecord = TaskRecord(
        deviceId = deviceId,
        taskKey = taskKey,
        fileName = "cube.gcode",
        startedAt = T0.plusSeconds(startSeconds.toLong()),
        outcome = outcome,
    )

    /** C# `TaskRecord` 风格的 JSON：camelCase、枚举文本、时间为 +08:00 偏移、null 字段照写。 */
    fun taskRecordJson(
        deviceId: String = DEVICE_A,
        taskKey: String = "task-1",
        startSeconds: Int = 0,
        outcome: TaskOutcome = TaskOutcome.Running,
    ): JsonObject = buildJsonObject {
        put("deviceId", deviceId)
        put("taskKey", taskKey)
        put("fileName", "cube.gcode")
        put("startedAt", csharpTime(T0.plusSeconds(startSeconds.toLong())))
        put("endedAt", JsonNull)
        put("outcome", outcome.name)
        put("progressPercent", JsonNull)
        put("layer", JsonNull)
        put("totalLayers", JsonNull)
        put("errorCode", JsonNull)
        put("inferred", false)
    }
}
