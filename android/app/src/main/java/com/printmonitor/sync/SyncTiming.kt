// §6 心跳与重连退避的纯逻辑（不依赖真实时间，便于 JVM 测试用合成时钟验证）。
//
// 协议要求：
//  - 客户端每 20 秒发 `{"type":"ping"}`，服务端回 `{"type":"pong"}`；
//  - 超过 60 秒无 pong 视为断开，退避重连 1s → 2s → 4s … 上限 30s；
//  - §9：PC 连续 2 次心跳失败（约 40 秒）切直连。
//
// 心跳失败的定义：发出 ping 后 20 秒内没有收到 pong（一次失败）；连续 2 次失败约 40 秒，
// 正好对应 §9 的切换阈值。超过 60 秒无 pong 时主动断开并按 §6 重连。
package com.printmonitor.sync

import kotlin.math.min

/**
 * 心跳时间判定器。
 *
 * 连接建立（[onConnected]）后立即（下一次 tick）发第一个 ping，因此：
 *  - 约 +20s：第一个 ping 未回 pong → 第 1 次心跳失败；
 *  - 约 +40s：第二个 ping 未回 pong → 第 2 次心跳失败（§9 切直连）；
 *  - 约 +60s：仍无 pong → 断开重连（§6）。
 *
 * 所有方法都应在同一个线程（WebSocket 会话协程）里调用；若跨线程请自行加锁。
 */
class HeartbeatMonitor(
    val pingIntervalMs: Long = SyncProtocol.PING_INTERVAL_MS,
    val pongTimeoutMs: Long = SyncProtocol.PONG_TIMEOUT_MS,
    val noPongTimeoutMs: Long = SyncProtocol.NO_PONG_TIMEOUT_MS,
) {
    private var lastPongAt: Long = 0L
    private var lastPingAt: Long = 0L
    private var pingPending: Boolean = false
    private var connected: Boolean = false

    /** 连接建立：记录基准时间，并让第一个 ping 在下一个 tick 立刻发出。 */
    fun onConnected(now: Long) {
        lastPongAt = now
        lastPingAt = now - pingIntervalMs
        pingPending = false
        connected = true
    }

    /** 收到 pong（或鉴权后快照帧，证明 PC 在线）：清空挂起标记并刷新最近存活时间。 */
    fun onPong(now: Long) {
        lastPongAt = now
        pingPending = false
    }

    /** 刚发出一个 ping。 */
    fun onPingSent(now: Long) {
        lastPingAt = now
        pingPending = true
    }

    /**
     * 检查当前挂起的 ping 是否已超时未回 pong。
     * 返回 true 表示「这一次心跳失败」，每个 ping 至多返回一次 true（随后清掉挂起标记）。
     */
    fun consumePingTimeout(now: Long): Boolean {
        if (!connected || !pingPending) return false
        if (now - lastPingAt < pongTimeoutMs) return false
        pingPending = false
        return true
    }

    /** 是否该发下一个 ping（距上次 ping 满 20 秒）。 */
    fun shouldPing(now: Long): Boolean = connected && now - lastPingAt >= pingIntervalMs

    /** 是否已超过 60 秒无 pong，应视为断开。 */
    fun shouldDisconnect(now: Long): Boolean = connected && now - lastPongAt >= noPongTimeoutMs

    fun reset() {
        connected = false
        pingPending = false
    }
}

/** §6 退避重连：1s → 2s → 4s … 上限 30s。 */
object ReconnectBackoff {
    private const val BASE_MS = 1_000L

    /** attempt 从 0 开始：0→1s，1→2s，2→4s，3→8s，4→16s，5→30s，之后保持 30s。 */
    fun delayMs(attempt: Int, maxMs: Long = SyncProtocol.MAX_RECONNECT_BACKOFF_MS): Long {
        if (attempt <= 0) return min(BASE_MS, maxMs)
        val exponent = min(attempt, 10)
        val value = BASE_MS shl exponent
        return min(value, maxMs)
    }
}
