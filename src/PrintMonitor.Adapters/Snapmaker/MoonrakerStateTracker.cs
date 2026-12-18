using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json.Nodes;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Snapmaker;

/// <summary>
/// 快造 U1（Moonraker）报文解析。
/// 处理两个实测踩过的坑：① 一次可能下发 JSON 数组；② notify_status_update 的 params 也可能是数组。
/// </summary>
public sealed class MoonrakerStateTracker
{
    private static readonly string[] ExtruderObjects = { "extruder", "extruder1", "extruder2", "extruder3" };

    private static readonly HashSet<string> KnownObjects = new(StringComparer.Ordinal)
    {
        "print_stats",
        "virtual_sdcard",
        "heater_bed",
        "extruder",
        "extruder1",
        "extruder2",
        "extruder3",
        "toolhead",
        "filament_detect",
    };

    private readonly JsonObject _merged = new();

    /// <summary>当前任务的文件名（用于生成 JobKey）。</summary>
    private string? _jobFile;

    /// <summary>当前任务的起始时间戳（秒）。</summary>
    private long? _jobStartUnix;

    /// <summary>合并后的对象表（诊断用）。</summary>
    public JsonObject Merged => _merged;

    public void Reset()
    {
        _merged.Clear();
        _jobFile = null;
        _jobStartUnix = null;
    }

    /// <summary>
    /// 处理一条 WebSocket 文本报文（可能是对象，也可能是数组）。
    /// 返回 true 表示这次报文带来了状态字段。
    /// </summary>
    public bool Apply(string payload)
    {
        JsonNode? node;
        try
        {
            node = JsonNode.Parse(payload);
        }
        catch (System.Text.Json.JsonException)
        {
            return false;
        }

        var any = false;
        foreach (var one in Enumerate(node))
        {
            if (one is null)
            {
                continue;
            }

            if (ApplyOne(one))
            {
                any = true;
            }
        }

        return any;
    }

    private static IEnumerable<JsonNode?> Enumerate(JsonNode? node)
    {
        if (node is JsonArray array)
        {
            foreach (var item in array)
            {
                yield return item;
            }
        }
        else
        {
            yield return node;
        }
    }

    private bool ApplyOne(JsonNode? node)
    {
        if (node is not JsonObject msg)
        {
            return false;
        }

        var method = JsonTool.ReadString(msg["method"]);

        if (method == "notify_status_update")
        {
            var any = false;
            foreach (var prm in Enumerate(msg["params"]))
            {
                if (prm is not JsonObject prmObj)
                {
                    continue;
                }

                var status = JsonTool.ReadObject(prmObj["status"]);
                if (status is null && prmObj.Select(kv => kv.Key).Any(k => KnownObjects.Contains(k)))
                {
                    // 分支固件可能直接把对象表放在 params 里。
                    status = prmObj;
                }

                if (status is not null && Merge(status))
                {
                    any = true;
                }
            }

            return any;
        }

        // 订阅响应：{"id":1,"result":{"status":{...}}}
        if (msg.ContainsKey("result"))
        {
            var status = JsonTool.ReadObject(JsonTool.ReadObject(msg["result"])?["status"]);
            return status is not null && Merge(status);
        }

        return false;
    }

    /// <summary>按对象合并：对象内逐字段覆盖，缺失对象容忍。</summary>
    public bool Merge(JsonObject status)
    {
        var any = false;

        foreach (var kv in status)
        {
            if (kv.Value is null)
            {
                continue;
            }

            if (kv.Value is JsonObject patchChild && _merged[kv.Key] is JsonObject targetChild)
            {
                JsonTool.Merge(targetChild, patchChild);
            }
            else
            {
                _merged[kv.Key] = kv.Value.DeepClone();
            }

            any = true;
        }

        return any;
    }

    /// <summary>把当前镜像归一化成状态快照。</summary>
    public PrinterStatus Build(string deviceId, DateTimeOffset? timestamp = null)
    {
        var now = timestamp ?? DateTimeOffset.Now;

        var printStats = JsonTool.ReadObject(_merged["print_stats"]);
        var sdcard = JsonTool.ReadObject(_merged["virtual_sdcard"]);

        var stateText = JsonTool.ReadString(printStats?["state"]);
        var fileName = JsonTool.ReadString(printStats?["filename"]);
        if (string.IsNullOrWhiteSpace(fileName))
        {
            fileName = null;
        }

        var progress = JsonTool.ReadDouble(sdcard?["progress"]);
        var elapsed = JsonTool.ReadDouble(printStats?["print_duration"]);

        var (layer, totalLayers) = ReadLayers(printStats, sdcard);

        UpdateJobKey(fileName, sdcard, elapsed, now);

        return new PrinterStatus
        {
            DeviceId = deviceId,
            Online = true,
            State = MapState(stateText),
            ProgressPercent = progress is null ? null : Math.Clamp(progress.Value * 100d, 0d, 100d),
            RemainingMinutes = EstimateRemainingMinutes(progress, elapsed),
            ElapsedSeconds = elapsed is null ? null : (int)Math.Round(elapsed.Value, MidpointRounding.AwayFromZero),
            Layer = layer,
            TotalLayers = totalLayers,
            FileName = fileName,
            NozzleTemp = ReadNozzleTemp(),
            BedTemp = JsonTool.ReadDouble(JsonTool.ReadObject(_merged["heater_bed"])?["temperature"]),
            ErrorCode = ReadErrorCode(printStats, stateText),
            JobKey = _jobFile is null || _jobStartUnix is null ? null : _jobFile + "|" + _jobStartUnix.Value,
            Raw = _merged.ToJsonString(),
            Timestamp = now,
        };
    }

