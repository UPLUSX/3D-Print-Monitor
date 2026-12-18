// §9 模式切换（纯状态机，不依赖 Android / 网络 / 时间，便于 JVM 单测）。
//
// 规则：
//  - PC 在线且已配对 → 数据来源 = PC 快照 + WebSocket，停止直连监控；
//  - PC 连续 2 次心跳失败（约 40 秒）→ 切直连打印机；
//  - PC 恢复（心跳成功 / 收到鉴权后快照）→ 切回 PC 数据源并停止直连；
//  - 令牌撤销 / 主动断开 → 回到未配对（直连）。
//
// “心跳失败”由 WebSocket 层在以下情况上报：ping 20s 内无 pong、连接意外断开/重连失败；
// 连续成功（pong / 快照）会清零计数。
package com.printmonitor.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 数据来源模式：PC 同步 / 直连打印机。 */
enum class SyncMode { Pc, Direct }

/**
 * 直连监控开关（生产实现转发给 MonitorService.start()/stop()；测试用假实现）。
 * 由 [PcSyncManager] 按模式切换调用，保证「PC 模式停止直连、直连模式恢复监控」。
 */
interface DirectMonitorControl {
    suspend fun start()

    suspend fun stop()
}

/**
 * 模式切换状态机（线程安全）。
 *
 * @param failureThreshold 连续心跳失败多少次切直连；协议为 2（约 40 秒）。
 */
class SyncModeController(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
) {
    private val lock = Any()
    private val _mode = MutableStateFlow(SyncMode.Direct)
    private val _paired = MutableStateFlow(false)
    private val _consecutiveFailures = MutableStateFlow(0)

    /** 当前数据来源模式。初始未配对 → 直连。 */
    val mode: StateFlow<SyncMode> = _mode.asStateFlow()

    /** 是否持有有效配对会话。 */
    val paired: StateFlow<Boolean> = _paired.asStateFlow()

    /** 当前连续心跳失败次数（诊断 / 测试用）。 */
    val consecutiveFailures: StateFlow<Int> = _consecutiveFailures.asStateFlow()

    /** 配对成功（已保存令牌）：进入 PC 模式并清零失败计数。 */
    fun onPaired(): SyncMode = synchronized(lock) {
        _paired.value = true
        _consecutiveFailures.value = 0
        _mode.value = SyncMode.Pc
        _mode.value
    }

    /** PC 恢复可用（心跳成功 / 收到快照）：清零失败计数并切回 PC 模式。 */
    fun onPcAvailable(): SyncMode = synchronized(lock) {
        _consecutiveFailures.value = 0
        if (_paired.value) {
            _mode.value = SyncMode.Pc
        }
        _mode.value
    }

    /**
     * 一次心跳失败（或 WS 意外断开 / 重连失败）。
     * 未配对时忽略；连续失败达到阈值才切直连（第 1 次失败保持 PC）。
     */
    fun onHeartbeatFailure(): SyncMode = synchronized(lock) {
        if (!_paired.value) {
            return@synchronized _mode.value
        }
        val next = _consecutiveFailures.value + 1
        _consecutiveFailures.value = next
        if (next >= failureThreshold && _mode.value != SyncMode.Direct) {
            _mode.value = SyncMode.Direct
        }
        _mode.value
    }

    /** 令牌被撤销：清除配对状态，回到未配对（直连）。 */
    fun onTokenRevoked(): SyncMode = synchronized(lock) {
        _paired.value = false
        _consecutiveFailures.value = 0
        _mode.value = SyncMode.Direct
        _mode.value
    }

    /** 用户主动断开电脑：清除配对状态，回到未配对（直连）。 */
    fun onUnpaired(): SyncMode = onTokenRevoked()

    /**
     * PC 端协议版本高于本 App 支持版本（§10）：不再使用 PC 数据源，切直连并停止自动恢复，
     * 但保留令牌（升级 App 后可继续使用，不必重新配对）。
     */
    fun onForceDirect(): SyncMode = synchronized(lock) {
        _consecutiveFailures.value = 0
        _mode.value = SyncMode.Direct
        _mode.value
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 2
    }
}
