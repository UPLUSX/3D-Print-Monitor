// §5 离线已读补交的本地队列：离线（或 ack 请求失败）时本地先标记已读并入队，
// 重连后通过 `POST /alerts/sync` 批量补交。
//
// 队列会落盘（`filesDir/printmonitor/sync_pending_acks.json`），进程被杀后重连仍能补交；
// 内容只有 alertId 与 ackedAt（本地确认时间），不含访问码 / 令牌等敏感信息。
package com.printmonitor.sync

import com.printmonitor.storage.StorageDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant

/** 一条待补交的已读记录（§5：`{ "alertId": "...", "ackedAt": "..." }`）。 */
data class PendingAck(
    val alertId: String,
    val ackedAt: Instant = Instant.now(),
)

/** 待补交队列存储接口（真实实现 [JsonPendingAckStore]；测试可用 [InMemoryPendingAckStore]）。 */
interface PendingAckStore {
    suspend fun load(): List<PendingAck>

    suspend fun save(items: List<PendingAck>)
}

/** 内存实现（测试 / 预览用）。 */
class InMemoryPendingAckStore(initial: List<PendingAck> = emptyList()) : PendingAckStore {
    private var items: List<PendingAck> = initial.toList()

    override suspend fun load(): List<PendingAck> = items

    override suspend fun save(items: List<PendingAck>) {
        this.items = items.toList()
    }
}

/**
 * JSON 文件实现：`{ "version": 1, "acked": [ { "alertId": "...", "ackedAt": "2026-12-15T11:59:00Z" } ] }`。
 * 读取失败 / 损坏 / 版本不认识时按空队列处理并备份成 `.bak`，不抛异常、不记录内容。
 */
class JsonPendingAckStore(private val file: File) : PendingAckStore {

    override suspend fun load(): List<PendingAck> {
        val text = StorageDefaults.readTextOrNull(file) ?: return emptyList()
        return try {
            val dto = SyncJson.decodeFromString(AckQueueFileDto.serializer(), text)
            if (dto.version != QUEUE_FORMAT_VERSION) {
                throw IllegalArgumentException("不支持的离线已读队列版本。")
            }
            val byId = LinkedHashMap<String, PendingAck>()
            for (item in dto.acked) {
                if (item.alertId.isBlank()) continue
                val at = SyncTime.parse(item.ackedAt) ?: continue
                val existing = byId[item.alertId]
                // 同一 alertId 重复入队时保留更早的确认时间（§5 取较早者）。
                if (existing == null || at.isBefore(existing.ackedAt)) {
                    byId[item.alertId] = PendingAck(item.alertId, at)
                }
            }
            byId.values.toList()
        } catch (_: Exception) {
            StorageDefaults.backupCorrupt(file)
            emptyList()
        }
    }

    override suspend fun save(items: List<PendingAck>) {
        val dto = AckQueueFileDto(
            version = QUEUE_FORMAT_VERSION,
            acked = items.map { AckedAlertDto(alertId = it.alertId, ackedAt = SyncTime.format(it.ackedAt)) },
        )
        withContext(Dispatchers.IO) {
            StorageDefaults.writeTextAtomic(file, SyncJson.encodeToString(AckQueueFileDto.serializer(), dto))
        }
    }

    private companion object {
        const val QUEUE_FORMAT_VERSION = 1
    }
}

@Serializable
internal data class AckQueueFileDto(
    val version: Int = 1,
    val acked: List<AckedAlertDto> = emptyList(),
)
