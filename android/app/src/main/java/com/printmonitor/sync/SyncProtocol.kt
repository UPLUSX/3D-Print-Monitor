// 局域网同步协议 v1 的报文模型与解析（与 docs/lan-sync-protocol.md 一一对应，不得改字段名/路径/状态码）。
//
// 本文件只包含纯 Kotlin 逻辑（DTO、JSON 编解码、WebSocket 事件解析、时间/URL 工具），
// 不依赖 Android，便于 JVM 单元测试直接覆盖。
package com.printmonitor.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** 协议常量：路径、端口、状态码、心跳与退避参数（见协议 §1/§2/§6/§8）。 */
object SyncProtocol {
    const val VERSION = 1

    /** PC 同步服务默认端口（§1；PC 设置里可改）。 */
    const val DEFAULT_PORT = 8765

    // —— HTTP 路径（§2/§3/§4/§5） ——
    const val PAIR_PATH = "/pair"
    const val SNAPSHOT_PATH = "/snapshot"
    const val ALERTS_SYNC_PATH = "/alerts/sync"

    // —— WebSocket（§6） ——
    const val WS_PATH = "/ws"
    const val WS_CLOSE_UNAUTHORIZED = 4001
    const val PING_INTERVAL_MS = 20_000L
    const val PONG_TIMEOUT_MS = 20_000L
    const val NO_PONG_TIMEOUT_MS = 60_000L
    const val MAX_RECONNECT_BACKOFF_MS = 30_000L

    /** 配对 HTTP 调用的超时：PC 端用户 60 秒内未确认会回 408，客户端多等一点余量。 */
    const val PAIR_CALL_TIMEOUT_MS = 75_000L

    /** 快照 / ack / 补交的 HTTP 调用超时。 */
    const val DEFAULT_CALL_TIMEOUT_MS = 15_000L

    // —— 已读来源（§4/§6） ——
    const val ACK_SOURCE_ANDROID = "android"
    const val ACK_SOURCE_PC = "pc"

    // —— 警报 kind（§3） ——
    const val ALERT_KIND_OFFLINE = "Offline"
    const val ALERT_KIND_FAILED = "Failed"
    const val ALERT_KIND_CANCELLED = "Cancelled"
    const val ALERT_KIND_RECOVERED = "Recovered"

    /** `POST /alerts/{alertId}/ack`（§4）。alertId 只作为单个路径段并做百分号编码。 */
    fun ackPath(alertId: String): String = "/alerts/${encodePathSegment(alertId)}/ack"

    /** 组装 `http://<pc-ip>:<port><path>`；token 永远只放在 Authorization 头，不进 URL。 */
    fun httpUrl(host: String, port: Int, path: String): String = "http://${host.trim()}:$port$path"

    /** 组装 `ws://<pc-ip>:<port>/ws`；token 只在首帧 auth 里，不进 URL。 */
    fun webSocketUrl(host: String, port: Int): String = "ws://${host.trim()}:$port$WS_PATH"

    fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

/** 同步层 JSON 配置：宽容未知字段（PC 后续加字段不崩）、可空字段回落到默认值。 */
val SyncJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = false
    explicitNulls = false
}

/** ISO-8601 UTC 时间工具：一律秒精度带 Z（如 `2026-12-15T12:00:00Z`）。 */
object SyncTime {
    private val ISO_SECONDS: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT

    fun format(instant: Instant): String = ISO_SECONDS.format(instant.truncatedTo(ChronoUnit.SECONDS))

    fun parse(text: String?): Instant? {
        if (text.isNullOrBlank()) return null
        return try {
            Instant.parse(text.trim())
        } catch (_: Exception) {
            null
        }
    }
}

// ============================================================================
// §2 配对
// ============================================================================

@Serializable
data class PairRequest(
    val deviceName: String,
    val deviceId: String,
    val appVersion: String? = null,
)

@Serializable
data class PairResponse(
    val token: String = "",
    val pcName: String = "",
    val protocolVersion: Int = 1,
)

// ============================================================================
// §3 快照
// ============================================================================

@Serializable
data class DeviceDto(
    val id: String = "",
    val brand: String = "",
    val displayName: String? = null,
    val host: String? = null,
    val port: Int? = null,
    val serial: String? = null,
    val enabled: Boolean = true,
    val state: String = "Unknown",
    val progressPercent: Double? = null,
    val remainingMinutes: Int? = null,
    val fileName: String? = null,
    val layer: Int? = null,
    val totalLayers: Int? = null,
    val nozzleTemp: Double? = null,
    val bedTemp: Double? = null,
    val errorCode: String? = null,
    val updatedAt: String? = null,
)

@Serializable
data class AlertDto(
    val alertId: String = "",
    val deviceId: String? = null,
    val kind: String = SyncProtocol.ALERT_KIND_OFFLINE,
    val title: String = "",
    val detail: String = "",
    val createdAt: String? = null,
    val acknowledged: Boolean = false,
    val acknowledgedBy: String? = null,
    val acknowledgedAt: String? = null,
)

@Serializable
data class SnapshotDto(
    val protocolVersion: Int = 1,
    val generatedAt: String? = null,
    val devices: List<DeviceDto> = emptyList(),
    val accessCodes: Map<String, String> = emptyMap(),
    val alerts: List<AlertDto> = emptyList(),
)

