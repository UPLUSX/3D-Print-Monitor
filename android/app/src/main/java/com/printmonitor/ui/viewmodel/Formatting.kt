package com.printmonitor.ui.viewmodel

import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.StateTransition
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import com.printmonitor.sync.AlertDto
import com.printmonitor.sync.DeviceDto
import com.printmonitor.sync.SyncProtocol
import com.printmonitor.sync.SyncTime
import com.printmonitor.sync.isRecovered
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// ============================================================================
// 纯函数：文本格式化与领域文案（与 Windows 版 DeviceRowViewModel / DurationText /
// DetailRowViewModels 的语义一致）。不依赖 Android / Compose，方便单测。
// 界面静态文案在 res/values/strings.xml；这里只保留"由数据计算出来"的文案与运行日志文案。
// ============================================================================

private val SHORT_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
private val FULL_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
private val ALERT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val ALERT_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val CLOCK_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/** 设备显示名：DisplayName → Model → Hostname → Id（与 Windows 版一致；不含凭证）。 */
fun displayNameOf(device: Device): String {
    val displayName = device.displayName?.takeIf { it.isNotBlank() }
    if (displayName != null) return displayName
    val model = device.model?.takeIf { it.isNotBlank() }
    if (model != null) return model
    val hostname = device.hostname?.takeIf { it.isNotBlank() }
    if (hostname != null) return hostname
    return device.id
}

/** 监控诊断日志里的设备名（MonitorService 用 DisplayName ?? Id 拼 `设备 {Name} ...`）。 */
fun diagnosticNameOf(device: Device): String =
    device.displayName?.takeIf { it.isNotBlank() } ?: device.id

fun brandText(brand: String?): String = when {
    brand.equals(Brands.BAMBU, ignoreCase = true) -> "拓竹"
    brand.equals(Brands.CREALITY, ignoreCase = true) -> "创想"
    brand.equals(Brands.SNAPMAKER, ignoreCase = true) -> "快造"
    else -> brand?.takeIf { it.isNotBlank() } ?: "未知"
}

fun jobStateText(state: JobState): String = when (state) {
    JobState.Idle -> "空闲"
    JobState.Preparing -> "准备中"
    JobState.Printing -> "打印中"
    JobState.Paused -> "已暂停"
    JobState.Finished -> "已完成"
    JobState.Failed -> "失败"
    JobState.Cancelled -> "已取消"
    JobState.Offline -> "离线"
    JobState.Unknown -> "未知"
}

fun taskOutcomeText(outcome: TaskOutcome): String = when (outcome) {
    TaskOutcome.Finished -> "完成"
    TaskOutcome.Failed -> "失败"
    TaskOutcome.Cancelled -> "取消"
    TaskOutcome.Interrupted -> "未记录结束"
    TaskOutcome.Running -> "进行中"
}

/** 异常标题（日志与无障碍文案用；界面标题走 strings.xml）。 */
fun alertKindTitle(kind: AlertKind): String = when (kind) {
    AlertKind.Offline -> "设备离线"
    AlertKind.Failed -> "打印失败"
    AlertKind.Cancelled -> "任务被取消"
}

/** 每品牌默认端口：拓竹 8883（MQTT over TLS）、创想 9999（WebSocket）、快造 7125（Moonraker）。 */
fun defaultPortForBrand(brand: String): Int = when {
    brand.equals(Brands.CREALITY, ignoreCase = true) -> 9999
    brand.equals(Brands.SNAPMAKER, ignoreCase = true) -> 7125
    else -> 8883
}

/** 规范化 MAC：去空白、转大写、短横线转冒号。空输入返回空串。 */
fun normalizeMac(raw: String?): String =
    raw.orEmpty().trim().uppercase(Locale.US).replace('-', ':')

private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

/** MAC 是否为合法的 `AA:BB:CC:DD:EE:FF` 形式（调用前先 [normalizeMac]）。 */
fun isValidMac(mac: String): Boolean = MAC_REGEX.matches(mac)

/** 秒数 → 「1 小时 5 分 3 秒」；null 返回「—」。 */
fun formatDuration(seconds: Double?): String {
    if (seconds == null) return "—"
    return formatDurationSeconds(seconds)
}

fun formatDurationSeconds(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).roundToInt()
    return formatDuration(total)
}

fun formatDuration(totalSeconds: Int): String {
    if (totalSeconds < 0) return "—"
    val h = totalSeconds / 3600
    val m = totalSeconds % 3600 / 60
    val s = totalSeconds % 60
    return when {
        h > 0 -> "$h 小时 $m 分 $s 秒"
        m > 0 -> "$m 分 $s 秒"
        else -> "$s 秒"
    }
}

/** 剩余分钟 → 「1 小时 5 分」/「5 分」/「即将完成」。 */
fun formatMinutes(minutes: Int): String {
    if (minutes <= 0) return "即将完成"
    val h = minutes / 60
    val m = minutes % 60
    return if (h > 0) "$h 小时 $m 分" else "$m 分"
}

/** 详情页的百分比（保留 1 位小数，整数不带小数点），对应 Windows 的 `{p:0.#}%`。 */
fun formatPercent(value: Double?): String {
    if (value == null) return "—"
    val rounded = (value * 10.0).roundToInt() / 10.0
    return if (rounded == rounded.toLong().toDouble()) {
        "${rounded.toLong()}%"
    } else {
        String.format(Locale.US, "%.1f%%", rounded)
    }
}

