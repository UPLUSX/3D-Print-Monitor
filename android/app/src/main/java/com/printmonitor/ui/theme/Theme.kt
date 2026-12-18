package com.printmonitor.ui.theme

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/** 语义色（状态 / 结果 / 告警 / 日志）通过 CompositionLocal 下发，随浅深主题切换。 */
val LocalMonitorColors = staticCompositionLocalOf { LightExtendedColors }

/**
 * 应用主题：
 *  - Material 3 动态取色：Android 12+ 且用户开启「动态取色」时使用壁纸配色；
 *  - 否则使用蓝色种子的 Material 3 备用浅色 / 深色方案；
 *  - 字体排印统一走 [PrintMonitorTypography]。
 *
 * 深色与否由调用方根据「跟随系统 / 浅色 / 深色」设置解析后传入。
 */
@Composable
fun PrintMonitorTheme(
    darkTheme: Boolean,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val colorScheme = when {
        dynamicColor && supportsDynamicColor ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalMonitorColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = PrintMonitorTypography,
            content = content,
        )
    }
}
