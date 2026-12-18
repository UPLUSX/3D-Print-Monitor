// §4 双端已读 + §5 离线补交 + §7 双端提示音（PC 模式侧）。
//
// 规则：
//  - 任一端确认 → 双端生效：本端确认时先本地移除 + 停止提示音，再 POST /alerts/{id}/ack；
//    请求失败则保留在离线队列里，重连后 POST /alerts/sync 批量补交。
//  - 409 already_acked / 404 not_found 都按成功处理（幂等，移除本地记录与队列）。
//  - 收到 PC 广播的 alert.acked → 立即移除该警报并停止提示音。
//  - 新警报（alertId 首次出现且 kind != Recovered）→ 本端播放提示音 + 发通知；
//    同一 alertId 的更新（detail 补全 / 离线→Recovered）原地更新，不重复响铃。
//  - 令牌 401 / WS 4001 → 回调 onUnauthorized，由 PcSyncManager 清令牌回未配对。
package com.printmonitor.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

class AlertSyncCoordinator(
    private val scope: CoroutineScope,
    private val client: PcSyncApi,
    private val notifier: SyncAlertNotifier,
    private val pendingStore: PendingAckStore,
    private val sessionProvider: () -> PcSyncSession?,
    private val clock: () -> Instant = { Instant.now() },
    private val onUnauthorized: (PcSyncSession?) -> Unit = {},
    private val onLog: (String) -> Unit = {},
) {
    private val mutex = Mutex()

    private val _alerts = MutableStateFlow<List<AlertDto>>(emptyList())

    /** 当前 PC 警报列表（未确认；最新的在前）。已恢复（Recovered）的条目保留到用户/PC 确认。 */
    val alerts: StateFlow<List<AlertDto>> = _alerts.asStateFlow()

    private val _pending = MutableStateFlow<List<PendingAck>>(emptyList())

    /** 待补交的离线已读队列（诊断 / 测试用）。 */
    val pending: StateFlow<List<PendingAck>> = _pending.asStateFlow()

    /** 已确认 / 已从 PC 列表消失的 alertId：抑制延迟到达的 alert.raised（防重复响铃/回弹）。 */
    private val ackedIds = LinkedHashSet<String>()

    private var loaded = false

    /** 启动时载入持久化的离线已读队列。幂等。 */
    suspend fun load() {
        mutex.withLock {
            if (loaded) return
            loaded = true
            val stored = try {
                pendingStore.load()
            } catch (_: Exception) {
                emptyList()
            }
            if (stored.isNotEmpty()) {
                _pending.value = stored
                onLog("载入 ${stored.size} 条待补交的离线已读记录。")
            }
        }
    }

    // ———————————————————————— 服务端事件 ————————————————————————

    /**
     * §3 快照对账：PC 是权威。
     *  - 快照里没有的本端警报 → 移除并停止提示音；
     *  - 快照里新出现且未确认的警报 → 新增；首次出现且非 Recovered 的播放提示音；
     *  - 已本地确认（待补交 / 已确认）的警报不因快照回弹，也不重复响铃。
     */
    suspend fun onSnapshot(snapshot: SnapshotDto) {
        val toNotify = ArrayList<AlertDto>()
        mutex.withLock {
            val pendingIds = _pending.value.mapTo(HashSet()) { it.alertId }
            val incoming = snapshot.alerts.filter { alert ->
                alert.alertId.isNotBlank() &&
                    !alert.acknowledged &&
                    alert.alertId !in pendingIds &&
                    alert.alertId !in ackedIds
            }
            val known = _alerts.value.associateBy { it.alertId }
            val incomingIds = incoming.mapTo(HashSet()) { it.alertId }

            for (id in known.keys) {
                if (id !in incomingIds) {
                    // PC 端已确认/清理，或本端已确认：移除并停止提示音。
                    ackedIds.add(id)
                    notifier.stopAlert(id)
                }
            }
            for (alert in incoming) {
                if (known[alert.alertId] == null && !alert.isRecovered()) {
                    toNotify.add(alert)
                }
            }
            trimAckedLocked()
            _alerts.value = incoming
        }
        for (alert in toNotify) {
            notifyNewAlert(alert)
        }
    }

    /**
     * 处理 `alert.raised`：按 alertId 做 upsert。
     *  - 新 alertId 且非 Recovered → 新增 + 播放提示音；
     *  - 新 alertId 但 kind=Recovered → 静默新增（不响铃）；
     *  - 同 alertId → 原地更新（detail 补全 / 离线→已恢复），不重复响铃；
     *  - 带 acknowledged=true 或已本地确认 → 移除 + 停止提示音，不回弹。
     * @return 是否作为“新警报”播放了提示音。
     */
    suspend fun onAlertRaised(alert: AlertDto): Boolean {
        if (alert.alertId.isBlank()) return false
        var alerting = false
        var stop = false
        mutex.withLock {
            val suppressed = alert.acknowledged || alert.alertId in ackedIds ||
                _pending.value.any { it.alertId == alert.alertId }
            if (suppressed) {
                val wasPresent = _alerts.value.any { it.alertId == alert.alertId }
                if (wasPresent) {
                    _alerts.value = _alerts.value.filterNot { it.alertId == alert.alertId }
                }
                ackedIds.add(alert.alertId)
                trimAckedLocked()
                stop = true
                return@withLock
            }

            val existing = _alerts.value.firstOrNull { it.alertId == alert.alertId }
            if (existing == null) {
                _alerts.value = listOf(alert) + _alerts.value
                if (!alert.isRecovered()) alerting = true
            } else {
                _alerts.value = _alerts.value.map { if (it.alertId == alert.alertId) alert else it }
            }
        }
        if (stop) {
            notifier.stopAlert(alert.alertId)
            return false
        }
        if (alerting) {
            notifyNewAlert(alert)
        }
        return alerting
    }

    /** 处理 `alert.acked` 广播：任一端已确认 → 本端立即移除并停止提示音。 */
    suspend fun onAlertAcked(alertId: String, acknowledgedBy: String?) {
        if (alertId.isBlank()) return
        var title = ""
        var changed = false
        mutex.withLock {
            val existing = _alerts.value.firstOrNull { it.alertId == alertId }
            if (existing != null) {
                title = existing.title
                _alerts.value = _alerts.value.filterNot { it.alertId == alertId }
                changed = true
            }
            ackedIds.add(alertId)
            trimAckedLocked()
            val remaining = _pending.value.filterNot { it.alertId == alertId }
            if (remaining.size != _pending.value.size) {
                _pending.value = remaining
                persistPendingLocked()
                changed = true
            }
            notifier.stopAlert(alertId)
        }
        if (changed) {
            val who = if (acknowledgedBy.equals(SyncProtocol.ACK_SOURCE_PC, ignoreCase = true)) "电脑端" else "手机端"
            onLog("$who 已确认警报${if (title.isNotBlank()) "：$title" else ""}，已移除并停止提示音。")
        }
    }

    // ———————————————————————— 本端确认 ————————————————————————

    /**
     * 本端确认（界面点击 / 通知「知道了」）。
     *
     * 先同步完成本地移除 + 停止提示音 + 入队落盘（通知 UI 立刻生效），再在后台发
     * `POST /alerts/{id}/ack`：
     *  - 200 / 409 / 404 → 视为成功，把该条移出队列；
     *  - 401 → 回调 onUnauthorized（令牌被撤销）；
     *  - 网络失败 / 其他错误 → 留在队列里，重连后由 [flushPending] 走 §5 补交。
     *
     * @return 该警报之前是否在本端列表中（false 表示无需处理）。
     */
    suspend fun acknowledge(alertId: String): Boolean {
        if (alertId.isBlank()) return false

        var wasPresent = false
        var hasPending = false
        var title = ""
        mutex.withLock {
            val existing = _alerts.value.firstOrNull { it.alertId == alertId }
            wasPresent = existing != null
            hasPending = _pending.value.any { it.alertId == alertId }
            if (existing != null) {
                title = existing.title
                _alerts.value = _alerts.value.filterNot { it.alertId == alertId }
            }
            ackedIds.add(alertId)
            trimAckedLocked()
            notifier.stopAlert(alertId)

            if (wasPresent || hasPending) {
                // 先入队再发请求：请求失败 / 进程被杀都不会丢已读，重连后 §5 补交。
                val at = clock()
                val existingPending = _pending.value.firstOrNull { it.alertId == alertId }
                if (existingPending == null) {
                    _pending.value = _pending.value + PendingAck(alertId, at)
                } else if (at.isBefore(existingPending.ackedAt)) {
                    // 同一 alertId 重复确认时保留更早的确认时间（§5 取较早者）。
                    _pending.value = _pending.value.map {
                        if (it.alertId == alertId) it.copy(ackedAt = at) else it
                    }
                }
                persistPendingLocked()
            }
        }

        // 本端列表里没有、也没有待补交记录：无需发 ack。
        if (!wasPresent && !hasPending) return false
        if (wasPresent) {
            onLog("已确认警报${if (title.isNotBlank()) "：$title" else ""}。")
        }

        val session = sessionProvider()
        if (session == null) {
            if (wasPresent) onLog("当前未连接电脑，已读已入队，重连后自动补交。")
            return wasPresent
        }

        // 不阻塞 UI：HTTP ack 在协调器作用域里完成，失败就留在队列中等待补交。
        scope.launch {
            try {
                when (val result = client.ack(session, alertId)) {
                    is AckResult.Acked,
                    AckResult.AlreadyAcked,
                    AckResult.NotFound -> {
                        removePending(alertId)
                    }

                    AckResult.Unauthorized -> onUnauthorized(session)

                    is AckResult.Failure -> {
                        onLog(
                            "已读同步失败，已入队等待重连补交" +
                                (result.reason.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: "") + "。",
                        )
                    }
                }
            } catch (_: Exception) {
                onLog("已读同步异常，已入队等待重连补交。")
            }
        }
        return true
    }

    /** 全部已读（界面「全部已读」）：逐条走本端确认，返回清掉的条数。 */
    suspend fun acknowledgeAll(): Int {
        val ids = _alerts.value.map { it.alertId }
        if (ids.isEmpty()) return 0
        var count = 0
        for (id in ids) {
            if (acknowledge(id)) count++
        }
        return count
    }

    /** 通知「知道了」/ 划掉通知触发的确认（非挂起回调里调用）。 */
    fun acknowledgeFromNotification(alertId: String) {
        scope.launch {
            try {
                acknowledge(alertId)
            } catch (_: Exception) {
                onLog("确认警报失败，已放弃本次通知确认。")
            }
        }
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    /**
     * 重连后批量补交离线已读：`POST /alerts/sync`。
     *  - applied / alreadyAcked / unknown 都从队列移除（PC 已处理或已不存在）；
     *  - 401 → onUnauthorized；网络失败 → 保留队列，等待下次。
     */
    suspend fun flushPending() {
        val session = sessionProvider() ?: return
        val batch = mutex.withLock { _pending.value.toList() }
        if (batch.isEmpty()) return

        when (val result = client.syncAcks(session, batch)) {
            is AlertSyncResult.Success -> {
                val handled = HashSet<String>()
                handled.addAll(result.response.applied)
                handled.addAll(result.response.alreadyAcked)
                handled.addAll(result.response.unknown)
                val remaining = mutex.withLock {
                    val left = _pending.value.filterNot { it.alertId in handled }
                    if (left.size != _pending.value.size) {
                        _pending.value = left
                        persistPendingLocked()
                    }
                    left
                }
                val done = batch.size - remaining.size
                if (done > 0) onLog("已补交 $done 条离线已读记录。")
                if (remaining.isNotEmpty()) {
                    onLog("还有 ${remaining.size} 条离线已读未获电脑端确认，稍后重试。")
                }
            }

            AlertSyncResult.Unauthorized -> onUnauthorized(session)

            is AlertSyncResult.Failure -> {
                onLog(
                    "离线已读补交失败，稍后重试" +
                        (result.reason.takeIf { it.isNotBlank() }?.let { "（$it）" } ?: "") + "。",
                )
            }
        }
    }

    // ———————————————————————— 生命周期 ————————————————————————

    /** 令牌撤销 / 断开：停止全部提示音并清空本端警报列表；离线已读队列保留，重配后补交。 */
    suspend fun onTokenRevoked() {
        val ids: List<String>
        mutex.withLock {
            ids = _alerts.value.map { it.alertId }
            _alerts.value = emptyList()
            ackedIds.clear()
        }
        ids.forEach { notifier.stopAlert(it) }
        notifier.stopAllAlerts()
    }

    /** 停止同步（服务停止）：停止全部 PC 警报提示音，保留数据状态。 */
    fun onStopped() {
        notifier.stopAllAlerts()
    }

    /**
     * PC 同步模式：设备从其他状态进入 Finished（任务完成）时由 [PcSyncManager] 调用。
     * PC 的同步警报只含离线/失败/取消/恢复，完成提醒由手机端按状态边沿在本地触发；
     * 复用通知/提示音策略（sound_repeat），不写入 PC 警报列表、不参与已读同步。
     */
    suspend fun notifyTaskFinished(device: DeviceDto) {
        try {
            notifier.showCompletion(device)
            val name = device.displayName?.takeIf { it.isNotBlank() }
                ?: device.host?.takeIf { it.isNotBlank() }
                ?: device.id
            onLog("检测到任务完成：$name。")
        } catch (_: Exception) {
            onLog("播放任务完成提示失败。")
        }
    }

    // ———————————————————————— 内部 ————————————————————————

    private suspend fun notifyNewAlert(alert: AlertDto) {
        try {
            notifier.showAlert(alert)
            onLog("收到新警报：${alert.title.ifBlank { alert.alertId }}。")
        } catch (_: Exception) {
            onLog("播放新警报提示失败。")
        }
    }

    private suspend fun removePending(alertId: String) {
        mutex.withLock {
            val remaining = _pending.value.filterNot { it.alertId == alertId }
            if (remaining.size != _pending.value.size) {
                _pending.value = remaining
                persistPendingLocked()
            }
        }
    }

    /** 必须在 mutex 内调用。保存失败不抛出（内存队列仍然有效）；不记录队列内容。 */
    private suspend fun persistPendingLocked() {
        try {
            pendingStore.save(_pending.value)
        } catch (_: Exception) {
            onLog("保存离线已读队列失败，重连后仍会尝试补交。")
        }
    }

    private fun trimAckedLocked() {
        while (ackedIds.size > MAX_ACKED_IDS) {
            val it = ackedIds.iterator()
            it.next()
            it.remove()
        }
    }

    private companion object {
        const val MAX_ACKED_IDS = 512
    }
}
