package com.printmonitor.ui.background

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.theme.LocalMonitorColors

/**
 * 「后台常驻」引导对话框：
 *  - 通知权限、忽略电池优化、厂商自启动/后台运行、监控服务运行状态四步；
 *  - 每步给出当前状态与直达系统设置页的按钮；
 *  - 全部就绪后显示「完成」，否则可「稍后再说」（不阻塞使用，主页会保留提醒横幅）。
 */
@Composable
fun BackgroundGuideDialog(
    status: BackgroundStatus,
    permissionRequested: Boolean,
    onAllowNotifications: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenBatteryOptimization: () -> Unit,
    onOpenAutostartSettings: () -> Unit,
    onStartMonitorService: () -> Unit,
    onDismiss: () -> Unit,
) {
    val okColor = LocalMonitorColors.current.success
    val offColor = MaterialTheme.colorScheme.error

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bg_guide_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(R.string.bg_guide_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))

                GuideStep(
                    index = 1,
                    title = stringResource(R.string.bg_guide_step_notif_title),
                    description = stringResource(R.string.bg_guide_step_notif_desc),
                    statusText = if (status.notificationsGranted) {
                        stringResource(R.string.bg_guide_status_on)
                    } else {
                        stringResource(R.string.bg_guide_status_off)
                    },
                    statusOk = status.notificationsGranted,
                    okColor = okColor,
                    offColor = offColor,
                    actionLabel = when {
                        status.notificationsGranted -> null
                        permissionRequested -> stringResource(R.string.bg_guide_action_notif_settings)
                        else -> stringResource(R.string.bg_guide_action_notif)
                    },
                    onAction = if (permissionRequested) onOpenNotificationSettings else onAllowNotifications,
                )

                GuideStep(
                    index = 2,
                    title = stringResource(R.string.bg_guide_step_battery_title),
                    description = stringResource(R.string.bg_guide_step_battery_desc),
                    statusText = if (status.ignoringBatteryOptimizations) {
                        stringResource(R.string.bg_guide_status_on)
                    } else {
                        stringResource(R.string.bg_guide_status_off)
                    },
                    statusOk = status.ignoringBatteryOptimizations,
                    okColor = okColor,
                    offColor = offColor,
                    actionLabel = if (status.ignoringBatteryOptimizations) null else stringResource(R.string.bg_guide_action_battery),
                    onAction = onOpenBatteryOptimization,
                )

                GuideStep(
                    index = 3,
                    title = stringResource(R.string.bg_guide_step_autostart_title),
                    description = stringResource(R.string.bg_guide_step_autostart_desc),
                    statusText = null,
                    statusOk = false,
                    okColor = okColor,
                    offColor = offColor,
                    actionLabel = stringResource(R.string.bg_guide_action_autostart),
                    onAction = onOpenAutostartSettings,
                )

                GuideStep(
                    index = 4,
                    title = stringResource(R.string.bg_guide_step_service_title),
                    description = stringResource(R.string.bg_guide_step_service_desc),
                    statusText = if (status.serviceRunning) {
                        stringResource(R.string.bg_guide_status_running)
                    } else {
                        stringResource(R.string.bg_guide_status_stopped)
                    },
                    statusOk = status.serviceRunning,
                    okColor = okColor,
                    offColor = offColor,
                    actionLabel = if (status.serviceRunning) null else stringResource(R.string.bg_guide_action_start),
                    onAction = onStartMonitorService,
                )

                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.bg_guide_audio_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(
                    stringResource(
                        if (status.isReady) R.string.bg_guide_done else R.string.bg_guide_later
                    )
                )
            }
        },
    )
}

@Composable
private fun GuideStep(
    index: Int,
    title: String,
    description: String,
    statusText: String?,
    statusOk: Boolean,
    okColor: androidx.compose.ui.graphics.Color,
    offColor: androidx.compose.ui.graphics.Color,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(22.dp),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = index.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
        Spacer(Modifier.size(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (statusText != null) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (statusOk) okColor else offColor,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (actionLabel != null) {
                Spacer(Modifier.height(4.dp))
                FilledTonalButton(
                    onClick = onAction,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(actionLabel)
                }
            }
        }
    }
}
