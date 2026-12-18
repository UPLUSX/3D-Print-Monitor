using PrintMonitor.Contracts;
using static PrintMonitor.Monitoring.Tests.StatusFactory;

namespace PrintMonitor.Monitoring.Tests;

public class JobStateMachineTests
{
    private static PrinterEvent Single(IReadOnlyList<PrinterEvent> events)
    {
        Assert.Single(events);
        return events[0];
    }

    // ———————————————— 正常边沿 ————————————————

    [Fact]
    public void 首帧只建立基线_不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);

        Assert.Empty(machine.Update(Make(JobState.Printing)));
        Assert.Equal(JobState.Printing, machine.CurrentState);
    }

    [Fact]
    public void 完整任务流程产出正确的事件序列()
    {
        var machine = new JobStateMachine(DeviceId, null);

        Assert.Empty(machine.Update(Make(JobState.Idle, 0)));
        Assert.Equal(PrinterEventKind.Started, Single(machine.Update(Make(JobState.Preparing, 1))).Kind);
        // Preparing → Printing：前后都是"进行中"，不产出事件。
        Assert.Empty(machine.Update(Make(JobState.Printing, 2)));
        Assert.Equal(PrinterEventKind.Paused, Single(machine.Update(Make(JobState.Paused, 3))).Kind);
        Assert.Equal(PrinterEventKind.Resumed, Single(machine.Update(Make(JobState.Printing, 4))).Kind);

        Assert.Empty(machine.Update(Make(JobState.Finished, 5)));
        var finished = Single(machine.Update(Make(JobState.Finished, 7)));

        Assert.Equal(PrinterEventKind.Finished, finished.Kind);
        Assert.False(finished.Inferred);
        Assert.Equal(JobState.Printing, finished.FromState);
        Assert.Equal(JobState.Finished, finished.ToState);
        Assert.Equal(DeviceId, finished.DeviceId);
    }

    [Fact]
    public void 重复状态不重复产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));

        Assert.Equal(PrinterEventKind.Started, Single(machine.Update(Make(JobState.Printing, 1))).Kind);
        Assert.Empty(machine.Update(Make(JobState.Printing, 2)));
        Assert.Empty(machine.Update(Make(JobState.Printing, 3)));
        Assert.Empty(machine.Update(Make(JobState.Idle, 4)));
        Assert.Empty(machine.Update(Make(JobState.Idle, 5)));
    }

    [Fact]
    public void 进度变化但状态不变时不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Printing, 1));

        var later = Make(JobState.Printing, 2) with { ProgressPercent = 42, Layer = 100 };

        Assert.Empty(machine.Update(later));
    }

    // ———————————————— 规则 3：防误报 ————————————————

    [Fact]
    public void 从Idle直接跳到Finished不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 1)));
        Assert.Empty(machine.Update(Make(JobState.Finished, 5)));
        Assert.Equal(JobState.Finished, machine.CurrentState);
    }

    [Fact]
    public void 从Unknown直接跳到Finished不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Unknown, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 1)));
    }

    [Fact]
    public void 从Idle直接跳到Failed或Cancelled不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));

        Assert.Empty(machine.Update(Make(JobState.Failed, 1)));
    }

    [Fact]
    public void 从Printing到Finished才产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        machine.Update(Make(JobState.Finished, 1));
        Assert.Equal(PrinterEventKind.Finished, Single(machine.Update(Make(JobState.Finished, 2))).Kind);
    }

    [Fact]
    public void 从Paused到Finished也产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Paused, 1));

        machine.Update(Make(JobState.Finished, 2));
        Assert.Equal(PrinterEventKind.Finished, Single(machine.Update(Make(JobState.Finished, 3))).Kind);
    }

    // ———————————————— 规则 4：去抖 ————————————————

    [Fact]
    public void Finished第一次只进入去抖等待()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 1)));
        Assert.True(machine.IsFinishPending);
        Assert.Equal(JobState.Printing, machine.CurrentState);
    }

    [Fact]
    public void Finished第二次间隔不足一秒时不产出()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 10)));
        var events = machine.Update(Make(JobState.Finished, 10) with { Timestamp = T0.AddSeconds(10.5) });

        Assert.Empty(events);
        Assert.True(machine.IsFinishPending);
    }

    [Fact]
    public void Finished第二次间隔满一秒后产出()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 10)));
        var events = machine.Update(Make(JobState.Finished, 10) with { Timestamp = T0.AddSeconds(11) });

        Assert.Equal(PrinterEventKind.Finished, Single(events).Kind);
        Assert.False(machine.IsFinishPending);
    }

    [Fact]
    public void 去抖等待期间Snapshot仍保持旧状态_确认后才更新()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        machine.Update(Make(JobState.Finished, 1));
        Assert.Equal(JobState.Printing, machine.Snapshot().State);

        machine.Update(Make(JobState.Finished, 3));
        Assert.Equal(JobState.Finished, machine.Snapshot().State);
    }

    [Fact]
    public void 去抖期间状态又变回去则取消Finished()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Empty(machine.Update(Make(JobState.Finished, 1)));
        Assert.Empty(machine.Update(Make(JobState.Printing, 2)));
        Assert.False(machine.IsFinishPending);

        // 之后就算再看到 Finished，也必须重新走两次确认。
        Assert.Empty(machine.Update(Make(JobState.Finished, 10)));
        Assert.Empty(machine.Update(Make(JobState.Finished, 10)));
    }

    [Fact]
    public void Failed立即产出_不需要二次确认()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        var events = machine.Update(Make(JobState.Failed, 1, errorCode: "E001"));

        var ev = Single(events);
        Assert.Equal(PrinterEventKind.Failed, ev.Kind);
        Assert.Contains("E001", ev.Reason);
    }

    [Fact]
    public void Cancelled立即产出()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Equal(PrinterEventKind.Cancelled, Single(machine.Update(Make(JobState.Cancelled, 1))).Kind);
    }

    [Fact]
    public void 去抖间隔可以通过构造函数调整()
    {
        var machine = new JobStateMachine(DeviceId, null, TimeSpan.FromMilliseconds(10));
        machine.Update(Make(JobState.Printing, 0));

        machine.Update(Make(JobState.Finished, 0));
        Assert.Equal(
            PrinterEventKind.Finished,
            Single(machine.Update(Make(JobState.Finished, 0) with { Timestamp = T0.AddMilliseconds(20) })).Kind);
    }

    // ———————————————— 规则 5：漏报兜底 ————————————————

    [Fact]
    public void 重启后首帧就是Finished_推断产出完成事件()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing));

        var ev = Single(machine.Update(Make(JobState.Finished, 0)));

        Assert.Equal(PrinterEventKind.Finished, ev.Kind);
        Assert.True(ev.Inferred);
        Assert.Equal(JobState.Printing, ev.FromState);
        Assert.Equal(JobState.Finished, ev.ToState);
        Assert.False(string.IsNullOrWhiteSpace(ev.Reason));
        Assert.Contains("推断", ev.Reason);
    }

    [Theory]
    [InlineData(JobState.Printing)]
    [InlineData(JobState.Preparing)]
    [InlineData(JobState.Paused)]
    public void 持久化为进行中_首帧Finished都推断(JobState persistedState)
    {
        var machine = new JobStateMachine(DeviceId, Persisted(persistedState));

        var ev = Single(machine.Update(Make(JobState.Finished, 0)));

        Assert.Equal(PrinterEventKind.Finished, ev.Kind);
        Assert.True(ev.Inferred);
    }

    [Fact]
    public void 持久化为打印中_首帧Idle且任务变了_推断产出完成事件()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing, "job-old"));

        var ev = Single(machine.Update(Make(JobState.Idle, 0, jobKey: "job-new")));

        Assert.Equal(PrinterEventKind.Finished, ev.Kind);
        Assert.True(ev.Inferred);
        Assert.Equal(JobState.Printing, ev.FromState);
        Assert.Equal(JobState.Idle, ev.ToState);
        Assert.Contains("推断", ev.Reason);
    }

    [Fact]
    public void 持久化为打印中_首帧Idle但任务没变_不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing, "job-1"));

        Assert.Empty(machine.Update(Make(JobState.Idle, 0, jobKey: "job-1")));
    }

    [Fact]
    public void 持久化为打印中_首帧是Printing_不补发完成()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing, "job-1"));

        Assert.Empty(machine.Update(Make(JobState.Printing, 0, jobKey: "job-1")));
    }

    // ———————————————— 规则 6：重启不补发 ————————————————

    [Fact]
    public void 持久化已经是Finished且任务相同_首帧Finished不补发()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Finished, "job-1"));

        Assert.Empty(machine.Update(Make(JobState.Finished, 0, jobKey: "job-1")));
        Assert.Empty(machine.Update(Make(JobState.Finished, 5, jobKey: "job-1")));
        Assert.Equal(JobState.Finished, machine.CurrentState);
    }

    [Fact]
    public void 没有持久化状态时首帧Finished不产出事件()
    {
        var machine = new JobStateMachine(DeviceId, null);

        Assert.Empty(machine.Update(Make(JobState.Finished, 0)));
    }

    // ———————————————— 离线 / 在线 ————————————————

    [Fact]
    public void Online为false时产出Offline()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));

        var ev = Single(machine.Update(Make(JobState.Idle, 1, online: false)));

        Assert.Equal(PrinterEventKind.Offline, ev.Kind);
        Assert.Equal(JobState.Offline, ev.ToState);
    }

    [Fact]
    public void State为Offline时产出Offline()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));

        Assert.Equal(PrinterEventKind.Offline, Single(machine.Update(Make(JobState.Offline, 1))).Kind);
    }

    [Fact]
    public void 从Offline恢复产出Online()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Idle, 2));

        Assert.Equal(PrinterEventKind.Online, Single(events).Kind);
    }

    [Fact]
    public void 断线后恢复同一个任务不会重复报Started()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        Assert.Equal(PrinterEventKind.Started, Single(machine.Update(Make(JobState.Printing, 1))).Kind);

        machine.Update(Make(JobState.Offline, 2));
        var events = machine.Update(Make(JobState.Printing, 3));

        Assert.Equal(PrinterEventKind.Online, Single(events).Kind);
    }

    [Fact]
    public void 断线后恢复的是新任务则补报Started()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Printing, 1, jobKey: "job-1"));
        machine.Update(Make(JobState.Offline, 2));

        var events = machine.Update(Make(JobState.Printing, 3, jobKey: "job-2"));

        Assert.Equal(2, events.Count);
        Assert.Contains(events, e => e.Kind == PrinterEventKind.Online);
        Assert.Contains(events, e => e.Kind == PrinterEventKind.Started);
    }

    // ———————————————— 规则 3 扩展：断线期间结束的任务补报 ————————————————

    [Fact]
    public void 断线期间完成_恢复连接时补报Finished并标记为推断()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Finished, 2));

        Assert.Contains(events, e => e.Kind == PrinterEventKind.Online);
        var finished = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Finished));
        Assert.True(finished.Inferred);
        Assert.Equal(JobState.Printing, finished.FromState);
        Assert.Equal(JobState.Finished, finished.ToState);
        Assert.Contains("断线期间完成", finished.Reason);
    }

    [Fact]
    public void 断线期间失败_恢复连接时补报Failed并标记为推断()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Failed, 2, errorCode: "E001"));

        var failed = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Failed));
        Assert.True(failed.Inferred);
        Assert.Equal(JobState.Printing, failed.FromState);
        Assert.Equal(JobState.Failed, failed.ToState);
        Assert.Contains("断线期间失败", failed.Reason);
        Assert.Contains("E001", failed.Reason);
    }

    [Fact]
    public void 断线期间取消_恢复连接时补报Cancelled并标记为推断()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Cancelled, 2));

        var cancelled = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Cancelled));
        Assert.True(cancelled.Inferred);
        Assert.Equal(JobState.Printing, cancelled.FromState);
        Assert.Equal(JobState.Cancelled, cancelled.ToState);
        Assert.Contains("断线期间取消", cancelled.Reason);
    }

    [Fact]
    public void 断线期间任务被清掉_恢复后Idle且任务标识变了_补报Finished()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0, jobKey: "job-1"));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Idle, 2, jobKey: "job-2"));

        var finished = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Finished));
        Assert.True(finished.Inferred);
        Assert.Equal(JobState.Printing, finished.FromState);
        Assert.Equal(JobState.Idle, finished.ToState);
        Assert.Contains("断线期间结束", finished.Reason);
    }

    [Fact]
    public void 断线期间任务被清掉_恢复后Idle且任务标识没变_保守不补报()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0, jobKey: "job-1"));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Idle, 2, jobKey: "job-1"));

        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Finished);
        Assert.Contains(events, e => e.Kind == PrinterEventKind.Online);
    }

    [Fact]
    public void 断线前是空闲_恢复后Finished_不补报()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Finished, 2));

        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Finished);
        Assert.Contains(events, e => e.Kind == PrinterEventKind.Online);
    }

    [Fact]
    public void 断线前是空闲锁存态_恢复后仍是Finished_不补报()
    {
        // 断线前设备就是"已完成"锁存态，恢复后还是 Finished：没有任务在断线期间结束，不补报。
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Finished, 1));
        machine.Update(Make(JobState.Finished, 2));
        machine.Update(Make(JobState.Offline, 3));

        var events = machine.Update(Make(JobState.Finished, 4));

        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Finished);
        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Failed);
        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Cancelled);
    }

    [Fact]
    public void 断线前是空闲_恢复后Failed或Cancelled_不补报()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Idle, 0));
        machine.Update(Make(JobState.Offline, 1));

        Assert.DoesNotContain(machine.Update(Make(JobState.Failed, 2)), e => e.Kind == PrinterEventKind.Failed);
    }

    [Theory]
    [InlineData(JobState.Printing)]
    [InlineData(JobState.Preparing)]
    [InlineData(JobState.Paused)]
    public void 断线前是进行中的任意一种_恢复后Finished都补报(JobState stateBeforeOffline)
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(stateBeforeOffline, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Finished, 2));

        var finished = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Finished));
        Assert.True(finished.Inferred);
        Assert.Equal(stateBeforeOffline, finished.FromState);
    }

    [Fact]
    public void 断线期间完成后不再重复补报()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));
        machine.Update(Make(JobState.Finished, 2));

        Assert.Empty(machine.Update(Make(JobState.Finished, 5)));
    }

    [Fact]
    public void 断线期间补报后Snapshot反映新状态()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));
        machine.Update(Make(JobState.Finished, 2));

        Assert.Equal(JobState.Finished, machine.Snapshot().State);
    }

    [Fact]
    public void 持久化为打印中且首帧就离线_恢复后Finished补报()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing, "job-1"));
        machine.Update(Make(JobState.Offline, 0));

        var events = machine.Update(Make(JobState.Finished, 1));

        var finished = Assert.Single(events.Where(e => e.Kind == PrinterEventKind.Finished));
        Assert.True(finished.Inferred);
        Assert.Equal(JobState.Printing, finished.FromState);
    }

    [Fact]
    public void 断线恢复后仍在打印_不补报任何结束事件()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Offline, 1));

        var events = machine.Update(Make(JobState.Printing, 2));

        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Finished);
        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Failed);
        Assert.DoesNotContain(events, e => e.Kind == PrinterEventKind.Cancelled);
    }

    [Fact]
    public void 首帧就是Offline时也产出离线事件()
    {
        var machine = new JobStateMachine(DeviceId, null);

        var ev = Single(machine.Update(Make(JobState.Offline, 0)));

        Assert.Equal(PrinterEventKind.Offline, ev.Kind);
        Assert.Equal(JobState.Unknown, ev.FromState);
        Assert.Equal(JobState.Offline, ev.ToState);
    }

    [Fact]
    public void 持久化为打印中但首帧Offline_不推断完成()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Printing));

        var ev = Single(machine.Update(Make(JobState.Offline, 0)));

        Assert.Equal(PrinterEventKind.Offline, ev.Kind);
        Assert.False(ev.Inferred);
    }

    // ———————————————— Snapshot ————————————————

    [Fact]
    public void Snapshot反映最新确认的状态()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0, jobKey: "job-9"));

        var snapshot = machine.Snapshot();

        Assert.Equal(DeviceId, snapshot.DeviceId);
        Assert.Equal(JobState.Printing, snapshot.State);
        Assert.Equal("job-9", snapshot.JobKey);
        Assert.Equal("cube.gcode", snapshot.FileName);
    }

    [Fact]
    public void Snapshot在状态变化后立即更新()
    {
        var machine = new JobStateMachine(DeviceId, null);
        machine.Update(Make(JobState.Printing, 0));
        machine.Update(Make(JobState.Paused, 1));

        Assert.Equal(JobState.Paused, machine.Snapshot().State);
    }

    [Fact]
    public void 构造时没有持久化状态则Snapshot为Unknown()
    {
        var machine = new JobStateMachine(DeviceId, null);

        Assert.Equal(JobState.Unknown, machine.Snapshot().State);
        Assert.Equal(DeviceId, machine.Snapshot().DeviceId);
    }

    [Fact]
    public void 持久化状态会被Snapshot继承()
    {
        var machine = new JobStateMachine(DeviceId, Persisted(JobState.Paused, "job-7"));

        var snapshot = machine.Snapshot();

        Assert.Equal(JobState.Paused, snapshot.State);
        Assert.Equal("job-7", snapshot.JobKey);
    }

    [Fact]
    public void 设备主键为空时抛异常()
    {
        Assert.Throws<ArgumentException>(() => new JobStateMachine(" ", null));
    }

    [Fact]
    public void 状态为null时抛异常()
    {
        var machine = new JobStateMachine(DeviceId, null);

        Assert.Throws<ArgumentNullException>(() => machine.Update(null!));
    }
}
