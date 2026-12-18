package com.printmonitor.ui.components

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Android 13（API 33）起发送通知需要 POST_NOTIFICATIONS 运行时权限；更低版本默认允许。
 * 设置页的权限提示与首页「测试提醒」按钮的权限请求共用这一判断。
 */
fun notificationsGranted(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
}
