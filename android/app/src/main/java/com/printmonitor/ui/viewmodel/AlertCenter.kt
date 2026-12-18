package com.printmonitor.ui.viewmodel

import com.printmonitor.model.Device
import com.printmonitor.model.JobState
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

/**
 * 「异常中心」状态机：把设备离线、打印失败、任务取消汇总成可点击已读的警报列表。
 * 纯 Kotlin（不依赖 Android / Compose），从 Windows 版 AlertCenter 逐条移植，规则一致：
 *
 *  - 同一设备、同一类型的异常合并成一条；新事件会把已有的已恢复条目前置并重新置为未读。
 *  - 用户点一下 = 已读 → 从列表移除。如果设备仍处于该异常状态（比如还离线着），
 *    记入抑制表，状态刷新不会把它反复加回来；等设备恢复正常后再解除抑制。
 *  - 设备离线后恢复在线：条目标「已恢复」（绿色）但保留在列表里，直到用户点掉。
 *  - 已读（或已恢复）的异常不算「活跃异常」：顶部「N 条异常」只看未恢复条数。
 *  - 事件里的离线原因常常只有一句「设备离线。」，这里会从诊断日志里补上真实原因
 *    （连接超时 / MQTT 握手失败 / 连接断开…）。
 *  - 所有方法应在主线程调用（由 MonitorRepository 统一在应用主线程作用域里调用）。
 */
