// 从 C# src/PrintMonitor.Adapters/Snapmaker/MoonrakerStateTracker.cs 逐行移植。
// 快造 U1（Moonraker）报文解析。
// 处理两个实测踩过的坑：① 一次可能下发 JSON 数组；② notify_status_update 的 params 也可能是数组。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.Locale
import kotlin.math.ceil

class MoonrakerStateTracker {

    private val mergedMap = LinkedHashMap<String, JsonElement>()

    /** 当前任务的文件名（用于生成 JobKey）。 */
    private var jobFile: String? = null

    /** 当前任务的起始时间戳（秒）。 */
    private var jobStartUnix: Long? = null

    /** 合并后的对象表（诊断用）。 */
    val merged: JsonObject get() = JsonObject(LinkedHashMap(mergedMap))

    fun reset() {
        mergedMap.clear()
        jobFile = null
        jobStartUnix = null
    }

    /**
     * 处理一条 WebSocket 文本报文（可能是对象，也可能是数组）。
     * 返回 true 表示这次报文带来了状态字段。
     */
    fun apply(payload: String): Boolean {
        val node = JsonTool.parse(payload) ?: return false

        var any = false
        for (one in enumerate(node)) {
            if (one == null || one is JsonNull) {
                continue
            }

            if (applyOne(one)) {
                any = true
            }
        }

        return any
    }

    private fun enumerate(node: JsonElement?): List<JsonElement?> =
        if (node is JsonArray) node.toList() else listOf(node)

    private fun applyOne(node: JsonElement?): Boolean {
        val msg = node as? JsonObject ?: return false

        val method = JsonTool.readString(msg["method"])

        if (method == "notify_status_update") {
            var any = false
            for (prm in enumerate(msg["params"])) {
                val prmObj = prm as? JsonObject ?: continue

                var status = JsonTool.readObject(prmObj["status"])
                if (status == null && prmObj.keys.any { it in KNOWN_OBJECTS }) {
                    // 分支固件可能直接把对象表放在 params 里。
                    status = prmObj
                }

                if (status != null && merge(status)) {
                    any = true
                }
            }

            return any
        }

        // 订阅响应：{"id":1,"result":{"status":{...}}}
        if (msg.containsKey("result")) {
            val status = JsonTool.readObject(JsonTool.readObject(msg["result"])?.get("status"))
            return status != null && merge(status)
        }

        return false
    }

    /** 按对象合并：对象内逐字段覆盖，缺失对象容忍。 */
    fun merge(status: JsonObject): Boolean {
        var any = false

        for ((key, value) in status) {
            // C#: kv.Value is null 时 continue（JSON null 不覆盖已有值）。
            if (value is JsonNull) {
                continue
            }

            val existing = mergedMap[key]
            if (value is JsonObject && existing is JsonObject) {
                val mergedChild = LinkedHashMap<String, JsonElement>(existing)
                JsonTool.merge(mergedChild, value)
                mergedMap[key] = JsonObject(mergedChild)
            } else {
                mergedMap[key] = value
            }

            any = true
        }

        return any
    }

    /** 把当前镜像归一化成状态快照。 */
    fun build(deviceId: String, timestamp: Instant? = null): PrinterStatus {
        val now = timestamp ?: Instant.now()

        val printStats = JsonTool.readObject(mergedMap["print_stats"])
        val sdcard = JsonTool.readObject(mergedMap["virtual_sdcard"])

        val stateText = JsonTool.readString(printStats?.get("state"))
        var fileName = JsonTool.readString(printStats?.get("filename"))
        if (fileName.isNullOrBlank()) {
            fileName = null
        }

        val progress = JsonTool.readDouble(sdcard?.get("progress"))
        val elapsed = JsonTool.readDouble(printStats?.get("print_duration"))

        val layers = readLayers(printStats, sdcard)

        updateJobKey(fileName, sdcard, elapsed, now)

        val currentJobFile = jobFile
        val currentJobStart = jobStartUnix
        val jobKey = if (currentJobFile == null || currentJobStart == null) {
            null
        } else {
            currentJobFile + "|" + currentJobStart
        }

        return PrinterStatus(
            deviceId = deviceId,
            online = true,
            state = mapState(stateText),
            progressPercent = progress?.let { (it * 100.0).coerceIn(0.0, 100.0) },
            remainingMinutes = estimateRemainingMinutes(progress, elapsed),
            elapsedSeconds = elapsed?.let { JsonTool.roundAwayFromZero(it).toInt() },
            layer = layers.first,
            totalLayers = layers.second,
            fileName = fileName,
            nozzleTemp = readNozzleTemp(),
            bedTemp = JsonTool.readDouble(JsonTool.readObject(mergedMap["heater_bed"])?.get("temperature")),
            errorCode = readErrorCode(printStats, stateText),
            jobKey = jobKey,
            raw = JsonTool.toJsonString(mergedMap),
            timestamp = now,
        )
    }

