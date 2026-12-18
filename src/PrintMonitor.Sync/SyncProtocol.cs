using System.Globalization;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Sync;

/// <summary>
/// 局域网同步协议 v1（docs/lan-sync-protocol.md，已冻结）的线上格式常量。
/// 字段名 / 路径 / 状态码必须与协议一致；本文件是唯一的落点，便于逐条核对。
/// </summary>
public static class SyncProtocol
{
    public const int Version = 1;

    /// <summary>§1 默认端口：8765（PC 可在设置里改）。</summary>
    public const int DefaultPort = 8765;

    /// <summary>§1 端口可选范围（设置页校验用）。</summary>
    public const int MinPort = 1024;

    public const int MaxPort = 65535;

    public const string PairPath = "/pair";
    public const string SnapshotPath = "/snapshot";
    public const string WebSocketPath = "/ws";
    public const string AlertsSyncPath = "/alerts/sync";

    public const string BearerScheme = "Bearer";

    /// <summary>§6 WebSocket 鉴权失败关闭码。</summary>
    public const int CloseUnauthorized = 4001;

    /// <summary>§2 配对请求超时（用户 60 秒内未操作 → 408）。</summary>
    public static readonly TimeSpan PairingTimeout = TimeSpan.FromSeconds(60);

    /// <summary>§6 客户端心跳间隔 / 超时；服务端按 60 秒收不到任何帧（含 ping）断开。</summary>
    public static readonly TimeSpan HeartbeatInterval = TimeSpan.FromSeconds(20);

    public static readonly TimeSpan HeartbeatTimeout = TimeSpan.FromSeconds(60);

    public static string AlertAckPath(string alertId) => $"/alerts/{alertId}/ack";

    /// <summary>§3 JobState → 线上枚举字符串。</summary>
    public static string ToWire(JobState state) => state switch
    {
        JobState.Idle => "Idle",
        JobState.Preparing => "Preparing",
        JobState.Printing => "Printing",
        JobState.Paused => "Paused",
        JobState.Finished => "Finished",
        JobState.Failed => "Failed",
        JobState.Cancelled => "Cancelled",
        JobState.Offline => "Offline",
        _ => "Unknown",
    };

    /// <summary>§3 AlertDto.kind → 线上字符串。</summary>
    public static string ToWire(SyncAlertKind kind) => kind switch
    {
        SyncAlertKind.Offline => "Offline",
        SyncAlertKind.Failed => "Failed",
        SyncAlertKind.Cancelled => "Cancelled",
        SyncAlertKind.Recovered => "Recovered",
        _ => "Failed",
    };

    /// <summary>§1 时间统一用 ISO-8601 UTC（2026-12-15T12:00:00Z），输出到秒。</summary>
    public static string FormatUtc(DateTimeOffset value)
        => value.ToUniversalTime().ToString("yyyy-MM-dd'T'HH:mm:ss'Z'", CultureInfo.InvariantCulture);

    /// <summary>解析客户端给的时间（ISO-8601，带 Z 或偏移均可）；失败返回 null。</summary>
    public static DateTimeOffset? TryParseUtc(string? text)
    {
        if (string.IsNullOrWhiteSpace(text))
        {
            return null;
        }

        if (DateTimeOffset.TryParse(
                text.Trim(),
                CultureInfo.InvariantCulture,
                DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal,
                out var parsed))
        {
            return parsed.ToUniversalTime();
        }

        return null;
    }
}

/// <summary>协议里 §3 的警报种类（PC 端映射自 AnomalyKind；Recovered 表示离线后已恢复、仍等待已读）。</summary>
public enum SyncAlertKind
{
    Offline,
    Failed,
    Cancelled,
    Recovered,
}

/// <summary>UTC 时间转换器：写出一律 <c>yyyy-MM-ddTHH:mm:ssZ</c>，读入兼容带毫秒 / 带偏移的 ISO-8601。</summary>
public sealed class UtcDateTimeOffsetConverter : JsonConverter<DateTimeOffset>
{
    public override DateTimeOffset Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        if (reader.TokenType != JsonTokenType.String)
        {
            throw new JsonException("时间必须是 ISO-8601 字符串。");
        }

        var text = reader.GetString();
        var parsed = SyncProtocol.TryParseUtc(text);
        if (parsed is null)
        {
            throw new JsonException("时间格式不是有效的 ISO-8601。");
        }

