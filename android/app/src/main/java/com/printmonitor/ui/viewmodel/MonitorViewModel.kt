package com.printmonitor.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.printmonitor.R
import com.printmonitor.model.JobState
import com.printmonitor.model.Notification
import com.printmonitor.model.NotificationKind
import com.printmonitor.model.Notifier
import com.printmonitor.model.StateTransition
import com.printmonitor.model.StateTransitionLog
import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.model.TaskRecord
import com.printmonitor.monitor.NotifierImpl
import com.printmonitor.ui.settings.AppSettings
import com.printmonitor.ui.settings.SettingsRepository
import com.printmonitor.ui.settings.SoundRepeatMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 主界面 ViewModel（应用级，MainActivity 创建并跨导航复用）：
 *  - 主页 / 异常中心：由 [MonitorRepository] 的 StateFlow 组合而成（单向数据流）；
 *  - 设备详情：按选中设备读取 TaskHistoryStore / StateTransitionLog，并在收到该设备事件时刷新；
 *  - 改名 / 删除 / 测试提醒 / 标记已读等操作在此发起，结果通过 [messages] 发一次性提示。
 *
 * 只依赖 model 接口与 AppContainer 注入的依赖，不直接创建具体实现。
 */
class MonitorViewModel(
    private val repository: MonitorRepository,
    private val history: TaskHistoryStore?,
    private val transitions: StateTransitionLog?,
    private val notifier: Notifier,
    private val settingsRepository: SettingsRepository,
    private val context: Context,
) : ViewModel() {

    // ---------- 主页 / 异常中心 ----------

    val homeUiState: StateFlow<HomeUiState> = combine(
        repository.devices,
        repository.alerts,
        repository.logs,
        repository.dataSource,
    ) { devices, alerts, logs, dataSource ->
        HomeUiState(devices = devices, alerts = alerts, logs = logs, dataSource = dataSource)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    /** 一次性提示（Snackbar 文案）。 */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    // ---------- 测试提醒 ----------

    private val _testAlert = MutableStateFlow<TestAlertUi?>(null)
    val testAlert: StateFlow<TestAlertUi?> = _testAlert.asStateFlow()

    // ---------- 设备详情 ----------

    private data class DetailData(
        val deviceId: String? = null,
        val loading: Boolean = false,
        val history: List<TaskHistoryUiModel> = emptyList(),
        val transitions: List<TransitionUiModel> = emptyList(),
        val historyAvailable: Boolean = true,
        val transitionsAvailable: Boolean = true,
    )

    private val selectedDeviceId = MutableStateFlow<String?>(null)
    private val segment = MutableStateFlow(DetailSegment.Tasks)
    private val detailData = MutableStateFlow(DetailData())
    private var detailVersion = 0

    val detailUiState: StateFlow<DetailUiState> = combine(
        repository.devices,
        selectedDeviceId,
        segment,
        detailData,
    ) { devices, selectedId, currentSegment, data ->
        val device = selectedId?.let { id -> devices.firstOrNull { it.id.equals(id, ignoreCase = true) } }
        val matches = selectedId != null &&
            data.deviceId != null &&
            data.deviceId.equals(selectedId, ignoreCase = true)
        DetailUiState(
            deviceId = selectedId,
            device = device,
            segment = currentSegment,
            isLoading = matches && data.loading,
            history = if (matches) data.history else emptyList(),
            transitions = if (matches) data.transitions else emptyList(),
            historyAvailable = if (matches) data.historyAvailable else history != null,
            transitionsAvailable = if (matches) data.transitionsAvailable else transitions != null,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DetailUiState())

    init {
        // 选中设备收到事件（开始 / 完成 / 失败 / 离线…）时，重读它的历史与时间线。
        viewModelScope.launch {
            repository.events.collect { event ->
                val selected = selectedDeviceId.value
                if (selected != null && selected.equals(event.deviceId, ignoreCase = true)) {
                    loadDetail(selected)
                }
            }
        }
    }

    // ---------- 主页动作 ----------

    /** 设备增删改后手动同步一次（诊断日志也会触发自动同步，这里是双保险）。 */
    fun refreshDevices() {
        repository.refreshDevices()
    }

    fun clearLogs() {
        repository.clearLogs()
    }

    // ---------- 异常中心动作 ----------

    fun acknowledgeAlert(alert: AlertUiModel) {
        // PC 模式下已读要走 POST /alerts/{id}/ack（失败入队补交），所以放到协程里发起。
        viewModelScope.launch {
            try {
                if (repository.acknowledgeAlert(alert)) {
                    postMessage(context.getString(R.string.alert_ack_one))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                repository.appendLog("标记已读失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    fun acknowledgeAllAlerts() {
        viewModelScope.launch {
            try {
                val count = repository.acknowledgeAllAlerts()
                if (count > 0) {
                    postMessage(context.getString(R.string.alert_ack_all_done, count))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                repository.appendLog("全部已读失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    // ---------- 设备管理 ----------

    fun renameDevice(deviceId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) {
            postMessage(context.getString(R.string.rename_empty_error))
            return
        }

        viewModelScope.launch {
            try {
                repository.renameDevice(deviceId, trimmed)
                postMessage(context.getString(R.string.msg_renamed, trimmed))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                repository.appendLog("改名失败：$reason")
                postMessage(context.getString(R.string.msg_rename_failed, reason))
            }
        }
    }

    fun deleteDevice(deviceId: String) {
        val name = repository.devices.value
            .firstOrNull { it.id.equals(deviceId, ignoreCase = true) }
            ?.displayName
            ?: deviceId

        viewModelScope.launch {
            try {
                repository.deleteDevice(deviceId)
                if (selectedDeviceId.value.equals(deviceId, ignoreCase = true)) {
                    closeDetail()
                }
                postMessage(context.getString(R.string.msg_deleted, name))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                repository.appendLog("删除失败：$reason")
                postMessage(context.getString(R.string.msg_delete_failed, reason))
            }
        }
    }

    // ---------- 测试提醒 ----------

    fun sendTestAlert() {
        val title = context.getString(R.string.test_alert_title)
        val body = context.getString(R.string.test_alert_body)
        _testAlert.value = TestAlertUi(
            title = title,
            body = body,
            hint = soundHint(settingsRepository.settings.value),
        )

        viewModelScope.launch {
            try {
                notifier.show(
                    Notification(
                        kind = NotificationKind.Test,
                        title = title,
                        body = body,
                        deviceIds = emptyList(),
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.msg_unknown_error)
                repository.appendLog("发送测试提醒失败：$reason")
                postMessage(context.getString(R.string.msg_test_failed, reason))
            }
        }
    }

    fun dismissTestAlert() {
        _testAlert.value = null
        // 应用内弹窗点「知道了」= 确认提醒：同步停止循环提示音并取消测试通知。
        // Notifier 契约只有 show()；按 lead 约定，确认/停止逻辑由 NotifierImpl 兜底提供，
        // 这里做可选调用（换成其它 Notifier 实现时不影响编译与基本功能）。
        acknowledgeTestAlert()
        // 覆盖「用户极快地点了知道了，而 notifier.show() 的协程才刚执行」的竞态：稍后再确认一次。
        viewModelScope.launch {
            delay(TEST_ACK_RETRY_DELAY_MS)
            acknowledgeTestAlert()
        }
    }

    private fun acknowledgeTestAlert() {
        (notifier as? NotifierImpl)?.acknowledge(NotificationKind.Test)
    }

    // ---------- 详情动作 ----------

    /** 进入详情页：切换选中设备并加载历史与时间线。 */
    fun openDetail(deviceId: String) {
        selectedDeviceId.value = deviceId
        loadDetail(deviceId)
    }

    /** 离开详情页：清空选中态与已加载数据。 */
    fun closeDetail() {
        detailVersion++
        selectedDeviceId.value = null
        segment.value = DetailSegment.Tasks
        detailData.value = DetailData()
    }

    fun selectSegment(target: DetailSegment) {
        segment.value = target
    }

    fun refreshDetail() {
        selectedDeviceId.value?.let { loadDetail(it) }
    }

    private fun loadDetail(deviceId: String) {
        val version = ++detailVersion
        val historyAvailable = history != null
        val transitionsAvailable = transitions != null
        val previous = detailData.value
        detailData.value = if (previous.deviceId.equals(deviceId, ignoreCase = true)) {
            previous.copy(loading = true, historyAvailable = historyAvailable, transitionsAvailable = transitionsAvailable)
        } else {
            DetailData(
                deviceId = deviceId,
                loading = true,
                historyAvailable = historyAvailable,
                transitionsAvailable = transitionsAvailable,
            )
        }

        viewModelScope.launch {
            var records: List<TaskRecord> = emptyList()
            if (history != null) {
                try {
                    records = history.getRecent(deviceId, DETAIL_HISTORY_LIMIT)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    repository.appendLog("读取任务历史失败（$deviceId）：${t.message ?: t.javaClass.simpleName}")
                }
            }

            var transitionItems: List<StateTransition> = emptyList()
            if (transitions != null) {
                try {
                    // 多取一些：程序每次重启都会写 Unknown → X，这些要在下面过滤掉。
                    val loaded = transitions.getRecent(deviceId, DETAIL_TRANSITION_LIMIT * 3)
                    // Unknown 是"程序刚启动、还不知道状态"，不是真实的设备状态变化，不显示。
                    transitionItems = loaded
                        .filter { it.fromState != JobState.Unknown }
                        .take(DETAIL_TRANSITION_LIMIT)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    repository.appendLog("读取状态变化失败（$deviceId）：${t.message ?: t.javaClass.simpleName}")
                }
            }

            // 加载期间又来了新的请求（或已经选中别的设备），丢弃这次结果。
            if (version != detailVersion || !selectedDeviceId.value.equals(deviceId, ignoreCase = true)) {
                return@launch
            }

            detailData.value = DetailData(
                deviceId = deviceId,
                loading = false,
                history = records.map { it.toHistoryUiModel() },
                transitions = transitionItems.map { it.toTransitionUiModel() },
                historyAvailable = historyAvailable,
                transitionsAvailable = transitionsAvailable,
            )
        }
    }

    // ---------- 内部 ----------

    private fun postMessage(text: String) {
        _messages.tryEmit(text)
    }

    private fun soundHint(settings: AppSettings): String = if (!settings.soundEnabled) {
        context.getString(R.string.test_alert_sound_off)
    } else {
        when (settings.soundRepeat) {
            SoundRepeatMode.Once -> context.getString(R.string.test_alert_sound_once)
            SoundRepeatMode.ThreeTimes -> context.getString(R.string.test_alert_sound_three)
            SoundRepeatMode.Loop -> context.getString(R.string.test_alert_sound_loop)
        }
    }

    companion object {
        private const val DETAIL_HISTORY_LIMIT = 20
        private const val DETAIL_TRANSITION_LIMIT = 50
        private const val TEST_ACK_RETRY_DELAY_MS = 400L

        fun factory(
            repository: MonitorRepository,
            history: TaskHistoryStore?,
            transitions: StateTransitionLog?,
            notifier: Notifier,
            settingsRepository: SettingsRepository,
            context: Context,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                MonitorViewModel(
                    repository = repository,
                    history = history,
                    transitions = transitions,
                    notifier = notifier,
                    settingsRepository = settingsRepository,
                    context = context.applicationContext,
                )
            }
        }
    }
}
