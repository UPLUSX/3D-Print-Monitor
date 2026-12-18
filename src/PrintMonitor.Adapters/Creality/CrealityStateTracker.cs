using System;
using System.Text.Json.Nodes;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Creality;

/// <summary>
/// 创想三维 K2 Pro 报文解析：扁平 JSON 增量合并 + 归一化。
/// </summary>
public sealed class CrealityStateTracker
{
    private readonly JsonObject _merged = new();

    /// <summary>合并后的完整状态（诊断用）。</summary>
    public JsonObject Merged => _merged;

    public void Reset() => _merged.Clear();

    /// <summary>
    /// 处理一条报文。JSON 对象才合并；纯文本（如 "ok"）和数组直接忽略。
    /// 返回 true 表示这是一条 JSON 对象报文。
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

        if (node is not JsonObject obj)
        {
            return false;
        }

        JsonTool.Merge(_merged, obj);
        return true;
    }

    /// <summary>把当前镜像归一化成状态快照。</summary>
    public PrinterStatus Build(string deviceId, DateTimeOffset? timestamp = null)
    {
        var jobTime = JsonTool.ReadDouble(_merged["printJobTime"]);
        var leftTime = JsonTool.ReadDouble(_merged["printLeftTime"]);

        return new PrinterStatus
        {
            DeviceId = deviceId,
            Online = true,
            State = MapState(JsonTool.ReadInt(_merged["state"])),
            ProgressPercent = ComputeProgress(jobTime, leftTime),
            RemainingMinutes = ToMinutes(leftTime),
            ElapsedSeconds = ToSeconds(jobTime),
            Layer = JsonTool.ReadInt(_merged["layer"]),
            TotalLayers = JsonTool.ReadInt(_merged["TotalLayer"]),
            FileName = NormalizeFileName(JsonTool.ReadString(_merged["printFileName"])),
            NozzleTemp = JsonTool.ReadDouble(_merged["nozzleTemp"]),
            BedTemp = JsonTool.ReadDouble(_merged["bedTemp0"]),
            ErrorCode = ReadErrorCode(),
            JobKey = BuildJobKey(),
            Raw = _merged.ToJsonString(),
            Timestamp = timestamp ?? DateTimeOffset.Now,
        };
    }

    /// <summary>状态码映射。</summary>
    public static JobState MapState(int? code) => code switch
    {
        0 => JobState.Idle,
        1 => JobState.Printing,
        2 => JobState.Finished,
        3 => JobState.Failed,
        4 => JobState.Cancelled,
        5 => JobState.Paused,
        6 => JobState.Paused,      // 暂停中
        7 => JobState.Paused,      // 停止中（尚未落到最终态，先按暂停处理）
        8 => JobState.Printing,    // 恢复中
        9 => JobState.Preparing,   // 启动中
        _ => JobState.Unknown,
    };

    /// <summary>
    /// 进度必须用 printJobTime / (printJobTime + printLeftTime) * 100。
    /// printProgress 是 G-code 文件位置，实测明显滞后，不能用。
    /// </summary>
    public static double? ComputeProgress(double? jobSeconds, double? leftSeconds)
    {
        if (jobSeconds is null || leftSeconds is null)
        {
            return null;
        }

        var total = jobSeconds.Value + leftSeconds.Value;
        if (total <= 0 || double.IsNaN(total) || double.IsInfinity(total))
        {
            return null;
        }

        var percent = jobSeconds.Value / total * 100d;
        return Math.Clamp(percent, 0d, 100d);
    }

    private static int? ToMinutes(double? seconds)
    {
        if (seconds is null || seconds.Value < 0 || double.IsNaN(seconds.Value))
        {
            return null;
        }

        return (int)Math.Ceiling(seconds.Value / 60d);
    }

    private static int? ToSeconds(double? seconds)
    {
        if (seconds is null || seconds.Value < 0 || double.IsNaN(seconds.Value))
        {
            return null;
        }

        return (int)Math.Round(seconds.Value);
    }

    private static string? NormalizeFileName(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        // 打印机给的是完整路径（/mnt/UDISK/printer_data/gcodes/xxx.gcode），只取文件名展示。
        var slash = raw.LastIndexOf('/');
        return slash >= 0 && slash < raw.Length - 1 ? raw[(slash + 1)..] : raw;
    }

    private string? BuildJobKey()
    {
        var start = JsonTool.ReadLong(_merged["printStartTime"]);
        var file = JsonTool.ReadString(_merged["printFileName"]);

        if (start is null && string.IsNullOrWhiteSpace(file))
        {
            return null;
        }

        return (start?.ToString() ?? string.Empty) + "|" + (file ?? string.Empty);
    }

    private string? ReadErrorCode()
    {
        var err = JsonTool.ReadObject(_merged["err"]);
        if (err is null)
        {
            return null;
        }

        var code = JsonTool.ReadLong(err["errcode"]);
        if (code is null || code.Value == 0)
        {
            return null;
        }

        return "errcode=" + code.Value;
    }
}
