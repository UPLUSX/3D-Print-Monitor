using System;
using System.Globalization;
using System.Linq;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace PrintMonitor.Adapters;

/// <summary>JSON 工具：递归合并与宽松取值。</summary>
public static class JsonTool
{
    /// <summary>
    /// 字典递归合并、列表整体替换。拓竹 A1/P1 系列的增量报文必须靠它还原完整状态。
    /// </summary>
    public static void Merge(JsonObject target, JsonObject patch)
    {
        foreach (var kv in patch.ToList())
        {
            var key = kv.Key;
            var value = kv.Value;

            if (value is JsonObject patchChild && target[key] is JsonObject targetChild)
            {
                Merge(targetChild, patchChild);
            }
            else
            {
                // JsonNode 不能同时挂在两个父节点上，克隆一份再挂。
                target[key] = value?.DeepClone();
            }
        }
    }

    /// <summary>把任意 JSON 文本解析成对象；失败返回 null。</summary>
    public static JsonObject? TryParseObject(string text)
    {
        try
        {
            return JsonNode.Parse(text) as JsonObject;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    /// <summary>宽松读 double：数字、字符串（含 "220.380000"）都能读。</summary>
    public static double? ReadDouble(JsonNode? node)
    {
        if (node is null)
        {
            return null;
        }

        try
        {
            if (node is JsonValue value)
            {
                if (value.TryGetValue<double>(out var d))
                {
                    return d;
                }

                if (value.TryGetValue<string>(out var s) &&
                    double.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out var parsed))
                {
                    return parsed;
                }
            }
        }
        catch (InvalidOperationException)
        {
            // 元素类型不匹配时按缺失处理
        }

        return null;
    }

    /// <summary>宽松读 int，失败返回 null。</summary>
    public static int? ReadInt(JsonNode? node)
    {
        var d = ReadDouble(node);
        if (d is null || double.IsNaN(d.Value) || double.IsInfinity(d.Value))
        {
            return null;
        }

        return (int)Math.Round(d.Value, MidpointRounding.AwayFromZero);
    }

    /// <summary>宽松读 long（创想 printStartTime 要按整数读）。</summary>
    public static long? ReadLong(JsonNode? node)
    {
        var d = ReadDouble(node);
        if (d is null || double.IsNaN(d.Value) || double.IsInfinity(d.Value))
        {
            return null;
        }

        return (long)Math.Round(d.Value, MidpointRounding.AwayFromZero);
    }

    /// <summary>宽松读字符串；数字也会转成字符串。</summary>
    public static string? ReadString(JsonNode? node)
    {
        if (node is not JsonValue value)
        {
            return null;
        }

        if (value.TryGetValue<string>(out var s))
        {
            return s;
        }

        try
        {
            return value.ToJsonString().Trim('"');
        }
        catch (InvalidOperationException)
        {
            return null;
        }
    }

    /// <summary>取子对象，不存在返回 null。</summary>
    public static JsonObject? ReadObject(JsonNode? node) => node as JsonObject;
}