fun AlertDto.isRecovered(): Boolean = kind.equals(SyncProtocol.ALERT_KIND_RECOVERED, ignoreCase = true)

// ============================================================================
// §4 已读 / §5 离线补交
// ============================================================================

@Serializable
data class AckRequest(
    // 注意：不能给默认值——SyncJson 关闭了 encodeDefaults，带默认值会在序列化时被省略，
    // 导致请求体缺 `source` 字段（协议 §4 要求必须带 `{"source":"android"}`）。
    val source: String,
)

@Serializable
data class AckResponse(
    val alertId: String = "",
    val acknowledged: Boolean = true,
    val acknowledgedBy: String? = null,
    val acknowledgedAt: String? = null,
)

@Serializable
data class AckedAlertDto(
    val alertId: String,
    val ackedAt: String,
)

@Serializable
data class AlertSyncRequest(
    val acked: List<AckedAlertDto> = emptyList(),
)

@Serializable
data class AlertSyncResponse(
    val applied: List<String> = emptyList(),
    val alreadyAcked: List<String> = emptyList(),
    val unknown: List<String> = emptyList(),
)

// ============================================================================
// §6 WebSocket 帧
// ============================================================================

/** 客户端 → 服务端首帧鉴权（token 只出现在这里，不进 URL、不进日志）。 */
fun authFrame(token: String): String = buildJsonObject {
    put("type", "auth")
    put("token", token)
}.toString()

/** 客户端 → 服务端心跳（每 20 秒）。 */
fun pingFrame(): String = """{"type":"ping"}"""

/** 服务端 → 客户端事件（§6 + 与 PC 端对齐后补充的鉴权后快照/访问码帧）。 */
sealed interface PcWsEvent {
    /** 鉴权通过后服务端推送的完整快照（字段与 GET /snapshot 一致，只发给已鉴权连接）。 */
    data class Snapshot(val snapshot: SnapshotDto) : PcWsEvent

    data class DeviceState(val device: DeviceDto) : PcWsEvent

    data class AlertRaised(val alert: AlertDto) : PcWsEvent

    data class AlertAcked(
        val alertId: String,
        val acknowledgedBy: String?,
        val acknowledgedAt: String?,
    ) : PcWsEvent

    data class DeviceRemoved(val deviceId: String) : PcWsEvent

    /** 访问码变化时 PC 补推的全量映射（只出现在已鉴权通道；绝不写日志）。 */
    data class AccessCodes(val accessCodes: Map<String, String>) : PcWsEvent

    data object PcShutdown : PcWsEvent

    data object Pong : PcWsEvent

    /** 未知事件：忽略，不崩溃，不记录原始报文（可能含敏感字段）。 */
    data class Unknown(val type: String?) : PcWsEvent
}

/** 解析服务端 WebSocket 文本帧。解析失败返回 [PcWsEvent.Unknown]（不带原始报文，避免敏感信息进日志）。 */
fun parseWsEvent(text: String, json: Json = SyncJson): PcWsEvent {
    return try {
        val obj = json.parseToJsonElement(text) as? JsonObject ?: return PcWsEvent.Unknown(null)
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        when (type) {
            "snapshot" -> PcWsEvent.Snapshot(json.decodeFromJsonElement(SnapshotDto.serializer(), obj))

            "device.state" -> {
                val device = obj["device"] ?: return PcWsEvent.Unknown(type)
                PcWsEvent.DeviceState(json.decodeFromJsonElement(DeviceDto.serializer(), device))
            }

            "alert.raised" -> {
                val alert = obj["alert"] ?: return PcWsEvent.Unknown(type)
                PcWsEvent.AlertRaised(json.decodeFromJsonElement(AlertDto.serializer(), alert))
            }

            "alert.acked" -> {
                val alertId = (obj["alertId"] as? JsonPrimitive)?.contentOrNull
                    ?: return PcWsEvent.Unknown(type)
                PcWsEvent.AlertAcked(
                    alertId = alertId,
                    acknowledgedBy = (obj["acknowledgedBy"] as? JsonPrimitive)?.contentOrNull,
                    acknowledgedAt = (obj["acknowledgedAt"] as? JsonPrimitive)?.contentOrNull,
                )
            }

            "device.removed" -> {
                val deviceId = (obj["deviceId"] as? JsonPrimitive)?.contentOrNull
                    ?: return PcWsEvent.Unknown(type)
                PcWsEvent.DeviceRemoved(deviceId)
            }

            "accessCodes" -> {
                val codes = obj["accessCodes"] as? JsonObject ?: return PcWsEvent.Unknown(type)
                val map = LinkedHashMap<String, String>()
                for ((key, value) in codes) {
                    val code = (value as? JsonPrimitive)?.contentOrNull
                    if (code != null) map[key] = code
                }
                PcWsEvent.AccessCodes(map)
            }

            "pc.shutdown" -> PcWsEvent.PcShutdown

            "pong" -> PcWsEvent.Pong

            else -> PcWsEvent.Unknown(type)
        }
    } catch (_: Exception) {
        PcWsEvent.Unknown(null)
    }
}
