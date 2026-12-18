// 从 C# src/PrintMonitor.Adapters/JsonTool.cs 逐行移植。
// 说明：C# 版用可变的 System.Text.Json.Nodes.JsonObject 作为合并镜像；
// kotlinx-serialization 的 JsonElement 是不可变树，因此这里用
// MutableMap<String, JsonElement>（LinkedHashMap）作为镜像容器，
// merge() 的语义与 C# 完全一致：字典递归合并、其余值（含列表）整体替换。
package com.printmonitor.adapters

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** JSON 工具：递归合并与宽松取值。 */
object JsonTool {

    /** 十进制数字（NumberStyles.Float 允许的写法：符号、小数点、指数、首尾空白）。 */
    private val decimalPattern = Regex("^[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?$")

    /** C# double.TryParse(NumberStyles.Float, InvariantCulture) 认的 NaN / Infinity 符号。 */
    private val specialPattern = Regex("^[+-]?(?:NaN|Infinity)$", RegexOption.IGNORE_CASE)

    /** 把任意 JSON 文本解析成 JsonElement；失败返回 null（对应 C# TryParseObject 的 try/catch）。 */
    fun parse(text: String): JsonElement? = try {
        Json.parseToJsonElement(text)
    } catch (e: Exception) {
        null
    }

    /** 把任意 JSON 文本解析成对象；失败（或根不是对象）返回 null。 */
    fun tryParseObject(text: String): JsonObject? = parse(text) as? JsonObject

    /**
     * 字典递归合并、列表整体替换（对应 C# JsonTool.Merge）。
     * patch 里值为 JSON null 时，target 对应键会被覆盖成 JsonNull（C# 里是 null）。
     */
    fun merge(target: MutableMap<String, JsonElement>, patch: JsonObject) {
        for ((key, value) in patch) {
            val existing = target[key]
            if (value is JsonObject && existing is JsonObject) {
                // 子对象递归合并：先拷贝一份再合并，避免修改不可变的 JsonObject。
                val mergedChild = LinkedHashMap<String, JsonElement>(existing)
                merge(mergedChild, value)
                target[key] = JsonObject(mergedChild)
            } else {
                // 列表、标量、null 整体替换。
                target[key] = value
            }
        }
    }

    /**
     * 宽松读 double：数字、字符串（含 "220.380000"）都能读。
     * 布尔、对象、数组、非法字符串、JSON null 一律返回 null。
     */
    fun readDouble(node: JsonElement?): Double? {
        if (node == null || node is JsonNull || node !is JsonPrimitive) {
            return null
        }
        // C#: 数字走 TryGetValue<double>；字符串再 double.TryParse(Float, Invariant)。
        // 两种来源都等价于对原始文本做一次严格的 Invariant 浮点解析。
        return parseDoubleText(node.content)
    }

    /** 宽松读 int，四舍五入远离零（对应 C# Math.Round(..., MidpointRounding.AwayFromZero)）；失败返回 null。 */
    fun readInt(node: JsonElement?): Int? {
        val d = readDouble(node) ?: return null
        if (d.isNaN() || d.isInfinite()) {
            return null
        }
        return roundAwayFromZero(d).toInt()
    }

    /** 宽松读 long（创想 printStartTime / 拓竹 HMS code 要按整数读）；失败返回 null。 */
    fun readLong(node: JsonElement?): Long? {
        val d = readDouble(node) ?: return null
        if (d.isNaN() || d.isInfinite()) {
            return null
        }
        return roundAwayFromZero(d)
    }

    /** 宽松读字符串；数字、布尔也会转成字符串（对应 C# value.ToJsonString().Trim('"')）。 */
    fun readString(node: JsonElement?): String? {
        if (node == null || node is JsonNull || node !is JsonPrimitive) {
            return null
        }
        if (node.isString) {
            return node.content
        }
        // 数字/布尔：content 就是 JSON 字面量文本（如 "123"、"true"）。
        return node.content.trim('"')
    }

    /** 取子对象，不存在（或不是对象）返回 null。 */
    fun readObject(node: JsonElement?): JsonObject? = node as? JsonObject

    /**
     * 把可变的 LinkedHashMap 镜像序列化成紧凑 JSON（对应 C# _merged.ToJsonString()）。
     * 注意：只用于 Raw 诊断字段；C# STJ 默认会把非 ASCII、HTML 敏感字符转义成 \uXXXX，
     * kotlinx-serialization 原样输出 UTF-8，两者解析后语义相同（跨端文本比对会不同）。
     */
    fun toJsonString(map: Map<String, JsonElement>): String = JsonObject(map).toString()

    /**
     * 四舍五入远离零（对应 C# Math.Round(value, MidpointRounding.AwayFromZero)）。
     *
     * 边界说明：NaN / ±Infinity 或超出 Long 范围的值，C# 的 (long)/(int) 强转属于未定义行为
     * （.NET 8 x64 实测会得到 MinValue），Kotlin 的 toLong()/toInt() 会饱和或截断。
     * 真实协议字段（进度、时长、时间戳、HMS code）不会出现这些值，这里不做额外的 MinValue 模拟。
     */
    fun roundAwayFromZero(value: Double): Long =
        if (value >= 0.0) floor(value + 0.5).toLong() else ceil(value - 0.5).toLong()

    private fun parseDoubleText(raw: String): Double? {
        val text = raw.trim()
        if (text.isEmpty()) {
            return null
        }
        if (specialPattern.matches(text)) {
            val upper = text.uppercase(Locale.ROOT)
            return when {
                upper.endsWith("NAN") -> Double.NaN
                upper.startsWith("-") -> Double.NEGATIVE_INFINITY
                else -> Double.POSITIVE_INFINITY
            }
        }
        if (!decimalPattern.matches(text)) {
            return null
        }
        return text.toDoubleOrNull()
    }
}
