package com.printmonitor.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.background.BackgroundStatus
import com.printmonitor.ui.components.DeviceCard
import com.printmonitor.ui.components.LogPanel
import com.printmonitor.ui.components.MonitorCard
import com.printmonitor.ui.components.MonitorEmptyState
import com.printmonitor.ui.components.SectionHeader
import com.printmonitor.ui.theme.LocalMonitorColors
import com.printmonitor.ui.viewmodel.DeviceUiModel
import com.printmonitor.ui.viewmodel.HomeDataSource
import com.printmonitor.ui.viewmodel.HomeUiState
import com.printmonitor.ui.viewmodel.OverallTone

/**
 * 主页：顶部总状态（N 台打印中 / 全部空闲 / N 条异常）+ 设备列表 + 运行日志。
 * 纯展示组件：所有状态来自 [HomeUiState]，所有交互通过回调上抛给 ViewModel / 导航。
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    onOpenDevice: (String) -> Unit,
    onAddDevice: () -> Unit,
    onOpenAlerts: () -> Unit,
    onClearLogs: () -> Unit,
    onRenameDevice: (DeviceUiModel) -> Unit,
    onDeleteDevice: (DeviceUiModel) -> Unit,
    backgroundStatus: BackgroundStatus,
    onOpenBackgroundGuide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!backgroundStatus.isReady) {
            item(key = "bg_banner") {
                BackgroundKeepAliveBanner(onOpen = onOpenBackgroundGuide)
            }
        }

        item(key = "overall") {
            OverallStatusCard(state = state, onOpenAlerts = onOpenAlerts)
        }

        item(key = "devices_header") {
            SectionHeader(
                title = stringResource(R.string.home_devices_title),
                trailingText = stringResource(R.string.home_devices_count, state.deviceCount),
            )
        }

        if (state.devices.isEmpty()) {
            item(key = "devices_empty") {
                DevicesEmptyState(onAddDevice = onAddDevice)
            }
        } else {
            items(items = state.devices, key = { it.id }) { device ->
                DeviceCard(
                    device = device,
                    onClick = { onOpenDevice(device.id) },
                    onRename = { onRenameDevice(device) },
                    onDelete = { onDeleteDevice(device) },
                )
            }
        }

        item(key = "log") {
            LogPanel(logs = state.logs, onClear = onClearLogs)
        }
    }
}

/** 后台常驻未就绪提示横幅：点击打开引导（通知权限 / 电池优化 / 自启动 / 监控服务）。 */
@Composable
private fun BackgroundKeepAliveBanner(onOpen: () -> Unit) {
    val extended = LocalMonitorColors.current
    val openLabel = stringResource(R.string.home_bg_banner_action)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = extended.warningContainer,
            contentColor = extended.onWarningContainer,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_bg_banner_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.home_bg_banner_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = openLabel,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/**
 * 顶部总状态卡：
 *  - 有未读异常 → 错误色 + 「N 条异常」，整卡可点跳到异常中心；
 *  - 有设备在打印 → 主色 + 「N 台打印中」；
 *  - 否则 → 中性色 + 「全部空闲」。
 */
@Composable
private fun OverallStatusCard(
    state: HomeUiState,
    onOpenAlerts: () -> Unit,
) {
    val tone = state.statusTone
    val scheme = MaterialTheme.colorScheme
    val extended = LocalMonitorColors.current

    val container = when (tone) {
        OverallTone.Danger -> scheme.errorContainer
        OverallTone.Active -> scheme.primaryContainer
        OverallTone.Idle -> scheme.surfaceContainerHigh
    }
    val content = when (tone) {
        OverallTone.Danger -> scheme.onErrorContainer
        OverallTone.Active -> scheme.onPrimaryContainer
        OverallTone.Idle -> scheme.onSurface
    }
    val dotColor = when (tone) {
        OverallTone.Danger -> scheme.error
        OverallTone.Active -> scheme.primary
        OverallTone.Idle -> extended.neutral
    }
    val statusText = when (tone) {
        OverallTone.Danger -> stringResource(R.string.home_status_anomalies, state.activeAnomalyCount)
        OverallTone.Active -> stringResource(R.string.home_status_printing, state.printingCount)
        OverallTone.Idle -> stringResource(R.string.home_status_idle)
    }
    val sourceText = stringResource(
        if (state.dataSource == HomeDataSource.Pc) R.string.home_source_pc else R.string.home_source_direct
    )
    val summary = stringResource(R.string.home_summary, state.deviceCount, sourceText)
    val hint = when (tone) {
        OverallTone.Danger -> stringResource(R.string.home_status_hint_anomalies)
        OverallTone.Active -> stringResource(R.string.home_status_hint_printing)
        OverallTone.Idle -> stringResource(R.string.home_status_hint_idle)
    }

    val shape = RoundedCornerShape(20.dp)
    val clickable = tone == OverallTone.Danger
    val openAlertsLabel = stringResource(R.string.home_status_open_alerts)
    val cardModifier = if (clickable) {
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClickLabel = openAlertsLabel, role = Role.Button, onClick = onOpenAlerts)
    } else {
        Modifier.fillMaxWidth()
    }

    Card(
        modifier = cardModifier,
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .background(dotColor, CircleShape),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.headlineSmall,
                    color = content,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (tone == OverallTone.Danger) "$summary · $hint" else summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = content.copy(alpha = 0.82f),
                )
            }
            if (clickable) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

/** 还没有设备时的空状态：说明 + 「扫描添加设备」主按钮。 */
@Composable
private fun DevicesEmptyState(onAddDevice: () -> Unit) {
    MonitorCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp)) {
        MonitorEmptyState(
            icon = Icons.Filled.Add,
            title = stringResource(R.string.home_empty_title),
            description = stringResource(R.string.home_empty_body),
            modifier = Modifier.fillMaxWidth(),
            action = {
                Button(onClick = onAddDevice) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.home_empty_action))
                }
            },
        )
    }
}
