using System;
using System.Collections.Generic;
using System.Text.Json.Nodes;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Bambu;

/// <summary>
/// 拓竹报文解析：把增量报文合并进镜像，再归一化成 <see cref="PrinterStatus"/>。
/// 纯逻辑，不做任何 IO，方便单元测试。
/// </summary>
/// <remarks>
/// JobKey 由适配器自己维护任务起点：实测本地打印时 task_id / subtask_id 恒为 0，
/// 同一文件连打两次 JobKey 完全一样，无法区分任务；报文里也没有任务起始时间字段。
/// 因此这里用"进入打印态的边沿 + 本机时间戳"来生成任务标识。
/// </remarks>
public sealed class BambuStateTracker
{
    /// <summary>属于"任务进行中"的状态：处于这些状态时不会重新生成任务起点。</summary>
    private static bool IsJobOngoing(JobState state) =>
        state is JobState.Preparing or JobState.Printing or JobState.Paused;

    private readonly JsonObject _merged = new();

    /// <summary>新任务开始时必须清掉的上一个任务残留字段。</summary>
    private static readonly string[] StaleJobFields =
    {
        "subtask_name",
        "gcode_file",
        "mc_percent",
        "mc_remaining_time",
        "layer_num",
        "total_layer_num",
        "hms",
        "print_error",
    };

    /// <summary>上一条报文归一化后的状态，用于检测任务起点边沿。</summary>
    private JobState _lastState = JobState.Unknown;

    /// <summary>当前任务起点（Unix 秒）。null 表示还没有识别到任务。</summary>
    private long? _jobStartUnix;

    /// <summary>当前任务的文件名（锁存：任务内首次看到非空名字后不再变）。</summary>
    private string _latchedName = string.Empty;

    /// <summary>合并后的 print 对象（诊断用）。</summary>
    public JsonObject Merged => _merged;

    /// <summary>当前任务起点（Unix 秒），仅用于诊断与测试。</summary>
    public long? JobStartUnix => _jobStartUnix;

    /// <summary>
    /// 清空合并镜像（断线重连后调用）。
    /// 任务起点与上一状态**故意保留**：重连后如果仍在打印同一个任务，
    /// 必须沿用断线前记录的起点，不能重新生成。
    /// </summary>
    public void Reset()
    {
        _merged.Clear();
    }

    /// <summary>
    /// 处理一条 report 报文。返回 true 表示这次报文带来了可用的 print 字段。
    /// </summary>
    public bool Apply(string payload, DateTimeOffset? now = null)
    {
        var root = JsonTool.TryParseObject(payload);
        if (root is null)
        {
            return false;
        }

        // 正常报文形如 {"print": {...}}；个别固件直接下发 print 内容，做一次兜底。
        JsonObject? print = JsonTool.ReadObject(root["print"]);
        if (print is null && root.ContainsKey("gcode_state"))
        {
            print = root;
        }

        if (print is null)
        {
            return false;
        }

        // 增量报文经常只带一两个字段，合并后关键字段可能仍来自历史镜像。
        // 先按"本条报文的状态（没带就沿用镜像）"判断任务起点边沿，
        // 再合并，避免新任务的第一条报文里带的新文件名被当成旧值清掉。
        var incomingState = JsonTool.ReadString(print["gcode_state"]);
        var stateText = incomingState ?? JsonTool.ReadString(_merged["gcode_state"]);

        var incomingName = ReadName(print) ?? ReadJobName();

        // 增量报文经常只带一两个字段；重连后镜像已清空时，本条报文可能既没有状态也没有文件名。
        // 这种情况下不能动"上一状态"，否则会把同一个任务误判成新任务。
        if (!string.IsNullOrWhiteSpace(stateText))
        {
            var isNewJob = TrackJobStartEdge(MapState(stateText), incomingName, now ?? DateTimeOffset.Now);

            if (isNewJob)
            {
                // 新任务开始：清掉上一个任务残留的字段。
                // 否则新任务的第一条报文没带进度时，会沿用上一个任务的 100% / 0 分钟。
                foreach (var stale in StaleJobFields)
                {
                    _merged.Remove(stale);
                }
            }
        }

        JsonTool.Merge(_merged, print);

        LatchJobName();
        return true;
    }

