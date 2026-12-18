// 从 C# src/PrintMonitor.Adapters/ReadOnlyGuard.cs 逐行移植。
// 只读闸门：适配器对外发送的报文必须经过这里校验；任何不在白名单里的内容直接抛异常。
// 允许发送的报文一共只有五种：
//   拓竹   —— pushing.pushall、pushing.start
//   创想   —— 心跳 {"ModeCode":"heart_beat",...}、对打印机心跳的纯文本 "ok"
//   快造   —— printer.objects.subscribe（仅订阅，不含任何控制方法）
package com.printmonitor.adapters

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 只读闸门。C# 抛 InvalidOperationException，这里对应 Kotlin 的 IllegalStateException。
 */
object ReadOnlyGuard {

    /** 拓竹：请求全量状态。 */
    const val BambuPushAll =
        "{\"pushing\":{\"sequence_id\":\"0\",\"command\":\"pushall\",\"version\":1,\"push_target\":1}}"

    /** 拓竹：请求恢复推送（仅在长时间收不到报文时使用）。 */
    const val BambuPushingStart = "{\"pushing\":{\"command\":\"start\"}}"

    /** 快造：订阅状态对象。 */
    const val MoonrakerSubscribe =
        "{\"jsonrpc\":\"2.0\",\"method\":\"printer.objects.subscribe\",\"params\":{\"objects\":{" +
            "\"print_stats\":null,\"virtual_sdcard\":null,\"heater_bed\":null,\"extruder\":null," +
            "\"extruder1\":null,\"extruder2\":null,\"extruder3\":null,\"toolhead\":null," +
            "\"filament_detect\":null}},\"id\":1}"

    /** 创想对打印机心跳的应答（纯文本）。 */
    const val CrealityOk = "ok"

    private val allowedBambuCommands = setOf("pushall", "start")

    private val allowedPushAllKeys = setOf("command", "sequence_id", "version", "push_target")

    private val allowedCrealityKeys = setOf("ModeCode", "msg")

    private val allowedMoonrakerKeys = setOf("jsonrpc", "method", "params", "id")

    private val heartbeatFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)

    /**
     * 创想心跳报文（唯一允许主动发送的 JSON）。
     *
     * 注意：C# 源码是 `DateTimeOffset.Now.ToString("yyyy-MM-ddTHH:mm:ss.fffZ")`。
     * 自定义格式里的 Z 只是字面量，不会把本地时间转成 UTC，所以实际发出的是
     * “本地时钟 + 字面 Z”。这里按同样行为实现（ZoneId.systemDefault() + 字面 Z），
     * 与 C# 线上实际报文一致；若后续想改成真正的 UTC，把 systemDefault() 换成 ZoneOffset.UTC 即可。
     */
    fun crealityHeartbeat(now: Instant = Instant.now()): String {
        val local = OffsetDateTime.ofInstant(now, ZoneId.systemDefault())
        val timestamp = local.format(heartbeatFormatter)
        return "{\"ModeCode\":\"heart_beat\",\"msg\":\"$timestamp\"}"
    }

    /** 校验拓竹发布报文。 */
    fun ensureBambuPayload(payload: String) {
        val node = JsonTool.parse(payload) ?: throw reject("不是合法 JSON")
        val root = node as? JsonObject ?: throw reject("顶层不是对象")

        if (root.size != 1 || !root.containsKey("pushing")) {
            throw reject("顶层只允许 pushing 一个键")
        }

        val pushing = root["pushing"] as? JsonObject ?: throw reject("pushing 不是对象")

        val command = strictString(pushing["command"])
        if (command == null || command !in allowedBambuCommands) {
            throw reject("pushing.command=" + (command ?: "null"))
        }

        for (key in pushing.keys) {
            if (key !in allowedPushAllKeys) {
                throw reject("pushing 含有不允许的字段 " + key)
            }
        }
    }

    /** 校验创想发送内容。 */
    fun ensureCrealityPayload(payload: String) {
        if (payload == CrealityOk) {
            return
        }

        val node = JsonTool.parse(payload) ?: throw reject("只允许纯文本 ok 或心跳 JSON")
        val root = node as? JsonObject ?: throw reject("只允许对象")

        if (root.keys.any { it !in allowedCrealityKeys }) {
            throw reject("含有心跳以外的字段")
        }

        // C# 是 root["ModeCode"]?.GetValue<string>() != "heart_beat"（非字符串会抛异常）；
        // 这里统一按“不是 heart_beat”拒绝，异常类型同为 IllegalStateException。
        if (strictString(root["ModeCode"]) != "heart_beat") {
            throw reject("ModeCode 必须是 heart_beat")
        }
    }

    /** 校验快造发送内容：只允许订阅方法。 */
    fun ensureMoonrakerPayload(payload: String) {
        val node = JsonTool.parse(payload) ?: throw reject("不是合法 JSON")
        val root = node as? JsonObject ?: throw reject("顶层不是对象")

        if (root.keys.any { it !in allowedMoonrakerKeys }) {
            throw reject("含有订阅以外的字段")
        }

        if (strictString(root["method"]) != "printer.objects.subscribe") {
            throw reject("method 必须是 printer.objects.subscribe")
        }
    }

    /** 只接受 JSON 字符串；数字/布尔/对象/缺失一律当 null（C# GetValue<string>() 对非字符串抛异常）。 */
    private fun strictString(node: JsonElement?): String? =
        if (node is JsonPrimitive && node.isString) node.content else null

    private fun reject(reason: String): IllegalStateException =
        IllegalStateException("只读保护：拒绝发送未列入白名单的报文（$reason）")
}
