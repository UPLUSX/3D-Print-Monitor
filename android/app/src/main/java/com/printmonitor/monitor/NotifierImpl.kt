// Android 系统通知出口：对应 C# 里由界面层实现的 INotifier（这里按 lead 冻结约定落在 monitor 包内）。
// 提示音开关 / 循环次数读取 SharedPreferences 文件 `printmonitor_settings`（key 与
// com.printmonitor.ui.settings.AppSettingsKeys 一致，通过 SettingsPrefs 读取）。
//
// 另外实现 sync.SyncAlertNotifier：PC 同步模式下的警报通知与提示音（§7）。
//  - 通知与循环提示音按 alertId 独立索引（多个设备同时异常不会互相顶掉）；
//  - stopAlert(alertId) 供 AlertSyncCoordinator 在「本端确认」或收到 PC 广播 `alert.acked` 时
//    外部停止循环提示音并取消通知；
//  - 点通知上的「知道了」/ 划掉通知 → 回调 onAlertAckListener(alertId)，由协调器走 §4 ack。
package com.printmonitor.monitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.printmonitor.R
import com.printmonitor.model.Notification
import com.printmonitor.model.NotificationKind
import com.printmonitor.model.Notifier
import com.printmonitor.sync.AlertDto
import com.printmonitor.sync.DeviceDto
import com.printmonitor.sync.SyncAlertNotifier
import com.printmonitor.sync.SyncProtocol
import com.printmonitor.ui.settings.SettingsPrefs
import com.printmonitor.ui.settings.SoundRepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 系统通知 + 提示音。
 *
 * 声音策略（对应 lead 冻结约定）：
 *  - once   → 响一遍。
 *  - three  → 每 1.5 秒一遍，共 3 遍。
 *  - loop   → 每 1.5 秒一遍，直到用户点「知道了」/ 划掉通知 / 收到 PC 的 `alert.acked`（进程停止时也随之停止）。
 *
 * 提示音由本应用**自行播放**（闹钟音量流），不再依赖系统通知渠道的提示音：
 * 即使通知权限未授予、通知渠道被静音或系统把通知静音，仍会响铃。
 * 通知渠道本身保持静音，避免通知渠道声音与自播提示音叠响。
 */
class NotifierImpl(context: Context) : Notifier, SyncAlertNotifier {

