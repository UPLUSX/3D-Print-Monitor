package com.printmonitor.ui.viewmodel

import com.printmonitor.model.CredentialStore
import com.printmonitor.model.Device
import com.printmonitor.model.MonitorService
import com.printmonitor.model.PrinterEvent
import com.printmonitor.model.PrinterEventKind
import com.printmonitor.model.PrinterStatus
import com.printmonitor.sync.AlertDto
import com.printmonitor.sync.PcSyncManager
import com.printmonitor.sync.PcSyncState
import com.printmonitor.sync.SyncMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * 应用级监控数据仓库：在应用主线程作用域里持续订阅 [MonitorService] 的三条热流
 * （statusUpdated / eventRaised / diagnostic），维护设备列表、异常中心、运行日志，
 * 供 ViewModel 组合成 StateFlow 界面状态（单向数据流）。
 *
 * 之所以不放在 ViewModel 里订阅：statusUpdated / eventRaised 是**热流且无 replay**，
 * 晚订阅会丢事件。AppContainer 在 Application.onCreate 里就创建本仓库并启动订阅，
 * 保证在前台服务调用 monitor.start() 之前就开始收集。
 *
 * PC 同步（§9）：注入 [PcSyncManager] 后，PC 在线且已配对时设备列表 / 异常列表改由
 * PC 快照 + WebSocket 提供；PC 离线（连续 2 次心跳失败）自动切回直连，仓库按模式
 * 在「PC 数据源」与「直连数据源」之间切换。默认未配对时行为与原直连版完全一致。
 *
 * 所有方法都在主线程调用（scope 使用 Dispatchers.Main.immediate）。
 */
