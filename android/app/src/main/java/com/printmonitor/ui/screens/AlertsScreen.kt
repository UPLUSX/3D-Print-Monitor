package com.printmonitor.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.components.AlertCard
import com.printmonitor.ui.components.MonitorEmptyState
import com.printmonitor.ui.theme.LocalMonitorColors
import com.printmonitor.ui.viewmodel.AlertUiModel

/**
 * 异常中心：离线 / 打印失败 / 任务取消条目，点击任意一条 = 标为已读并移除；
 * 顶部栏的「全部已读」清空整个列表。已恢复的设备会先显示「已恢复」徽章，直到用户点掉。
 */
@Composable
fun AlertsScreen(
    alerts: List<AlertUiModel>,
    activeCount: Int,
    onAcknowledge: (AlertUiModel) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (alerts.isEmpty()) {
        val extended = LocalMonitorColors.current
        MonitorEmptyState(
            icon = Icons.Filled.CheckCircle,
            title = stringResource(R.string.alerts_empty_title),
            description = stringResource(R.string.alerts_empty_body),
            iconContainerColor = extended.successContainer,
            iconTint = extended.onSuccessContainer,
            modifier = modifier.fillMaxSize(),
        )
        return
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "alerts_header") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.alerts_summary, activeCount, alerts.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.alerts_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        items(items = alerts, key = { it.id }) { alert ->
            AlertCard(
                alert = alert,
                onClick = { onAcknowledge(alert) },
            )
        }
    }
}
