package com.printmonitor.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.theme.alertBadgeColors
import com.printmonitor.ui.viewmodel.AlertUiModel
import com.printmonitor.ui.viewmodel.formatAlertTime

/**
 * 异常中心条目：离线 / 打印失败 / 任务取消；已恢复的条目保留并显示「已恢复」徽章。
 * 整卡可点 = 标为已读并移除。TalkBack 朗读完整的「标为已读：…」句子。
 */
@Composable
fun AlertCard(
    alert: AlertUiModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // PC 同步模式下来自电脑端的标题原样展示（如「设备恢复在线」）；直连模式按本地 kind 映射。
    val title = alert.titleOverride?.takeIf { it.isNotBlank() }
        ?: stringResource(alertKindLabelRes(alert.kind))
    val timeText = formatAlertTime(alert.timestamp)
    val colors = alertBadgeColors(alert.kind, alert.resolved)
    val icon: ImageVector = if (alert.resolved) Icons.Filled.CheckCircle else Icons.Filled.Warning

    val ackDescription = stringResource(R.string.cd_alert_ack, title, alert.detail, timeText)
    val ackOnClickLabel = stringResource(R.string.cd_ack_alert_label)

    MonitorClickableCard(
        onClick = onClick,
        onClickLabel = ackOnClickLabel,
        contentDescription = ackDescription,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                shape = CircleShape,
                color = colors.container,
                contentColor = colors.content,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (alert.resolved) {
                        Spacer(Modifier.width(8.dp))
                        PillBadge(
                            text = stringResource(R.string.alerts_resolved),
                            containerColor = colors.container,
                            contentColor = colors.content,
                        )
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text(
                    text = alert.detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(R.string.alerts_ack_affordance),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