/** 列表 / 进度条用的整数百分比，对应 Windows 的 `{0:0}%`。 */
fun formatPercentRounded(value: Double?): String {
    if (value == null) return "—"
    return "${value.coerceIn(0.0, 100.0).roundToInt()}%"
}

fun formatTemperature(value: Double?): String {
    if (value == null) return "—"
    val rounded = (value * 10.0).roundToInt() / 10.0
    return if (rounded == rounded.toLong().toDouble()) {
        "${rounded.toLong()}℃"
    } else {
        String.format(Locale.US, "%.1f℃", rounded)
    }
}

fun formatShortDateTime(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    SHORT_DATE_TIME.format(instant.atZone(zone))

fun formatFullDateTime(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    FULL_DATE_TIME.format(instant.atZone(zone))

fun formatTimeOfDay(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String =
    CLOCK_TIME.format(instant.atZone(zone))

/** 异常列表时间：今天显示 HH:mm，跨天显示 MM-dd HH:mm（与 Windows 版一致）。 */
fun formatAlertTime(instant: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val zoned = instant.atZone(zone)
    return if (zoned.toLocalDate() == LocalDate.now(zone)) {
        ALERT_TIME.format(zoned)
    } else {
        ALERT_DATE_TIME.format(zoned)
    }
}

// ----------------------------------------------------------------------------
// 领域模型 → 界面模型
// ----------------------------------------------------------------------------

fun TaskRecord.toHistoryUiModel(): TaskHistoryUiModel = TaskHistoryUiModel(
    taskKey = taskKey,
    fileName = fileName?.takeIf { it.isNotBlank() } ?: "—",
    startedAt = startedAt,
    endedAt = endedAt,
    outcome = outcome,
    progressPercent = progressPercent,
)

fun StateTransition.toTransitionUiModel(): TransitionUiModel = TransitionUiModel(
    fromState = fromState,
    toState = toState,
    at = at,
    previousStateSeconds = previousStateSeconds,
    fileName = fileName?.takeIf { it.isNotBlank() },
)

// ----------------------------------------------------------------------------
// DeviceUiModel 派生文本
// ----------------------------------------------------------------------------

/** 层数，形如 27/33；没有层数返回「—」。 */
fun DeviceUiModel.layerText(): String {
    val current = layer ?: return "—"
    val total = totalLayers
    return if (total != null) "$current/$total" else current.toString()
}

fun DeviceUiModel.nozzleText(): String = formatTemperature(nozzleTemp)

fun DeviceUiModel.bedText(): String = formatTemperature(bedTemp)

/** 剩余时间；没有数据返回 null（界面据此省略「剩余」文案）。 */
fun DeviceUiModel.remainingText(): String? =
    remainingMinutes?.let { formatMinutes(it) }

/** 已打印时长；没有数据返回「—」。 */
fun DeviceUiModel.elapsedText(): String =
    elapsedSeconds?.let { formatDuration(it) } ?: "—"

// ----------------------------------------------------------------------------
// PC 同步 DTO → 界面模型（§3 快照 / §6 事件）
// ----------------------------------------------------------------------------

/** PC 快照里的 DeviceDto → 设备卡片模型（状态字符串按 JobState 解析，未知值回落 Unknown）。 */
fun DeviceDto.toDeviceUiModel(): DeviceUiModel {
    val parsedState = JobState.entries.firstOrNull { it.name.equals(state, ignoreCase = true) } ?: JobState.Unknown
    return DeviceUiModel(
        id = id,
        displayName = displayName?.takeIf { it.isNotBlank() } ?: id,
        brand = brand,
        model = null,
        host = host,
        port = port,
        enabled = enabled,
        state = parsedState,
        online = parsedState != JobState.Offline && parsedState != JobState.Unknown,
        progressPercent = progressPercent,
        remainingMinutes = remainingMinutes,
        elapsedSeconds = null,
        layer = layer,
        totalLayers = totalLayers,
        fileName = fileName,
        nozzleTemp = nozzleTemp,
        bedTemp = bedTemp,
        errorCode = errorCode,
        statusTimestamp = SyncTime.parse(updatedAt),
    )
}

/** PC 警报 AlertDto → 异常中心条目：标题 / 详情原样采用电脑端文案；Recovered 映射为「已恢复」。 */
fun AlertDto.toAlertUiModel(devices: List<DeviceDto>): AlertUiModel {
    val recovered = isRecovered()
    val mappedKind = when {
        kind.equals(SyncProtocol.ALERT_KIND_FAILED, ignoreCase = true) -> AlertKind.Failed
        kind.equals(SyncProtocol.ALERT_KIND_CANCELLED, ignoreCase = true) -> AlertKind.Cancelled
        else -> AlertKind.Offline
    }
    val device = deviceId?.let { id -> devices.firstOrNull { it.id.equals(id, ignoreCase = true) } }
    val deviceName = device?.let { d -> d.displayName?.takeIf { it.isNotBlank() } ?: d.id } ?: deviceId.orEmpty()
    val fallbackTitle = if (recovered) "设备恢复在线" else alertKindTitle(mappedKind)
    return AlertUiModel(
        id = alertId,
        kind = mappedKind,
        deviceId = deviceId.orEmpty(),
        deviceName = deviceName,
        fileName = "",
        reason = detail,
        timestamp = SyncTime.parse(createdAt) ?: Instant.now(),
        resolved = recovered,
        titleOverride = title.takeIf { it.isNotBlank() } ?: fallbackTitle,
        detailOverride = detail.takeIf { it.isNotBlank() },
    )
}
