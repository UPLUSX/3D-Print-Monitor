package com.printmonitor.ui.viewmodel

import com.printmonitor.model.Brands
import com.printmonitor.model.JobState
import com.printmonitor.model.TaskOutcome
import java.time.Instant

// ============================================================================
// 界面状态模型（不可变 data class）。所有数据由 ViewModel / Repository 产出，
// 纯展示组件只读这些状态并回调事件，不持有业务逻辑、不产生副作用。
// ============================================================================

/** 主页顶部总状态的语气：有未读异常 / 有设备在打印 / 全部空闲。 */
enum class OverallTone { Idle, Active, Danger }

/** 设备列表里的一台设备（设备清单 + 最近一次状态快照）。 */
data class DeviceUiModel(
    val id: String,
    val displayName: String,
    val brand: String,
    val model: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val enabled: Boolean = true,
    val state: JobState = JobState.Unknown,
    val online: Boolean = false,
    val progressPercent: Double? = null,
    val remainingMinutes: Int? = null,
    val elapsedSeconds: Int? = null,
    val layer: Int? = null,
    val totalLayers: Int? = null,
    val fileName: String? = null,
    val nozzleTemp: Double? = null,
    val bedTemp: Double? = null,
    val errorCode: String? = null,
    val statusTimestamp: Instant? = null,
) {
    val hasProgress: Boolean get() = progressPercent != null

    /** 正在打印（含准备中、已暂停）——决定顶部「N 台打印中」与删除设备时的额外提醒。 */
    val isBusy: Boolean
        get() = state == JobState.Preparing || state == JobState.Printing || state == JobState.Paused

    val hasFileName: Boolean get() = !fileName.isNullOrBlank()

    /** 有任务文件名或处于打印流程中，即认为当前有任务。 */
    val hasCurrentJob: Boolean get() = hasFileName || isBusy

    val hostText: String get() = host?.takeIf { it.isNotBlank() } ?: "—"
}

/** 异常类型：设备离线 / 打印失败 / 任务被取消。 */
enum class AlertKind { Offline, Failed, Cancelled }

/** 异常中心里的一条；同一设备同一类型合并为一条，点一下 = 已读并移除。 */
data class AlertUiModel(
    val id: String,
    val kind: AlertKind,
    val deviceId: String,
    val deviceName: String,
    val fileName: String,
    val reason: String,
    val timestamp: Instant,
    val resolved: Boolean = false,
    /** PC 同步模式下来自电脑端的标题 / 详情（原样展示，留空则退回本地拼装）。 */
    val titleOverride: String? = null,
    val detailOverride: String? = null,
) {
    /** 是否仍未恢复（只有未恢复的异常计入顶部「N 条异常」）。 */
    val isActive: Boolean get() = !resolved

    val title: String
        get() = titleOverride?.takeIf { it.isNotBlank() } ?: alertKindTitle(kind)

    /** 一行说明：设备名 · 文件名（任务类）· 原因；全空时退回设备主键。 */
    val detail: String
        get() {
            detailOverride?.takeIf { it.isNotBlank() }?.let { return it }
            val parts = ArrayList<String>(3)
            if (deviceName.isNotBlank()) parts.add(deviceName)
            if (kind != AlertKind.Offline && fileName.isNotBlank()) parts.add(fileName)
            if (reason.isNotBlank()) parts.add(reason)
            return if (parts.isEmpty()) deviceId else parts.joinToString(" · ")
        }
}

/** 运行日志的一行（时间戳单独保存，展示时与消息拼成 `[HH:mm:ss] message`）。 */
data class LogEntry(
    val id: Long,
    val timestamp: Instant,
    val text: String,
) {
    val timeText: String get() = formatTimeOfDay(timestamp)

    val fullText: String get() = "[$timeText] $text"
}

/** 主页数据来源：PC 同步 / 局域网直连（§9 模式切换）。 */
enum class HomeDataSource { Direct, Pc }

/** 主页状态：设备列表 + 异常列表（供底部导航角标 / 异常中心）+ 运行日志。 */
data class HomeUiState(
    val devices: List<DeviceUiModel> = emptyList(),
    val alerts: List<AlertUiModel> = emptyList(),
    val logs: List<LogEntry> = emptyList(),
    val dataSource: HomeDataSource = HomeDataSource.Direct,
) {
    val deviceCount: Int get() = devices.size

    val printingCount: Int get() = devices.count { it.isBusy }

    /** 未读且未恢复的异常条数：只有它决定顶部是否显示「N 条异常」。 */
    val activeAnomalyCount: Int get() = alerts.count { it.isActive }

    val alertCount: Int get() = alerts.size

    val statusTone: OverallTone
        get() = when {
            activeAnomalyCount > 0 -> OverallTone.Danger
            printingCount > 0 -> OverallTone.Active
            else -> OverallTone.Idle
        }
}

/** 详情页三个分段：当前任务 / 任务历史 / 状态时间线。 */
enum class DetailSegment { Tasks, History, Timeline }