class MonitorRepository(
    private val monitor: MonitorService,
    private val credentialStore: CredentialStore?,
    private val scope: CoroutineScope,
    private val pcSync: PcSyncManager? = null,
) {
    private val alertCenter = AlertCenter { monitor.devices }

    private val _alerts = MutableStateFlow<List<AlertUiModel>>(emptyList())

    /** 异常列表（PC 模式下来自电脑端警报；直连模式下由 AlertCenter 生成）。 */
    val alerts: StateFlow<List<AlertUiModel>> = _alerts.asStateFlow()

    private val _devices = MutableStateFlow<List<DeviceUiModel>>(emptyList())

    /** 设备列表（含最新状态快照）。 */
    val devices: StateFlow<List<DeviceUiModel>> = _devices.asStateFlow()

    private val _dataSource = MutableStateFlow(HomeDataSource.Direct)

    /** 当前主页数据来源（PC 同步 / 直连），用于摘要文案。 */
    val dataSource: StateFlow<HomeDataSource> = _dataSource.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())

    /** 运行日志（最多保留 [MAX_LOG_LINES] 条，超出丢弃最旧的）。 */
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _events = MutableSharedFlow<PrinterEvent>(extraBufferCapacity = 64)

    /** 事件转发给详情页（选中设备的任务历史 / 时间线需要随之刷新）。 */
    val events: SharedFlow<PrinterEvent> = _events.asSharedFlow()

    /** 每台设备最近一次状态快照，key = 小写设备主键（直连模式）。 */
    private val statuses = HashMap<String, PrinterStatus>()

    /** PC 同步最新状态 / 警报（仅 PC 模式使用）。 */
    private var pcState: PcSyncState = PcSyncState()
    private var pcAlerts: List<AlertDto> = emptyList()

    private var nextLogId = 0L

    init {
        // 必须在 MonitorService.start() 之前完成订阅（Application.onCreate 里创建本仓库）。
        scope.launch { monitor.statusUpdated.collect { onStatus(it) } }
        scope.launch { monitor.eventRaised.collect { onEvent(it) } }
        scope.launch { monitor.diagnostic.collect { onDiagnostic(it) } }

        if (pcSync != null) {
            scope.launch { pcSync.state.collect { onPcState(it) } }
            scope.launch { pcSync.alerts.collect { onPcAlerts(it) } }
            scope.launch { pcSync.logs.collect { message -> appendLog("[电脑同步] $message") } }
        }

        refreshDevices()
    }

    // ---------- 设备清单 ----------

    /**
     * 按当前数据来源重建数组并套用最近状态：
     *  - PC 模式：设备来自 PC 快照 / WebSocket 事件；
     *  - 直连模式：设备来自本地清单 + 直连监控状态（原逻辑）。
     */
    fun refreshDevices() {
        val pcMode = isPcMode()
        val updated: List<DeviceUiModel>
        if (pcMode) {
            updated = pcState.devices.map { it.toDeviceUiModel() }
        } else {
            val snapshot = monitor.devices
            val alive = snapshot.map { it.id.lowercase() }.toSet()
            statuses.keys.retainAll(alive)
            updated = snapshot.map { device -> device.toUiModel(statuses[device.id.lowercase()]) }
        }
        if (updated != _devices.value) {
            _devices.value = updated
        }

        _dataSource.value = if (pcMode) HomeDataSource.Pc else HomeDataSource.Direct

        // 设备增删改后同步异常中心：去掉已删设备的条目、更新改名后的显示名。
        alertCenter.syncDevices()
        refreshAlerts()
    }

    // ---------- 异常中心 ----------

    /** 点一下标为已读：从列表移除并记一笔日志。返回是否真的移除了。 */
    suspend fun acknowledgeAlert(alert: AlertUiModel): Boolean {
        val current = alerts.value.firstOrNull { it.id == alert.id } ?: return false

        val removed = if (isPcMode()) {
            // PC 模式：§4 双端已读。协调器先本地移除 + 停音，再发 ack；失败入队，重连后 §5 补交。
            val ok = pcSync?.acknowledgeAlert(current.id) ?: false
            if (ok) {
                // 乐观更新，避免等待数据流回推造成界面延迟。
                pcAlerts = pcAlerts.filterNot { it.alertId == current.id }
            }
            ok
        } else {
            alertCenter.acknowledge(current)
        }

        if (!removed) return false
        refreshAlerts()
        appendLog("[异常] 已读：${current.title} · ${current.detail}")
        return true
    }

    /** 「全部已读」：清空异常列表并记日志，返回清掉的条数。 */
    suspend fun acknowledgeAllAlerts(): Int {
        val count = if (isPcMode()) {
            val current = alerts.value
            if (current.isEmpty()) {
                0
            } else {
                val n = pcSync?.acknowledgeAllAlerts() ?: 0
                val cleared = current.mapTo(HashSet()) { it.id }
                pcAlerts = pcAlerts.filterNot { it.alertId in cleared }
                n
            }
        } else {
            alertCenter.acknowledgeAll()
        }
        if (count > 0) {
            refreshAlerts()
            appendLog("[异常] 已读全部（$count 条）。")
        }
        return count
    }

    // ---------- 运行日志 ----------

    /** 追加一行运行日志（调用方负责给出完整消息；时间戳自动加）。 */
    fun appendLog(message: String) {
        val entry = LogEntry(id = nextLogId++, timestamp = Instant.now(), text = message)
        val current = _logs.value
        _logs.value = if (current.size >= MAX_LOG_LINES) {
            current.subList(current.size - MAX_LOG_LINES + 1, current.size) + entry
        } else {
            current + entry
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    // ---------- 设备管理（改名 / 删除） ----------

    /**
     * 改名：只改 DisplayName，凭证不动（secret 传 null，监控层据此不修改凭证）。
     * 监控层会持久化设备清单并重启该设备的连接。
     *
     * PC 同步模式：PC 是权威数据源，协议未定义设备写接口，改名需在电脑端操作。
     */
    suspend fun renameDevice(deviceId: String, newName: String) {
        val trimmed = newName.trim()
        require(trimmed.isNotEmpty()) { "名称不能为空" }

        if (isPcMode()) {
            appendLog("[电脑同步] 设备名称由电脑端维护，请在电脑端修改。")
            error("电脑同步模式下请在电脑端修改设备")
        }

        val device = monitor.devices.firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
            ?: error("设备不存在")
        val oldName = displayNameOf(device)

        monitor.addOrUpdateDevice(device.copy(displayName = trimmed), secret = null)
        appendLog("[$trimmed] 已改名（原名：$oldName）。")
        refreshDevices()
    }

    /**
     * 删除：停掉监控并清理访问码。
     * 监控层的 removeDevice 已负责保存清单与删凭证；这里再幂等兜底删一次凭证，
     * 避免界面依赖具体实现细节。
     *
     * PC 同步模式：PC 是权威数据源，删除需在电脑端操作（PC 端移除后通过 device.removed 同步）。
     */
    suspend fun deleteDevice(deviceId: String) {
        val device = monitor.devices.firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
        val name = device?.let(::displayNameOf) ?: deviceId

        if (isPcMode()) {
            appendLog("[电脑同步] 设备清单由电脑端维护，请在电脑端删除设备（$name）。")
            error("电脑同步模式下请在电脑端删除设备")
        }

        monitor.removeDevice(deviceId)
        try {
            credentialStore?.delete(deviceId)
        } catch (_: Throwable) {
            // 凭证清理失败不阻塞删除流程；监控层也会尝试删除并写诊断日志。
        }

        statuses.remove(deviceId.lowercase())
        appendLog("[$name] 已删除，监控与访问码已清理。")
        refreshDevices()
    }

    // ---------- 监控流回调（均在主线程） ----------

    private fun onStatus(status: PrinterStatus) {
        statuses[status.deviceId.lowercase()] = status
        refreshDevices()
        alertCenter.handleStatus(status)
        refreshAlerts()
    }

    private fun onEvent(event: PrinterEvent) {
        val name = deviceNameOf(event.deviceId)
        val text = when (event.kind) {
            PrinterEventKind.Started -> "[$name] 开始打印"
            PrinterEventKind.Finished -> "[$name] 打印完成"
            PrinterEventKind.Failed ->
                "[$name] 打印失败" + (event.reason?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "")

            PrinterEventKind.Cancelled -> "[$name] 任务被取消"
            PrinterEventKind.Paused -> "[$name] 已暂停"
            PrinterEventKind.Resumed -> "[$name] 继续打印"
            PrinterEventKind.Offline -> "[$name] 离线"
            PrinterEventKind.Online -> "[$name] 恢复在线"
        }

        appendLog(text)
        alertCenter.handleEvent(event)
        refreshAlerts()
        _events.tryEmit(event)
    }

    private fun onDiagnostic(message: String) {
        appendLog(message)
        // 诊断里带着离线/失败的真实原因（连接超时、MQTT 握手失败…），异常中心拿它做说明。
        alertCenter.observeDiagnostic(message)
        // 设备清单可能在监控侧变化（启动加载 / 保存 / 移除 / 重新加载）：诊断是信号，顺手同步。
        refreshDevices()
    }

    // ---------- PC 同步回调（主线程） ----------

    private fun onPcState(state: PcSyncState) {
        val previousMode = pcState.mode
        pcState = state
        if (previousMode != SyncMode.Pc && state.mode == SyncMode.Pc) {
            // 进入 PC 模式：清掉直连模式遗留的本地异常，避免与 PC 警报混在一起（切回直连时也不会回弹）。
            alertCenter.clearAll()
        }
        refreshDevices()
        refreshAlerts()
    }

    private fun onPcAlerts(alerts: List<AlertDto>) {
        pcAlerts = alerts
        refreshAlerts()
    }

    private fun refreshAlerts() {
        val next = if (isPcMode()) {
            pcAlerts.map { it.toAlertUiModel(pcState.devices) }
        } else {
            alertCenter.alerts.value
        }
        if (next != _alerts.value) {
            _alerts.value = next
        }
    }

    private fun isPcMode(): Boolean = pcSync != null && pcState.mode == SyncMode.Pc

    private fun deviceNameOf(deviceId: String): String =
        monitor.devices.firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
            ?.let(::displayNameOf)
            ?: deviceId

    private fun Device.toUiModel(status: PrinterStatus?): DeviceUiModel = DeviceUiModel(
        id = id,
        displayName = displayNameOf(this),
        brand = brand,
        model = model,
        host = host,
        port = port,
        enabled = enabled,
        state = status?.state ?: com.printmonitor.model.JobState.Unknown,
        online = status?.online ?: false,
        progressPercent = status?.progressPercent,
        remainingMinutes = status?.remainingMinutes,
        elapsedSeconds = status?.elapsedSeconds,
        layer = status?.layer,
        totalLayers = status?.totalLayers,
        fileName = status?.fileName,
        nozzleTemp = status?.nozzleTemp,
        bedTemp = status?.bedTemp,
        errorCode = status?.errorCode,
        statusTimestamp = status?.timestamp,
    )

    private companion object {
        const val MAX_LOG_LINES = 500
    }
}