    /// <summary>状态映射。</summary>
    public static JobState MapState(string? state) => state?.Trim().ToLowerInvariant() switch
    {
        "standby" => JobState.Idle,
        "printing" => JobState.Printing,
        "paused" => JobState.Paused,
        "complete" => JobState.Finished,
        "error" => JobState.Failed,
        "cancelled" => JobState.Cancelled,
        _ => JobState.Unknown,
    };

    private void UpdateJobKey(string? fileName, JsonObject? sdcard, double? elapsed, DateTimeOffset now)
    {
        if (string.IsNullOrWhiteSpace(fileName))
        {
            _jobFile = null;
            _jobStartUnix = null;
            return;
        }

        if (!string.Equals(_jobFile, fileName, StringComparison.Ordinal))
        {
            _jobFile = fileName;

            // 优先用固件给的起始时间；没有就用 print_duration 反推。
            var start = JsonTool.ReadLong(
                JsonTool.ReadObject(JsonTool.ReadObject(sdcard?["cur_print_data"])?["start_time"]));

            if (start is null || start.Value <= 0)
            {
                start = now.ToUnixTimeSeconds() - (long)(elapsed ?? 0);
            }

            _jobStartUnix = start;
        }
    }

    private static (int? Layer, int? Total) ReadLayers(JsonObject? printStats, JsonObject? sdcard)
    {
        var info = JsonTool.ReadObject(printStats?["info"]);
        var layer = JsonTool.ReadInt(info?["current_layer"]);
        var total = JsonTool.ReadInt(info?["total_layer"]);

        // 实测 info 里常常是 null，退回 virtual_sdcard 的 layer / layer_count。
        layer ??= JsonTool.ReadInt(sdcard?["layer"]);
        total ??= JsonTool.ReadInt(sdcard?["layer_count"]);

        return (layer, total);
    }

    private static int? EstimateRemainingMinutes(double? progress, double? elapsed)
    {
        if (progress is null || elapsed is null)
        {
            return null;
        }

        if (progress.Value <= 0.001d || progress.Value >= 1d || elapsed.Value <= 0)
        {
            return null;
        }

        var total = elapsed.Value / progress.Value;
        var remaining = total - elapsed.Value;
        if (remaining < 0 || double.IsNaN(remaining) || double.IsInfinity(remaining))
        {
            return null;
        }

        return (int)Math.Ceiling(remaining / 60d);
    }

    private double? ReadNozzleTemp()
    {
        var toolhead = JsonTool.ReadObject(_merged["toolhead"]);
        var active = JsonTool.ReadString(toolhead?["extruder"]);

        if (!string.IsNullOrWhiteSpace(active) &&
            JsonTool.ReadObject(_merged[active]) is { } activeObj)
        {
            var temp = JsonTool.ReadDouble(activeObj["temperature"]);
            if (temp is not null)
            {
                return temp;
            }
        }

        // 活动挤出机缺失时，退回第一个存在的挤出机对象。
        foreach (var name in ExtruderObjects)
        {
            var obj = JsonTool.ReadObject(_merged[name]);
            var temp = JsonTool.ReadDouble(obj?["temperature"]);
            if (temp is not null)
            {
                return temp;
            }
        }

        return null;
    }

    private static string? ReadErrorCode(JsonObject? printStats, string? state)
    {
        if (printStats is null)
        {
            return null;
        }

        var message = JsonTool.ReadString(printStats["message"]);
        if (!string.IsNullOrWhiteSpace(message))
        {
            return message;
        }

        var exception = JsonTool.ReadObject(printStats["exception"]);
        if (exception is not null && exception.Count > 0)
        {
            return exception.ToJsonString();
        }

        return string.Equals(state, "error", StringComparison.OrdinalIgnoreCase) ? "error" : null;
    }
}