        return parsed.Value;
    }

    public override void Write(Utf8JsonWriter writer, DateTimeOffset value, JsonSerializerOptions options)
        => writer.WriteStringValue(SyncProtocol.FormatUtc(value));
}

/// <summary>同步协议 JSON 选项。读写共用：字段名严格按协议（camelCase 显式标注），中文不转义。</summary>
public static class SyncJson
{
    public static readonly JsonSerializerOptions Options = Create();

    public static JsonSerializerOptions Create()
    {
        var options = new JsonSerializerOptions
        {
            PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
            PropertyNameCaseInsensitive = true,
            DefaultIgnoreCondition = JsonIgnoreCondition.Never,
            Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
            WriteIndented = false,
        };
        options.Converters.Add(new UtcDateTimeOffsetConverter());
        return options;
    }

    public static string Serialize<T>(T value) => JsonSerializer.Serialize(value, Options);

    public static T? Deserialize<T>(string json) => JsonSerializer.Deserialize<T>(json, Options);

    public static byte[] SerializeToUtf8<T>(T value) => JsonSerializer.SerializeToUtf8Bytes(value, Options);
}

// ———————————————————————— §3 快照 DTO ————————————————————————

/// <summary>§3 DeviceDto。</summary>
public sealed record DeviceDto
{
    [JsonPropertyName("id")] public required string Id { get; init; }

    [JsonPropertyName("brand")] public required string Brand { get; init; }

    [JsonPropertyName("displayName")] public required string DisplayName { get; init; }

    [JsonPropertyName("host")] public string? Host { get; init; }

    [JsonPropertyName("port")] public int? Port { get; init; }

    [JsonPropertyName("serial")] public string? Serial { get; init; }

    [JsonPropertyName("enabled")] public bool Enabled { get; init; }

    [JsonPropertyName("state")] public required string State { get; init; }

    [JsonPropertyName("progressPercent")] public double? ProgressPercent { get; init; }

    [JsonPropertyName("remainingMinutes")] public int? RemainingMinutes { get; init; }

    [JsonPropertyName("fileName")] public string? FileName { get; init; }

    [JsonPropertyName("layer")] public int? Layer { get; init; }

    [JsonPropertyName("totalLayers")] public int? TotalLayers { get; init; }

    [JsonPropertyName("nozzleTemp")] public double? NozzleTemp { get; init; }

    [JsonPropertyName("bedTemp")] public double? BedTemp { get; init; }

    [JsonPropertyName("errorCode")] public string? ErrorCode { get; init; }

    [JsonPropertyName("updatedAt")] public DateTimeOffset UpdatedAt { get; init; }
}

/// <summary>§3 AlertDto。</summary>
public sealed record AlertDto
{
    [JsonPropertyName("alertId")] public required string AlertId { get; init; }

    [JsonPropertyName("deviceId")] public required string DeviceId { get; init; }

    [JsonPropertyName("kind")] public required string Kind { get; init; }

    [JsonPropertyName("title")] public required string Title { get; init; }

    [JsonPropertyName("detail")] public required string Detail { get; init; }

    [JsonPropertyName("createdAt")] public DateTimeOffset CreatedAt { get; init; }

    [JsonPropertyName("acknowledged")] public bool Acknowledged { get; init; }

    [JsonPropertyName("acknowledgedBy")] public string? AcknowledgedBy { get; init; }

    [JsonPropertyName("acknowledgedAt")] public DateTimeOffset? AcknowledgedAt { get; init; }
}

/// <summary>§3 GET /snapshot 响应体。</summary>
public sealed record SnapshotDto
{
    [JsonPropertyName("protocolVersion")] public int ProtocolVersion { get; init; } = SyncProtocol.Version;

    [JsonPropertyName("generatedAt")] public DateTimeOffset GeneratedAt { get; init; }

    [JsonPropertyName("devices")] public IReadOnlyList<DeviceDto> Devices { get; init; } = Array.Empty<DeviceDto>();

    /// <summary>仅拓竹设备；只通过已鉴权通道下发。</summary>
    [JsonPropertyName("accessCodes")] public IReadOnlyDictionary<string, string> AccessCodes { get; init; }
        = new Dictionary<string, string>();

    [JsonPropertyName("alerts")] public IReadOnlyList<AlertDto> Alerts { get; init; } = Array.Empty<AlertDto>();
}

// ———————————————————————— §2 配对 ————————————————————————

public sealed record PairRequestDto
{
    [JsonPropertyName("deviceName")] public string? DeviceName { get; init; }

