package com.printmonitor.ui.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.printmonitor.monitor.MonitorService
import com.printmonitor.ui.settings.SettingsPrefs

/**
 * 开机自启：接收 BOOT_COMPLETED / MY_PACKAGE_REPLACED（清单已声明），
 * 仅当用户在设置里开启「开机后自动启动监控服务」时拉起前台监控服务。
 * 服务本人负责 MonitorServiceImpl.start()/stop()；开关状态存在
 * SharedPreferences `printmonitor_settings` 的 `run_at_startup`。
 *
 * 注意：Android 15（targetSdk 35）限制从 BOOT_COMPLETED 直接启动 dataSync 前台服务，
 * 这种情况下 startForegroundService 会抛异常，这里捕获并记录，不影响用户手动打开应用时启动监控。
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        if (!SettingsPrefs.isRunAtStartupEnabled(context)) {
            Log.i(TAG, "开机自启未开启，跳过启动监控服务。")
            return
        }

        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MonitorService::class.java),
            )
            Log.i(TAG, "开机自启：已请求启动监控服务。")
        } catch (t: Throwable) {
            Log.w(TAG, "开机自启启动监控服务失败", t)
        }
    }

    private companion object {
        const val TAG = "BootCompletedReceiver"
    }
}
