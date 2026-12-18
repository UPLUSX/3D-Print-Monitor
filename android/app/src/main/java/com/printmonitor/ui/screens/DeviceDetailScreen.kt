package com.printmonitor.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.model.TaskOutcome
import com.printmonitor.ui.components.MonitorCard
import com.printmonitor.ui.components.MonitorEmptyState
import com.printmonitor.ui.components.OutcomeBadge
import com.printmonitor.ui.components.SectionHeader
import com.printmonitor.ui.components.StateDot
import com.printmonitor.ui.components.brandLabelRes
import com.printmonitor.ui.components.detailSegmentLabelRes
import com.printmonitor.ui.components.jobStateLabelRes
import com.printmonitor.ui.theme.LocalMonitorColors
import com.printmonitor.ui.theme.jobStateColor
import com.printmonitor.ui.viewmodel.DetailSegment
import com.printmonitor.ui.viewmodel.DetailUiState
import com.printmonitor.ui.viewmodel.DeviceUiModel
import com.printmonitor.ui.viewmodel.TaskHistoryUiModel
import com.printmonitor.ui.viewmodel.TransitionUiModel
import com.printmonitor.ui.viewmodel.formatDuration
import com.printmonitor.ui.viewmodel.formatPercent
import com.printmonitor.ui.viewmodel.formatShortDateTime
import com.printmonitor.ui.viewmodel.layerText
import java.time.Instant

/**
 * 设备详情：三个分段（当前任务 / 任务历史 / 状态时间线）。
 * 当前任务来自设备实时状态；历史与时间线来自 TaskHistoryStore / StateTransitionLog，
 * 时间线已过滤 FromState=Unknown 的启动噪声（过滤在 MonitorViewModel 加载时完成）。
 */
@Composable
fun DeviceDetailScreen(
    state: DetailUiState,
    onBack: () -> Unit,
    onSegmentChange: (DetailSegment) -> Unit,
    onViewAllHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val device = state.device
    if (device == null) {
        // 刚进入详情页（还没选中设备 / 正在加载）先显示加载态，加载完仍不存在才提示「设备不存在」。
        if (state.deviceId == null || state.isLoading) {
            val loadingDescription = stringResource(R.string.detail_loading)
            Box(
                modifier = modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.semantics { contentDescription = loadingDescription },
                )
            }
            return
        }

        MonitorEmptyState(
            icon = Icons.Filled.Info,
            title = stringResource(R.string.detail_missing_title),
            description = stringResource(R.string.detail_missing_body),
            modifier = modifier.fillMaxSize(),
            action = {
                Button(onClick = onBack) {
                    Text(stringResource(R.string.detail_missing_action))
                }
            },
        )
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        DetailHeader(
            device = device,
            segment = state.segment,
            onSegmentChange = onSegmentChange,
        )

        if (state.isLoading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(4.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }

        when (state.segment) {
            DetailSegment.Tasks -> TasksSegment(
                state = state,
                device = device,
                onViewAllHistory = onViewAllHistory,
                modifier = Modifier.weight(1f),
            )

            DetailSegment.History -> HistorySegment(
                state = state,
                modifier = Modifier.weight(1f),
            )

            DetailSegment.Timeline -> TimelineSegment(
                state = state,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 详情头部：状态色点 + 状态 + 地址/品牌型号；设备主键；任务 / 历史 / 时间线分段按钮。 */
@Composable
private fun DetailHeader(
    device: DeviceUiModel,
    segment: DetailSegment,
    onSegmentChange: (DetailSegment) -> Unit,
) {
    val stateColor = jobStateColor(device.state)
    val stateLabel = stringResource(jobStateLabelRes(device.state))
    val brandLabel = stringResource(brandLabelRes(device.brand))
    val brandModel = if (device.model.isNullOrBlank()) brandLabel else "$brandLabel ${device.model}"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateDot(state = device.state)
            Spacer(Modifier.width(8.dp))
            Text(
                text = stateLabel,
                style = MaterialTheme.typography.labelLarge,
                color = stateColor,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "${device.hostText} · $brandModel",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.detail_id, device.id),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            DetailSegment.entries.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = segment == item,
                    onClick = { onSegmentChange(item) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = DetailSegment.entries.size),
                    label = { Text(stringResource(detailSegmentLabelRes(item))) },
                )
            }
        }
    }
}

// ============================================================================
// 分段一：当前任务 + 最近任务
// ============================================================================

