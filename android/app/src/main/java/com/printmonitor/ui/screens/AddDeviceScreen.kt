package com.printmonitor.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.model.Brands
import com.printmonitor.ui.components.MonitorCard
import com.printmonitor.ui.components.MonitorEmptyState
import com.printmonitor.ui.components.PillBadge
import com.printmonitor.ui.components.brandLabelRes
import com.printmonitor.ui.components.sourceLabelRes
import com.printmonitor.ui.theme.LocalMonitorColors
import com.printmonitor.ui.viewmodel.AddDeviceMode
import com.printmonitor.ui.viewmodel.AddDeviceUiState
import com.printmonitor.ui.viewmodel.DiscoveredDeviceUiModel
import com.printmonitor.ui.viewmodel.isValidMac
import com.printmonitor.ui.viewmodel.normalizeMac

/**
 * 添加设备页：分段切换「扫描添加 / 手动添加」。
 *
 *  - 扫描添加：开始扫描 → 勾选设备 →（拓竹）填访问码 → 添加 / 更新所选设备；
 *    Android 10+ 可能读不到 MAC，此时行内出现 MAC 输入框，设备主键始终用 MAC（绝不拿 IP 当主键）。
 *  - 手动添加：品牌 / IP 或主机名 / 端口 / 访问码（拓竹必填）/ 可选 MAC 与显示名称，
 *    支持「测试连接」；确认后通过 MonitorService.addOrUpdateDevice 落盘并开始监控。
 */
