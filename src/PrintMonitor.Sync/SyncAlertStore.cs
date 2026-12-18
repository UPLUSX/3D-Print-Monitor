namespace PrintMonitor.Sync;

/// <summary>同步层的一条警报（含已读历史）。不持久化：与 PC 端异常列表同生命周期，重启后由状态快照重建。</summary>
public sealed record SyncAlertRecord
{
    public required string AlertId { get; init; }

    public required string DeviceId { get; init; }

    public required SyncAlertKind Kind { get; init; }

    public required string Title { get; init; }

    public required string Detail { get; init; }

    public DateTimeOffset CreatedAt { get; init; }

    public bool Acknowledged { get; init; }

    /// <summary>"pc" | "android" | null。</summary>
    public string? AcknowledgedBy { get; init; }

    public DateTimeOffset? AcknowledgedAt { get; init; }

    public AlertDto ToDto() => new()
    {
        AlertId = AlertId,
        DeviceId = DeviceId,
        Kind = SyncProtocol.ToWire(Kind),
        Title = Title,
        Detail = Detail,
        CreatedAt = CreatedAt,
        Acknowledged = Acknowledged,
        AcknowledgedBy = AcknowledgedBy,
        AcknowledgedAt = AcknowledgedAt,
    };
}

public enum AckState
{
    /// <summary>本次调用把警报从未读改为已读。</summary>
    Applied,

    /// <summary>之前已被任一端确认（幂等：409 already_acked）。</summary>
    AlreadyAcked,

    /// <summary>警报不存在（404 not_found）。</summary>
    NotFound,
}

public sealed record AckOutcome(AckState State, SyncAlertRecord? Record);

/// <summary>
/// 同步层的警报登记表：PC 端异常列表（AlertCenter）负责产生/移除，这里保存权威的 alertId 与已读状态。
/// 已读后警报从「活动列表」消失（不再进 snapshot），但记录仍保留在本表里作为历史，
/// 所以重复 ack 返回 already_acked 而不是 not_found。
/// </summary>
public sealed class SyncAlertStore
{
    private readonly object _gate = new();
    private readonly Dictionary<string, SyncAlertRecord> _byId = new(StringComparer.Ordinal);

    /// <summary>登记一条新警报（PC 端 AlertCenter 产生时调用），返回生成的全局唯一 alertId。</summary>
    public string Register(string deviceId, SyncAlertKind kind, string title, string detail, DateTimeOffset createdAt)
    {
        string alertId;
        do
        {
            alertId = Guid.NewGuid().ToString("N");
        }
        while (_byId.ContainsKey(alertId));

        var record = new SyncAlertRecord
        {
            AlertId = alertId,
            DeviceId = deviceId ?? string.Empty,
            Kind = kind,
            Title = title ?? string.Empty,
            Detail = detail ?? string.Empty,
            CreatedAt = createdAt.ToUniversalTime(),
        };

        lock (_gate)
        {
            _byId[alertId] = record;
        }

        return alertId;
    }

    public SyncAlertRecord? Get(string alertId)
    {
        if (string.IsNullOrEmpty(alertId))
        {
            return null;
        }

        lock (_gate)
        {
            return _byId.TryGetValue(alertId, out var record) ? record : null;
        }
    }

    /// <summary>
    /// 更新未读警报的 kind / title / detail（例如诊断日志补全了离线原因、已恢复的警报又进入同一异常）。
    /// 已读警报不再更新，返回 null。
    /// </summary>
    public SyncAlertRecord? Update(string alertId, SyncAlertKind kind, string title, string detail)
    {
        if (string.IsNullOrEmpty(alertId))
        {
            return null;
        }

        lock (_gate)
        {
            if (!_byId.TryGetValue(alertId, out var current) || current.Acknowledged)
            {
                return null;
            }

            if (current.Kind == kind && current.Title == title && current.Detail == detail)
            {
                return null;
            }

            var updated = current with { Kind = kind, Title = title, Detail = detail };
            _byId[alertId] = updated;
            return updated;
        }
    }

    /// <summary>
    /// 设备恢复在线：把未读的离线警报改成 Recovered（保留同一 alertId，不新增）。
    /// 已读或非离线警报返回 null。
    /// </summary>
    public SyncAlertRecord? MarkRecovered(string alertId, string recoveredTitle, string? detail = null)
    {
        if (string.IsNullOrEmpty(alertId))
        {
            return null;
        }

        lock (_gate)
        {
            if (!_byId.TryGetValue(alertId, out var current)
                || current.Acknowledged
                || current.Kind != SyncAlertKind.Offline)
            {
                return null;
            }

            var updated = current with
            {
                Kind = SyncAlertKind.Recovered,
                Title = recoveredTitle,
                Detail = detail ?? current.Detail,
            };
            _byId[alertId] = updated;
            return updated;
        }
    }

    /// <summary>把警报标为已读。第一次生效，重复调用返回 AlreadyAcked（保留第一次的确认方与时间）。</summary>
    public AckOutcome Acknowledge(string alertId, string acknowledgedBy, DateTimeOffset acknowledgedAt)
    {
        if (string.IsNullOrEmpty(alertId))
        {
            return new AckOutcome(AckState.NotFound, null);
        }

        lock (_gate)
        {
            if (!_byId.TryGetValue(alertId, out var current))
            {
                return new AckOutcome(AckState.NotFound, null);
            }

            if (current.Acknowledged)
            {
                return new AckOutcome(AckState.AlreadyAcked, current);
            }

            var updated = current with
            {
                Acknowledged = true,
                AcknowledgedBy = acknowledgedBy,
                AcknowledgedAt = acknowledgedAt.ToUniversalTime(),
            };
            _byId[alertId] = updated;
            return new AckOutcome(AckState.Applied, updated);
        }
    }

    /// <summary>未读警报，最新在前（snapshot.alerts 与 alert 广播用）。</summary>
    public IReadOnlyList<SyncAlertRecord> GetActive()
    {
        lock (_gate)
        {
            return _byId.Values
                .Where(a => !a.Acknowledged)
                .OrderByDescending(a => a.CreatedAt)
                .ThenBy(a => a.AlertId, StringComparer.Ordinal)
                .ToList();
        }
    }

    /// <summary>全部警报（含已读历史），最新在前。</summary>
    public IReadOnlyList<SyncAlertRecord> GetHistory()
    {
        lock (_gate)
        {
            return _byId.Values
                .OrderByDescending(a => a.CreatedAt)
                .ThenBy(a => a.AlertId, StringComparer.Ordinal)
                .ToList();
        }
    }
}
