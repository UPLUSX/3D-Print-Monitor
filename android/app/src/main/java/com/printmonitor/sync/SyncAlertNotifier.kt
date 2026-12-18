// §7 双端提示音：PC 模式下的警报通知 + 提示音（由 NotifierImpl 实现，界面/协调器只依赖本接口）。
//
// 与 model.Notifier（直连模式、按 NotificationKind 合并）分离：
//  - PC 警报有全局唯一 alertId，通知与循环提示音都按 alertId 索引；
//  - 收到 PC 的 `alert.acked` 广播、或本端确认（UI / 通知「知道了」）时调用 [stopAlert]，
//    立即停止循环提示音并取消对应通知；
//  - 点在系统通知上的「知道了」/ 划掉通知会通过 [setAlertAckListener] 回调 alertId，
//    由 AlertSyncCoordinator 走 §4 的 ack 流程（失败则本地先标记 + 入队补交）。
package com.printmonitor.sync

interface SyncAlertNotifier {
    /** 新警报：发系统通知（按当前声音设置选渠道）并按 sound_repeat 播放提示音。 */
    suspend fun showAlert(alert: AlertDto)

    /**
     * PC 同步模式下的任务完成提示（设备状态边沿 → Finished）。
     * 与 [showAlert] 共用通知与提示音策略，但只是本地提醒、不属于 PC 警报列表。
     */
    suspend fun showCompletion(device: DeviceDto)

    /** 停止该警报的循环提示音并取消通知（任一端确认 / PC 广播 alert.acked 时调用）。 */
    fun stopAlert(alertId: String)

    /** 停止全部 PC 警报提示音并取消通知（令牌撤销 / 断开 / 停止同步时调用）。 */
    fun stopAllAlerts()

    /** 注册通知「知道了」/ 划掉通知的确认回调；传 null 取消。 */
    fun setAlertAckListener(listener: ((String) -> Unit)?)
}
