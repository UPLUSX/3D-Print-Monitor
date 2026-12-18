// 跨模块契约（Kotlin 版，对应 src/PrintMonitor.Contracts/Contracts.cs）。
// 所有模块只依赖本文件，不得随意修改字段名与语义。
package com.printmonitor.model

import java.time.Instant

object Brands {
    const val BAMBU = "bambu"
    const val CREALITY = "creality"
    const val SNAPMAKER = "snapmaker"
}

/** 归一化任务状态，三家协议状态码都映射到这里。 */
enum class JobState {
    Unknown,
    Idle,
    Preparing,
    Printing,
    Paused,
    Finished,
    Failed,
    Cancelled,
    Offline,
}

/** 状态机产出的事件类型。 */
enum class PrinterEventKind {
    Started, Finished, Failed, Cancelled, Paused, Resumed, Offline, Online,
}

enum class NotificationKind { Finished, Failed, Cancelled, Offline, Test }

/** 适配器上报的归一化状态快照。 */
data class PrinterStatus(
    val deviceId: String,
    val online: Boolean = false,
    val state: JobState = JobState.Unknown,
    val progressPercent: Double? = null,
    val remainingMinutes: Int? = null,
    val elapsedSeconds: Int? = null,
    val layer: Int? = null,
    val totalLayers: Int? = null,
    val fileName: String? = null,
    val nozzleTemp: Double? = null,
    val bedTemp: Double? = null,
    /** 厂商错误码，没有则为 null。 */
    val errorCode: String? = null,
    /** 任务唯一标识，同一任务内不变，换任务时改变（漏报兜底用）。 */
    val jobKey: String? = null,
    val raw: String? = null,
    val timestamp: Instant = Instant.now(),
)

/** 设备清单记录，不含任何凭证。 */
data class Device(
    /** 主键：MAC 地址，大写带冒号。不要用 IP 做主键。 */
    val id: String,
    /** 取值见 [Brands]。 */
    val brand: String,
    val model: String? = null,
    val serial: String? = null,
    val hostname: String? = null,
    /** 界面显示名，用户可改。 */
    val displayName: String? = null,
    /** IP 或主机名。 */
    val host: String? = null,
    val port: Int? = null,
    val enabled: Boolean = true,
    val notes: String? = null,
)

/** 状态机产出的事件。 */
data class PrinterEvent(
    val deviceId: String,
    val kind: PrinterEventKind,
    val fromState: JobState = JobState.Unknown,
    val toState: JobState = JobState.Unknown,
    val status: PrinterStatus? = null,
    val timestamp: Instant = Instant.now(),
    /** true 表示靠持久化状态推断（漏报兜底），不是实时边沿。 */
    val inferred: Boolean = false,
    val reason: String? = null,
)

/** 发给界面层的通知。 */
data class Notification(
    val kind: NotificationKind,
    val title: String,
    val body: String,
    /** 合并进来的一批设备主键。 */
    val deviceIds: List<String> = emptyList(),
    val timestamp: Instant = Instant.now(),
)

/** 扫描发现到的一台设备。 */
data class DiscoveredDevice(
    val ip: String? = null,
    val mac: String? = null,
    val brand: String? = null,
    val model: String? = null,
    val serial: String? = null,
    val hostname: String? = null,
    val port: Int? = null,
    /** 拓竹连接模式：lan / cloud。 */
    val connectionMode: String? = null,
    /** 发现来源：ssdp / portscan / studio-config。 */
    val source: String? = null,
)

/** 持久化的上次任务状态，用于重启不补发、漏报兜底。 */
data class PersistedJobState(
    val deviceId: String,
    val state: JobState = JobState.Unknown,
    val jobKey: String? = null,
    val fileName: String? = null,
    val updatedAt: Instant = Instant.now(),
)

/** 任务结局。 */
enum class TaskOutcome {
    /** 进行中。 */
    Running,
    Finished,
    Failed,
    Cancelled,
    /** 未记录到结束（重启或断线期间换了任务标识）。界面显示"未记录结束"，不要当"进行中"。 */
    Interrupted,
}

/** 一次打印任务记录。 */
data class TaskRecord(
    val deviceId: String,
    /** 任务唯一标识，与 PrinterStatus.jobKey 同源。 */
    val taskKey: String,
    val fileName: String? = null,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val outcome: TaskOutcome = TaskOutcome.Running,
    val progressPercent: Double? = null,
    val layer: Int? = null,
    val totalLayers: Int? = null,
    val errorCode: String? = null,
    /** true 表示推断出来的记录（漏报兜底 / 断线补报）。 */
    val inferred: Boolean = false,
)

/** 一次状态变化，用于诊断"某状态持续多久"。 */
data class StateTransition(
    val deviceId: String,
    val fromState: JobState = JobState.Unknown,
    val toState: JobState,
    val at: Instant = Instant.now(),
    /** 上一个状态持续秒数；首个状态为 null。 */
    val previousStateSeconds: Double? = null,
    val fileName: String? = null,
)

/** 异常条目（离线 / 打印失败 / 任务取消），界面用。 */
data class AnomalyAlert(
    val deviceId: String,
    val kind: PrinterEventKind,
    val title: String,
    val detail: String,
    val timestamp: Instant,
    val recovered: Boolean = false,
    val acknowledged: Boolean = false,
)
