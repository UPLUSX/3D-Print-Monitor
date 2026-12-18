package com.printmonitor.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * 存储层公共约定：文件名、损坏备份与原子写入，对应 C# 的 `PrintMonitor.Storage.StorageDefaults`。
 *
 * 与 C# 版的对应关系：
 * - C# 默认数据目录是 `%APPDATA%\PrintMonitor`；Android 上由 [StorageDirectories.defaultDirectory]
 *   返回 `filesDir/printmonitor`（应用私有目录，无需存储权限）。
 * - 原子写入与 C# 一致：先完整写入同目录下的临时文件并 `fsync`，再原子 rename 覆盖目标。
 *   中途崩溃/失败时目标文件要么是旧内容、要么是新内容，不会出现半截文件；失败会清理临时文件。
 * - 损坏文件改名成 `xxx.bak`（覆盖旧备份），备份失败不抛异常。
 *
 * 所有文件 IO 都在 [Dispatchers.IO] 上执行：调用方直接 `suspend` 调用这些函数即可，不会阻塞主线程。
 */
object StorageDefaults {
    /** 设备清单文件名（对应 C# `devices.json`）。 */
    const val DEVICES_FILE_NAME = "devices.json"

    /** 上次任务状态文件名（对应 C# `state.json`）。 */
    const val STATE_FILE_NAME = "state.json"

    /** 状态变化日志文件名（对应 C# `transitions.json`）。 */
    const val TRANSITIONS_FILE_NAME = "transitions.json"

    /** 任务历史文件名（对应 C# `history.json`）。 */
    const val HISTORY_FILE_NAME = "history.json"

    /** 凭证密文文件名（C# 为 `credentials.bin`；Android 版是带密文的 JSON 封装，见 KeystoreCredentialStore）。 */
    const val CREDENTIALS_FILE_NAME = "credentials.json"

    /** 损坏文件备份后缀；`devices.json` -> `devices.json.bak`。 */
    const val CORRUPT_BACKUP_SUFFIX = ".bak"

    /**
     * 取目录并确保存在（对应 C# `EnsureDirectory`）。
     * 目录已存在时直接返回；创建失败（如路径被同名文件占用）抛 [IOException]。
     */
    fun ensureDirectory(directory: File): File {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建数据目录：${directory.absolutePath}")
        }
        return directory
    }

    /**
     * 把损坏的文件改名成 `xxx.bak`（已存在则覆盖），对应 C# `BackupCorrupt`。
     * 失败不抛异常：调用方会返回空数据，不能让备份失败影响主流程。
     */
    fun backupCorrupt(path: File) {
        try {
            if (!path.exists()) return
            val backup = File(path.path + CORRUPT_BACKUP_SUFFIX)
            Files.move(path.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            // 备份失败不影响主流程：调用方会返回空数据。
        }
    }

    /**
     * 读取 UTF-8 文本（对应 C# `File.ReadAllTextAsync`）。
     *
     * - 文件不存在、内容为空/纯空白、读取失败（IO/权限）都返回 `null`；
     * - 读取失败**不备份**、不抛异常：与 C# 一致，避免把被占用/无权限的文件误当损坏删掉。
     *
     * 解析失败（JSON 损坏）由调用方处理后调用 [backupCorrupt]，不要和读取失败混为一谈。
     */
    suspend fun readTextOrNull(path: File): String? = withContext(Dispatchers.IO) {
        try {
            if (!path.isFile) return@withContext null
            val text = path.readText(Charsets.UTF_8)
            // C# `string.IsNullOrWhiteSpace` 视为空文件。
            if (text.isBlank()) null else text
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** 原子写入 UTF-8 文本（无 BOM），对应 C# `WriteAllTextAtomicAsync`。 */
    suspend fun writeTextAtomic(path: File, content: String) {
        writeBytesAtomic(path, content.toByteArray(Charsets.UTF_8))
    }

    /**
     * 原子写入字节，对应 C# `WriteAllBytesAtomicAsync`：
     * 同目录临时文件 -> 写入并 `fd.sync()` -> 原子 rename 覆盖目标；失败时清理临时文件后原样抛出。
     */
    suspend fun writeBytesAtomic(path: File, content: ByteArray) {
        withContext(Dispatchers.IO) {
            val target = path.absoluteFile
            val dir = target.parentFile ?: throw IOException("无效的文件路径：${path.path}")
            ensureDirectory(dir)

            // 临时文件与目标同目录，保证 rename 在同一文件系统内、具备原子性。
            val tmp = File(dir, target.name + "." + UUID.randomUUID().toString().replace("-", "") + ".tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(content)
                    out.flush()
                    // 刷盘后再 rename：掉电/崩溃时要么是完整旧文件，要么是完整新文件。
                    out.fd.sync()
                }
                moveReplacing(tmp, target)
            } catch (t: Throwable) {
                try {
                    if (tmp.exists()) tmp.delete()
                } catch (_: Exception) {
                    // 清理临时文件失败无所谓。
                }
                throw t
            }
        }
    }

    /**
     * 用 rename 覆盖目标。
     * [StandardCopyOption.ATOMIC_MOVE] 在个别文件系统/实现上可能不支持，退回普通替换（仍优先保证不产生半截文件）。
     */
    private fun moveReplacing(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** 大小写不敏感地写入：已存在仅大小写不同的键时，移除旧键再写入新键（对应 C# 的 `OrdinalIgnoreCase` 字典）。 */
internal fun <V> MutableMap<String, V>.putKeyIgnoreCase(key: String, value: V) {
    val existing = keys.firstOrNull { it.equals(key, ignoreCase = true) }
    if (existing != null && existing != key) {
        remove(existing)
    }
    put(key, value)
}

/** 返回与 [key] 大小写不敏感匹配的实际键；找不到返回 `null`。 */
internal fun <V> Map<String, V>.keyIgnoreCase(key: String): String? =
    keys.firstOrNull { it.equals(key, ignoreCase = true) }
