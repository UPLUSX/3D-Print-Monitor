using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace PrintMonitor.Adapters;

/// <summary>
/// 只读闸门：适配器对外发送的报文必须经过这里校验。
/// 任何不在白名单里的内容都会直接抛异常，不存在绕过路径。
/// 允许发送的报文一共只有五种：
///   拓竹   —— pushing.pushall、pushing.start
///   创想   —— 心跳 {"ModeCode":"heart_beat",...}、对打印机心跳的纯文本 "ok"
///   快造   —— printer.objects.subscribe（仅订阅，不含任何控制方法）
/// </summary>
public static class ReadOnlyGuard
{
    /// <summary>拓竹：请求全量状态。</summary>
    public const string BambuPushAll =
        "{\"pushing\":{\"sequence_id\":\"0\",\"command\":\"pushall\",\"version\":1,\"push_target\":1}}";

    /// <summary>拓竹：请求恢复推送（仅在长时间收不到报文时使用）。</summary>
    public const string BambuPushingStart = "{\"pushing\":{\"command\":\"start\"}}";

    /// <summary>快造：订阅状态对象。</summary>
    public const string MoonrakerSubscribe =
        "{\"jsonrpc\":\"2.0\",\"method\":\"printer.objects.subscribe\",\"params\":{\"objects\":{" +
        "\"print_stats\":null,\"virtual_sdcard\":null,\"heater_bed\":null,\"extruder\":null," +
        "\"extruder1\":null,\"extruder2\":null,\"extruder3\":null,\"toolhead\":null," +
        "\"filament_detect\":null}},\"id\":1}";

    private static readonly HashSet<string> AllowedBambuCommands = new(StringComparer.Ordinal)
    {
        "pushall",
        "start",
    };

    private static readonly HashSet<string> AllowedPushAllKeys = new(StringComparer.Ordinal)
    {
        "command",
        "sequence_id",
        "version",
        "push_target",
    };

    private static readonly HashSet<string> AllowedCrealityKeys = new(StringComparer.Ordinal)
    {
        "ModeCode",
        "msg",
    };

    private static readonly HashSet<string> AllowedMoonrakerKeys = new(StringComparer.Ordinal)
    {
        "jsonrpc",
        "method",
        "params",
        "id",
    };

    /// <summary>创想心跳报文（唯一允许主动发送的 JSON）。</summary>
    public static string CrealityHeartbeat(DateTimeOffset now) =>
        "{\"ModeCode\":\"heart_beat\",\"msg\":\"" + now.ToString("yyyy-MM-ddTHH:mm:ss.fffZ") + "\"}";

    /// <summary>创想对打印机心跳的应答（纯文本）。</summary>
    public const string CrealityOk = "ok";

    private static InvalidOperationException Reject(string reason) =>
        new("只读保护：拒绝发送未列入白名单的报文（" + reason + "）");

    /// <summary>校验拓竹发布报文。</summary>
    public static void EnsureBambuPayload(string payload)
    {
        JsonNode? node;
        try
        {
            node = JsonNode.Parse(payload);
        }
        catch (JsonException)
        {
            throw Reject("不是合法 JSON");
        }

        if (node is not JsonObject root)
        {
            throw Reject("顶层不是对象");
        }

        if (root.Count != 1 || !root.ContainsKey("pushing"))
        {
            throw Reject("顶层只允许 pushing 一个键");
        }

        if (root["pushing"] is not JsonObject pushing)
        {
            throw Reject("pushing 不是对象");
        }

        var command = pushing["command"]?.GetValue<string>();
        if (command is null || !AllowedBambuCommands.Contains(command))
        {
            throw Reject("pushing.command=" + (command ?? "null"));
        }

        foreach (var kv in pushing)
        {
            if (!AllowedPushAllKeys.Contains(kv.Key))
            {
                throw Reject("pushing 含有不允许的字段 " + kv.Key);
            }
        }
    }

    /// <summary>校验创想发送内容。</summary>
    public static void EnsureCrealityPayload(string payload)
    {
        if (payload == CrealityOk)
        {
            return;
        }

        JsonNode? node;
        try
        {
            node = JsonNode.Parse(payload);
        }
        catch (JsonException)
        {
            throw Reject("只允许纯文本 ok 或心跳 JSON");
        }

        if (node is not JsonObject root)
        {
            throw Reject("只允许对象");
        }

        if (root.Select(kv => kv.Key).Any(k => !AllowedCrealityKeys.Contains(k)))
        {
            throw Reject("含有心跳以外的字段");
        }

        if (root["ModeCode"]?.GetValue<string>() != "heart_beat")
        {
            throw Reject("ModeCode 必须是 heart_beat");
        }
    }

    /// <summary>校验快造发送内容：只允许订阅方法。</summary>
    public static void EnsureMoonrakerPayload(string payload)
    {
        JsonNode? node;
        try
        {
            node = JsonNode.Parse(payload);
        }
        catch (JsonException)
        {
            throw Reject("不是合法 JSON");
        }

        if (node is not JsonObject root)
        {
            throw Reject("顶层不是对象");
        }

        if (root.Select(kv => kv.Key).Any(k => !AllowedMoonrakerKeys.Contains(k)))
        {
            throw Reject("含有订阅以外的字段");
        }

        if (root["method"]?.GetValue<string>() != "printer.objects.subscribe")
        {
            throw Reject("method 必须是 printer.objects.subscribe");
        }
    }
}