    /// <summary>
    /// 检测任务起点边沿：gcode_state 从"非进行中"进入 PREPARE / RUNNING 时记录本机时间戳。
    /// 状态判定只认 gcode_state；mc_print_stage 与 print_type 仅作辅助，不参与判定。
    /// 返回 true 表示识别到了新任务。
    /// </summary>
    private bool TrackJobStartEdge(JobState state, string? incomingName, DateTimeOffset now)
    {
        var isNewJob = false;

        if (state is JobState.Preparing or JobState.Printing)
        {
            if (!IsJobOngoing(_lastState))
            {
                _jobStartUnix = now.ToUnixTimeSeconds();
                _latchedName = string.Empty;
                isNewJob = true;
            }
            else if (_latchedName.Length > 0)
            {
                // 断线期间换了任务（边沿丢了）时，用文件名变化兜底识别新任务。
                if (!string.IsNullOrWhiteSpace(incomingName) &&
                    !string.Equals(incomingName, _latchedName, StringComparison.Ordinal))
                {
                    _jobStartUnix = now.ToUnixTimeSeconds();
                    _latchedName = string.Empty;
                    isNewJob = true;
                }
            }
        }

        _lastState = state;
        return isNewJob;
    }

    private void LatchJobName()
    {
        if (_latchedName.Length != 0)
        {
            return;
        }

        var name = ReadJobName();
        if (!string.IsNullOrWhiteSpace(name))
        {
            _latchedName = name!;
        }
    }

    private string? ReadJobName() => ReadName(_merged);

    /// <summary>从任意 print 对象里读任务文件名：优先 subtask_name，其次 gcode_file。</summary>
    private static string? ReadName(JsonObject source)
    {
        var subtask = JsonTool.ReadString(source["subtask_name"]);
        if (!string.IsNullOrWhiteSpace(subtask))
        {
            return subtask;
        }

        var gcodeFile = JsonTool.ReadString(source["gcode_file"]);
        return string.IsNullOrWhiteSpace(gcodeFile) ? null : gcodeFile;
    }

    /// <summary>把当前镜像归一化成状态快照。</summary>
    public PrinterStatus Build(string deviceId, DateTimeOffset? timestamp = null)
    {
        var fileName = ReadJobName();

        return new PrinterStatus
        {
            DeviceId = deviceId,
            Online = true,
            State = MapState(JsonTool.ReadString(_merged["gcode_state"])),
            ProgressPercent = ClampPercent(JsonTool.ReadDouble(_merged["mc_percent"])),
            RemainingMinutes = JsonTool.ReadInt(_merged["mc_remaining_time"]),
            ElapsedSeconds = null,
            Layer = PositiveOrNull(JsonTool.ReadInt(_merged["layer_num"])),
            TotalLayers = PositiveOrNull(JsonTool.ReadInt(_merged["total_layer_num"])),
            FileName = fileName,
            NozzleTemp = JsonTool.ReadDouble(_merged["nozzle_temper"]),
            BedTemp = JsonTool.ReadDouble(_merged["bed_temper"]),
            ErrorCode = BuildErrorCode(),
            JobKey = BuildJobKey(),
            Raw = _merged.ToJsonString(),
            Timestamp = timestamp ?? DateTimeOffset.Now,
        };
    }

    /// <summary>状态映射：gcode_state 是唯一依据。</summary>
    public static JobState MapState(string? gcodeState) => gcodeState?.Trim().ToUpperInvariant() switch
    {
        "IDLE" => JobState.Idle,
        "PREPARE" => JobState.Preparing,
        "RUNNING" => JobState.Printing,
        "PAUSE" => JobState.Paused,
        "FINISH" => JobState.Finished,
        "FAILED" => JobState.Failed,
        _ => JobState.Unknown,
    };

    /// <summary>JobKey = 文件名 + "|" + 任务起点（Unix 秒）。没有识别到任务起点时为 null。</summary>
    private string? BuildJobKey() =>
        _jobStartUnix is null ? null : _latchedName + "|" + _jobStartUnix.Value;

    private string? BuildErrorCode()
    {
        var parts = new List<string>();

        if (_merged["hms"] is JsonArray hms)
        {
            foreach (var item in hms)
            {
                if (item is not JsonObject entry)
                {
                    continue;
                }

                var code = JsonTool.ReadLong(entry["code"]);
                var attr = JsonTool.ReadLong(entry["attr"]);
                if (code is null)
                {
                    continue;
                }

                parts.Add("HMS_" + code.Value.ToString("X8") + "_" + (attr ?? 0).ToString("X8"));
            }
        }

        var printError = JsonTool.ReadLong(_merged["print_error"]);
        if (printError is not null && printError.Value != 0)
        {
            parts.Add("print_error=" + printError.Value);
        }

        return parts.Count == 0 ? null : string.Join(";", parts);
    }

    private static double? ClampPercent(double? value)
    {
        if (value is null || double.IsNaN(value.Value))
        {
            return null;
        }

        return Math.Clamp(value.Value, 0d, 100d);
    }

    private static int? PositiveOrNull(int? value) => value is > 0 ? value : null;
}
