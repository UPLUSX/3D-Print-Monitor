package com.printmonitor.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.printmonitor.R
import com.printmonitor.ui.viewmodel.TestAlertUi

/** 设备名称最大长度（与 Windows 版 RenameDeviceDialog 的 MaxLength=40 一致）。 */
const val MAX_DEVICE_NAME_LENGTH = 40

/** 重命名设备对话框：预填当前名，校验非空与长度；不修改凭证。 */
@Composable
fun RenameDeviceDialog(
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(currentName) }
    var error by remember { mutableStateOf<String?>(null) }

    val emptyError = stringResource(R.string.rename_empty_error)
    val tooLongError = stringResource(R.string.rename_too_long_error, MAX_DEVICE_NAME_LENGTH)
    val errorMessage = error

    val confirm = {
        val trimmed = name.trim()
        when {
            trimmed.isEmpty() -> error = emptyError
            trimmed.length > MAX_DEVICE_NAME_LENGTH -> error = tooLongError
            else -> {
                error = null
                onConfirm(trimmed)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.rename_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { value ->
                        // 允许略微超出上限以便显示校验错误；极端粘贴长度直接截断。
                        if (value.length <= MAX_DEVICE_NAME_LENGTH + 20) {
                            name = value
                            error = null
                        }
                    },
                    label = { Text(stringResource(R.string.rename_label)) },
                    singleLine = true,
                    isError = errorMessage != null,
                    supportingText = if (errorMessage != null) {
                        { Text(errorMessage) }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = confirm) {
                Text(stringResource(R.string.rename_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.rename_cancel))
            }
        },
    )
}

/**
 * 删除设备确认框：说明会移除监控与访问码、不可撤销；正在打印时追加提醒。
 * 确认按钮用错误色，符合危险操作规范。
 */
@Composable
fun DeleteDeviceDialog(
    deviceName: String,
    isPrinting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val base = stringResource(R.string.delete_message, deviceName)
    val extra = if (isPrinting) stringResource(R.string.delete_message_busy_extra) else ""

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text(stringResource(R.string.delete_title)) },
        text = {
            Text(
                text = base + extra,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(stringResource(R.string.delete_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.delete_cancel))
            }
        },
    )
}

/**
 * 测试提醒的应用内弹窗：展示提醒正文与当前提示音设置说明；
 * 点「知道了」关闭（系统通知与提示音由 NotifierImpl 处理，循环停止也由其负责）。
 */
@Composable
fun TestAlertDialog(
    alert: TestAlertUi,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Notifications,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(alert.title) },
        text = {
            Column {
                Text(
                    text = alert.body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = alert.hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.test_alert_confirm))
            }
        },
    )
}