/** 任务历史中的一条。 */
data class TaskHistoryUiModel(
    val taskKey: String,
    val fileName: String,
    val startedAt: Instant,
    val endedAt: Instant?,
    val outcome: TaskOutcome,
    val progressPercent: Double?,
)

/** 状态时间线中的一条（已过滤 FromState=Unknown 的启动噪声）。 */
data class TransitionUiModel(
    val fromState: JobState,
    val toState: JobState,
    val at: Instant,
    val previousStateSeconds: Double?,
    val fileName: String?,
)

/** 设备详情页状态。当前任务来自实时状态；历史与时间线来自存储接口。 */
data class DetailUiState(
    val deviceId: String? = null,
    val device: DeviceUiModel? = null,
    val segment: DetailSegment = DetailSegment.Tasks,
    val isLoading: Boolean = false,
    val history: List<TaskHistoryUiModel> = emptyList(),
    val transitions: List<TransitionUiModel> = emptyList(),
    val historyAvailable: Boolean = true,
    val transitionsAvailable: Boolean = true,
) {
    /** 进行中任务记录的开始时间（当前任务卡展示「开始 …」）。 */
    val runningStartedAt: Instant?
        get() = history.firstOrNull { it.outcome == TaskOutcome.Running }?.startedAt
}

/** 测试提醒的应用内弹窗内容（同时会通过 Notifier 发系统通知与提示音）。 */
data class TestAlertUi(
    val title: String,
    val body: String,
    val hint: String,
)

// ----------------------------------------------------------------------------
// 添加设备
// ----------------------------------------------------------------------------

enum class AddDeviceMode { Scan, Manual }

/** 扫描发现的一台设备 + 勾选 / 访问码 / 手填 MAC 的编辑态。 */
data class DiscoveredDeviceUiModel(
    val key: String,
    val ip: String? = null,
    val mac: String? = null,
    val serial: String? = null,
    val brand: String? = null,
    val model: String? = null,
    val hostname: String? = null,
    val port: Int? = null,
    val source: String? = null,
    val alreadyAdded: Boolean = false,
    val selected: Boolean = false,
    val accessCode: String = "",
    val autoCodeMatched: Boolean = false,
    /** 扫描结果没有 MAC 时，用户手动填写的 MAC。 */
    val manualMac: String = "",
    /** PC 在线且已配对（§9 PC 模式）：拓竹访问码由 PC 快照下发，无需手填。 */
    val pcMode: Boolean = false,
) {
    val displayIp: String get() = ip?.takeIf { it.isNotBlank() } ?: "—"

    /** 是否需要访问码（目前只有拓竹需要）。 */
    val needsCredential: Boolean get() = brand.equals(Brands.BAMBU, ignoreCase = true)

    /** 新设备必须填访问码；已添加的设备留空表示不修改凭证；PC 模式下拓竹无需手填（快照下发）。 */
    val requiresCredential: Boolean get() = needsCredential && !alreadyAdded && !pcMode

    /** 合法 MAC：手填优先，其次扫描结果；都不合法时为空（界面提示手填 MAC）。 */
    val effectiveMac: String
        get() = normalizeMac(manualMac).takeIf { isValidMac(it) }
            ?: normalizeMac(mac).takeIf { isValidMac(it) }
            ?: ""

    val hasMac: Boolean get() = effectiveMac.isNotBlank()

    /** 需要凭证但没填访问码时不允许确认。 */
    val canConfirm: Boolean get() = !requiresCredential || accessCode.isNotBlank()
}

/** 手动添加表单。 */
data class ManualDeviceForm(
    val brand: String = Brands.BAMBU,
    val host: String = "",
    val port: String = defaultPortForBrand(Brands.BAMBU).toString(),
    val mac: String = "",
    val accessCode: String = "",
    val displayName: String = "",
) {
    val needsCredential: Boolean get() = brand.equals(Brands.BAMBU, ignoreCase = true)
}

/** 手动添加「测试连接」的结果。 */
data class ManualTestResult(
    val text: String,
    val ok: Boolean,
)

/** 添加设备页状态。 */
data class AddDeviceUiState(
    val mode: AddDeviceMode = AddDeviceMode.Scan,
    val isScanning: Boolean = false,
    val scanAttempted: Boolean = false,
    val scanStatusText: String = "",
    val scanError: String? = null,
    val discovered: List<DiscoveredDeviceUiModel> = emptyList(),
    val isSubmittingScan: Boolean = false,
    val scanErrorText: String? = null,
    val manual: ManualDeviceForm = ManualDeviceForm(),
    val manualError: String? = null,
    val manualTest: ManualTestResult? = null,
    val manualTesting: Boolean = false,
    val manualSubmitting: Boolean = false,
    /** 大于 0 表示已经成功添加/更新了这么多台设备，界面应返回主页。 */
    val addedCount: Int = 0,
    /** 当前是否 PC 同步模式（PC 在线且已配对）：拓竹访问码可从 PC 快照取得，无需手填。 */
    val pcMode: Boolean = false,
) {
    val selectedCount: Int get() = discovered.count { it.selected }

    val canSubmitScan: Boolean
        get() = !isScanning && !isSubmittingScan && selectedCount > 0
}

