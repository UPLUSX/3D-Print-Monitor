package com.printmonitor.storage

import com.printmonitor.model.JobState
import com.printmonitor.model.StateTransition
import com.printmonitor.model.StateTransitionLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.time.Instant
import java.util.Locale

/**
 * 状态变化日志：`transitions.json`，一个 `StateTransition` 数组，只追加，对应 C# 的 `JsonStateTransitionLog`。
 *
 * - 文件结构：JSON 数组，元素字段为 camelCase（`deviceId`、`fromState`、`toState`、`at`、
 *   `previousStateSeconds`、`fileName`），枚举写成文本，与 C# 版一致。
 * - 条数上限：每台设备最多 [MAX_PER_DEVICE] 条、全部设备合计最多 [MAX_TOTAL] 条；
 *   超出时丢弃最旧的（按 `at`），与 C# `StorageDefaults` 的 300 / 2000 对应。
 * - 写入原子化（临时文件 + rename），全部文件 IO 在 [Dispatchers.IO] 上执行。
 * - 文件损坏时改名为 `transitions.json.bak` 并当空处理，不抛异常；读取 IO 失败当空但不备份。
 * - 设备主键为空时抛 [IllegalArgumentException]（读写路径均校验）。
 *
 * @param dir 数据目录：测试传临时目录，App 传 [StorageDirectories.defaultDirectory]。
 */
class JsonStateTransitionLog(dir: File) : StateTransitionLog {
    companion object {
        /** 每台设备最多保留的状态变化条数（对应 C# `MaxPerDevice = 300`）。 */
        const val MAX_PER_DEVICE = 300

        /** 全部设备合计最多保留的状态变化条数（对应 C# `MaxTotal = 2000`）。 */
        const val MAX_TOTAL = 2000
    }

    private val dataFile = File(dir, StorageDefaults.TRANSITIONS_FILE_NAME)
    private val gate = Mutex()

    /** 实际使用的文件路径（测试与诊断用），对应 C# 的 `FilePath`。 */
    val filePath: String get() = dataFile.path

    override suspend fun append(transition: StateTransition) {
        require(transition.deviceId.isNotBlank()) { "设备主键不能为空。" }
        gate.withLock {
            withContext(Dispatchers.IO) {
                val records = loadCore().toMutableList()
                records.add(transition)
                val trimmed = trim(records)
                val json = StorageJson.encode(
                    ListSerializer(StateTransitionDto.serializer()),
                    trimmed.map { it.toDto() },
                )
                StorageDefaults.writeTextAtomic(dataFile, json)
            }
        }
    }

    override suspend fun getRecent(deviceId: String, maxCount: Int): List<StateTransition> {
        require(deviceId.isNotBlank()) { "设备主键不能为空。" }
        if (maxCount <= 0) return emptyList()
        return gate.withLock {
            withContext(Dispatchers.IO) {
                loadCore()
                    .asSequence()
                    .filter { it.deviceId.equals(deviceId, ignoreCase = true) }
                    .sortedByDescending { it.at }
                    .take(maxCount)
                    .toList()
            }
        }
    }

    /**
     * 裁剪：先按设备各留最新的 [MAX_PER_DEVICE] 条（按 `at` 倒序），
     * 再整体留最新的 [MAX_TOTAL] 条；与 C# `Trim` 的语义一致（稳定排序，同时间戳保持原顺序）。
     */
    private fun trim(records: List<StateTransition>): List<StateTransition> {
        val kept = records
            .groupBy { it.deviceId.lowercase(Locale.ROOT) }
            .values
            .flatMap { group -> group.sortedByDescending { it.at }.take(MAX_PER_DEVICE) }
        return if (kept.size > MAX_TOTAL) {
            kept.sortedByDescending { it.at }.take(MAX_TOTAL)
        } else {
            kept
        }
    }

    /**
     * 读整个列表；文件不存在/为空/读失败返回空列表；解析或字段映射失败则备份为 `.bak` 并返回空列表。
     * 调用方必须已在 [Dispatchers.IO] 上（由 [append]/[getRecent] 保证）。
     */
    private suspend fun loadCore(): List<StateTransition> {
        val text = StorageDefaults.readTextOrNull(dataFile) ?: return emptyList()
        try {
            return StorageJson.decode(ListSerializer(StateTransitionDto.serializer()), text)
                .map { it.toModel() }
        } catch (e: Exception) {
            if (!e.isCorruptData()) throw e
            StorageDefaults.backupCorrupt(dataFile)
            return emptyList()
        }
    }
}

/**
 * `transitions.json` 的序列化模型；字段名/顺序与 C# `StateTransition` 一致。
 * `fromState` 缺省为 `"Unknown"`，`toState` 为必填（对应 C# `required`）；`at` 缺省取当前时间。
 */
@Serializable
internal data class StateTransitionDto(
    val deviceId: String,
    val fromState: String = JobState.Unknown.name,
    val toState: String,
    val at: String? = null,
    val previousStateSeconds: Double? = null,
    val fileName: String? = null,
)

internal fun StateTransitionDto.toModel(): StateTransition = StateTransition(
    deviceId = deviceId,
    fromState = StorageJson.parseEnum<JobState>(fromState, "fromState"),
    toState = StorageJson.parseEnum<JobState>(toState, "toState"),
    at = StorageJson.parseInstantOrNull(at) ?: Instant.now(),
    previousStateSeconds = previousStateSeconds,
    fileName = fileName,
)

internal fun StateTransition.toDto(): StateTransitionDto = StateTransitionDto(
    deviceId = deviceId,
    fromState = StorageJson.formatEnum(fromState),
    toState = StorageJson.formatEnum(toState),
    at = StorageJson.formatInstant(at),
    previousStateSeconds = previousStateSeconds,
    fileName = fileName,
)
