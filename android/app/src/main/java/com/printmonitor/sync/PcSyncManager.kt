// PC 同步总控：把 PcSyncClient（§2–§6）、PcTokenStore（§8）、SyncModeController（§9）、
// AlertSyncCoordinator（§4/§5/§7）串起来，并把 PC 快照里的设备清单与访问码落到本地存储，
// 供 PC 不可用时直连回退使用。
//
// 数据流：
//  - 启动：读取 Keystore 加密的配对会话；没有 → 未配对/直连；有 → 拉快照、连 WS。
//  - 快照（HTTP 或 WS 首帧）：设备清单写 DeviceRegistry；accessCodes 只写 CredentialStore
//    （KeystoreCredentialStore），绝不写日志、不进状态、不显示明文。
//  - WS：device.state / device.removed 更新设备；alert.raised / alert.acked 交给
//    AlertSyncCoordinator；pc.shutdown 仅记日志（随后的连接断开触发重连与切直连）。
//  - §9：模式切换时调用 DirectMonitorControl 启动/停止直连监控（MonitorServiceImpl）。
//  - 令牌撤销（401 / WS 4001）：清令牌、清警报提示音、回未配对并切直连。
package com.printmonitor.sync

import com.printmonitor.model.CredentialStore
import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/** 当前配对会话的共享持有者（PcSyncManager 写入；AlertSyncCoordinator 读取）。 */
class SyncSessionHolder {
    @Volatile
    var session: PcSyncSession? = null
}

/** 连接状态（界面展示用；不含任何令牌/访问码）。 */
enum class PcConnectionState {
    /** 未配对（直连模式）。 */
    Unpaired,

    /** 配对请求进行中：等待用户在电脑上确认。 */
    Pairing,

    /** 已配对，正在拉取快照 / 建立 WebSocket。 */
    Connecting,

    /** PC 在线，数据来自快照 + WebSocket。 */
    Online,

    /** PC 短暂不可用（心跳失败尚未达到阈值 / 正在重连），仍保留 PC 数据源。 */
    Reconnecting,

    /** PC 连续 2 次心跳失败，已切回直连打印机（后台继续重连 PC）。 */
    DirectFallback,

    /** PC 端协议版本高于本 App 支持版本（§10）：提示更新 App，暂用直连。 */
    UnsupportedVersion,
}

/** PC 同步对外状态（界面只读这份；不包含访问码与令牌）。 */
data class PcSyncState(
    val paired: Boolean = false,
    val pairing: Boolean = false,
    val pcName: String? = null,
    val pcHost: String? = null,
    val pcPort: Int = SyncProtocol.DEFAULT_PORT,
    val mode: SyncMode = SyncMode.Direct,
    val connection: PcConnectionState = PcConnectionState.Unpaired,
    val devices: List<DeviceDto> = emptyList(),
    /** 面向用户的状态/错误提示（已脱敏，可直接展示）。 */
    val lastError: String? = null,
)

/** 配对结果（界面按类型给文案）。 */
sealed interface PairOutcome {
    data class Success(val pcName: String) : PairOutcome

    data object Rejected : PairOutcome

    data object TimedOut : PairOutcome

    data object UnsupportedVersion : PairOutcome

    data class InvalidInput(val message: String) : PairOutcome

    data class Failed(val message: String) : PairOutcome
}

