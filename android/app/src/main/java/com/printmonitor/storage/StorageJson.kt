package com.printmonitor.storage

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * 存储层公共 JSON 约定，对应 C# 各存储里重复的 `JsonSerializerOptions`：
 *
 * - 字段名 camelCase（由各 DTO 的属性名保证，与 C# `PropertyNamingPolicy = CamelCase` 一致）；
 * - 枚举写成文本（如 `"Finished"`，与 C# `JsonStringEnumConverter` 一致），由 `parseEnum`/`formatEnum` 转换；
 * - 缩进两空格、UTF-8 无 BOM（对应 C# `WriteIndented = true`，默认 2 空格）；
 * - 容忍注释与尾随逗号、忽略未知字段（对应 C# `ReadCommentHandling.Skip` / `AllowTrailingCommas` / 未知属性忽略）；
 * - 时间统一写成 ISO-8601 字符串：Kotlin 侧用 UTC 瞬时（`Instant.toString()`，如 `2026-01-01T04:00:00Z`），
 *   读取时兼容 C# `DateTimeOffset` 的带偏移格式（如 `2026-01-01T12:00:00+08:00`）；
 * - null 字段照常写出（对应 C# 默认序列化行为），保证文件结构稳定、便于人工排查。
 *
 * DTO 是独立的 `@Serializable` 数据类，不直接序列化契约模型（`Models.kt` 是冻结文件，且
 * `java.time.Instant` 需要自定义字符串编解码）；由各存储内的 `toModel()`/`toDto()` 显式映射。
 */
internal object StorageJson {
    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
        isLenient = false
        allowComments = true
        allowTrailingComma = true
    }

    fun <T> encode(serializer: KSerializer<T>, value: T): String = json.encodeToString(serializer, value)

    fun <T> decode(serializer: KSerializer<T>, text: String): T = json.decodeFromString(serializer, text)

    /** 序列化时间：UTC ISO-8601 瞬时（C# `DateTimeOffset` 能直接解析带 `Z` 的格式）。 */
    fun formatInstant(instant: Instant): String = instant.toString()

    /** 解析可空时间：字段缺失（`null`）返回 `null`；字段存在但格式非法则抛 [IllegalArgumentException]（按损坏处理）。 */
    fun parseInstantOrNull(raw: String?): Instant? = if (raw == null) null else parseInstant(raw)

    /** 解析时间：先按 UTC 瞬时，再按带偏移的 ISO-8601（C# `DateTimeOffset` 的默认输出）兜底。 */
    fun parseInstant(raw: String): Instant {
        try {
            return Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            // C# DateTimeOffset 默认写本地偏移（如 +08:00），Instant.parse 不接受偏移，转用 OffsetDateTime 兜底。
        }
        try {
            return OffsetDateTime.parse(raw, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant()
        } catch (_: DateTimeParseException) {
            // 落到下面统一抛 IllegalArgumentException，由调用方按损坏文件处理。
        }
        throw IllegalArgumentException("无法解析 ISO-8601 时间：$raw")
    }

    /** 枚举 -> 文本（与 C# `JsonStringEnumConverter` 写出的名称一致）。 */
    fun formatEnum(value: Enum<*>): String = value.name

    /** 文本 -> 枚举，大小写不敏感（与 C# 读取枚举名称的行为一致）；无法识别时抛 [IllegalArgumentException]。 */
    inline fun <reified T : Enum<T>> parseEnum(raw: String, field: String): T {
        enumValues<T>().firstOrNull { it.name.equals(raw, ignoreCase = true) }?.let { return it }
        throw IllegalArgumentException("无法解析枚举字段 $field：$raw")
    }
}

/**
 * 判断异常是否属于「文件内容损坏」：JSON 结构/类型不合法（[SerializationException]）或字段值无法映射
 * （时间/枚举解析失败抛出 [IllegalArgumentException]）。调用方据此备份 `.bak` 并当空处理。
 */
internal fun Throwable.isCorruptData(): Boolean =
    this is SerializationException || this is IllegalArgumentException
