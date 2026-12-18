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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.theme.jobStateColor
import com.printmonitor.ui.viewmodel.DeviceUiModel
import com.printmonitor.ui.viewmodel.formatMinutes
import com.printmonitor.ui.viewmodel.formatPercentRounded
import com.printmonitor.ui.viewmodel.formatTemperature
import com.printmonitor.ui.viewmodel.layerText

/**
 * 主页设备卡片：名称 / 地址 / 品牌型号 / 状态 / 当前文件 / 进度条 / 进度与剩余时间 / 温度；
 * 整卡可点进入详情；右上角溢出菜单提供「重命名 / 删除」。
 */
@Composable
fun DeviceCard(
    device: DeviceUiModel,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    val stateColor = jobStateColor(device.state)
    val stateLabel = stringResource(jobStateLabelRes(device.state))
    val brandLabel = stringResource(brandLabelRes(device.brand))
    val brandModel = if (device.model.isNullOrBlank()) brandLabel else "$brandLabel ${device.model}"
    val openDetailsLabel = stringResource(R.string.cd_show_device_details)

    MonitorClickableCard(
        onClick = onClick,
        onClickLabel = openDetailsLabel,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 14.dp),
        ) {
            // ---- 标题行：状态色点 + 名称 + 地址/品牌 + 更多操作 ----
            Row(verticalAlignment = Alignment.CenterVertically) {
                StateDot(state = device.state)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "${device.hostText} · $brandModel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = stringResource(R.string.cd_more_actions, device.displayName),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.device_rename)) },
                            leadingIcon = {
                                Icon(imageVector = Icons.Filled.Edit, contentDescription = null)
                            },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.device_delete),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            },
                        )
                    }
                }
            }

            // ---- 状态 + 当前文件 ----
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stateLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = stateColor,
                    fontWeight = FontWeight.SemiBold,
                )
                if (device.hasFileName) {
                    Text(
                        text = " · ",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = device.fileName.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // ---- 进度条 + 百分比 / 剩余 / 层数 ----
            if (device.hasProgress) {
                Spacer(Modifier.height(10.dp))
                val fraction = ((device.progressPercent ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 12.dp)
                        .height(8.dp),
                    color = stateColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val percent = formatPercentRounded(device.progressPercent)
                    val remaining = device.remainingMinutes?.let { formatMinutes(it) }
                    Text(
                        text = if (remaining != null) {
                            stringResource(R.string.device_progress_remaining, percent, remaining)
                        } else {
                            percent
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (device.layer != null) {
                        Text(
                            text = stringResource(R.string.device_layer, device.layerText()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // ---- 温度（无进度时也带上层数）----
            val metricParts = buildList {
                if (!device.hasProgress) {
                    device.layer?.let { add(stringResource(R.string.device_layer, device.layerText())) }
                }
                device.nozzleTemp?.let { add(stringResource(R.string.device_nozzle, formatTemperature(it))) }
                device.bedTemp?.let { add(stringResource(R.string.device_bed, formatTemperature(it))) }
            }
            if (metricParts.isNotEmpty()) {
                Spacer(Modifier.height(if (device.hasProgress) 4.dp else 8.dp))
                Text(
                    text = metricParts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 12.dp),
                )
            }
        }
    }
}
