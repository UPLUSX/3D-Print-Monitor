package com.printmonitor.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// ============================================================================
// 配色说明
//  - 浅色 / 深色主题都走 Material 3 ColorScheme：Android 12+ 且用户开启「动态取色」时
//    使用壁纸取色（dynamicLightColorScheme / dynamicDarkColorScheme），否则使用下面这套
//    以蓝色为种子的 Material 3 备用配色（非 Windows 调色板照搬）。
//  - 打印状态、任务结果、告警等语义色放在 MonitorExtendedColors 里：它们不属于 M3
//    ColorScheme 的固定角色，但在浅/深色下都需要保证可读对比度。
// ============================================================================

val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0061A4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD1E4FF),
    onPrimaryContainer = Color(0xFF001D36),
    inversePrimary = Color(0xFF9ECAFF),
    secondary = Color(0xFF535F70),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD7E3F7),
    onSecondaryContainer = Color(0xFF101C2B),
    tertiary = Color(0xFF6B5778),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF2DAFF),
    onTertiaryContainer = Color(0xFF251431),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF8F9FF),
    onBackground = Color(0xFF191C20),
    surface = Color(0xFFF8F9FF),
    onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFDFE2EB),
    onSurfaceVariant = Color(0xFF43474E),
    outline = Color(0xFF73777F),
    outlineVariant = Color(0xFFC3C7CF),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFF2E3036),
    inverseOnSurface = Color(0xFFEFF0F7),
    surfaceDim = Color(0xFFD8DAE0),
    surfaceBright = Color(0xFFF8F9FF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F3FA),
    surfaceContainer = Color(0xFFECEEF4),
    surfaceContainerHigh = Color(0xFFE6E8EE),
    surfaceContainerHighest = Color(0xFFE1E2E8),
)

val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF9ECAFF),
    onPrimary = Color(0xFF003258),
    primaryContainer = Color(0xFF00497D),
    onPrimaryContainer = Color(0xFFD1E4FF),
    inversePrimary = Color(0xFF0061A4),
    secondary = Color(0xFFBBC7DB),
    onSecondary = Color(0xFF253140),
    secondaryContainer = Color(0xFF3B4858),
    onSecondaryContainer = Color(0xFFD7E3F7),
    tertiary = Color(0xFFD6BEE4),
    onTertiary = Color(0xFF3B2948),
    tertiaryContainer = Color(0xFF523F5F),
    onTertiaryContainer = Color(0xFFF2DAFF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF111318),
    onBackground = Color(0xFFE2E2E6),
    surface = Color(0xFF111318),
    onSurface = Color(0xFFE2E2E6),
    surfaceVariant = Color(0xFF43474E),
    onSurfaceVariant = Color(0xFFC3C7CF),
    outline = Color(0xFF8D9199),
    outlineVariant = Color(0xFF43474E),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFFE2E2E6),
    inverseOnSurface = Color(0xFF2E3036),
    surfaceDim = Color(0xFF111318),
    surfaceBright = Color(0xFF37393E),
    surfaceContainerLowest = Color(0xFF0C0E13),
    surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024),
    surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF32353A),
)

/**
 * Material 3 之外的语义色：
 *  - success / warning / danger：完成、暂停/取消、失败等状态
 *  - neutral：离线 / 未知 / 未记录结束
 *  - logBackground / logText：运行日志区域
 *  - timelineLine：状态时间线连接线
 */
@Immutable
data class MonitorExtendedColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warning: Color,
    val onWarning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val danger: Color,
    val onDanger: Color,
    val dangerContainer: Color,
    val onDangerContainer: Color,
    val neutral: Color,
    val neutralContainer: Color,
    val onNeutralContainer: Color,
    val logBackground: Color,
    val logText: Color,
    val timelineLine: Color,
)

val LightExtendedColors = MonitorExtendedColors(
    success = Color(0xFF1B6E38),
    onSuccess = Color(0xFFFFFFFF),
    successContainer = Color(0xFFB7F1C8),
    onSuccessContainer = Color(0xFF00210E),
    warning = Color(0xFF8A5000),
    onWarning = Color(0xFFFFFFFF),
    warningContainer = Color(0xFFFFDDB8),
    onWarningContainer = Color(0xFF2C1600),
    danger = Color(0xFFB3261E),
    onDanger = Color(0xFFFFFFFF),
    dangerContainer = Color(0xFFFFDAD6),
    onDangerContainer = Color(0xFF410002),
    neutral = Color(0xFF74777F),
    neutralContainer = Color(0xFFE5E7EE),
    onNeutralContainer = Color(0xFF43474E),
    logBackground = Color(0xFFF0F2F8),
    logText = Color(0xFF3F434B),
    timelineLine = Color(0xFFC3C7CF),
)

val DarkExtendedColors = MonitorExtendedColors(
    success = Color(0xFF7BD88F),
    onSuccess = Color(0xFF00391A),
    successContainer = Color(0xFF0B4A22),
    onSuccessContainer = Color(0xFFB7F1C8),
    warning = Color(0xFFFFB95C),
    onWarning = Color(0xFF472A00),
    warningContainer = Color(0xFF5C3A00),
    onWarningContainer = Color(0xFFFFDDB8),
    danger = Color(0xFFFFB4AB),
    onDanger = Color(0xFF690005),
    dangerContainer = Color(0xFF93000A),
    onDangerContainer = Color(0xFFFFDAD6),
    neutral = Color(0xFF8E9099),
    neutralContainer = Color(0xFF2A2D33),
    onNeutralContainer = Color(0xFFC3C7CF),
    logBackground = Color(0xFF191C20),
    logText = Color(0xFFC3C7CF),
    timelineLine = Color(0xFF43474E),
)
