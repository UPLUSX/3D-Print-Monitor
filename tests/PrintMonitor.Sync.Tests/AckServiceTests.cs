using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>§4 已读幂等 + §5 离线补交（时间取较早者、分类、历史保留）。</summary>
public class AckServiceTests
{
    private static readonly DateTimeOffset T0 = new(2026, 12, 15, 12, 0, 0, TimeSpan.Zero);

    private sealed class Clock
    {
        public DateTimeOffset Now { get; set; } = T0;

        public DateTimeOffset Read() => Now;
    }

    private static (SyncAlertStore Store, AckService Acks, Clock Clock) Create()
    {
        var clock = new Clock();
        var store = new SyncAlertStore();
        var acks = new AckService(store, clock.Read);
        return (store, acks, clock);
    }

    [Fact]
    public void 首次ack生效_广播一次且记录确认方与时间()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("AA:BB:CC:DD:EE:FF", SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时", T0.AddSeconds(-5));
        var events = new List<AlertAckedEventArgs>();
        acks.Acknowledged += (_, e) => events.Add(e);

        clock.Now = T0.AddSeconds(10);
        var outcome = acks.Acknowledge(alertId, AckService.SourceAndroid);

        Assert.Equal(AckState.Applied, outcome.State);
        Assert.True(outcome.Record!.Acknowledged);
        Assert.Equal("android", outcome.Record.AcknowledgedBy);
        Assert.Equal(T0.AddSeconds(10), outcome.Record.AcknowledgedAt);
        Assert.Single(events);
        Assert.Equal(alertId, events[0].AlertId);
        Assert.Equal("android", events[0].AcknowledgedBy);
    }

    [Fact]
    public void 重复ack返回AlreadyAcked_不覆盖第一次确认方与时间_也不再广播()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("AA:BB:CC:DD:EE:FF", SyncAlertKind.Failed, "打印失败", "书房 P1S · 喷嘴堵头", T0);
        var events = 0;
        acks.Acknowledged += (_, _) => events++;

        clock.Now = T0.AddSeconds(5);
        Assert.Equal(AckState.Applied, acks.Acknowledge(alertId, AckService.SourceAndroid).State);

        clock.Now = T0.AddSeconds(30);
        var second = acks.Acknowledge(alertId, AckService.SourcePc);

