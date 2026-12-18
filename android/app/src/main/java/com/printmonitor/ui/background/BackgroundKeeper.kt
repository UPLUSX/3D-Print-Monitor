package com.printmonitor.ui.background

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.printmonitor.monitor.MonitorService
import com.printmonitor.ui.components.notificationsGranted
import com.printmonitor.ui.settings.AppSettingsKeys
import com.printmonitor.ui.settings.SettingsPrefs

/**
 * 「后台常驻」状态检测与系统设置跳转。
 *
 * Android 没有统一的后台保活开关，各厂商（小米/华为/OPPO/vivo 等）把自启动与后台限制放在
 * 自家「自启动管理 / 电池优化 / 应用详情」里。这里做的是：
 *  1. 检测通知权限、电池优化白名单、监控前台服务是否在运行；
 *  2. 提供跳转到系统对应页面的 Intent（各厂商页面逐个尝试，最终回退到应用详情页）；
 *  3. 记录首次后台常驻引导是否已被用户关闭，避免每次启动都弹窗。
 */
data class BackgroundStatus(
    val notificationsGranted: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val serviceRunning: Boolean,
) {
    /** 通知、电池优化、监控服务三项都就绪才算后台常驻完成。 */
    val isReady: Boolean
        get() = notificationsGranted && ignoringBatteryOptimizations && serviceRunning
}

object BackgroundKeeper {

    fun status(context: Context): BackgroundStatus = BackgroundStatus(
        notificationsGranted = notificationsGranted(context),
        ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(context),
        serviceRunning = MonitorService.runningState.value,
    )

    /** 是否已在系统电池优化白名单内（允许后台不受限制）。 */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return try {
            pm.isIgnoringBatteryOptimizations(context.applicationContext.packageName)
        } catch (_: Exception) {
            false
        }
    }

    /** 请求忽略电池优化：优先直接弹系统确认框，失败则打开电池优化列表，再失败打开应用详情。 */
    fun openIgnoreBatteryOptimization(context: Context) {
        val app = context.applicationContext
        val pkg = app.packageName
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startActivitySafely(app, direct)) return
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startActivitySafely(app, list)) return
        openAppDetails(app)
    }

    /**
     * 打开厂商「自启动 / 后台运行」管理页；识别不到时回退到系统应用详情页。
     * 返回 true 表示已成功尝试启动某个页面。
     */
    fun openAutostartSettings(context: Context): Boolean {
        val app = context.applicationContext
        for ((pkg, cls) in AUTOSTART_COMPONENTS) {
            val intent = Intent().apply {
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (startActivitySafely(app, intent)) return true
        }
        for ((pkg, action) in AUTOSTART_ACTIONS) {
            val intent = Intent(action).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (startActivitySafely(app, intent)) return true
        }
        return openAppDetails(app)
    }

    fun openNotificationSettings(context: Context): Boolean {
        val app = context.applicationContext
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (startActivitySafely(app, intent)) return true
        return openAppDetails(app)
    }

    fun openAppDetails(context: Context): Boolean {
        val app = context.applicationContext
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${app.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return startActivitySafely(app, intent)
    }

    /** 重新拉起监控前台服务；失败返回 false。 */
    fun startMonitorService(context: Context): Boolean = try {
        ContextCompat.startForegroundService(
            context.applicationContext,
            Intent(context.applicationContext, MonitorService::class.java),
        )
        true
    } catch (_: Throwable) {
        false
    }

    fun isGuideDismissed(context: Context): Boolean =
        SettingsPrefs.prefs(context).getBoolean(AppSettingsKeys.BG_GUIDE_DISMISSED, false)

    fun markGuideDismissed(context: Context) {
        SettingsPrefs.prefs(context).edit()
            .putBoolean(AppSettingsKeys.BG_GUIDE_DISMISSED, true)
            .apply()
    }

    private fun startActivitySafely(context: Context, intent: Intent): Boolean = try {
        context.packageManager.resolveActivity(intent, 0)?.let {
            context.startActivity(intent)
            true
        } ?: false
    } catch (_: Throwable) {
        false
    }

    /**
     * 常见国产 ROM 的自启动/后台管理页面。不同系统版本类名可能不同，
     * 逐个尝试 + resolveActivity 校验；全部失败则回退应用详情页。
     */
    private val AUTOSTART_COMPONENTS = listOf(
        // 小米 / Redmi（MIUI / HyperOS）
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        // 华为 / 荣耀
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        "com.hihonor.systemmanager" to "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        // OPPO / OnePlus / realme
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        // vivo / iQOO
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
        // 三星
        "com.samsung.android.lool" to "com.samsung.android.lool.activity.BatteryActivity",
        "com.samsung.android.sm_cn" to "com.samsung.android.sm.ui.battery.BatteryActivity",
        // 魅族
        "com.meizu.safe" to "com.meizu.safe.permission.SmartBGActivity",
    )

    private val AUTOSTART_ACTIONS = listOf(
        "com.miui.securitycenter" to "miui.intent.action.OP_AUTO_START",
    )
}