    private fun updateJobKey(fileName: String?, sdcard: JsonObject?, elapsed: Double?, now: Instant) {
        if (fileName.isNullOrBlank()) {
            jobFile = null
            jobStartUnix = null
            return
        }

        if (jobFile != fileName) {
            jobFile = fileName

            // 优先用固件给的起始时间；没有就用 print_duration 反推。
            //
            // 注意：这里逐行照搬 C# 的
            //   JsonTool.ReadLong(JsonTool.ReadObject(JsonTool.ReadObject(sdcard?["cur_print_data"])?["start_time"]))
            // 实测 cur_print_data.start_time 是 JSON 数字（如 1797094846.9896445），
            // 外层多套的 ReadObject 对数字永远返回 null，所以 C# 实际总是走下面的回退分支。
            // 为保持与 C# 行为一致（以及测试输入输出一致），Kotlin 保留同样的写法；
            // 疑似上游 bug，已在移植报告中标注。
            var start: Long? = JsonTool.readLong(
                JsonTool.readObject(JsonTool.readObject(sdcard?.get("cur_print_data"))?.get("start_time"))
            )

            if (start == null || start <= 0L) {
                start = now.epochSecond - (elapsed ?: 0.0).toLong()
            }

            jobStartUnix = start
        }
    }

    private fun readLayers(printStats: JsonObject?, sdcard: JsonObject?): Pair<Int?, Int?> {
        val info = JsonTool.readObject(printStats?.get("info"))
        var layer = JsonTool.readInt(info?.get("current_layer"))
        var total = JsonTool.readInt(info?.get("total_layer"))

        // 实测 info 里常常是 null，退回 virtual_sdcard 的 layer / layer_count。
        if (layer == null) {
            layer = JsonTool.readInt(sdcard?.get("layer"))
        }
        if (total == null) {
            total = JsonTool.readInt(sdcard?.get("layer_count"))
        }

        return layer to total
    }

    private fun estimateRemainingMinutes(progress: Double?, elapsed: Double?): Int? {
        if (progress == null || elapsed == null) {
            return null
        }

        if (progress <= 0.001 || progress >= 1.0 || elapsed <= 0) {
            return null
        }

        val total = elapsed / progress
        val remaining = total - elapsed
        if (remaining < 0 || remaining.isNaN() || remaining.isInfinite()) {
            return null
        }

        return ceil(remaining / 60.0).toInt()
    }

    private fun readNozzleTemp(): Double? {
        val toolhead = JsonTool.readObject(mergedMap["toolhead"])
        val active = JsonTool.readString(toolhead?.get("extruder"))

        if (!active.isNullOrBlank()) {
            val activeObj = JsonTool.readObject(mergedMap[active])
            if (activeObj != null) {
                val temp = JsonTool.readDouble(activeObj["temperature"])
                if (temp != null) {
                    return temp
                }
            }
        }

        // 活动挤出机缺失时，退回第一个存在的挤出机对象。
        for (name in EXTRUDER_OBJECTS) {
            val obj = JsonTool.readObject(mergedMap[name])
            val temp = JsonTool.readDouble(obj?.get("temperature"))
            if (temp != null) {
                return temp
            }
        }

        return null
    }

    private fun readErrorCode(printStats: JsonObject?, state: String?): String? {
        if (printStats == null) {
            return null
        }

        val message = JsonTool.readString(printStats["message"])
        if (!message.isNullOrBlank()) {
            return message
        }

        val exception = JsonTool.readObject(printStats["exception"])
        if (exception != null && exception.isNotEmpty()) {
            return exception.toString()
        }

        return if (state != null && state.equals("error", ignoreCase = true)) "error" else null
    }

    companion object {
        private val EXTRUDER_OBJECTS = listOf("extruder", "extruder1", "extruder2", "extruder3")

        private val KNOWN_OBJECTS = setOf(
            "print_stats",
            "virtual_sdcard",
            "heater_bed",
            "extruder",
            "extruder1",
            "extruder2",
            "extruder3",
            "toolhead",
            "filament_detect",
        )

        /** 状态映射。 */
        fun mapState(state: String?): JobState =
            when (state?.trim()?.lowercase(Locale.ROOT)) {
                "standby" -> JobState.Idle
                "printing" -> JobState.Printing
                "paused" -> JobState.Paused
                "complete" -> JobState.Finished
                "error" -> JobState.Failed
                "cancelled" -> JobState.Cancelled
                else -> JobState.Unknown
            }
    }
}
