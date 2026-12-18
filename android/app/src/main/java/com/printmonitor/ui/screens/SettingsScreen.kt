package com.printmonitor.ui.screens

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.printmonitor.R
import com.printmonitor.sync.PcConnectionState
import com.printmonitor.sync.PcSyncState
import com.printmonitor.ui.background.BackgroundStatus
import com.printmonitor.ui.components.MonitorCard
import com.printmonitor.ui.components.SectionHeader
import com.printmonitor.ui.components.notificationsGranted
import com.printmonitor.ui.components.soundRepeatLabelRes
import com.printmonitor.ui.components.themeModeLabelRes
import com.printmonitor.ui.settings.AppSettings
import com.printmonitor.ui.settings.SoundRepeatMode
import com.printmonitor.ui.settings.ThemeMode
import com.printmonitor.ui.theme.LocalMonitorColors
import com.printmonitor.ui.viewmodel.PcSyncUiState

/**
 * 设置页：外观（主题 / 动态取色）、提醒（提示音开关 / 循环次数 / 测试提醒 / 通知权限）、
 * 启动（开机后自动启动监控服务）、关于（版本 / 数据与隐私）。
 * 所有设置写入 SharedPreferences（printmonitor_settings），NotifierImpl 读取同一份文件。
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    appVersion: String,
    syncState: PcSyncState,
    syncUi: PcSyncUiState,
    onSyncHostChange: (String) -> Unit,
    onSyncPortChange: (String) -> Unit,
    onSyncPair: () -> Unit,
    onSyncUnpair: () -> Unit,
    onSyncClearMessage: () -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onSoundEnabledChange: (Boolean) -> Unit,
    onSoundRepeatChange: (SoundRepeatMode) -> Unit,
    onRunAtStartupChange: (Boolean) -> Unit,
    onSendTestAlert: () -> Unit,
    backgroundStatus: BackgroundStatus,
    onOpenBackgroundGuide: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val extended = LocalMonitorColors.current

    val needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    var hasNotificationPermission by remember { mutableStateOf(notificationsGranted(context)) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }

    // 从系统设置页返回时刷新通知权限状态。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotificationPermission = notificationsGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 点「发送测试提醒」时若没有通知权限：先请求，结果回来后照样发测试提醒（应用内弹窗仍会显示）。
    val requestForTest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        permissionRequested = !granted
        onSendTestAlert()
    }

    // 点「开启通知权限」：只请求权限，不触发测试提醒。
    val requestForPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        permissionRequested = !granted
    }

    val openNotificationSettings = {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
        Unit
    }

    val onTestClick: () -> Unit = {
        if (needsNotificationPermission && !hasNotificationPermission) {
            requestForTest.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onSendTestAlert()
        }
    }

    val onPermissionAction: () -> Unit = {
        if (permissionRequested) {
            openNotificationSettings()
        } else {
            requestForPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)

    // 「连接电脑」配对对话框：配对成功后自动关闭（PcSyncViewModel 递增 pairSuccessCounter）。
    var showSyncDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(syncUi.pairSuccessCounter) {
        if (syncUi.pairSuccessCounter > 0) {
            showSyncDialog = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ============ 后台常驻 ============
        SectionHeader(title = stringResource(R.string.settings_background_title))
        MonitorCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(
                            if (backgroundStatus.isReady) {
                                R.string.settings_background_hint_ready
                            } else {
                                R.string.settings_background_hint_not_ready
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (backgroundStatus.isReady) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            extended.warning
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = onOpenBackgroundGuide) {
                    Text(stringResource(R.string.settings_background_open))
                }
            }
        }

        // ============ 局域网同步（§2 配对 / §9 模式） ============
        SectionHeader(title = stringResource(R.string.settings_sync))
        MonitorCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = syncStatusTitle(syncState),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = syncStatusDetail(syncState),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val lastError = syncState.lastError
                        if (!lastError.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = lastError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    if (syncState.paired) {
                        OutlinedButton(
                            onClick = onSyncUnpair,
                            enabled = !syncUi.isPairing,
                        ) {
                            Text(stringResource(R.string.settings_sync_disconnect))
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    FilledTonalButton(
                        onClick = {
                            onSyncClearMessage()
                            showSyncDialog = true
                        },
                        enabled = !syncUi.isPairing,
                    ) {
                        Text(
                            stringResource(
                                if (syncState.paired) R.string.settings_sync_reconnect
                                else R.string.settings_sync_connect
                            )
                        )
                    }
                }
            }
        }

        // ============ 外观 ============
        SectionHeader(title = stringResource(R.string.settings_appearance))
        MonitorCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_theme),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.settings_theme_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        ThemeMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = settings.themeMode == mode,
                                onClick = { onThemeModeChange(mode) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = ThemeMode.entries.size,
                                ),
                                label = { Text(stringResource(themeModeLabelRes(mode))) },
                            )
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = dividerColor)

                SettingSwitchRow(
                    title = stringResource(R.string.settings_dynamic_color),
                    supporting = if (supportsDynamicColor) {
                        stringResource(R.string.settings_dynamic_color_hint)
                    } else {
                        stringResource(R.string.settings_dynamic_color_unsupported)
                    },
                    checked = supportsDynamicColor && settings.dynamicColor,
                    enabled = supportsDynamicColor,
                    onCheckedChange = onDynamicColorChange,
                )
            }
        }

        // ============ 提醒 ============
        SectionHeader(title = stringResource(R.string.settings_reminders))
        MonitorCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                SettingSwitchRow(
                    title = stringResource(R.string.settings_sound),
                    supporting = stringResource(R.string.settings_sound_hint),
                    checked = settings.soundEnabled,
                    onCheckedChange = onSoundEnabledChange,
                )

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = dividerColor)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.settings_repeat),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (settings.soundEnabled) {
                            stringResource(R.string.settings_repeat_hint)
                        } else {
                            stringResource(R.string.settings_repeat_hint_disabled)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SoundRepeatMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = settings.soundRepeat == mode,
                                onClick = { onSoundRepeatChange(mode) },
                                enabled = settings.soundEnabled,
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = SoundRepeatMode.entries.size,
                                ),
                                label = { Text(stringResource(soundRepeatLabelRes(mode))) },
                            )
                        }
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = dividerColor)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_test),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.settings_test_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        val testContentDescription = stringResource(R.string.cd_test_send)
                        FilledTonalButton(
                            onClick = onTestClick,
                            modifier = Modifier.semantics { contentDescription = testContentDescription },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.settings_test_send))
                        }
                    }

                    if (needsNotificationPermission && !hasNotificationPermission) {
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = extended.warningContainer,
                            contentColor = extended.onWarningContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.settings_notif_off),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onPermissionAction) {
                                    Text(
                                        text = stringResource(
                                            if (permissionRequested) {
                                                R.string.settings_notif_open_settings
                                            } else {
                                                R.string.settings_notif_request
                                            }
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ============ 启动 ============
        SectionHeader(title = stringResource(R.string.settings_startup))
        MonitorCard {
            SettingSwitchRow(
                title = stringResource(R.string.settings_boot),
                supporting = stringResource(R.string.settings_boot_hint),
                checked = settings.runAtStartup,
                onCheckedChange = onRunAtStartupChange,
            )
        }

        // ============ 关于 ============
        SectionHeader(title = stringResource(R.string.settings_about))
        MonitorCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    headlineContent = {
                        Text(
                            text = stringResource(R.string.settings_version),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    },
                    trailingContent = {
                        Text(
                            text = stringResource(R.string.settings_version_value, appVersion),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), color = dividerColor)

                ListItem(
                    headlineContent = {
                        Text(
                            text = stringResource(R.string.settings_privacy),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    },
                    supportingContent = {
                        Text(
                            text = stringResource(R.string.settings_privacy_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }

        Text(
            text = stringResource(R.string.settings_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        )
    }

    // ---- 「连接电脑」配对对话框（§2：输入 PC IP → 点配对 → 请在电脑上确认 → 成功保存令牌） ----
    if (showSyncDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!syncUi.isPairing) showSyncDialog = false
            },
            title = { Text(stringResource(R.string.sync_dialog_title)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.sync_dialog_intro),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = syncUi.host,
                        onValueChange = onSyncHostChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !syncUi.isPairing,
                        singleLine = true,
                        label = { Text(stringResource(R.string.sync_dialog_host)) },
                        placeholder = { Text(stringResource(R.string.sync_dialog_host_placeholder)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = syncUi.port,
                        onValueChange = onSyncPortChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !syncUi.isPairing,
                        singleLine = true,
                        label = { Text(stringResource(R.string.sync_dialog_port)) },
                        supportingText = { Text(stringResource(R.string.sync_dialog_port_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    val message = syncUi.message
                    if (!message.isNullOrBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (syncUi.isPairing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (syncUi.messageIsError) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onSyncPair,
                    enabled = !syncUi.isPairing,
                ) {
                    if (syncUi.isPairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = LocalContentColor.current,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        stringResource(
                            if (syncUi.isPairing) R.string.sync_dialog_pairing else R.string.sync_dialog_pair
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { if (!syncUi.isPairing) showSyncDialog = false },
                    enabled = !syncUi.isPairing,
                ) {
                    Text(stringResource(R.string.sync_dialog_cancel))
                }
            },
        )
    }
}

@Composable
private fun syncStatusTitle(state: PcSyncState): String =
    if (!state.paired) {
        stringResource(R.string.settings_sync_unpaired)
    } else {
        val name = state.pcName?.takeIf { it.isNotBlank() } ?: state.pcHost ?: "PC"
        stringResource(R.string.settings_sync_connected, name)
    }

@Composable
private fun syncStatusDetail(state: PcSyncState): String {
    if (!state.paired) return stringResource(R.string.settings_sync_hint)
    val address = "${state.pcHost ?: "—"}:${state.pcPort}"
    val connectionText = stringResource(
        when (state.connection) {
            PcConnectionState.Online -> R.string.sync_connection_online
            PcConnectionState.Connecting, PcConnectionState.Pairing -> R.string.sync_connection_connecting
            PcConnectionState.Reconnecting -> R.string.sync_connection_reconnecting
            PcConnectionState.DirectFallback -> R.string.sync_connection_direct_fallback
            PcConnectionState.UnsupportedVersion -> R.string.sync_connection_unsupported
            PcConnectionState.Unpaired -> R.string.settings_sync_hint
        }
    )
    return stringResource(R.string.settings_sync_detail, address, connectionText)
}

/**
 * 设置开关行：整行 toggleable（Role.Switch，触控目标 ≥ 48dp），右侧 Switch 只负责展示状态，
 * 避免「整行可点 + 开关也可点」的双重点击目标；TalkBack 朗读标题、说明与开关状态。
 */
@Composable
private fun SettingSwitchRow(
    title: String,
    supporting: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        supportingContent = {
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
    )
}

