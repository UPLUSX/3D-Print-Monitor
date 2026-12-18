// 测试工具：固定时间基点 + 状态构造（对应 C# StatusFactory.cs）。
package com.printmonitor.monitor

import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.PrinterStatus
import java.time.Instant

object StatusFactory {
    const val DEVICE_ID = "AA:BB:CC:DD:EE:FF"

    /** 2026-01-01 12:00:00 +08:00 = 2026-01-01T04:00:00Z。 */
    val T0: Instant = Instant.parse("2026-01-01T04:00:00Z")

    fun make(
        state: JobState,
        seconds: Int = 0,
        jobKey: String? = "job-1",
        online: Boolean = true,
        errorCode: String? = null,
    ): PrinterStatus = PrinterStatus(
        deviceId = DEVICE_ID,
        online = online,
        state = state,
        jobKey = jobKey,
        fileName = "cube.gcode",
        errorCode = errorCode,
        timestamp = T0.plusSeconds(seconds.toLong()),
    )

    fun persisted(state: JobState, jobKey: String? = "job-1"): PersistedJobState = PersistedJobState(
        deviceId = DEVICE_ID,
        state = state,
        jobKey = jobKey,
        fileName = "cube.gcode",
        updatedAt = T0.minusSeconds(300),
    )
}
