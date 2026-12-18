package com.printmonitor.storage

import com.printmonitor.model.TaskHistoryStore
import com.printmonitor.model.TaskOutcome
import com.printmonitor.model.TaskRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.Locale

/**
 * 任务记录存储：`history.json`，一个 `TaskRecord` 数组，对应 C# 的 `JsonTaskHistoryStore`。
 *
 * - 文件结构：JSON 数组，元素字段为 camelCase（`deviceId`、`taskKey`、`fileName`、`startedAt`、
 *   `endedAt`、`outcome`、`progressPercent`、`layer`、`totalLayers`、`errorCode`、`inferred`），
 *   枚举写成文本，与 C# 版一致。
 * - 同 `deviceId + taskKey` 的记录会被覆盖（用于把"进行中"更新成"已完成"）：
 *   deviceId 大小写不敏感、taskKey 大小写敏感（对应 C# 的 `OrdinalIgnoreCase` + `Ordinal`）。
 * - 条数上限：每台设备最多 [MAX_PER_DEVICE] 条、全部设备合计最多 [MAX_TOTAL] 条；
 *   超出时丢弃最旧的（按 `startedAt`），与 C# 的 100 / 500 对应。
 * - 写入原子化（临时文件 + rename），全部文件 IO 在 [Dispatchers.IO] 上执行。
 * - 文件损坏时改名为 `history.json.bak` 并当空处理，不抛异常；读取 IO 失败当空但不备份。
 * - 设备主键或任务标识为空时抛 [IllegalArgumentException]。
 *
 * @param dir 数据目录：测试传临时目录，App 传 [StorageDirectories.defaultDirectory]。
 */
class JsonTaskHistoryStore(dir: File) : TaskHistoryStore {
    companion object {
        /** 每台设备最多保留的任务记录条数（对应 C# `MaxPerDevice = 100`）。 */
        const val MAX_PER_DEVICE = 100

        /** 全部设备合计最多保留的任务记录条数（对应 C# `MaxTotal = 500`）。 */
        const val MAX_TOTAL = 500
    }

    private val dataFile = File(dir, StorageDefaults.HISTORY_FILE_NAME)
    private val gate = Mutex()

    /** 实际使用的文件路径（测试与诊断用），对应 C# 的 `FilePath`。 */
    val filePath: String get() = dataFile.path

    override suspend fun getRecent(deviceId: String, maxCount: Int): List<TaskRecord> {
        require(deviceId.isNotBlank()) { "设备主键不能为空。" }
        if (maxCount <= 0) return emptyList()
        return gate.withLock {
            withContext(Dispatchers.IO) {
                loadCore()
                    .asSequence()
                    .filter { it.deviceId.equals(deviceId, ignoreCase = true) }
                    .sortedByDescending { it.startedAt }
                    .take(maxCount)
                    .toList()
            }
        }
    }

    override suspend fun getAllRecent(maxCount: Int): List<TaskRecord> {
        if (maxCount <= 0) return emptyList()
        return gate.withLock {
            withContext(Dispatchers.IO) {
                loadCore().sortedByDescending { it.startedAt }.take(maxCount)
            }
        }
    }

    override suspend fun appendOrUpdate(record: TaskRecord) {
        require(record.deviceId.isNotBlank()) { "设备主键不能为空。" }
        require(record.taskKey.isNotBlank()) { "任务标识不能为空。" }
        gate.withLock {
            withContext(Dispatchers.IO) {
                val records = loadCore().toMutableList()
                val index = records.indexOfFirst { isSameTask(it, record) }
                if (index >= 0) {
                    records[index] = record
                } else {
                    records.add(record)
                }
                val trimmed = trim(records)
                val json = StorageJson.encode(
                    ListSerializer(TaskRecordDto.serializer()),
                    trimmed.map { it.toDto() },
                )
                StorageDefaults.writeTextAtomic(dataFile, json)
            }
        }
    }

