// 从 C# src/PrintMonitor.Adapters/Creality/CrealityStateTracker.cs 逐行移植。
// 创想三维 K2 Pro 报文解析：扁平 JSON 增量合并 + 归一化。
package com.printmonitor.adapters

import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterStatus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.round

class CrealityStateTracker {

    private val mergedMap = LinkedHashMap<String, JsonElement>()

    /** 合并后的完整状态（诊断用）。 */
    val merged: JsonObject get() = JsonObject(LinkedHashMap(mergedMap))

    fun reset() {
        mergedMap.clear()
    }

    /**
     * 处理一条报文。JSON 对象才合并；纯文本（如 "ok"）和数组直接忽略。
     * 返回 true 表示这是一条 JSON 对象报文。
     */
    fun apply(payload: String): Boolean {
        val obj = JsonTool.tryParseObject(payload) ?: return false
        JsonTool.merge(mergedMap, obj)
        return true
    }

    /** 把当前镜像归一化成状态快照。 */
    fun build(deviceId: String, timestamp: Instant? = null): PrinterStatus {
        val jobTime = JsonTool.readDouble(mergedMap["printJobTime"])
        val leftTime = JsonTool.readDouble(mergedMap["printLeftTime"])

        return PrinterStatus(
            deviceId = deviceId,
            online = true,
            state = mapState(JsonTool.readInt(mergedMap["state"])),
            progressPercent = computeProgress(jobTime, leftTime),
            remainingMinutes = toMinutes(leftTime),
            elapsedSeconds = toSeconds(jobTime),
            layer = JsonTool.readInt(mergedMap["layer"]),
            totalLayers = JsonTool.readInt(mergedMap["TotalLayer"]),
            fileName = normalizeFileName(JsonTool.readString(mergedMap["printFileName"])),
            nozzleTemp = JsonTool.readDouble(mergedMap["nozzleTemp"]),
            bedTemp = JsonTool.readDouble(mergedMap["bedTemp0"]),
            errorCode = readErrorCode(),
            jobKey = buildJobKey(),
            raw = JsonTool.toJsonString(mergedMap),
            timestamp = timestamp ?: Instant.now(),
        )
    }

    private fun toMinutes(seconds: Double?): Int? {
        if (seconds == null || seconds < 0 || seconds.isNaN()) {
            return null
        }
        return ceil(seconds / 60.0).toInt()
    }

    /** C# 是 (int)Math.Round(seconds)，即银行家舍入（ToEven），不是 AwayFromZero。 */
    private fun toSeconds(seconds: Double?): Int? {
        if (seconds == null || seconds < 0 || seconds.isNaN()) {
            return null
        }
        return round(seconds).toInt()
    }

    private fun normalizeFileName(raw: String?): String? {
        if (raw.isNullOrBlank()) {
            return null
        }

        // 打印机给的是完整路径（/mnt/UDISK/printer_data/gcodes/xxx.gcode），只取文件名展示。
        val slash = raw.lastIndexOf('/')
        return if (slash >= 0 && slash < raw.length - 1) raw.substring(slash + 1) else raw
    }

    private fun buildJobKey(): String? {
        val start = JsonTool.readLong(mergedMap["printStartTime"])
        val file = JsonTool.readString(mergedMap["printFileName"])

        if (start == null && file.isNullOrBlank()) {
            return null
        }

        return (start?.toString() ?: "") + "|" + (file ?: "")
    }

    private fun readErrorCode(): String? {
        val err = JsonTool.readObject(mergedMap["err"]) ?: return null

        val code = JsonTool.readLong(err["errcode"])
        if (code == null || code == 0L) {
            return null
        }

        return "errcode=" + code
    }

    companion object {
        /** 状态码映射。 */
        fun mapState(code: Int?): JobState = when (code) {
            0 -> JobState.Idle
            1 -> JobState.Printing
            2 -> JobState.Finished
            3 -> JobState.Failed
            4 -> JobState.Cancelled
            5 -> JobState.Paused
            6 -> JobState.Paused      // 暂停中
            7 -> JobState.Paused      // 停止中（尚未落到最终态，先按暂停处理）
            8 -> JobState.Printing    // 恢复中
            9 -> JobState.Preparing   // 启动中
            else -> JobState.Unknown
        }

        /**
         * 进度必须用 printJobTime / (printJobTime + printLeftTime) * 100。
         * printProgress 是 G-code 文件位置，实测明显滞后，不能用。
         */
        fun computeProgress(jobSeconds: Double?, leftSeconds: Double?): Double? {
            if (jobSeconds == null || leftSeconds == null) {
                return null
            }

            val total = jobSeconds + leftSeconds
            if (total <= 0 || total.isNaN() || total.isInfinite()) {
                return null
            }

            val percent = jobSeconds / total * 100.0
            return percent.coerceIn(0.0, 100.0)
        }
    }
}
