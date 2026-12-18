package com.printmonitor.storage

import com.printmonitor.model.Device
import com.printmonitor.model.DeviceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.Locale

/**
 * 设备清单存储：`devices.json`，对应 C# 的 `JsonDeviceRegistry`。
 *
 * - 文件内容是一个设备数组，字段为 camelCase（`id`、`brand`、`model`、`serial`、`hostname`、
 *   `displayName`、`host`、`port`、`enabled`、`notes`），与 C# 版一致；不含任何凭证。
 * - 写入原子化（临时文件 + rename），全部文件 IO 在 [Dispatchers.IO] 上执行。
 * - 文件损坏（JSON 解析失败、字段类型不对、缺必填字段）时改名为 `devices.json.bak` 并返回空列表，不抛异常。
 * - 读取 IO 失败（文件被占用、无权限）时返回空列表但**不备份**，避免误删数据。
 * - 保存前校验：主键不能为空，主键不能重复（大小写不敏感，与 C# 的 `OrdinalIgnoreCase` 一致）。
 *
 * @param dir 数据目录（对应 C# 构造函数的 `dataDirectory`）：测试传临时目录；
 *   App 传 [StorageDirectories.defaultDirectory]。目录不存在时在首次写入时创建。
 */
class JsonDeviceRegistry(dir: File) : DeviceRegistry {
    private val dataFile = File(dir, StorageDefaults.DEVICES_FILE_NAME)
    private val gate = Mutex()

    /** 实际使用的文件路径（测试与诊断用），对应 C# 的 `FilePath`。 */
    val filePath: String get() = dataFile.path

    override suspend fun load(): List<Device> = gate.withLock {
        withContext(Dispatchers.IO) {
            val text = StorageDefaults.readTextOrNull(dataFile) ?: return@withContext emptyList<Device>()
            try {
                val dtos = StorageJson.decode(ListSerializer(DeviceDto.serializer()), text)
                dtos.map { it.toModel() }
            } catch (e: Exception) {
                if (!e.isCorruptData()) throw e
                StorageDefaults.backupCorrupt(dataFile)
                emptyList()
            }
        }
    }

    override suspend fun save(devices: List<Device>) {
        // 先做快照 + 校验，再碰文件：校验失败时既不创建目录也不覆盖旧数据（与 C# 行为一致）。
        val snapshot = devices.toList()
        val seen = HashSet<String>()
        for (device in snapshot) {
            if (device.id.isBlank()) {
                throw IllegalArgumentException("设备清单里存在主键为空的设备。")
            }
            if (!seen.add(device.id.lowercase(Locale.ROOT))) {
                throw IllegalArgumentException("设备清单里存在重复主键：${device.id}。")
            }
        }

        val json = StorageJson.encode(ListSerializer(DeviceDto.serializer()), snapshot.map { it.toDto() })
        gate.withLock {
            withContext(Dispatchers.IO) {
                StorageDefaults.writeTextAtomic(dataFile, json)
            }
        }
    }
}

/** `devices.json` 的序列化模型：字段名/顺序与 C# `Device` 的 camelCase 输出一一对应。 */
@Serializable
internal data class DeviceDto(
    val id: String,
    val brand: String,
    val model: String? = null,
    val serial: String? = null,
    val hostname: String? = null,
    val displayName: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val enabled: Boolean = true,
    val notes: String? = null,
)

internal fun DeviceDto.toModel(): Device = Device(
    id = id,
    brand = brand,
    model = model,
    serial = serial,
    hostname = hostname,
    displayName = displayName,
    host = host,
    port = port,
    enabled = enabled,
    notes = notes,
)

internal fun Device.toDto(): DeviceDto = DeviceDto(
    id = id,
    brand = brand,
    model = model,
    serial = serial,
    hostname = hostname,
    displayName = displayName,
    host = host,
    port = port,
    enabled = enabled,
    notes = notes,
)
