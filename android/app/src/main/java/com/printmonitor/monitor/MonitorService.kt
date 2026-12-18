// Android 前台服务：把监控总控（MonitorServiceImpl）的生命周期挂在系统前台服务上。
// UI 通过 ContextCompat.startForegroundService(Intent(ctx, com.printmonitor.monitor.MonitorService::class.java))
// 拉起；服务内部从 (application as PrintMonitorApp).container.monitor 取 MonitorServiceImpl 调 start/stop。
package com.printmonitor.monitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.printmonitor.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
        startForeground(FOREGROUND_ID, buildForegroundNotification())

        if (startJob?.isActive != true) {
            startJob = scope.launch {
                // 局域网同步（增量功能）：已配对时由 PC 同步总控接管（停止直连）；
                // 未配对 / 默认情况下 pcSyncManager.start() 会启动直连监控，行为与原版一致。
                runCatching { container.startMonitoring() }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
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
            .setContentText("正在监控打印任务")
            .setOngoing(true)
            .build()

    private companion object {
        const val CHANNEL_ID = "print_monitor_service"
        const val FOREGROUND_ID = 1001
    }
}
