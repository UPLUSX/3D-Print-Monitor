package com.printmonitor.storage

import android.content.Context
import java.io.File

/**
 * Android 侧数据目录约定（对应 C# `StorageDefaults.DefaultDirectory`，只算路径、不读写文件）。
 *
 * C# 版把数据放在 `%APPDATA%\PrintMonitor\`；Android 上应用私有目录是 `context.filesDir`，
 * 因此统一放在 `filesDir/printmonitor/` 下，文件名与 C# 版一致：
 *
 * ```
 * filesDir/printmonitor/devices.json      // 设备清单
 * filesDir/printmonitor/state.json        // 上次任务状态（deviceId -> PersistedJobState）
 * filesDir/printmonitor/transitions.json  // 状态变化日志
 * filesDir/printmonitor/history.json      // 任务历史
 * filesDir/printmonitor/credentials.json  // 访问码密文（AES-GCM，仅密文，密钥在 Android Keystore）
 * ```
 *
 * 目录不会在构造时创建，而是在首次写入时按需创建；读取不存在的目录按空数据处理。
 * AppContainer 里统一用 [defaultDirectory] 取目录，再传给四个 JSON 存储。
 */
object StorageDirectories {
    /** 应用私有数据子目录名（对应 C# 的 `PrintMonitor` 子目录）。 */
    const val DATA_DIR_NAME = "printmonitor"

    /** 默认数据目录：`context.filesDir/printmonitor`。 */
    fun defaultDirectory(context: Context): File = File(context.filesDir, DATA_DIR_NAME)
}