@Composable
private fun TasksSegment(
    state: DetailUiState,
    device: DeviceUiModel,
    onViewAllHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val recent = state.history.take(RECENT_TASK_LIMIT)
    val hasMore = state.history.size > RECENT_TASK_LIMIT

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "current_header") {
            SectionHeader(title = stringResource(R.string.detail_current_title))
        }
        item(key = "current_card") {
            CurrentTaskCard(device = device, startedAt = state.runningStartedAt)
        }
        item(key = "recent_header") {
            SectionHeader(
                title = stringResource(R.string.detail_recent_title),
                trailingText = if (hasMore) stringResource(R.string.detail_view_all) else null,
                onTrailingClick = if (hasMore) onViewAllHistory else null,
            )
        }
        item(key = "recent_card") {
            if (recent.isEmpty()) {
                MonitorCard(contentPadding = PaddingValues(16.dp)) {
                    Text(
                        text = historyEmptyText(state),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                MonitorCard {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        recent.forEachIndexed { index, item ->
                            HistoryRow(item = item)
                            if (index < recent.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 当前任务卡：文件名 / 设备 · 层数 / 大号进度 / 已打印 / 开始时间 / 进度条。 */
@Composable
private fun CurrentTaskCard(
    device: DeviceUiModel,
    startedAt: Instant?,
) {
    val stateColor = jobStateColor(device.state)

    MonitorCard(contentPadding = PaddingValues(16.dp)) {
        if (!device.hasCurrentJob) {
            Text(
                text = stringResource(R.string.detail_current_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val fileName = device.fileName?.takeIf { it.isNotBlank() } ?: "—"
            val layerPart = device.layer?.let { stringResource(R.string.detail_current_layer, device.layerText()) }
            val subtitle = listOfNotNull(device.displayName, layerPart).joinToString(" · ")

            Text(
                text = fileName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = formatPercent(device.progressPercent),
                    style = MaterialTheme.typography.displaySmall,
                    color = stateColor,
                )
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = stringResource(
                            R.string.detail_elapsed,
                            formatDuration(device.elapsedSeconds?.toDouble()),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(
                            R.string.detail_started,
                            startedAt?.let { formatShortDateTime(it) } ?: "—",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val progress = device.progressPercent
            if (progress != null) {
                Spacer(Modifier.height(14.dp))
                val fraction = (progress / 100.0).toFloat().coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp),
                    color = stateColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
            }
        }
    }
}

// ============================================================================
// 分段二：任务历史
// ============================================================================

@Composable
private fun HistorySegment(
    state: DetailUiState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "history_header") {
            SectionHeader(title = stringResource(R.string.detail_history_title))
        }
        item(key = "history_card") {
            if (state.history.isEmpty()) {
                MonitorCard(contentPadding = PaddingValues(16.dp)) {
                    Text(
                        text = historyEmptyText(state),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                MonitorCard {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.history.forEachIndexed { index, item ->
                            HistoryRow(item = item)
                            if (index < state.history.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 任务历史行：文件名 + 起止时间（进行中显示「进行中」）+ 进度 + 结果徽章。 */
@Composable
private fun HistoryRow(
    item: TaskHistoryUiModel,
    modifier: Modifier = Modifier,
) {
    val endedText = if (item.outcome == TaskOutcome.Running) {
        stringResource(R.string.outcome_running)
    } else {
        item.endedAt?.let { formatShortDateTime(it) } ?: "—"
    }
    val timeText = stringResource(
        R.string.detail_history_time_range,
        formatShortDateTime(item.startedAt),
        endedText,
    )
    val progressText = item.progressPercent?.let {
        stringResource(R.string.detail_history_progress, formatPercent(it))
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.fileName,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = listOfNotNull(timeText, progressText).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(10.dp))
        OutcomeBadge(outcome = item.outcome)
    }
}

// ============================================================================
// 分段三：状态时间线
// ============================================================================

@Composable
private fun TimelineSegment(
    state: DetailUiState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "timeline_header") {
            SectionHeader(title = stringResource(R.string.detail_timeline_title))
        }
        item(key = "timeline_card") {
            if (state.transitions.isEmpty()) {
                MonitorCard(contentPadding = PaddingValues(16.dp)) {
                    Text(
                        text = if (state.transitionsAvailable) {
                            stringResource(R.string.detail_timeline_empty)
                        } else {
                            stringResource(R.string.detail_timeline_empty_unavailable)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                MonitorCard(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 2.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        state.transitions.forEachIndexed { index, item ->
                            TimelineRow(
                                item = item,
                                isLast = index == state.transitions.lastIndex,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 时间线一行：状态色点 + 连接线 + 「旧状态 → 新状态」+ 时间 + 停留时长 + 文件名。 */
@Composable
private fun TimelineRow(
    item: TransitionUiModel,
    isLast: Boolean,
    modifier: Modifier = Modifier,
) {
    val stateColor = jobStateColor(item.toState)
    val timelineLine = LocalMonitorColors.current.timelineLine
    val changeText = stringResource(
        R.string.detail_timeline_change,
        stringResource(jobStateLabelRes(item.fromState)),
        stringResource(jobStateLabelRes(item.toState)),
    )
    val durationText = item.previousStateSeconds?.let {
        stringResource(R.string.detail_timeline_duration, formatDuration(it))
    } ?: stringResource(R.string.detail_timeline_first)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        Column(
            modifier = Modifier
                .width(20.dp)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(stateColor, CircleShape),
            )
            if (!isLast) {
                Spacer(Modifier.height(2.dp))
                Box(
                    modifier = Modifier
                        .width(2.dp)
                        .weight(1f)
                        .background(timelineLine),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = changeText,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = formatShortDateTime(item.at),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = durationText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val fileName = item.fileName
            if (!fileName.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ============================================================================
// 辅助
// ============================================================================

@Composable
private fun historyEmptyText(state: DetailUiState): String = if (state.historyAvailable) {
    stringResource(R.string.detail_history_empty)
} else {
    stringResource(R.string.detail_history_empty_unavailable)
}

/** 详情页「最近任务」最多显示 3 条，更多时提供「查看全部」切到历史分段。 */
private const val RECENT_TASK_LIMIT = 3
