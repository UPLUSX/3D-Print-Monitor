package com.printmonitor.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import com.printmonitor.model.JobState
import com.printmonitor.model.TaskOutcome
import com.printmonitor.ui.viewmodel.AlertKind

/** 徽章 / 药丸的成对配色（淡色底 + 内容色）。 */
@Immutable
data class BadgeColors(
    val container: Color,
    val content: Color,
)

/**
 * 设备状态色：打印中 / 准备中用主题主色，完成用成功色，失败用错误色，
 * 暂停 / 取消用警告色，空闲 / 离线 / 未知用中性色。浅深主题与动态取色下都自动适配。
 */
@Composable
@ReadOnlyComposable
fun jobStateColor(state: JobState): Color {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalMonitorColors.current
    return when (state) {
        JobState.Preparing, JobState.Printing -> scheme.primary
        JobState.Paused -> extended.warning
        JobState.Finished -> extended.success
        JobState.Failed -> scheme.error
        JobState.Cancelled -> extended.warning
        JobState.Idle -> scheme.onSurfaceVariant
        JobState.Offline -> extended.neutral
        JobState.Unknown -> scheme.outline
    }
}

/** 任务结果徽章配色：完成 / 失败 / 取消 / 未记录结束 / 进行中。 */
@Composable
@ReadOnlyComposable
fun taskOutcomeBadgeColors(outcome: TaskOutcome): BadgeColors {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalMonitorColors.current
    return when (outcome) {
        TaskOutcome.Finished -> BadgeColors(extended.successContainer, extended.onSuccessContainer)
        TaskOutcome.Failed -> BadgeColors(scheme.errorContainer, scheme.onErrorContainer)
        TaskOutcome.Cancelled -> BadgeColors(extended.warningContainer, extended.onWarningContainer)
        TaskOutcome.Interrupted -> BadgeColors(extended.neutralContainer, extended.onNeutralContainer)
        TaskOutcome.Running -> BadgeColors(scheme.primaryContainer, scheme.onPrimaryContainer)
    }
}

/** 异常条目配色：已恢复 = 成功绿；取消 = 警告橙；离线 / 失败 = 错误红。 */
@Composable
@ReadOnlyComposable
fun alertBadgeColors(kind: AlertKind, resolved: Boolean): BadgeColors {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalMonitorColors.current
    return when {
        resolved -> BadgeColors(extended.successContainer, extended.onSuccessContainer)
        kind == AlertKind.Cancelled -> BadgeColors(extended.warningContainer, extended.onWarningContainer)
        else -> BadgeColors(scheme.errorContainer, scheme.onErrorContainer)
    }
}