    private val appContext: Context = context.applicationContext
    private val manager = NotificationManagerCompat.from(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 声音 Job 的 key：直连通知 `kind:<ordinal>`；PC 警报 `alert:<alertId>`。 */
    private val soundJobs = ConcurrentHashMap<String, Job>()

    /** 当前正在播放的铃声（按 key 跟踪）：外部停止时立即停声，不用等 5 秒自然结束。 */
    private val activeRingtones = ConcurrentHashMap<String, android.media.Ringtone>()

    /** 当前已发通知的 PC 警报 alertId（stopAllAlerts 用）。 */
    private val activeAlertIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 通知「知道了」/ 划掉时回调 alertId（由 AlertSyncCoordinator 走 §4 ack）。 */
    @Volatile
    private var alertAckListener: ((String) -> Unit)? = null

    private val acknowledgeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val alertId = intent.getStringExtra(EXTRA_ALERT_ID)
            if (!alertId.isNullOrBlank()) {
                // PC 警报：停止提示音 + 取消通知 + 通知协调器发 ack。
                stopAlert(alertId)
                try {
                    alertAckListener?.invoke(alertId)
                } catch (_: Exception) {
                    // 回调失败不影响停止提示音。
                }
                return
            }

            val id = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
            if (id < 0) return
            stopSound(kindSoundKey(id))
            manager.cancel(id)
        }
    }

    init {
        createChannels()
        ContextCompat.registerReceiver(
            appContext,
            acknowledgeReceiver,
            IntentFilter(ACTION_ACKNOWLEDGE),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override suspend fun show(notification: Notification) {
        val id = notificationId(notification.kind)
        val key = kindSoundKey(id)
        val soundEnabled = SettingsPrefs.isSoundEnabled(appContext)

        val builder = NotificationCompat.Builder(appContext, CHANNEL_ALERTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent())
            .setDeleteIntent(acknowledgePendingIntent(id))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "知道了", acknowledgePendingIntent(id))

        postNotification(id, builder)

        if (soundEnabled) {
            startSound(key, id)
        }
    }

    // ———————— §7 PC 警报：通知 + 提示音（按 alertId 独立索引） ————————

    override suspend fun showAlert(alert: AlertDto) {
        if (alert.alertId.isBlank()) return
        val id = alertNotificationId(alert.alertId)
        val key = alertSoundKey(alert.alertId)
        val soundEnabled = SettingsPrefs.isSoundEnabled(appContext)

        val title = alert.title.takeIf { it.isNotBlank() } ?: defaultAlertTitle(alert.kind)
        val body = alert.detail.takeIf { it.isNotBlank() } ?: title

        val builder = NotificationCompat.Builder(appContext, CHANNEL_ALERTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent())
            // 划掉通知 / 点「知道了」都视为本端确认（走 §4 ack，失败则入队补交）。
            .setDeleteIntent(acknowledgePendingIntent(id, alert.alertId))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "知道了", acknowledgePendingIntent(id, alert.alertId))

        activeAlertIds.add(alert.alertId)
        postNotification(id, builder)

        if (soundEnabled) {
            startSound(key, id)
        }
    }

    /**
     * PC 同步模式下任务完成（Finished）的提示：协议里的警报只含离线/失败/取消/恢复，
     * 完成提醒在手机端按设备状态边沿（Printing/Preparing/Paused → Finished）由本地触发。
     * 复用 alert 的通知/提示音链路：同一设备固定 alertId，重复完成只更新同一条通知。
     */
    override suspend fun showCompletion(device: DeviceDto) {
        val name = device.displayName?.takeIf { it.isNotBlank() }
            ?: device.host?.takeIf { it.isNotBlank() }
            ?: device.id
        val file = device.fileName?.takeIf { it.isNotBlank() }
        val detail = if (file != null) "$name 已完成打印 · $file" else "$name 已完成打印"
        showAlert(
            AlertDto(
                alertId = "completion:${device.id}",
                deviceId = device.id,
                kind = "Finished",
                title = "打印完成",
                detail = detail,
            )
        )
    }

    override fun stopAlert(alertId: String) {
        if (alertId.isBlank()) return
        activeAlertIds.remove(alertId)
        stopSound(alertSoundKey(alertId))
        manager.cancel(alertNotificationId(alertId))
    }

    override fun stopAllAlerts() {
        for (alertId in activeAlertIds.toList()) {
            stopAlert(alertId)
        }
        // 兜底：即使 activeAlertIds 因进程状态异常没记录全，也清掉残留的 alert:* 声音任务。
        for (key in soundJobs.keys.toList()) {
            if (key.startsWith(ALERT_SOUND_PREFIX)) {
                stopSound(key)
            }
        }
    }

    override fun setAlertAckListener(listener: ((String) -> Unit)?) {
        alertAckListener = listener
    }

    /**
     * 应用内弹窗「知道了」兜底：停止循环提示音并取消对应通知。
     * 供 UI 在应用内 AlertDialog 的确认按钮里可选调用（`(notifier as? NotifierImpl)?.acknowledge(...)`），
     * 解决「通知权限被拒 / 通知不显示」时用户点不到系统通知上的「知道了」导致循环停不下来。
     */
    fun acknowledge(kind: NotificationKind) {
        val id = notificationId(kind)
        stopSound(kindSoundKey(id))
        try {
            manager.cancel(id)
        } catch (_: SecurityException) {
            // 忽略。
        }
    }

    // ———————— 声音 ————————

    private fun startSound(key: String, notificationId: Int) {
        // 同一 key 再次触发时先停掉旧的循环，避免叠加。
        stopSound(key)

        val mode = SettingsPrefs.soundRepeat(appContext)
        if (mode == SoundRepeatMode.Once) {
            playRingtone(key)
            return
        }

        // 通知权限缺失时，用户没有可点「知道了」的入口：无限循环降级为 3 遍，避免停不下来。
        val notificationsEnabled = try {
            manager.areNotificationsEnabled()
        } catch (_: Exception) {
            false
        }
        val loop = mode == SoundRepeatMode.Loop && notificationsEnabled
        val totalPlays = if (loop) Int.MAX_VALUE else 3

        val job = scope.launch {
            playRingtone(key)
            var played = 1
            while (isActive && played < totalPlays) {
                delay(REPEAT_INTERVAL_MS)
                if (!SettingsPrefs.isSoundEnabled(appContext)) break
                playRingtone(key)
                played++
            }
        }
        soundJobs[key] = job
    }

    private fun stopSound(key: String) {
        soundJobs.remove(key)?.cancel()
        // 立即停止正在播放的铃声（否则当前一遍会响到自然结束）。
        try {
            activeRingtones.remove(key)?.stop()
        } catch (_: Exception) {
            // 停止铃声失败不影响取消通知。
        }
    }

    private fun playRingtone(key: String) {
        val uri = alarmUri() ?: return
        val ringtone = try {
            RingtoneManager.getRingtone(appContext, uri)
        } catch (_: Exception) {
            null
        } ?: return
        // 使用闹钟音量流：通知静音/静音模式下仍可听到提醒。
        try {
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        } catch (_: Exception) {
            // 设置音频属性失败时退回默认属性仍尝试播放。
        }
        try {
            activeRingtones.put(key, ringtone)?.stop()
        } catch (_: Exception) {
            // 忽略上一遍铃声的停止失败。
        }
        acquirePlaybackWakeLock()
        try {
            ringtone.play()
        } catch (_: Exception) {
            return
        }
        scope.launch {
            delay(5_000)
            if (activeRingtones[key] === ringtone) {
                activeRingtones.remove(key)
            }
            try {
                ringtone.stop()
            } catch (_: Exception) {
                // 忽略。
            }
        }
    }

    private fun alarmUri(): Uri? =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

    /** 播放提示音期间短时持有 PARTIAL_WAKE_LOCK，避免锁屏/Doze 下 CPU 立刻休眠。 */
    private fun acquirePlaybackWakeLock() {
        try {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrintMonitor:sound")
            lock.setReferenceCounted(false)
            lock.acquire(6_000L)
        } catch (_: Exception) {
            // 获取唤醒锁失败不影响播放尝试。
        }
    }

    /** 通知权限缺失时不调用 notify（避免 SecurityException），但应用自身提示音仍由 startSound 播放。 */
    private fun postNotification(id: Int, builder: NotificationCompat.Builder) {
        try {
            if (manager.areNotificationsEnabled()) {
                manager.notify(id, builder.build())
            }
        } catch (_: SecurityException) {
            // 没有通知权限：跳过系统通知，提示音照常。
        } catch (_: Exception) {
            // 通知发送失败不影响提示音与监控主流程。
        }
    }

    // ———————— 渠道 ————————

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // 新渠道 v2：通知渠道保持静音，提示音由应用用闹钟音量流自行播放（见 playRingtone）。
        // 旧渠道（带渠道提示音）删除，避免升级后渠道声音叠加。
        val alertChannel = NotificationChannel(CHANNEL_ALERTS, "打印监控提醒", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "打印完成、失败、取消与设备离线提醒（提示音由应用播放）"
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(alertChannel)
        runCatching { nm.deleteNotificationChannel(CHANNEL_SOUND) }
        runCatching { nm.deleteNotificationChannel(CHANNEL_SILENT) }
    }

    private fun notificationId(kind: NotificationKind): Int = kind.ordinal + 1

    private fun kindSoundKey(notificationId: Int): String = "kind:${notificationId - 1}"

    private fun alertSoundKey(alertId: String): String = "$ALERT_SOUND_PREFIX$alertId"

    private fun alertNotificationId(alertId: String): Int {
        val hash = alertId.hashCode() and 0x7FFFFFFF
        return ALERT_NOTIFICATION_BASE + hash % ALERT_NOTIFICATION_RANGE
    }

    private fun defaultAlertTitle(kind: String): String = when {
        kind.equals(SyncProtocol.ALERT_KIND_FAILED, ignoreCase = true) -> "打印失败"
        kind.equals(SyncProtocol.ALERT_KIND_CANCELLED, ignoreCase = true) -> "任务被取消"
        kind.equals(SyncProtocol.ALERT_KIND_RECOVERED, ignoreCase = true) -> "设备恢复在线"
        else -> "设备离线"
    }

    // ———————— PendingIntent ————————

    private fun contentPendingIntent(): PendingIntent {
        val intent = Intent(appContext, com.printmonitor.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun acknowledgePendingIntent(id: Int, alertId: String? = null): PendingIntent {
        val intent = Intent(ACTION_ACKNOWLEDGE).apply {
            setPackage(appContext.packageName)
            putExtra(EXTRA_NOTIFICATION_ID, id)
            if (!alertId.isNullOrBlank()) putExtra(EXTRA_ALERT_ID, alertId)
        }
        return PendingIntent.getBroadcast(
            appContext,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private companion object {
        const val CHANNEL_ALERTS = "print_monitor_alerts_v2"
        const val CHANNEL_SOUND = "print_monitor_notifications"
        const val CHANNEL_SILENT = "print_monitor_notifications_silent"
        const val ACTION_ACKNOWLEDGE = "com.printmonitor.monitor.ACTION_ACKNOWLEDGE"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val EXTRA_ALERT_ID = "alert_id"
        const val REPEAT_INTERVAL_MS = 1_500L

        const val ALERT_SOUND_PREFIX = "alert:"
        const val ALERT_NOTIFICATION_BASE = 2000
        const val ALERT_NOTIFICATION_RANGE = 100_000
    }
}