class AlertCenter(
    private val devicesProvider: () -> List<Device>,
) {
    private val _alerts = MutableStateFlow<List<AlertUiModel>>(emptyList())

    /** 当前异常列表，最新的在最前面。 */
    val alerts: StateFlow<List<AlertUiModel>> = _alerts.asStateFlow()

    /** 每台设备最近一条诊断错误（用于离线原因），key = 小写设备主键。 */
    private val lastErrors = HashMap<String, String>()

    /** 已读掉、但设备状态还没恢复的「设备|类型」，防止状态刷新把警报又加回来。key 为小写。 */
    private val dismissed = HashSet<String>()

    // ---------- 事件入口 ----------

    /** 状态机事件：失败 / 取消 / 离线 → 生成或刷新警报；在线 / 新任务 → 解除恢复状态与抑制。 */
    fun handleEvent(event: PrinterEvent) {
        val deviceId = event.deviceId
        val name = deviceNameOf(deviceId)
        val time = event.timestamp

        when (event.kind) {
            PrinterEventKind.Offline -> upsertFromEvent(
                AlertKind.Offline, deviceId, name, event.status?.fileName,
                pickReason(event.reason, errorFor(deviceId)), time,
            )

            PrinterEventKind.Failed -> upsertFromEvent(
                AlertKind.Failed, deviceId, name, event.status?.fileName,
                pickReason(event.reason, errorFor(deviceId)), time,
            )

            PrinterEventKind.Cancelled -> upsertFromEvent(
                AlertKind.Cancelled, deviceId, name, event.status?.fileName,
                pickReason(event.reason, null), time,
            )

            PrinterEventKind.Online -> {
                resolve(AlertKind.Offline, deviceId)
                dismissed.remove(key(deviceId, AlertKind.Offline))
            }

            // 暂停不是异常，不生成 / 不解除任何异常条目。
            PrinterEventKind.Paused -> Unit

            PrinterEventKind.Started,
            PrinterEventKind.Resumed,
            PrinterEventKind.Finished -> {
                // 进入新任务 / 任务结束：之前「已读」的失败、取消抑制解除，下次再发生会重新提示。
                dismissed.remove(key(deviceId, AlertKind.Failed))
                dismissed.remove(key(deviceId, AlertKind.Cancelled))
            }
        }
    }

    /**
     * 状态快照：用于程序启动时已经处于离线 / 失败 / 取消状态的设备（这种没有边沿事件），
     * 以及离线恢复（非异常状态）时把离线条目标成已恢复。
     */
    fun handleStatus(status: PrinterStatus) {
        val deviceId = status.deviceId
        val name = deviceNameOf(deviceId)
        val time = status.timestamp

        when (status.state) {
            JobState.Offline -> upsertFromStatus(
                AlertKind.Offline, deviceId, name, status.fileName, errorFor(deviceId), time,
            )

            JobState.Failed -> upsertFromStatus(
                AlertKind.Failed, deviceId, name, status.fileName, statusErrorReason(status), time,
            )

            JobState.Cancelled -> upsertFromStatus(
                AlertKind.Cancelled, deviceId, name, status.fileName, "", time,
            )

            else -> if (status.state != JobState.Unknown) {
                resolve(AlertKind.Offline, deviceId)
                dismissed.remove(key(deviceId, AlertKind.Offline))
                dismissed.remove(key(deviceId, AlertKind.Failed))
                dismissed.remove(key(deviceId, AlertKind.Cancelled))
            }
        }
    }

    /**
     * 从诊断日志里抓每台设备最近一条错误（连接超时、MQTT 握手失败、断开…），
     * 作为离线警报的原因；如果离线警报已经生成但还没有原因，顺手补上。
     *
     * MonitorService 的诊断格式约定：设备级为 `设备 {显示名} ...`。
     */
    fun observeDiagnostic(message: String) {
        if (message.isBlank() || !looksLikeError(message)) return

        for (device in devicesProvider()) {
            val diagName = diagnosticNameOf(device)
            val prefix = "设备 $diagName"
            if (!message.startsWith(prefix)) continue

            val rest = message.removePrefix(prefix)
                .trimStart('：', ':', ' ', '，', ',')
                .trimEnd('。', '.', ' ')
            if (rest.isBlank()) return

            lastErrors[device.id.lowercase()] = rest

            val alert = find(AlertKind.Offline, device.id)
            if (alert != null) {
                val updated = alert.copy(
                    deviceName = displayNameOf(device),
                    reason = alert.reason.ifBlank { rest },
                )
                if (updated != alert) replaceInPlace(updated)
            }
            return
        }
    }

    // ---------- 已读 ----------

    /** 点一下标为已读：从列表移除；设备还没恢复的话记入抑制表。返回是否真的移除了。 */
    fun acknowledge(alert: AlertUiModel): Boolean {
        val current = _alerts.value.firstOrNull { it.id == alert.id } ?: return false
        _alerts.value = _alerts.value.filterNot { it.id == alert.id }
        if (!current.resolved) {
            dismissed.add(key(current.deviceId, current.kind))
        }
        return true
    }

    /** 全部标为已读，返回清掉的条数。 */
    fun acknowledgeAll(): Int {
        val items = _alerts.value
        if (items.isEmpty()) return 0
        _alerts.value = emptyList()
        items.filter { !it.resolved }.forEach { dismissed.add(key(it.deviceId, it.kind)) }
        return items.size
    }

    // ---------- 设备清单变化 ----------

    /**
     * 模式切换（直连 → PC 同步）时清空直连模式遗留的异常与抑制表：
     * 不把旧条目当成"已读"保留，切回直连后按真实状态重新产生。
     */
    fun clearAll() {
        _alerts.value = emptyList()
        dismissed.clear()
        lastErrors.clear()
    }

    /** 设备增删改后同步：去掉已删除设备的警报与抑制记录，并更新改名设备的显示名。 */
    fun syncDevices() {
        val alive = HashMap<String, Device>()
        for (device in devicesProvider()) {
            alive[device.id.lowercase()] = device
        }

        val updated = _alerts.value.mapNotNull { alert ->
            val device = alive[alert.deviceId.lowercase()] ?: return@mapNotNull null
            val name = displayNameOf(device)
            if (alert.deviceName != name) alert.copy(deviceName = name) else alert
        }
        if (updated != _alerts.value) {
            _alerts.value = updated
        }

        dismissed.removeAll { !alive.containsKey(it.substringBefore('|')) }
        lastErrors.keys.removeAll { !alive.containsKey(it) }
    }

    // ---------- 内部实现 ----------

    private fun upsertFromEvent(
        kind: AlertKind,
        deviceId: String,
        deviceName: String,
        fileName: String?,
        reason: String,
        time: Instant,
    ) {
        dismissed.remove(key(deviceId, kind))

        val existing = find(kind, deviceId)
        if (existing == null) {
            _alerts.value = listOf(newAlert(kind, deviceId, deviceName, fileName, reason, time, resolved = false)) + _alerts.value
            return
        }

        val updated = existing.copy(
            deviceName = deviceName,
            fileName = fileName?.takeIf { it.isNotBlank() } ?: existing.fileName,
            reason = reason.takeIf { it.isNotBlank() } ?: existing.reason,
            timestamp = time,
            resolved = false,
        )
        _alerts.value = listOf(updated) + _alerts.value.filterNot { it.id == existing.id }
    }

    private fun upsertFromStatus(
        kind: AlertKind,
        deviceId: String,
        deviceName: String,
        fileName: String?,
        reason: String,
        time: Instant,
    ) {
        val existing = find(kind, deviceId)
        if (existing != null) {
            if (!existing.resolved) {
                // 状态刷新很频繁：只补缺失的信息，不动时间，也不挪顺序。
                val merged = existing.copy(
                    deviceName = deviceName.takeIf { it.isNotBlank() } ?: existing.deviceName,
                    fileName = existing.fileName.ifBlank { fileName.orEmpty() },
                    reason = existing.reason.ifBlank { reason },
                )
                if (merged != existing) replaceInPlace(merged)
                return
            }

            // 之前已恢复、现在又进入同一异常：重新置为未读并置顶。
            val updated = existing.copy(
                deviceName = deviceName,
                fileName = fileName?.takeIf { it.isNotBlank() } ?: existing.fileName,
                reason = reason.takeIf { it.isNotBlank() } ?: existing.reason,
                timestamp = time,
                resolved = false,
            )
            _alerts.value = listOf(updated) + _alerts.value.filterNot { it.id == existing.id }
            return
        }

        if (dismissed.contains(key(deviceId, kind))) {
            // 用户已读掉，而设备还在这个异常状态里：不要反复加回来，等它恢复后再解除。
            return
        }

        _alerts.value = listOf(newAlert(kind, deviceId, deviceName, fileName, reason, time, resolved = false)) + _alerts.value
    }

    private fun resolve(kind: AlertKind, deviceId: String) {
        var changed = false
        val updated = _alerts.value.map { alert ->
            if (alert.kind == kind && alert.deviceId.equals(deviceId, ignoreCase = true) && !alert.resolved) {
                changed = true
                alert.copy(resolved = true)
            } else {
                alert
            }
        }
        if (changed) {
            _alerts.value = updated
        }
    }

    private fun find(kind: AlertKind, deviceId: String): AlertUiModel? =
        _alerts.value.firstOrNull { it.kind == kind && it.deviceId.equals(deviceId, ignoreCase = true) }

    private fun replaceInPlace(updated: AlertUiModel) {
        _alerts.value = _alerts.value.map { if (it.id == updated.id) updated else it }
    }

    private fun newAlert(
        kind: AlertKind,
        deviceId: String,
        deviceName: String,
        fileName: String?,
        reason: String,
        time: Instant,
        resolved: Boolean,
    ): AlertUiModel = AlertUiModel(
        id = key(deviceId, kind),
        kind = kind,
        deviceId = deviceId,
        deviceName = deviceName,
        fileName = fileName?.trim().orEmpty(),
        reason = reason,
        timestamp = time,
        resolved = resolved,
    )

    private fun deviceNameOf(deviceId: String): String {
        val device = devicesProvider().firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
        return if (device != null) displayNameOf(device) else deviceId
    }

    private fun errorFor(deviceId: String): String = lastErrors[deviceId.lowercase()] ?: ""

    /** 失败状态的错误码：厂商码（HMS_…）加点说明，否则退回诊断错误。 */
    private fun statusErrorReason(status: PrinterStatus): String {
        val code = status.errorCode
        if (!code.isNullOrBlank()) {
            return if (code.contains('：') || code.contains(':') || code.contains("失败")) {
                normalizeReason(code)
            } else {
                "错误码 ${code.trim()}"
            }
        }
        return errorFor(status.deviceId)
    }

    private fun key(deviceId: String, kind: AlertKind): String = "${deviceId.lowercase()}|${kind.name}"

    private companion object {
        val GENERIC_REASONS = setOf("设备离线", "首帧即为离线", "任务失败", "任务被取消", "任务已取消")

        val ERROR_KEYWORDS = listOf("超时", "失败", "断开", "错误", "异常", "无法", "未完成", "拒绝", "重置", "取消")

        /** 事件原因优先；事件里只有「任务失败。」这类空话时改用诊断日志里的错误。 */
        fun pickReason(eventReason: String?, lastError: String?): String {
            val normalized = normalizeReason(eventReason)
            return if (normalized.isNotEmpty()) normalized else normalizeReason(lastError)
        }

        /**
         * 把状态机给出的原因整理成适合列表展示的一行：
         * 「设备离线（连接失败：xxx）。」→「连接失败：xxx」；「任务失败（错误码 X）。」→「错误码 X」；
         * 「设备离线。」「任务失败。」这类没有信息量的一律丢掉。
         */
        fun normalizeReason(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var text = raw.trim().trimEnd('。', '.', '，', ',', ' ', '；', ';')
            text = unwrap(text, "设备离线（")
            text = unwrap(text, "任务失败（")
            return if (text in GENERIC_REASONS) "" else text
        }

        fun unwrap(text: String, prefix: String): String =
            if (text.startsWith(prefix) && text.endsWith("）")) {
                text.substring(prefix.length, text.length - 1).trim()
            } else {
                text
            }

        fun looksLikeError(message: String): Boolean = ERROR_KEYWORDS.any { message.contains(it) }
    }
}
