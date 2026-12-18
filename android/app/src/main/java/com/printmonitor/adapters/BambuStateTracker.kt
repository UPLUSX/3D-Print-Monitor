// 从 C# src/PrintMonitor.Adapters/Bambu/BambuStateTracker.cs 逐行移植。
// 拓竹报文解析：把增量报文合并进镜像，再归一化成 PrinterStatus。纯逻辑，不做任何 IO。
//
// JobKey 由适配器自己维护任务起点：实测本地打印时 task_id / subtask_id 恒为 0，
// 同一文件连打两次 JobKey 完全一样，无法区分任务；报文里也没有任务起始时间字段。
// 因此这里用“进入打印态的边沿 + 本机时间戳”来生成任务标识。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.Locale

class BambuStateTracker {

    /** 合并后的镜像（C# 里是可变 JsonObject；这里用 LinkedHashMap 保持插入顺序）。 */
    private val mergedMap = LinkedHashMap<String, JsonElement>()

    /** 上一条报文归一化后的状态，用于检测任务起点边沿。 */
    private var lastState: JobState = JobState.Unknown

    /** 当前任务起点（Unix 秒）。null 表示还没有识别到任务。 */
    private var jobStartUnixValue: Long? = null

    /** 当前任务的文件名（锁存：任务内首次看到非空名字后不再变）。 */
    private var latchedName: String = ""

    /** 合并后的 print 对象（诊断用）。 */
    val merged: JsonObject get() = JsonObject(LinkedHashMap(mergedMap))

    /** 当前任务起点（Unix 秒），仅用于诊断与测试。 */
    val jobStartUnix: Long? get() = jobStartUnixValue

    /**
     * 清空合并镜像（断线重连后调用）。
     * 任务起点与上一状态**故意保留**：重连后如果仍在打印同一个任务，
     * 必须沿用断线前记录的起点，不能重新生成。
     */
    fun reset() {
        mergedMap.clear()
    }

    /**
     * 处理一条 report 报文。返回 true 表示这次报文带来了可用的 print 字段。
     * [now] 对应 C# 的 DateTimeOffset? now，默认当前时间。
     */
    fun apply(payload: String, now: Instant? = null): Boolean {
        val root = JsonTool.tryParseObject(payload) ?: return false

        // 正常报文形如 {"print": {...}}；个别固件直接下发 print 内容，做一次兜底。
        val print: JsonObject = JsonTool.readObject(root["print"])
            ?: (if (root.containsKey("gcode_state")) root else return false)

        // 增量报文经常只带一两个字段，合并后关键字段可能仍来自历史镜像。
        // 先按“本条报文的状态（没带就沿用镜像）”判断任务起点边沿，
        // 再合并，避免新任务的第一条报文里带的新文件名被当成旧值清掉。
        val incomingState = JsonTool.readString(print["gcode_state"])
        val stateText = incomingState ?: JsonTool.readString(mergedMap["gcode_state"])

        val incomingName = readName(print) ?: readJobName()

        // 增量报文经常只带一两个字段；重连后镜像已清空时，本条报文可能既没有状态也没有文件名。
        // 这种情况下不能动“上一状态”，否则会把同一个任务误判成新任务。
        if (!stateText.isNullOrBlank()) {
            val isNewJob = trackJobStartEdge(mapState(stateText), incomingName, now ?: Instant.now())

            if (isNewJob) {
                // 新任务开始：清掉上一个任务残留的字段。
                // 否则新任务的第一条报文没带进度时，会沿用上一个任务的 100% / 0 分钟。
                for (stale in STALE_JOB_FIELDS) {
                    mergedMap.remove(stale)
                }
            }
        }

        JsonTool.merge(mergedMap, print)

        latchJobName()
        return true
    }

    /**
     * 检测任务起点边沿：gcode_state 从“非进行中”进入 PREPARE / RUNNING 时记录本机时间戳。
     * 状态判定只认 gcode_state；mc_print_stage 与 print_type 仅作辅助，不参与判定。
     * 返回 true 表示识别到了新任务。
     */
    private fun trackJobStartEdge(state: JobState, incomingName: String?, now: Instant): Boolean {
        var isNewJob = false

        if (state == JobState.Preparing || state == JobState.Printing) {
            if (!isJobOngoing(lastState)) {
                jobStartUnixValue = now.epochSecond
                latchedName = ""
                isNewJob = true
            } else if (latchedName.isNotEmpty()) {
                // 断线期间换了任务（边沿丢了）时，用文件名变化兜底识别新任务。
                if (!incomingName.isNullOrBlank() && incomingName != latchedName) {
                    jobStartUnixValue = now.epochSecond
                    latchedName = ""
                    isNewJob = true
                }
            }
        }

        lastState = state
        return isNewJob
    }