        Assert.Equal(AckState.AlreadyAcked, second.State);
        Assert.Equal("android", second.Record!.AcknowledgedBy);
        Assert.Equal(T0.AddSeconds(5), second.Record.AcknowledgedAt);
        Assert.Equal(1, events);
    }

    [Fact]
    public void PC先已读_安卓再ack得到AlreadyAcked()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("AA:BB:CC:DD:EE:FF", SyncAlertKind.Cancelled, "任务被取消", "书房 P1S", T0);
        clock.Now = T0.AddSeconds(1);

        var pc = acks.Acknowledge(alertId, AckService.SourcePc);
        var android = acks.Acknowledge(alertId, AckService.SourceAndroid);

        Assert.Equal(AckState.Applied, pc.State);
        Assert.Equal("pc", pc.Record!.AcknowledgedBy);
        Assert.Equal(AckState.AlreadyAcked, android.State);
        Assert.Equal("pc", android.Record!.AcknowledgedBy);
    }

    [Fact]
    public void 不存在的警报_返回NotFound()
    {
        var (_, acks, _) = Create();
        Assert.Equal(AckState.NotFound, acks.Acknowledge("no-such-alert", AckService.SourceAndroid).State);
        Assert.Equal(AckState.NotFound, acks.Acknowledge("", AckService.SourceAndroid).State);
    }

    [Fact]
    public void 已读后从活动列表消失_但历史保留且可区分404与409()
    {
        var (store, acks, clock) = Create();
        var acked = store.Register("dev-1", SyncAlertKind.Failed, "打印失败", "设备 A", T0.AddSeconds(-2));
        var active = store.Register("dev-2", SyncAlertKind.Offline, "设备离线", "设备 B", T0.AddSeconds(-1));

        clock.Now = T0;
        acks.Acknowledge(acked, AckService.SourceAndroid);

        Assert.Equal(new[] { active }, store.GetActive().Select(a => a.AlertId).ToArray());
        Assert.Equal(2, store.GetHistory().Count);
        var history = store.GetHistory().Single(a => a.AlertId == acked);
        Assert.True(history.Acknowledged);
        Assert.Equal(AckState.AlreadyAcked, acks.Acknowledge(acked, AckService.SourceAndroid).State);
        Assert.Equal(AckState.NotFound, acks.Acknowledge("missing", AckService.SourceAndroid).State);
    }

    [Fact]
    public void 离线补交_分类为applied_alreadyAcked_unknown()
    {
        var (store, acks, clock) = Create();
        var fresh = store.Register("dev-1", SyncAlertKind.Failed, "打印失败", "A", T0.AddSeconds(-10));
        var already = store.Register("dev-2", SyncAlertKind.Offline, "设备离线", "B", T0.AddSeconds(-10));
        clock.Now = T0.AddSeconds(-5);
        acks.Acknowledge(already, AckService.SourcePc);
        clock.Now = T0;

        var outcome = acks.AcknowledgeBatch(new[]
        {
            new OfflineAckItem(fresh, T0.AddSeconds(-8)),
            new OfflineAckItem(already, T0.AddSeconds(-9)),
            new OfflineAckItem("ghost-alert", T0.AddSeconds(-9)),
        });

        Assert.Equal(new[] { fresh }, outcome.Applied);
        Assert.Equal(new[] { already }, outcome.AlreadyAcked);
        Assert.Equal(new[] { "ghost-alert" }, outcome.Unknown);
        Assert.True(store.Get(fresh)!.Acknowledged);
        Assert.Equal("android", store.Get(fresh)!.AcknowledgedBy);
        // 已被 PC 确认的保留 PC 的确认时间，不被补交覆盖
        Assert.Equal("pc", store.Get(already)!.AcknowledgedBy);
        Assert.Equal(T0.AddSeconds(-5), store.Get(already)!.AcknowledgedAt);
    }

    [Fact]
    public void 离线补交_取PC收到时间与客户端时间的较早者()
    {
        var (store, acks, clock) = Create();
        var earlier = store.Register("dev-1", SyncAlertKind.Failed, "打印失败", "A", T0.AddMinutes(-10));
        var future = store.Register("dev-2", SyncAlertKind.Failed, "打印失败", "B", T0.AddMinutes(-10));
        var missing = store.Register("dev-3", SyncAlertKind.Failed, "打印失败", "C", T0.AddMinutes(-10));
        clock.Now = T0;

        var outcome = acks.AcknowledgeBatch(new[]
        {
            new OfflineAckItem(earlier, T0.AddSeconds(-120)),       // 客户端更早 → 用客户端时间
            new OfflineAckItem(future, T0.AddSeconds(3600)),        // 客户端时钟超前 → 用 PC 时间
            new OfflineAckItem(missing, null),                      // 没带 ackedAt → 用 PC 时间
        });

        Assert.Equal(3, outcome.Applied.Count);
        Assert.Equal(T0.AddSeconds(-120), store.Get(earlier)!.AcknowledgedAt);
        Assert.Equal(T0, store.Get(future)!.AcknowledgedAt);
        Assert.Equal(T0, store.Get(missing)!.AcknowledgedAt);
        Assert.All(outcome.Applied, id => Assert.Equal("android", store.Get(id)!.AcknowledgedBy));
    }

    [Fact]
    public void 离线补交_同批重复alertId_第一条applied其余alreadyAcked_且只广播一次()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("dev-1", SyncAlertKind.Failed, "打印失败", "A", T0.AddSeconds(-10));
        var broadcast = new List<string>();
        acks.Acknowledged += (_, e) => broadcast.Add(e.AlertId);
        clock.Now = T0;

        var outcome = acks.AcknowledgeBatch(new[]
        {
            new OfflineAckItem(alertId, T0.AddSeconds(-3)),
            new OfflineAckItem(alertId, T0.AddSeconds(-2)),
        });

        Assert.Equal(new[] { alertId }, outcome.Applied);
        Assert.Equal(new[] { alertId }, outcome.AlreadyAcked);
        Assert.Empty(outcome.Unknown);
        Assert.Single(broadcast);
        // 第一次生效的时间（较早者）不被第二条覆盖
        Assert.Equal(T0.AddSeconds(-3), store.Get(alertId)!.AcknowledgedAt);
    }

    [Fact]
    public void 离线补交_已读后广播alert_acked且后续重复批次进入alreadyAcked()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("dev-1", SyncAlertKind.Offline, "设备离线", "A", T0.AddSeconds(-10));
        var events = new List<AlertAckedEventArgs>();
        acks.Acknowledged += (_, e) => events.Add(e);
        clock.Now = T0;

        var first = acks.AcknowledgeBatch(new[] { new OfflineAckItem(alertId, T0.AddSeconds(-4)) });
        var second = acks.AcknowledgeBatch(new[] { new OfflineAckItem(alertId, T0.AddSeconds(-4)) });

        Assert.Equal(new[] { alertId }, first.Applied);
        Assert.Equal(new[] { alertId }, second.AlreadyAcked);
        Assert.Empty(second.Applied);
        Assert.Single(events);
        Assert.Equal(T0.AddSeconds(-4), events[0].AcknowledgedAt);
    }

    [Fact]
    public void 已恢复的警报也能被已读()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("dev-1", SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时", T0);
        var recovered = store.MarkRecovered(alertId, LanSyncHost.RecoveredTitle);
        Assert.NotNull(recovered);
        Assert.Equal(SyncAlertKind.Recovered, recovered!.Kind);
        Assert.Equal("设备恢复在线", recovered.Title);
        Assert.Equal(alertId, recovered.AlertId);

        clock.Now = T0.AddSeconds(5);
        var outcome = acks.Acknowledge(alertId, AckService.SourceAndroid);
        Assert.Equal(AckState.Applied, outcome.State);
        Assert.Empty(store.GetActive());
        Assert.Single(store.GetHistory());
    }

    [Fact]
    public void 更新已读警报无效_未读警报可更新()
    {
        var (store, acks, clock) = Create();
        var alertId = store.Register("dev-1", SyncAlertKind.Offline, "设备离线", "书房 P1S", T0);

        var updated = store.Update(alertId, SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时");
        Assert.NotNull(updated);
        Assert.Equal("书房 P1S · 连接超时", updated!.Detail);
        Assert.Null(store.Update(alertId, SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时")); // 无变化不重复广播

        clock.Now = T0.AddSeconds(1);
        acks.Acknowledge(alertId, AckService.SourceAndroid);
        Assert.Null(store.Update(alertId, SyncAlertKind.Offline, "设备离线", "不应覆盖"));
        Assert.Null(store.MarkRecovered(alertId, "设备恢复在线"));
    }

    [Fact]
    public void 恢复只对未读离线警报生效_且不新增alertId()
    {
        var (store, _, _) = Create();
        var offline = store.Register("dev-1", SyncAlertKind.Offline, "设备离线", "A", T0);
        var failed = store.Register("dev-2", SyncAlertKind.Failed, "打印失败", "B", T0);

        Assert.NotNull(store.MarkRecovered(offline, "设备恢复在线"));
        Assert.Equal(SyncAlertKind.Recovered, store.Get(offline)!.Kind);
        Assert.Null(store.MarkRecovered(offline, "设备恢复在线")); // 重复恢复无变化

        Assert.Null(store.MarkRecovered(failed, "设备恢复在线")); // 只有离线警报有"已恢复"语义
        Assert.Equal(2, store.GetActive().Count);
    }
}
