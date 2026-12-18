// §9 模式切换阈值：PC 连续 2 次心跳失败（约 40 秒）才切直连；PC 恢复切回 PC；令牌撤销回未配对。
package com.printmonitor.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncModeControllerTest {

    @Test
    fun `未配对时默认直连`() {
        val controller = SyncModeController()
        assertEquals(SyncMode.Direct, controller.mode.value)
        assertFalse(controller.paired.value)
        assertEquals(0, controller.consecutiveFailures.value)
    }

    @Test
    fun `连续两次心跳失败才切直连`() {
        val controller = SyncModeController()
        controller.onPaired()
        assertEquals(SyncMode.Pc, controller.mode.value)

        // 第 1 次失败：仍保持 PC（阈值未到）。
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Pc, controller.mode.value)
        assertEquals(1, controller.consecutiveFailures.value)

        // 第 2 次失败：达到阈值 → 切直连。
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)
        assertEquals(2, controller.consecutiveFailures.value)
        assertTrue(controller.paired.value)
    }

    @Test
    fun `一次失败后心跳恢复会清零计数，不算连续失败`() {
        val controller = SyncModeController()
        controller.onPaired()

        controller.onHeartbeatFailure()
        assertEquals(1, controller.consecutiveFailures.value)
        controller.onPcAvailable()
        assertEquals(0, controller.consecutiveFailures.value)
        assertEquals(SyncMode.Pc, controller.mode.value)

        // 清零后再失败一次，不应切直连。
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Pc, controller.mode.value)

        // 再来一次才切。
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)
    }

    @Test
    fun `PC 恢复后切回 PC 数据源`() {
        val controller = SyncModeController()
        controller.onPaired()
        controller.onHeartbeatFailure()
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)

        controller.onPcAvailable()
        assertEquals(SyncMode.Pc, controller.mode.value)
        assertEquals(0, controller.consecutiveFailures.value)
        assertTrue(controller.paired.value)
    }

    @Test
    fun `未配对时忽略心跳失败`() {
        val controller = SyncModeController()
        controller.onHeartbeatFailure()
        controller.onHeartbeatFailure()
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)
        assertEquals(0, controller.consecutiveFailures.value)
        assertFalse(controller.paired.value)
    }

    @Test
    fun `令牌撤销后回到未配对并切直连`() {
        val controller = SyncModeController()
        controller.onPaired()
        controller.onHeartbeatFailure()
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)

        controller.onPcAvailable()
        assertEquals(SyncMode.Pc, controller.mode.value)

        controller.onTokenRevoked()
        assertFalse(controller.paired.value)
        assertEquals(SyncMode.Direct, controller.mode.value)
        assertEquals(0, controller.consecutiveFailures.value)
    }

    @Test
    fun `主动断开电脑回到未配对直连`() {
        val controller = SyncModeController()
        controller.onPaired()
        controller.onUnpaired()
        assertFalse(controller.paired.value)
        assertEquals(SyncMode.Direct, controller.mode.value)
    }

    @Test
    fun `协议版本过高时强制切直连但保留配对`() {
        val controller = SyncModeController()
        controller.onPaired()
        controller.onForceDirect()
        assertEquals(SyncMode.Direct, controller.mode.value)
        assertTrue(controller.paired.value)
        // 保留配对：后续 onPcAvailable（升级 App 后）仍可切回 PC。
        controller.onPcAvailable()
        assertEquals(SyncMode.Pc, controller.mode.value)
    }

    @Test
    fun `阈值可配置`() {
        val controller = SyncModeController(failureThreshold = 3)
        controller.onPaired()
        controller.onHeartbeatFailure()
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Pc, controller.mode.value)
        controller.onHeartbeatFailure()
        assertEquals(SyncMode.Direct, controller.mode.value)
    }
}
