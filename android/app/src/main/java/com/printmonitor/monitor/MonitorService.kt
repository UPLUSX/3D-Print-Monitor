// Android 前台服务：把监控总控（MonitorServiceImpl）的生命周期挂在系统前台服务上。
// UI 通过 ContextCompat.startForegroundService(Intent(ctx, com.printmonitor.monitor.MonitorService::class.java))
// 拉起；服务内部从 (application as PrintMonitorApp).container.monitor 取 MonitorServiceImpl 调 start/stop。
package com.printmonitor.monitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.printmonitor.MainActivity
import com.printmonitor.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * manifest 已声明：
 * ```
 * <service android:name=".monitor.MonitorService" android:exported="false"
 *          android:foregroundServiceType="dataSync" />
 * ```
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 保证 start() 只被排队一次；stop() 时取消未完成的 start。 */
    private var startJob: Job? = null

    private val container: com.printmonitor.AppContainer
        get() = (application as com.printmonitor.PrintMonitorApp).container

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this,
            FOREGROUND_ID,
            buildForegroundNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
        _runningState.value = true

        if (startJob?.isActive != true) {
            startJob = scope.launch {
                // 局域网同步（增量功能）：已配对时由 PC 同步总控接管（停止直连）；
                // 未配对 / 默认情况下 pcSyncManager.start() 会启动直连监控，行为与原版一致。
                runCatching { container.startMonitoring() }
            }
        }
        return START_STICKY
    }

    /**
     * 用户从最近任务列表划掉应用时：前台服务默认继续运行（manifest stopWithTask=false）。
     * 这里再请求一次启动，确保被系统短暂回收后仍能恢复监控（受各厂商后台策略影响）。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            ContextCompat.startForegroundService(this, Intent(this, MonitorService::class.java))
        } catch (_: Throwable) {
            // 系统限制后台启动时忽略，用户下次打开 App 会重新拉起。
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        _runningState.value = false
        startJob?.cancel()
        startJob = null

        scope.launch {
            // 停止 PC 同步（保留配对会话与离线已读队列）并停止直连监控。
            runCatching { container.stopMonitoring() }
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "监控服务", NotificationManager.IMPORTANCE_LOW).apply {
            description = "打印监控前台服务"
            setSound(null, null)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildForegroundNotification(): android.app.Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("打印监控")
            .setContentText("后台常驻运行中，正在监控打印任务")
            .setContentIntent(contentPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    private fun contentPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val CHANNEL_ID = "print_monitor_service"
        const val FOREGROUND_ID = 1001

        /** 监控前台服务是否在运行（进程内状态，供「后台常驻」引导界面实时显示）。 */
        private val _runningState = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = _runningState.asStateFlow()
    }
}