@Composable
fun AddDeviceScreen(
    state: AddDeviceUiState,
    onBack: () -> Unit,
    onModeChange: (AddDeviceMode) -> Unit,
    onScan: () -> Unit,
    onToggleDiscovered: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onAccessCodeChange: (String, String) -> Unit,
    onRowMacChange: (String, String) -> Unit,
    onConfirmScan: () -> Unit,
    onManualBrandChange: (String) -> Unit,
    onManualHostChange: (String) -> Unit,
    onManualPortChange: (String) -> Unit,
    onManualMacChange: (String) -> Unit,
    onManualAccessCodeChange: (String) -> Unit,
    onManualNameChange: (String) -> Unit,
    onTestManual: () -> Unit,
    onSubmitManual: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
    ) {
        // 模式切换：扫描添加 / 手动添加
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        ) {
            AddDeviceMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = state.mode == mode,
                    onClick = { onModeChange(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = AddDeviceMode.entries.size),
                    label = {
                        Text(
                            stringResource(
                                if (mode == AddDeviceMode.Scan) R.string.add_mode_scan else R.string.add_mode_manual
                            )
                        )
                    },
                )
            }
        }

        when (state.mode) {
            AddDeviceMode.Scan -> ScanContent(
                state = state,
                onScan = onScan,
                onToggleDiscovered = onToggleDiscovered,
                onSelectAll = onSelectAll,
                onClearSelection = onClearSelection,
                onAccessCodeChange = onAccessCodeChange,
                onRowMacChange = onRowMacChange,
                onConfirmScan = onConfirmScan,
                onBack = onBack,
                modifier = Modifier.weight(1f),
            )

            AddDeviceMode.Manual -> ManualContent(
                state = state,
                pcMode = state.pcMode,
                onBrandChange = onManualBrandChange,
                onHostChange = onManualHostChange,
                onPortChange = onManualPortChange,
                onMacChange = onManualMacChange,
                onAccessCodeChange = onManualAccessCodeChange,
                onNameChange = onManualNameChange,
                onTest = onTestManual,
                onSubmit = onSubmitManual,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ============================================================================
// 扫描添加
// ============================================================================

@Composable
private fun ScanContent(
    state: AddDeviceUiState,
    onScan: () -> Unit,
    onToggleDiscovered: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onAccessCodeChange: (String, String) -> Unit,
    onRowMacChange: (String, String) -> Unit,
    onConfirmScan: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val busy = state.isScanning || state.isSubmittingScan
    val scanningDescription = stringResource(R.string.cd_scanning)

    Column(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "scan_intro") {
                Text(
                    text = stringResource(R.string.add_scan_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            item(key = "scan_actions") {
                ScanActionRow(
                    state = state,
                    onScan = onScan,
                    onSelectAll = onSelectAll,
                    onClearSelection = onClearSelection,
                )
            }

            val scanError = state.scanError
            if (scanError != null) {
                item(key = "scan_error") {
                    ErrorBanner(text = scanError)
                }
            }

            if (state.isScanning) {
                item(key = "scan_progress") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(24.dp)
                                .semantics { contentDescription = scanningDescription },
                            strokeWidth = 3.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.add_scanning),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (state.scanAttempted && state.discovered.isEmpty() && scanError == null) {
                item(key = "scan_empty") {
                    MonitorCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        MonitorEmptyState(
                            icon = Icons.Filled.Search,
                            title = stringResource(R.string.add_scan_empty_title),
                            description = stringResource(R.string.add_scan_empty_body),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            items(items = state.discovered, key = { it.key }) { row ->
                DiscoveredDeviceCard(
                    row = row,
                    enabled = !busy,
                    onToggle = { onToggleDiscovered(row.key) },
                    onAccessCodeChange = { value -> onAccessCodeChange(row.key, value) },
                    onMacChange = { value -> onRowMacChange(row.key, value) },
                )
            }
        }

        // 底部操作栏：错误提示 + 取消 + 添加 / 更新所选设备
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                val errorText = state.scanErrorText
                if (errorText != null) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = onBack,
                        enabled = !state.isSubmittingScan,
                    ) {
                        Text(stringResource(R.string.add_cancel))
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onConfirmScan,
                        enabled = state.canSubmitScan,
                    ) {
                        if (state.isSubmittingScan) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = LocalContentColor.current,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.add_confirm))
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanActionRow(
    state: AddDeviceUiState,
    onScan: () -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
) {
    val busy = state.isScanning || state.isSubmittingScan
    val hasRows = state.discovered.isNotEmpty()

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onScan, enabled = !busy) {
                if (state.isScanning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = LocalContentColor.current,
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                } else {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    stringResource(
                        if (state.scanAttempted) R.string.add_scan_rescan else R.string.add_scan_start
                    )
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onSelectAll, enabled = hasRows && !busy) {
                Text(stringResource(R.string.add_select_all))
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onClearSelection, enabled = hasRows && !busy) {
                Text(stringResource(R.string.add_clear_all))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = state.scanStatusText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 扫描到的一台设备：勾选 + 型号 / 来源 / 序列号 / MAC / 端口 + 访问码（拓竹）+ MAC 手填（缺失时）。 */
@Composable
private fun DiscoveredDeviceCard(
    row: DiscoveredDeviceUiModel,
    enabled: Boolean,
    onToggle: () -> Unit,
    onAccessCodeChange: (String) -> Unit,
    onMacChange: (String) -> Unit,
) {
    val extended = LocalMonitorColors.current
    val scheme = MaterialTheme.colorScheme
    val brandLabel = stringResource(brandLabelRes(row.brand))
    val brandModel = if (row.model.isNullOrBlank()) brandLabel else "$brandLabel ${row.model}"
    val sourceLabel = stringResource(sourceLabelRes(row.source))
    val statusContainer = if (row.alreadyAdded) extended.successContainer else scheme.surfaceContainerHighest
    val statusContent = if (row.alreadyAdded) extended.onSuccessContainer else scheme.onSurfaceVariant
    val selectDescription = stringResource(R.string.cd_select_device, row.displayIp)

    val manualMac = normalizeMac(row.manualMac)
    val manualMacValid = manualMac.isNotBlank() && isValidMac(manualMac)
    val showMacInput = row.manualMac.isNotBlank() || !row.hasMac

    MonitorCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
        ) {
            // 整行可勾选（Role.Checkbox）；Checkbox 只展示状态，避免双重点击目标。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = row.selected,
                        enabled = enabled,
                        role = Role.Checkbox,
                        onValueChange = { onToggle() },
                    ),
                verticalAlignment = Alignment.Top,
            ) {
                Checkbox(
                    checked = row.selected,
                    onCheckedChange = null,
                    enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = selectDescription },
                )
                Spacer(Modifier.width(4.dp))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = row.displayIp,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(8.dp))
                        PillBadge(
                            text = stringResource(
                                if (row.alreadyAdded) R.string.add_row_added else R.string.add_row_not_added
                            ),
                            containerColor = statusContainer,
                            contentColor = statusContent,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "$brandModel · $sourceLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    val infoParts = buildList {
                        if (!row.serial.isNullOrBlank()) {
                            add(stringResource(R.string.add_row_serial_inline, row.serial.orEmpty()))
                        }
                        if (row.hasMac && row.manualMac.isBlank()) {
                            add(stringResource(R.string.add_row_mac_inline, row.effectiveMac))
                        }
                        row.port?.let { add(stringResource(R.string.add_row_port_inline, it)) }
                    }
                    if (infoParts.isNotEmpty()) {
                        Text(
                            text = infoParts.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // MAC 缺失（或用户正在手填）：行内输入框，MAC 是设备主键。
            if (showMacInput) {
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = row.manualMac,
                    onValueChange = onMacChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp),
                    enabled = enabled,
                    singleLine = true,
                    label = { Text(stringResource(R.string.add_row_mac_label)) },
                    placeholder = { Text(stringResource(R.string.add_row_mac_placeholder)) },
                    supportingText = {
                        Text(
                            stringResource(
                                if (manualMacValid) R.string.add_row_mac_valid else R.string.add_row_mac_hint_missing
                            )
                        )
                    },
                    isError = manualMac.isNotBlank() && !manualMacValid,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        keyboardType = KeyboardType.Ascii,
                    ),
                )
            }

            // 访问码：拓竹需要；已添加的设备留空 = 不修改凭证。
            if (row.needsCredential) {
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = row.accessCode,
                    onValueChange = onAccessCodeChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp),
                    enabled = enabled,
                    singleLine = true,
                    label = { Text(stringResource(R.string.add_row_credential_label)) },
                    supportingText = {
                        Text(
                            stringResource(
                                when {
                                    row.pcMode && !row.alreadyAdded -> R.string.add_row_credential_hint_pc
                                    row.alreadyAdded -> R.string.add_row_credential_hint_added
                                    row.autoCodeMatched -> R.string.add_row_credential_hint_auto
                                    else -> R.string.add_row_credential_hint_manual
                                }
                            )
                        )
                    },
                    isError = row.requiresCredential && row.accessCode.isBlank() && row.selected,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            } else {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.add_row_no_credential),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

// ============================================================================
// 手动添加
// ============================================================================

private val MANUAL_BRANDS = listOf(Brands.BAMBU, Brands.CREALITY, Brands.SNAPMAKER)

@Composable
private fun ManualContent(
    state: AddDeviceUiState,
    pcMode: Boolean,
    onBrandChange: (String) -> Unit,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onMacChange: (String) -> Unit,
    onAccessCodeChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
    onTest: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val form = state.manual
    val busy = state.manualTesting || state.manualSubmitting
    val extended = LocalMonitorColors.current
    val scheme = MaterialTheme.colorScheme
    val manualMac = normalizeMac(form.mac)

    Column(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.add_manual_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            MonitorCard(contentPadding = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // 品牌
                    Column {
                        Text(
                            text = stringResource(R.string.add_manual_brand),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            MANUAL_BRANDS.forEachIndexed { index, brand ->
                                SegmentedButton(
                                    selected = form.brand == brand,
                                    onClick = { onBrandChange(brand) },
                                    enabled = !busy,
                                    shape = SegmentedButtonDefaults.itemShape(
                                        index = index,
                                        count = MANUAL_BRANDS.size,
                                    ),
                                    label = { Text(stringResource(brandLabelRes(brand))) },
                                )
                            }
                        }
                    }

                    // IP / 主机名
                    OutlinedTextField(
                        value = form.host,
                        onValueChange = onHostChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.add_manual_host)) },
                        placeholder = { Text(stringResource(R.string.add_manual_host_placeholder)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )

                    // 端口
                    OutlinedTextField(
                        value = form.port,
                        onValueChange = onPortChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.add_manual_port)) },
                        supportingText = { Text(stringResource(R.string.add_manual_port_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )

                    // MAC（可选；ARP 解析失败时必须手填）
                    OutlinedTextField(
                        value = form.mac,
                        onValueChange = onMacChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.add_manual_mac)) },
                        placeholder = { Text(stringResource(R.string.add_row_mac_placeholder)) },
                        supportingText = { Text(stringResource(R.string.add_manual_mac_hint)) },
                        isError = manualMac.isNotBlank() && !isValidMac(manualMac),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            keyboardType = KeyboardType.Ascii,
                        ),
                    )

                    // 访问码：仅拓竹需要
                    if (form.needsCredential) {
                        OutlinedTextField(
                            value = form.accessCode,
                            onValueChange = onAccessCodeChange,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(R.string.add_manual_access_code)) },
                            supportingText = {
                                Text(
                                    stringResource(
                                        if (pcMode) R.string.add_manual_access_code_hint_pc
                                        else R.string.add_manual_access_code_hint
                                    )
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.add_manual_no_credential),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // 显示名称（可选）
                    OutlinedTextField(
                        value = form.displayName,
                        onValueChange = onNameChange,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        label = { Text(stringResource(R.string.add_manual_name)) },
                        placeholder = { Text(stringResource(R.string.add_manual_name_placeholder)) },
                    )
                }
            }

            // 测试连接结果
            val testResult = state.manualTest
            if (testResult != null) {
                val container = if (testResult.ok) extended.successContainer else scheme.errorContainer
                val content = if (testResult.ok) extended.onSuccessContainer else scheme.onErrorContainer
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = container,
                    contentColor = content,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (testResult.ok) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = testResult.text,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // 底部操作栏：错误提示 + 测试连接 + 添加设备
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                val errorText = state.manualError
                if (errorText != null) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = onTest, enabled = !busy) {
                        if (state.manualTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = LocalContentColor.current,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            stringResource(
                                if (state.manualTesting) R.string.add_manual_testing else R.string.add_manual_test
                            )
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = onSubmit, enabled = !busy) {
                        if (state.manualSubmitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = LocalContentColor.current,
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(stringResource(R.string.add_confirm_manual))
                    }
                }
            }
        }
    }
}

// ============================================================================
// 辅助
// ============================================================================

@Composable
private fun ErrorBanner(text: String) {
    val extended = LocalMonitorColors.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = extended.danger,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
