package com.printmonitor.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.printmonitor.R
import com.printmonitor.sync.PairOutcome
import com.printmonitor.sync.PcSyncManager
import com.printmonitor.sync.PcSyncState
import com.printmonitor.sync.SyncLocalSettings
import com.printmonitor.sync.SyncProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 「连接电脑」对话框的表单与配对进度（配对中显示「请在电脑上确认…」）。 */
data class PcSyncUiState(
    val host: String = "",
    val port: String = SyncProtocol.DEFAULT_PORT.toString(),
    val isPairing: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
    /** 每次配对成功自增：设置页据此自动关闭对话框。 */
    val pairSuccessCounter: Int = 0,
)

/**
 * 设置页「局域网同步」ViewModel：把 [PcSyncManager] 的配对 / 断开 / 状态包给界面。
 * 配对流程对应协议 §2：输入 PC 的 IP（+ 端口，默认 8765）→ POST /pair →
 * 界面显示「请在电脑上确认…」→ 用户在 PC 点允许后保存令牌并自动切到 PC 数据源。
 */
class PcSyncViewModel(
    private val manager: PcSyncManager,
    private val localSettings: SyncLocalSettings,
    private val context: Context,
) : ViewModel() {

    /** 配对 / 模式 / 连接状态（来自同步总控）。 */
    val syncState: StateFlow<PcSyncState> = manager.state

    private val _uiState = MutableStateFlow(
        PcSyncUiState(
            host = localSettings.lastHost(),
            port = localSettings.lastPort().toString(),
        )
    )
    val uiState: StateFlow<PcSyncUiState> = _uiState.asStateFlow()

    /** 一次性提示（Snackbar）。 */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    fun setHost(value: String) {
        _uiState.update { it.copy(host = value, message = null, messageIsError = false) }
    }

    fun setPort(value: String) {
        _uiState.update { it.copy(port = value, message = null, messageIsError = false) }
    }

    fun clearMessage() {
        if (_uiState.value.message != null) {
            _uiState.update { it.copy(message = null, messageIsError = false) }
        }
    }

    /** 点击「配对」：校验输入 → 发起 POST /pair，等待用户在电脑上确认。 */
    fun pair() {
        val state = _uiState.value
        if (state.isPairing) return

        val host = state.host.trim()
        val port = state.port.trim().toIntOrNull()
        if (host.isBlank() || host.any { it.isWhitespace() }) {
            fail(context.getString(R.string.sync_pair_invalid_host))
            return
        }
        if (port == null || port !in 1..65535) {
            fail(context.getString(R.string.sync_pair_invalid_port))
            return
        }

        _uiState.update {
            it.copy(
                isPairing = true,
                message = context.getString(R.string.sync_dialog_waiting),
                messageIsError = false,
            )
        }

        viewModelScope.launch {
            try {
                when (val outcome = manager.pair(host, port)) {
                    is PairOutcome.Success -> {
                        localSettings.saveLastTarget(host, port)
                        val name = outcome.pcName.takeIf { it.isNotBlank() } ?: host
                        val text = context.getString(R.string.sync_pair_success, name)
                        _uiState.update {
                            it.copy(
                                isPairing = false,
                                message = text,
                                messageIsError = false,
                                pairSuccessCounter = it.pairSuccessCounter + 1,
                            )
                        }
                        _messages.tryEmit(text)
                    }

                    PairOutcome.Rejected -> fail(context.getString(R.string.sync_pair_rejected))
                    PairOutcome.TimedOut -> fail(context.getString(R.string.sync_pair_timeout))
                    PairOutcome.UnsupportedVersion -> fail(context.getString(R.string.sync_pair_unsupported))
                    is PairOutcome.InvalidInput -> fail(outcome.message)
                    is PairOutcome.Failed -> fail(outcome.message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                fail(context.getString(R.string.sync_pair_failed, t.message ?: context.getString(R.string.msg_unknown_error)))
            }
        }
    }

    /** 断开电脑：清令牌回到未配对，切回直连打印机。 */
    fun unpair() {
        viewModelScope.launch {
            try {
                manager.unpair()
                _messages.tryEmit(context.getString(R.string.sync_unpair_done))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _messages.tryEmit(context.getString(R.string.sync_unpair_failed, t.message ?: context.getString(R.string.msg_unknown_error)))
            }
        }
    }

    private fun fail(message: String) {
        _uiState.update { it.copy(isPairing = false, message = message, messageIsError = true) }
        _messages.tryEmit(message)
    }

    companion object {
        fun factory(
            manager: PcSyncManager,
            localSettings: SyncLocalSettings,
            context: Context,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PcSyncViewModel(
                    manager = manager,
                    localSettings = localSettings,
                    context = context.applicationContext,
                )
            }
        }
    }
}