    /** 同一次任务：deviceId 大小写不敏感，taskKey 大小写敏感（与 C# `IsSameTask` 一致）。 */
    private fun isSameTask(a: TaskRecord, b: TaskRecord): Boolean =
        a.deviceId.equals(b.deviceId, ignoreCase = true) && a.taskKey == b.taskKey

    /**
     * 裁剪：先按设备各留最新的 [MAX_PER_DEVICE] 条（按 `startedAt` 倒序），
     * 再整体留最新的 [MAX_TOTAL] 条；与 C# `Trim` 的语义一致（稳定排序，同时间戳保持原顺序）。
     */
    private fun trim(records: List<TaskRecord>): List<TaskRecord> {
        val kept = records
            .groupBy { it.deviceId.lowercase(Locale.ROOT) }
            .values
            .flatMap { group -> group.sortedByDescending { it.startedAt }.take(MAX_PER_DEVICE) }
        return if (kept.size > MAX_TOTAL) {
            kept.sortedByDescending { it.startedAt }.take(MAX_TOTAL)
        } else {
            kept
        }
    }

    /**
     * 读整个列表；文件不存在/为空/读失败返回空列表；解析或字段映射失败则备份为 `.bak` 并返回空列表。
     * 调用方必须已在 [Dispatchers.IO] 上（由 [getRecent]/[getAllRecent]/[appendOrUpdate] 保证）。
     */
    private suspend fun loadCore(): List<TaskRecord> {
        val text = StorageDefaults.readTextOrNull(dataFile) ?: return emptyList()
        try {
            return StorageJson.decode(ListSerializer(TaskRecordDto.serializer()), text)
                .map { it.toModel() }
        } catch (e: Exception) {
            if (!e.isCorruptData()) throw e
            StorageDefaults.backupCorrupt(dataFile)
            return emptyList()
        }
    }
}

/**
 * C# `TaskRecord.StartedAt` 未赋值时是 `default(DateTimeOffset)` = `0001-01-01T00:00:00+00:00`；
 * Android 端 `startedAt` 是必填的 `Instant`，缺字段时沿用同一语义（UTC 公元 1 年），不凭空造一个"现在"。
 */
private const val CSHARP_DEFAULT_STARTED_AT = "0001-01-01T00:00:00Z"

/** `history.json` 的序列化模型；字段名/顺序与 C# `TaskRecord` 一致。 */
@Serializable
internal data class TaskRecordDto(
    val deviceId: String,
    val taskKey: String,
    val fileName: String? = null,
    val startedAt: String = CSHARP_DEFAULT_STARTED_AT,
    val endedAt: String? = null,
    val outcome: String = TaskOutcome.Running.name,
    val progressPercent: Double? = null,
    val layer: Int? = null,
    val totalLayers: Int? = null,
    val errorCode: String? = null,
    val inferred: Boolean = false,
)

internal fun TaskRecordDto.toModel(): TaskRecord = TaskRecord(
    deviceId = deviceId,
    taskKey = taskKey,
    fileName = fileName,
    startedAt = StorageJson.parseInstant(startedAt),
    endedAt = StorageJson.parseInstantOrNull(endedAt),
    outcome = StorageJson.parseEnum<TaskOutcome>(outcome, "outcome"),
    progressPercent = progressPercent,
    layer = layer,
    totalLayers = totalLayers,
    errorCode = errorCode,
    inferred = inferred,
)

internal fun TaskRecord.toDto(): TaskRecordDto = TaskRecordDto(
    deviceId = deviceId,
    taskKey = taskKey,
    fileName = fileName,
    startedAt = StorageJson.formatInstant(startedAt),
    endedAt = endedAt?.let { StorageJson.formatInstant(it) },
    outcome = StorageJson.formatEnum(outcome),
    progressPercent = progressPercent,
    layer = layer,
    totalLayers = totalLayers,
    errorCode = errorCode,
    inferred = inferred,
)
