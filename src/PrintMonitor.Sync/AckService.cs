namespace PrintMonitor.Sync;

public sealed class AlertAckedEventArgs : EventArgs
{
    public AlertAckedEventArgs(SyncAlertRecord record)
    {
        Record = record;
        AlertId = record.AlertId;
        AcknowledgedBy = record.AcknowledgedBy ?? "android";
        AcknowledgedAt = record.AcknowledgedAt ?? DateTimeOffset.UtcNow;
    }

    public string AlertId { get; }

    public string AcknowledgedBy { get; }

    public DateTimeOffset AcknowledgedAt { get; }

    /// <summary>已读后的警报记录（Acknowledged = true，含最终确认方与时间）。</summary>
    public SyncAlertRecord Record { get; }
}

/// <summary>POST /alerts/sync 的一条补交项。</summary>
public sealed record OfflineAckItem(string AlertId, DateTimeOffset? AckedAt);

/// <summary>POST /alerts/sync 的处理结果。</summary>
public sealed record SyncBatchOutcome(
    IReadOnlyList<string> Applied,
    IReadOnlyList<string> AlreadyAcked,
    IReadOnlyList<string> Unknown);

/// <summary>
/// 协议 §4 已读 + §5 离线补交。PC 是权威：
///  - 任一端确认都走这里，第一次生效，重复确认返回 already_acked（不覆盖第一次的确认方/时间）；
///  - 只在「第一次从未读变成已读」时触发 <see cref="Acknowledged"/>，由宿主广播 alert.acked 并通知 PC 界面移除；
///  - 离线补交以 PC 收到时间与客户端 ackedAt 的较早者作为 acknowledgedAt。
/// </summary>
public sealed class AckService
{
    public const string SourcePc = "pc";
    public const string SourceAndroid = "android";

    private readonly SyncAlertStore _store;
    private readonly Func<DateTimeOffset> _utcNow;

    public AckService(SyncAlertStore store, Func<DateTimeOffset>? utcNow = null)
    {
        _store = store ?? throw new ArgumentNullException(nameof(store));
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
    }

    /// <summary>某条警报第一次被确认时触发（已读即广播）。</summary>
    public event EventHandler<AlertAckedEventArgs>? Acknowledged;

    /// <summary>单条 ack（§4）。<paramref name="source"/> 为 "pc" 或 "android"。</summary>
    public AckOutcome Acknowledge(string alertId, string source)
    {
        var now = _utcNow();
        var by = NormalizeSource(source);
        var outcome = _store.Acknowledge(alertId, by, now);
        if (outcome.State == AckState.Applied && outcome.Record is not null)
        {
            RaiseAcknowledged(outcome.Record);
        }

        return outcome;
    }

    /// <summary>
    /// 批量补交离线已读（§5）。按请求顺序处理并分别归入 applied / alreadyAcked / unknown；
    /// 同一批里重复的 alertId：第一条 applied，后续 appears 在 alreadyAcked。
    /// </summary>
    public SyncBatchOutcome AcknowledgeBatch(IReadOnlyList<OfflineAckItem> items)
    {
        ArgumentNullException.ThrowIfNull(items);

        var now = _utcNow();
        var applied = new List<string>();
        var already = new List<string>();
        var unknown = new List<string>();
        var appliedRecords = new List<SyncAlertRecord>();

        foreach (var item in items)
        {
            var alertId = item?.AlertId ?? string.Empty;
            if (alertId.Length == 0)
            {
                unknown.Add(alertId);
                continue;
            }

            // §5：以 PC 收到的时间与客户端 ackedAt 取较早者为准。
            var effectiveAt = now;
            if (item!.AckedAt is { } clientAt)
            {
                var normalized = clientAt.ToUniversalTime();
                if (normalized < effectiveAt)
                {
                    effectiveAt = normalized;
                }
            }

            var outcome = _store.Acknowledge(alertId, SourceAndroid, effectiveAt);
            switch (outcome.State)
            {
                case AckState.Applied:
                    applied.Add(alertId);
                    if (outcome.Record is not null)
                    {
                        appliedRecords.Add(outcome.Record);
                    }

                    break;
                case AckState.AlreadyAcked:
                    already.Add(alertId);
                    break;
                default:
                    unknown.Add(alertId);
                    break;
            }
        }

        foreach (var record in appliedRecords)
        {
            RaiseAcknowledged(record);
        }

        return new SyncBatchOutcome(applied, already, unknown);
    }

    /// <summary>只接受协议里的两个确认方；HTTP 入口固定传 android，PC 界面固定传 pc。</summary>
    public static string NormalizeSource(string? source)
        => string.Equals(source, SourcePc, StringComparison.OrdinalIgnoreCase) ? SourcePc : SourceAndroid;

    private void RaiseAcknowledged(SyncAlertRecord record)
    {
        var handler = Acknowledged;
        if (handler is null)
        {
            return;
        }

        try
        {
            handler.Invoke(this, new AlertAckedEventArgs(record));
        }
        catch (Exception)
        {
            // 已读已经落库（内存权威状态已更新）；广播/界面回调出错不能把已读回滚，也不能让 HTTP 500。
        }
    }
}