    private fun latchJobName() {
        if (latchedName.isNotEmpty()) {
            return
        }

        val name = readJobName()
        if (name != null && name.isNotBlank()) {
            latchedName = name
        }
    }

    private fun readJobName(): String? = readName(mergedMap)

    /** 从任意 print 对象里读任务文件名：优先 subtask_name，其次 gcode_file。 */
    private fun readName(source: Map<String, JsonElement>): String? {
        val subtask = JsonTool.readString(source["subtask_name"])
        if (!subtask.isNullOrBlank()) {
            return subtask
        }

        val gcodeFile = JsonTool.readString(source["gcode_file"])
        return if (gcodeFile.isNullOrBlank()) null else gcodeFile
    }

    /** 把当前镜像归一化成状态快照。 */
    fun build(deviceId: String, timestamp: Instant? = null): PrinterStatus {
        val fileName = readJobName()

        return PrinterStatus(
            deviceId = deviceId,
            online = true,
            state = mapState(JsonTool.readString(mergedMap["gcode_state"])),
            progressPercent = clampPercent(JsonTool.readDouble(mergedMap["mc_percent"])),
            remainingMinutes = JsonTool.readInt(mergedMap["mc_remaining_time"]),
            elapsedSeconds = null,
            layer = positiveOrNull(JsonTool.readInt(mergedMap["layer_num"])),
            totalLayers = positiveOrNull(JsonTool.readInt(mergedMap["total_layer_num"])),
            fileName = fileName,
            nozzleTemp = JsonTool.readDouble(mergedMap["nozzle_temper"]),
            bedTemp = JsonTool.readDouble(mergedMap["bed_temper"]),
            errorCode = buildErrorCode(),
            jobKey = buildJobKey(),
            raw = JsonTool.toJsonString(mergedMap),
            timestamp = timestamp ?: Instant.now(),
        )
    }

    /** JobKey = 文件名 + "|" + 任务起点（Unix 秒）。没有识别到任务起点时为 null。 */
    private fun buildJobKey(): String? =
        jobStartUnixValue?.let { latchedName + "|" + it }

    private fun buildErrorCode(): String? {
        val parts = mutableListOf<String>()

        val hms = mergedMap["hms"]
        if (hms is JsonArray) {
            for (item in hms) {
                val entry = item as? JsonObject ?: continue

                val code = JsonTool.readLong(entry["code"]) ?: continue
                val attr = JsonTool.readLong(entry["attr"]) ?: 0L

                parts.add("HMS_" + formatHex8(code) + "_" + formatHex8(attr))
            }
        }

        val printError = JsonTool.readLong(mergedMap["print_error"])
        if (printError != null && printError != 0L) {
            parts.add("print_error=" + printError)
        }

        return if (parts.isEmpty()) null else parts.joinToString(";")
    }

    /** C# long.ToString("X8")：大写十六进制，至少 8 位；负数按二进制补码输出 16 位。 */
    private fun formatHex8(value: Long): String = String.format(Locale.ROOT, "%08X", value)

    private fun clampPercent(value: Double?): Double? {
        if (value == null || value.isNaN()) {
            return null
        }
        return value.coerceIn(0.0, 100.0)
    }

    private fun positiveOrNull(value: Int?): Int? = if (value != null && value > 0) value else null

    companion object {
        /** 属于“任务进行中”的状态：处于这些状态时不会重新生成任务起点。 */
        private fun isJobOngoing(state: JobState): Boolean =
            state == JobState.Preparing || state == JobState.Printing || state == JobState.Paused

        /** 新任务开始时必须清掉的上一个任务残留字段。 */
        private val STALE_JOB_FIELDS = listOf(
            "subtask_name",
            "gcode_file",
            "mc_percent",
            "mc_remaining_time",
            "layer_num",
            "total_layer_num",
            "hms",
            "print_error",
        )

        /** 状态映射：gcode_state 是唯一依据。 */
        fun mapState(gcodeState: String?): JobState =
            when (gcodeState?.trim()?.uppercase(Locale.ROOT)) {
                "IDLE" -> JobState.Idle
                "PREPARE" -> JobState.Preparing
                "RUNNING" -> JobState.Printing
                "PAUSE" -> JobState.Paused
                "FINISH" -> JobState.Finished
                "FAILED" -> JobState.Failed
                else -> JobState.Unknown
            }
    }
}