    [JsonPropertyName("deviceId")] public string? DeviceId { get; init; }

    [JsonPropertyName("appVersion")] public string? AppVersion { get; init; }
}

public sealed record PairResponseDto
{
    [JsonPropertyName("token")] public required string Token { get; init; }

    [JsonPropertyName("pcName")] public required string PcName { get; init; }

    [JsonPropertyName("protocolVersion")] public int ProtocolVersion { get; init; } = SyncProtocol.Version;
}

// ———————————————————————— §4 / §5 已读 ————————————————————————

public sealed record AckRequestDto
{
    [JsonPropertyName("source")] public string? Source { get; init; }
}

public sealed record AckResponseDto
{
    [JsonPropertyName("alertId")] public required string AlertId { get; init; }

    [JsonPropertyName("acknowledged")] public bool Acknowledged { get; init; } = true;

    [JsonPropertyName("acknowledgedBy")] public required string AcknowledgedBy { get; init; }

    [JsonPropertyName("acknowledgedAt")] public DateTimeOffset AcknowledgedAt { get; init; }
}

public sealed record OfflineAckDto
{
    [JsonPropertyName("alertId")] public string? AlertId { get; init; }

    /// <summary>客户端离线时记录的已读时间；缺省时按 PC 收到时间处理。</summary>
    [JsonPropertyName("ackedAt")] public DateTimeOffset? AckedAt { get; init; }
}

public sealed record AlertsSyncRequestDto
{
    [JsonPropertyName("acked")] public IReadOnlyList<OfflineAckDto>? Acked { get; init; }
}

public sealed record AlertsSyncResponseDto
{
    [JsonPropertyName("applied")] public IReadOnlyList<string> Applied { get; init; } = Array.Empty<string>();

    [JsonPropertyName("alreadyAcked")] public IReadOnlyList<string> AlreadyAcked { get; init; } = Array.Empty<string>();

    [JsonPropertyName("unknown")] public IReadOnlyList<string> Unknown { get; init; } = Array.Empty<string>();
}

// ———————————————————————— 错误响应 ————————————————————————

public sealed record ErrorResponseDto
{
    [JsonPropertyName("error")] public required string Error { get; init; }
}

// ———————————————————————— §6 WebSocket 帧 ————————————————————————

public sealed record SnapshotFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "snapshot";

    [JsonPropertyName("protocolVersion")] public int ProtocolVersion { get; init; } = SyncProtocol.Version;

    [JsonPropertyName("generatedAt")] public DateTimeOffset GeneratedAt { get; init; }

    [JsonPropertyName("devices")] public IReadOnlyList<DeviceDto> Devices { get; init; } = Array.Empty<DeviceDto>();

    [JsonPropertyName("accessCodes")] public IReadOnlyDictionary<string, string> AccessCodes { get; init; }
        = new Dictionary<string, string>();

    [JsonPropertyName("alerts")] public IReadOnlyList<AlertDto> Alerts { get; init; } = Array.Empty<AlertDto>();

    public static SnapshotFrame From(SnapshotDto snapshot) => new()
    {
        ProtocolVersion = snapshot.ProtocolVersion,
        GeneratedAt = snapshot.GeneratedAt,
        Devices = snapshot.Devices,
        AccessCodes = snapshot.AccessCodes,
        Alerts = snapshot.Alerts,
    };
}

public sealed record AccessCodesFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "accessCodes";

    [JsonPropertyName("accessCodes")] public IReadOnlyDictionary<string, string> AccessCodes { get; init; }
        = new Dictionary<string, string>();
}

public sealed record DeviceStateFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "device.state";

    [JsonPropertyName("device")] public required DeviceDto Device { get; init; }
}

public sealed record DeviceRemovedFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "device.removed";

    [JsonPropertyName("deviceId")] public required string DeviceId { get; init; }
}

public sealed record AlertRaisedFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "alert.raised";

    [JsonPropertyName("alert")] public required AlertDto Alert { get; init; }
}

public sealed record AlertAckedFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "alert.acked";

    [JsonPropertyName("alertId")] public required string AlertId { get; init; }

    [JsonPropertyName("acknowledgedBy")] public required string AcknowledgedBy { get; init; }

    [JsonPropertyName("acknowledgedAt")] public DateTimeOffset AcknowledgedAt { get; init; }
}

public sealed record PcShutdownFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "pc.shutdown";
}

public sealed record PongFrame
{
    [JsonPropertyName("type")] public string Type { get; init; } = "pong";
}
