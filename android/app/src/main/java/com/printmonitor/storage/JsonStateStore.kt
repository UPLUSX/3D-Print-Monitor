package com.printmonitor.storage

import com.printmonitor.model.JobState
import com.printmonitor.model.PersistedJobState
import com.printmonitor.model.StateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.time.Instant

/**
 * 任务状态存储：`state.json`，`deviceId -> 上次任务状态` 的字典，对应 C# 的 `JsonStateStore`。
 *
 * - 文件结构：JSON 对象，键是设备主键，值是 `PersistedJobState` 的 camelCase 对象：
 *   `{"AA:BB:CC:DD:EE:FF": {"deviceId": "...", "state": "Printing", "jobKey": "...", "fileName": "...", "updatedAt": "..."}}`。
 * - 设备主键按大小写不敏感处理（与 C# 的 `OrdinalIgnoreCase` 字典一致）。
 * - 写入原子化（临时文件 + rename），全部文件 IO 在 [Dispatchers.IO] 上执行。
 * - 文件损坏时改名为 `state.json.bak` 并当空处理，不抛异常；读取 IO 失败当空但不备份。
 * - 设备主键为空时抛 [IllegalArgumentException]（读写路径均校验）。
 *
 * @param dir 数据目录：测试传临时目录，App 传 [StorageDirectories.defaultDirectory]。
 */
class JsonStateStore(dir: File) : StateStore {
    private val dataFile = File(dir, StorageDefaults.STATE_FILE_NAME)
    private val gate = Mutex()

    /** 实际使用的文件路径（测试与诊断用），对应 C# 的 `FilePath`。 */
    val filePath: String get() = dataFile.path

    override suspend fun get(deviceId: String): PersistedJobState? {
        require(deviceId.isNotBlank()) { "设备主键不能为空。" }
        return gate.withLock {
            withContext(Dispatchers.IO) {
                val map = loadCore()
                val key = map.keyIgnoreCase(deviceId) ?: return@withContext null
                map[key]
            }
        }
    }

    override suspend fun save(state: PersistedJobState) {
        require(state.deviceId.isNotBlank()) { "设备主键不能为空。" }
        gate.withLock {
            withContext(Dispatchers.IO) {
                val map = loadCore()
                map.putKeyIgnoreCase(state.deviceId, state)
                val dtos = map.mapValues { it.value.toDto() }
                val json = StorageJson.encode(
                    MapSerializer(String.serializer(), PersistedJobStateDto.serializer()),
                    dtos,
                )
                StorageDefaults.writeTextAtomic(dataFile, json)
            }
        }
    }

    /**
     * 读整个字典；文件不存在/为空/读失败返回空 map；解析或字段映射失败则备份为 `.bak` 并返回空 map。
     * 调用方必须已在 [Dispatchers.IO] 上（由 [get]/[save] 保证）。
     */
    private suspend fun loadCore(): LinkedHashMap<String, PersistedJobState> {
        val empty = LinkedHashMap<String, PersistedJobState>()
        val text = StorageDefaults.readTextOrNull(dataFile) ?: return empty
        try {
            val decoded = StorageJson.decode(
                MapSerializer(String.serializer(), PersistedJobStateDto.serializer()),
                text,
            )
            val map = LinkedHashMap<String, PersistedJobState>()
            for ((key, dto) in decoded) {
                map.putKeyIgnoreCase(key, dto.toModel())
            }
            return map
        } catch (e: Exception) {
            if (!e.isCorruptData()) throw e
            StorageDefaults.backupCorrupt(dataFile)
            return empty
        }
    }
}

/** `state.json` 中单个设备的状态对象；字段名/顺序与 C# `PersistedJobState` 一致。 */
@Serializable
internal data class PersistedJobStateDto(
    val deviceId: String,
    val state: String = JobState.Unknown.name,
    val jobKey: String? = null,
    val fileName: String? = null,
    /** 字段缺失时 C# 默认取当前时间；沿用同一语义。 */
    val updatedAt: String? = null,
)

internal fun PersistedJobStateDto.toModel(): PersistedJobState = PersistedJobState(
    deviceId = deviceId,
    state = StorageJson.parseEnum<JobState>(state, "state"),
    jobKey = jobKey,
    fileName = fileName,
    updatedAt = StorageJson.parseInstantOrNull(updatedAt) ?: Instant.now(),
)

internal fun PersistedJobState.toDto(): PersistedJobStateDto = PersistedJobStateDto(
    deviceId = deviceId,
    state = StorageJson.formatEnum(state),
    jobKey = jobKey,
    fileName = fileName,
    updatedAt = StorageJson.formatInstant(updatedAt),
)