class PcSyncManager(
    private val client: PcSyncApi,
    private val tokenStore: PcTokenStore,
    private val modeController: SyncModeController,
    private val alertCoordinator: AlertSyncCoordinator,
    private val directMonitor: DirectMonitorControl,
    private val deviceRegistry: DeviceRegistry,
    private val credentials: CredentialStore,
    private val sessionHolder: SyncSessionHolder,
    private val deviceId: String,
    private val deviceName: String,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val defaultPort: Int = SyncProtocol.DEFAULT_PORT,
) {
    private val gate = Mutex()
    private val authGate = Mutex()
    private val snapshotGate = Mutex()

    private val _state = MutableStateFlow(PcSyncState(pcPort = defaultPort))

    /** 对外状态（配对 / 模式 / 连接 / 设备快照）。 */
    val state: StateFlow<PcSyncState> = _state.asStateFlow()

    /** PC 警报列表（§4/§7）；与 [state] 分开，避免设备状态刷新带动警报重排。 */
    val alerts: StateFlow<List<AlertDto>> = alertCoordinator.alerts

    private val _logs = MutableSharedFlow<String>(
        replay = 64,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** 运行日志（界面「运行日志」用）；绝不包含访问码 / 令牌。 */
    val logs: SharedFlow<String> = _logs.asSharedFlow()

    private var started = false
    private var modeJob: Job? = null
    private var recoveryJob: Job? = null
    private var socket: PcSocketConnection? = null
    private var directRunning = false

    /** 当前是否处于 PC 数据源模式（PC 在线且已配对）。 */
    fun isPcMode(): Boolean = modeController.mode.value == SyncMode.Pc

    // ———————————————————————— 生命周期 ————————————————————————

    /** 由前台服务 / App 启动时调用。幂等。 */
    suspend fun start() {
        gate.withLock {
            if (started) return
            started = true
            alertCoordinator.load()

            val saved = try {
                tokenStore.load()
            } catch (_: Exception) {
                null
            }

            if (saved == null) {
                sessionHolder.session = null
                modeController.onUnpaired()
                _state.value = PcSyncState(
                    paired = false,
                    pairing = false,
                    pcName = null,
                    pcHost = _state.value.pcHost,
                    pcPort = _state.value.pcPort,
                    mode = SyncMode.Direct,
                    connection = PcConnectionState.Unpaired,
                    devices = emptyList(),
                    lastError = null,
                )
                launchModeCollector()
                log("未配对电脑，使用直连打印机模式。")
            } else {
                sessionHolder.session = saved
                modeController.onPaired()
                _state.update {
                    it.copy(
                        paired = true,
                        pairing = false,
                        pcName = saved.pcName.takeIf { name -> name.isNotBlank() },
                        pcHost = saved.pcHost,
                        pcPort = saved.pcPort,
                        mode = SyncMode.Pc,
                        connection = PcConnectionState.Connecting,
                        devices = emptyList(),
                        lastError = null,
                    )
                }
                launchModeCollector()
                log("已载入配对信息，正在连接电脑 ${saved.pcHost}:${saved.pcPort}…")
                startRecovery(saved)
            }
        }
    }

    /** 前台服务停止 / App 退出时调用：断开 WS、停止重连、停止直连（保留配对会话与待补交队列）。 */
    suspend fun stop() {
        gate.withLock {
            if (!started) return
            started = false
            modeJob?.cancel()
            modeJob = null
            val rj = recoveryJob
            recoveryJob = null
            rj?.cancel()
            val sock = socket
            socket = null
            sock?.close()
            alertCoordinator.onStopped()
            stopDirectIfRunning(silent = true)
        }
    }

    // ———————————————————————— §2 配对 ————————————————————————

    /**
     * 发起配对：`POST /pair` → 等待用户在 PC 上确认（PC 最多等 60 秒，超时回 408）。
     * 成功即保存令牌到 Keystore 加密存储、切 PC 模式、拉快照并建立 WebSocket。
     */
    suspend fun pair(hostInput: String, portInput: Int = defaultPort): PairOutcome {
        val host = normalizeHost(hostInput)
            ?: return PairOutcome.InvalidInput("请填写电脑的 IP 地址（例如 192.168.1.10）。")
        if (portInput !in 1..65535) {
            return PairOutcome.InvalidInput("端口需为 1–65535 之间的数字。")
        }

        gate.withLock {
            if (_state.value.pairing) return PairOutcome.Failed("正在配对中，请稍候。")
            _state.update { it.copy(pairing = true, lastError = null) }
        }

        log("正在向 $host:$portInput 发起配对，请在电脑上确认…")
        val result = try {
            client.pair(host, portInput, deviceName, deviceId, appVersion)
        } catch (e: CancellationException) {
            setPairing(false)
            throw e
        } catch (e: Exception) {
            setPairing(false)
            log("配对失败（${e.javaClass.simpleName}）。")
            return PairOutcome.Failed("配对失败，请稍后重试。")
        }

        return when (result) {
            is PairResult.Success -> onPairSuccess(host, portInput, result.response)

            is PairResult.Rejected -> {
                setPairing(false)
                log("电脑端拒绝了配对请求。")
                PairOutcome.Rejected
            }

            PairResult.TimedOut -> {
                setPairing(false)
                log("电脑端 60 秒内未确认，配对超时。")
                PairOutcome.TimedOut
            }

            is PairResult.UnsupportedVersion -> {
                setPairing(false)
                val message = unsupportedVersionMessage(result.protocolVersion)
                _state.update { it.copy(lastError = message) }
                log(message)
                PairOutcome.UnsupportedVersion
            }

            is PairResult.HttpError -> {
                setPairing(false)
                log("配对失败（HTTP ${result.status}）。")
                PairOutcome.Failed("配对失败（HTTP ${result.status}），请检查电脑端服务。")
            }

            is PairResult.NetworkFailure -> {
                setPairing(false)
                log("配对失败：无法连接到电脑。")
                PairOutcome.Failed("无法连接到电脑，请检查 IP、端口与局域网。")
            }
        }
    }

    private suspend fun onPairSuccess(host: String, port: Int, response: PairResponse): PairOutcome {
        if (response.protocolVersion > SyncProtocol.VERSION) {
            setPairing(false)
            val message = unsupportedVersionMessage(response.protocolVersion)
            _state.update { it.copy(lastError = message) }
            log(message)
            return PairOutcome.UnsupportedVersion
        }

        val newSession = PcSyncSession(
            pcHost = host,
            pcPort = port,
            token = response.token,
            deviceId = deviceId,
            pcName = response.pcName,
        )
        try {
            tokenStore.save(newSession)
        } catch (e: Exception) {
            // 异常消息由 KeystorePcTokenStore 构造，只含类型名；这里也只记类型名。
            setPairing(false)
            log("保存配对令牌失败（${e.javaClass.simpleName}）。")
            return PairOutcome.Failed("保存配对信息失败，请重试。")
        }

        // 旧连接/旧恢复任务先停掉，避免旧令牌的 4001/401 干扰新会话。
        val oldSocket = socket
        socket = null
        oldSocket?.close()
        val oldRecovery = recoveryJob
        recoveryJob = null
        oldRecovery?.cancel()

        sessionHolder.session = newSession
        val mode = modeController.onPaired()
        _state.update {
            it.copy(
                paired = true,
                pairing = false,
                pcName = response.pcName.takeIf { name -> name.isNotBlank() },
                pcHost = host,
                pcPort = port,
                mode = mode,
                connection = PcConnectionState.Connecting,
                devices = emptyList(),
                lastError = null,
            )
        }
        log("配对成功${if (response.pcName.isNotBlank()) "：${response.pcName}" else ""}，正在同步电脑端数据…")
        startRecovery(newSession)
        return PairOutcome.Success(response.pcName.ifBlank { host })
    }

    /** 主动断开电脑：清令牌 → 未配对 → 切回直连；离线已读队列保留（重配后补交）。 */
    suspend fun unpair() {
        gate.withLock {
            val rj = recoveryJob
            recoveryJob = null
            rj?.cancel()
            val sock = socket
            socket = null
            sock?.close()
            try {
                tokenStore.clear()
            } catch (_: Exception) {
                log("清除配对令牌失败。")
            }
            sessionHolder.session = null
            alertCoordinator.onTokenRevoked()
            val mode = modeController.onUnpaired()
            _state.update {
                it.copy(
                    paired = false,
                    pairing = false,
                    pcName = null,
                    mode = mode,
                    connection = PcConnectionState.Unpaired,
                    devices = emptyList(),
                    lastError = null,
                )
            }
        }
        log("已断开电脑，切回直连打印机。")
    }

    // ———————————————————————— §4 已读（界面 / 通知入口） ————————————————————————

    suspend fun acknowledgeAlert(alertId: String): Boolean = alertCoordinator.acknowledge(alertId)

    suspend fun acknowledgeAllAlerts(): Int = alertCoordinator.acknowledgeAll()

    /** 系统通知「知道了」/ 划掉通知触发的确认。 */
    fun acknowledgeAlertFromNotification(alertId: String) {
        alertCoordinator.acknowledgeFromNotification(alertId)
    }

    /** 警报协调器在 ack / 补交收到 401 时回调（在 syncScope 上异步调用）。 */
    suspend fun onUnauthorizedFromAck(expected: PcSyncSession?) {
        handleUnauthorized(expected)
    }

    /** 供警报协调器把日志汇入同一运行日志流（不包含访问码 / 令牌）。 */
    fun appendLog(message: String) {
        log(message)
    }

    // ———————————————————————— 恢复 / 快照 ————————————————————————

    private fun startRecovery(session: PcSyncSession) {
        val previous = recoveryJob
        recoveryJob = scope.launch {
            previous?.cancel()
            var attempt = 0
            while (isActive) {
                if (sessionHolder.session !== session) return@launch
                when (val result = client.snapshot(session)) {
                    is SnapshotResult.Success -> {
                        if (sessionHolder.session !== session) return@launch
                        handleSnapshot(session, result.snapshot)
                        if (sessionHolder.session === session && modeController.mode.value == SyncMode.Pc) {
                            startSocket(session)
                        }
                        return@launch
                    }

                    SnapshotResult.Unauthorized -> {
                        handleUnauthorized(session)
                        return@launch
                    }

                    is SnapshotResult.UnsupportedVersion -> {
                        handleUnsupportedVersion(session, result.protocolVersion)
                        return@launch
                    }

                    is SnapshotResult.Failure -> {
                        if (sessionHolder.session !== session) return@launch
                        val wasDirect = _state.value.mode == SyncMode.Direct
                        val mode = modeController.onHeartbeatFailure()
                        val paired = modeController.paired.value
                        _state.update {
                            it.copy(
                                paired = paired,
                                mode = mode,
                                connection = when {
                                    !paired -> PcConnectionState.Unpaired
                                    mode == SyncMode.Direct -> PcConnectionState.DirectFallback
                                    else -> PcConnectionState.Reconnecting
                                },
                            )
                        }
                        if (!wasDirect && mode == SyncMode.Direct) {
                            log("电脑暂不可用，已先切回直连打印机，后台继续重连。")
                        }
                        val wait = ReconnectBackoff.delayMs(attempt)
                        attempt += 1
                        delay(wait)
                    }
                }
            }
        }
    }

    /** 应用快照（HTTP 与 WS 首帧共用）：设备清单、访问码、警报对账、离线已读补交。 */
    private suspend fun handleSnapshot(session: PcSyncSession, snapshot: SnapshotDto) {
        if (sessionHolder.session !== session) return
        if (snapshot.protocolVersion > SyncProtocol.VERSION) {
            handleUnsupportedVersion(session, snapshot.protocolVersion)
            return
        }
        snapshotGate.withLock {
            if (sessionHolder.session !== session) return

            // 1) 设备清单写本地 registry：PC 不可用时直连回退直接复用同一份清单。
            val devices = snapshot.devices.mapNotNull { it.toDevice() }
            try {
                deviceRegistry.save(devices)
            } catch (e: Exception) {
                log("保存电脑端设备清单失败（${e.javaClass.simpleName}）。")
            }

            // 2) 访问码只写 KeystoreCredentialStore（deviceId 为键），绝不写日志/状态。
            applyAccessCodes(snapshot.accessCodes)

            // 记录快照前的设备状态，用于检测断线/重连期间发生的任务完成。
            val previousById = _state.value.devices.associateBy { it.id.uppercase() }

            // 3) 状态 → PC 在线
            _state.update {
                it.copy(
                    paired = true,
                    pcName = it.pcName,
                    mode = SyncMode.Pc,
                    connection = PcConnectionState.Online,
                    devices = snapshot.devices,
                    lastError = null,
                )
            }
            modeController.onPcAvailable()

            // 4) 警报对账 + §5 离线已读补交
            alertCoordinator.onSnapshot(snapshot)
            alertCoordinator.flushPending()

            // 5) 任务完成提醒：PC 警报只含离线/失败/取消，Finished 由手机端按状态边沿触发。
            for (device in snapshot.devices) {
                maybeNotifyFinished(previousById[device.id.uppercase()], device)
            }
        }
    }

    private suspend fun applyAccessCodes(codes: Map<String, String>) {
        if (codes.isEmpty()) return
        for ((deviceId, code) in codes) {
            if (deviceId.isBlank() || code.isBlank()) continue
            try {
                credentials.set(deviceId, code)
            } catch (e: Exception) {
                // 绝不记录 code，也不记录可能包含 code 的异常原文；只记设备主键 + 异常类型名。
                log("保存设备访问码失败（$deviceId，${e.javaClass.simpleName}）。")
            }
        }
    }

    // ———————————————————————— §6 WebSocket ————————————————————————

    private fun startSocket(session: PcSyncSession) {
        val old = socket
        socket = null
        old?.close()

        socket = client.connect(
            session = session,
            scope = scope,
            onEvent = { event -> handleSocketEvent(session, event) },
            onHeartbeatSuccess = {
                if (sessionHolder.session === session) {
                    val mode = modeController.onPcAvailable()
                    _state.update {
                        it.copy(
                            paired = true,
                            mode = mode,
                            connection = PcConnectionState.Online,
                            lastError = null,
                        )
                    }
                }
            },
            onHeartbeatFailure = {
                if (sessionHolder.session === session) {
                    val before = _state.value.mode
                    val mode = modeController.onHeartbeatFailure()
                    val paired = modeController.paired.value
                    _state.update {
                        it.copy(
                            paired = paired,
                            mode = mode,
                            connection = when {
                                !paired -> PcConnectionState.Unpaired
                                mode == SyncMode.Pc -> PcConnectionState.Reconnecting
                                else -> PcConnectionState.DirectFallback
                            },
                        )
                    }
                    if (before == SyncMode.Pc && mode == SyncMode.Direct) {
                        log("电脑连续 2 次心跳失败，已切换到直连打印机。")
                    }
                }
            },
            onTokenRevoked = {
                if (sessionHolder.session === session) {
                    scope.launch { handleUnauthorized(session) }
                }
            },
        )
    }

    private suspend fun handleSocketEvent(session: PcSyncSession, event: PcWsEvent) {
        if (sessionHolder.session !== session) return
        when (event) {
            is PcWsEvent.Snapshot -> handleSnapshot(session, event.snapshot)

            is PcWsEvent.AccessCodes -> {
                applyAccessCodes(event.accessCodes)
                log("已更新电脑端下发的设备访问码。")
            }

            is PcWsEvent.DeviceState -> {
                val device = event.device
                if (device.id.isNotBlank()) {
                    val previous = _state.value.devices.firstOrNull { it.id.equals(device.id, ignoreCase = true) }
                    _state.update { current ->
                        val index = current.devices.indexOfFirst { it.id.equals(device.id, ignoreCase = true) }
                        val next = if (index >= 0) {
                            current.devices.toMutableList().also { it[index] = device }
                        } else {
                            current.devices + device
                        }
                        current.copy(devices = next)
                    }
                    maybeNotifyFinished(previous, device)
                }
            }

            is PcWsEvent.DeviceRemoved -> {
                _state.update { current ->
                    current.copy(devices = current.devices.filterNot { it.id.equals(event.deviceId, ignoreCase = true) })
                }
                removeDeviceFromRegistry(event.deviceId)
                log("电脑端已移除设备 ${event.deviceId}。")
            }

            is PcWsEvent.AlertRaised -> {
                alertCoordinator.onAlertRaised(event.alert)
            }

            is PcWsEvent.AlertAcked -> {
                alertCoordinator.onAlertAcked(event.alertId, event.acknowledgedBy)
            }

            PcWsEvent.PcShutdown -> {
                log("电脑端正在关闭；连接断开后会自动切回直连并持续重连。")
            }

            PcWsEvent.Pong -> Unit

            is PcWsEvent.Unknown -> Unit
        }
    }

    private suspend fun removeDeviceFromRegistry(deviceId: String) {
        try {
            val current = deviceRegistry.load()
            val next = current.filterNot { it.id.equals(deviceId, ignoreCase = true) }
            if (next.size != current.size) {
                deviceRegistry.save(next)
            }
        } catch (e: Exception) {
            log("从本地设备清单移除设备失败（${e.javaClass.simpleName}）。")
        }
    }

    /**
     * 设备状态边沿检测：从非 Finished/Unknown 的其他状态进入 Finished 时触发一次完成提醒。
     * 首次见到设备（previous == null）或重复 Finished 快照不提醒，避免打开 App/重连时误响。
     */
    private suspend fun maybeNotifyFinished(previous: DeviceDto?, next: DeviceDto) {
        if (previous == null) return
        if (!next.state.equals(STATE_FINISHED, ignoreCase = true)) return
        val prev = previous.state
        if (prev.isBlank() ||
            prev.equals(STATE_FINISHED, ignoreCase = true) ||
            prev.equals(STATE_UNKNOWN, ignoreCase = true)
        ) {
            return
        }
        alertCoordinator.notifyTaskFinished(next)
    }

    // ———————————————————————— 令牌撤销 / 版本过高 ————————————————————————

    /**
     * 令牌被撤销（任意已鉴权请求 401 / WS 关闭码 4001）：
     * 清令牌 → 回未配对 → 清 PC 警报与提示音 → 切直连。
     */
    private suspend fun handleUnauthorized(expected: PcSyncSession?) {
        authGate.withLock {
            val current = sessionHolder.session
            if (expected != null) {
                if (current == null || current.token != expected.token) {
                    // 过期会话的 401（例如刚重新配对成功）：忽略，不能误清新令牌。
                    return
                }
            } else if (current == null) {
                return
            }

            sessionHolder.session = null
            val currentJob = coroutineContext[Job]
            val rj = recoveryJob
            recoveryJob = null
            if (rj != null && rj !== currentJob) rj.cancel()
            val sock = socket
            socket = null
            sock?.close()
            try {
                tokenStore.clear()
            } catch (_: Exception) {
                log("清除配对令牌失败。")
            }
            alertCoordinator.onTokenRevoked()
            val mode = modeController.onTokenRevoked()
            _state.update {
                it.copy(
                    paired = false,
                    pairing = false,
                    pcName = null,
                    mode = mode,
                    connection = PcConnectionState.Unpaired,
                    devices = emptyList(),
                    lastError = TOKEN_REVOKED_MESSAGE,
                )
            }
            log("配对令牌已失效，已回到未配对状态并切回直连打印机。")
        }
    }

    /** PC 端协议版本高于本 App 支持版本（§10）：提示更新 App，不崩溃，暂用直连。 */
    private suspend fun handleUnsupportedVersion(session: PcSyncSession, version: Int) {
        if (sessionHolder.session !== session) return
        val message = unsupportedVersionMessage(version)
        val currentJob = coroutineContext[Job]
        val rj = recoveryJob
        recoveryJob = null
        if (rj != null && rj !== currentJob) rj.cancel()
        val sock = socket
        socket = null
        sock?.close()
        val mode = modeController.onForceDirect()
        _state.update {
            it.copy(
                paired = true,
                mode = mode,
                connection = PcConnectionState.UnsupportedVersion,
                lastError = message,
            )
        }
        log(message)
    }

    // ———————————————————————— 模式切换 ————————————————————————

    private fun launchModeCollector() {
        modeJob?.cancel()
        modeJob = scope.launch {
            try {
                modeController.mode.collect { mode -> onModeChanged(mode) }
            } catch (_: CancellationException) {
                // 正常停止。
            }
        }
    }

    private suspend fun onModeChanged(mode: SyncMode) {
        _state.update { it.copy(mode = mode) }
        if (mode == SyncMode.Pc) {
            stopDirectIfRunning()
        } else {
            startDirectIfNeeded()
        }
    }

    private suspend fun startDirectIfNeeded() {
        if (directRunning) return
        try {
            directMonitor.start()
            directRunning = true
            log("已启用直连打印机监控。")
        } catch (e: Exception) {
            log("启动直连监控失败（${e.javaClass.simpleName}）。")
        }
    }

    private suspend fun stopDirectIfRunning(silent: Boolean = false) {
        if (!directRunning) return
        try {
            directMonitor.stop()
            if (!silent) log("已停止直连打印机监控，改用电脑同步数据。")
        } catch (e: Exception) {
            if (!silent) log("停止直连监控失败（${e.javaClass.simpleName}）。")
        } finally {
            directRunning = false
        }
    }

    // ———————————————————————— 辅助 ————————————————————————

    private fun setPairing(value: Boolean) {
        _state.update { it.copy(pairing = value) }
    }

    private fun log(message: String) {
        _logs.tryEmit(message)
    }

    private fun unsupportedVersionMessage(version: Int): String =
        "电脑端协议版本较新（v$version），请更新 App 后再连接电脑。"

    private fun DeviceDto.toDevice(): Device? {
        if (id.isBlank()) return null
        return Device(
            id = id,
            brand = brand.ifBlank { "unknown" },
            model = null,
            serial = serial,
            displayName = displayName?.takeIf { it.isNotBlank() } ?: id,
            host = host,
            port = port,
            enabled = enabled,
        )
    }

    private fun normalizeHost(raw: String): String? {
        var host = raw.trim()
        if (host.startsWith("http://", ignoreCase = true)) host = host.substring(7)
        if (host.startsWith("https://", ignoreCase = true)) host = host.substring(8)
        host = host.trimEnd('/')
        if (host.isBlank() || host.length > 253) return null
        if (host.any { it.isWhitespace() } || host.contains('/') || host.contains(':')) return null
        if (!HOST_REGEX.matches(host)) return null
        return host
    }

    companion object {
        const val TOKEN_REVOKED_MESSAGE = "配对已失效，请在电脑端重新允许配对。"
        private val HOST_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private const val STATE_FINISHED = "Finished"
        private const val STATE_UNKNOWN = "Unknown"
    }
}
