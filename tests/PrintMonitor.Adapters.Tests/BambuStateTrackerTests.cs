using System;
using System.Text.Json.Nodes;
using PrintMonitor.Adapters;
using PrintMonitor.Adapters.Bambu;
using PrintMonitor.Contracts;
using Xunit;

namespace PrintMonitor.Adapters.Tests;

public class BambuStateTrackerTests
{
    private const string DeviceId = "AA:BB:CC:DD:EE:01";

    // 实测全量报文（A1 mini 打印中）里的关键字段
    private const string FullRunning = """
        {"print":{"nozzle_temper":239.90625,"bed_temper":70.09375,"chamber_temper":5,
        "mc_print_stage":"2","mc_percent":28,"mc_remaining_time":78,
        "gcode_state":"RUNNING","task_id":"0","subtask_id":"0",
        "subtask_name":"吊坠D定制7x7A1mini.swap.3mf","gcode_file":"吊坠D定制7x7A1mini.swap.3mf",
        "print_type":"local","layer_num":33,"total_layer_num":0,"hms":[],"print_error":0}}
        """;

    [Theory]
    [InlineData("IDLE", JobState.Idle)]
    [InlineData("PREPARE", JobState.Preparing)]
    [InlineData("RUNNING", JobState.Printing)]
    [InlineData("PAUSE", JobState.Paused)]
    [InlineData("FINISH", JobState.Finished)]
    [InlineData("FAILED", JobState.Failed)]
    [InlineData("running", JobState.Printing)]
    [InlineData("SOMETHING_ELSE", JobState.Unknown)]
    [InlineData(null, JobState.Unknown)]
    public void MapState_按_gcode_state_映射(string? gcodeState, JobState expected)
    {
        Assert.Equal(expected, BambuStateTracker.MapState(gcodeState));
    }

    [Fact]
    public void 状态判定只看_gcode_state_不看_mc_print_stage()
    {
        var tracker = new BambuStateTracker();

        // 实测：FINISH 时 mc_print_stage 会从 "2" 变成 "1"，print_type 从 local 变成 idle。
        tracker.Apply("""{"print":{"gcode_state":"RUNNING","mc_print_stage":"2","print_type":"local","subtask_name":"a.3mf"}}""");
        tracker.Apply("""{"print":{"gcode_state":"FINISH","mc_print_stage":"1","print_type":"idle"}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Finished, status.State);
    }

    [Fact]
    public void 全量报文_归一化出状态进度温度文件名()
    {
        var tracker = new BambuStateTracker();
        Assert.True(tracker.Apply(FullRunning));

        var status = tracker.Build(DeviceId);

        Assert.True(status.Online);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(28d, status.ProgressPercent);
        Assert.Equal(78, status.RemainingMinutes);
        Assert.Equal("吊坠D定制7x7A1mini.swap.3mf", status.FileName);
        Assert.Equal(239.90625d, status.NozzleTemp);
        Assert.Equal(70.09375d, status.BedTemp);
        Assert.Equal(33, status.Layer);

        // total_layer_num 为 0 时要容错成 null，而不是 0。
        Assert.Null(status.TotalLayers);
        Assert.Null(status.ErrorCode);
    }

    [Fact]
    public void 增量报文_只带一个字段时_其余字段沿用合并镜像()
    {
        var tracker = new BambuStateTracker();
        tracker.Apply(FullRunning);

        // 实测增量报文经常只带一两个字段。
        tracker.Apply("""{"print":{"nozzle_temper":240.5,"command":"push_status","msg":1,"sequence_id":"51372"}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(28d, status.ProgressPercent);
        Assert.Equal(78, status.RemainingMinutes);
        Assert.Equal(240.5d, status.NozzleTemp);
        Assert.Equal("吊坠D定制7x7A1mini.swap.3mf", status.FileName);
    }

    [Fact]
    public void 增量报文_缺失关键字段时不崩()
    {
        var tracker = new BambuStateTracker();
        tracker.Apply("""{"print":{"sequence_id":"1"}}""");
        tracker.Apply("""{"print":{}}""");
        tracker.Apply("not json");
        tracker.Apply("""{"info":{"foo":1}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Unknown, status.State);
        Assert.Null(status.ProgressPercent);
        Assert.Null(status.FileName);
        Assert.Null(status.JobKey);
    }

    [Fact]
    public void 列表整体替换_字典递归合并()
    {
        var target = JsonNode.Parse("""{"a":{"b":1,"c":2},"list":[1,2,3]}""")!.AsObject();
        var patch = JsonNode.Parse("""{"a":{"c":9,"d":4},"list":[7]}""")!.AsObject();

        JsonTool.Merge(target, patch);

        Assert.Equal(1, target["a"]!["b"]!.GetValue<int>());
        Assert.Equal(9, target["a"]!["c"]!.GetValue<int>());
        Assert.Equal(4, target["a"]!["d"]!.GetValue<int>());
        Assert.Single(target["list"]!.AsArray());
        Assert.Equal(7, target["list"]![0]!.GetValue<int>());
    }

    [Fact]
    public void JobKey_同一任务内保持不变()
    {
        var tracker = new BambuStateTracker();
        var t0 = DateTimeOffset.FromUnixTimeSeconds(1_797_094_000);

        tracker.Apply("""{"print":{"gcode_state":"PREPARE","subtask_name":"a.3mf"}}""", t0);
        var first = tracker.Build(DeviceId);

        tracker.Apply("""{"print":{"gcode_state":"RUNNING","mc_percent":10}}""", t0.AddSeconds(5));
        var second = tracker.Build(DeviceId);

        tracker.Apply("""{"print":{"gcode_state":"RUNNING","mc_percent":50}}""", t0.AddSeconds(600));
        var third = tracker.Build(DeviceId);

        Assert.Equal("a.3mf|1797094000", first.JobKey);
        Assert.Equal(first.JobKey, second.JobKey);
        Assert.Equal(first.JobKey, third.JobKey);
    }

    [Fact]
    public void JobKey_重打同一文件时必然变化()
    {
        // 实测：本地打印 task_id 恒为 0，同一文件连打两次旧的 JobKey 方案完全一样。
        var tracker = new BambuStateTracker();
        var t0 = DateTimeOffset.FromUnixTimeSeconds(1_797_094_000);

        tracker.Apply("""{"print":{"gcode_state":"PREPARE","task_id":"0","subtask_name":"吊坠D定制7x7P1.3mf"}}""", t0);
        tracker.Apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.AddSeconds(4));
        var firstJob = tracker.Build(DeviceId).JobKey;

        tracker.Apply("""{"print":{"gcode_state":"FINISH","mc_print_stage":"1","print_type":"idle"}}""", t0.AddSeconds(3600));
        tracker.Apply("""{"print":{"gcode_state":"PREPARE","task_id":"0","subtask_name":"吊坠D定制7x7P1.3mf"}}""", t0.AddSeconds(5400));
        tracker.Apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.AddSeconds(5404));
        var secondJob = tracker.Build(DeviceId).JobKey;

        Assert.NotNull(firstJob);
        Assert.NotNull(secondJob);
        Assert.NotEqual(firstJob, secondJob);
        Assert.Equal("吊坠D定制7x7P1.3mf|1797099400", secondJob);
    }

    [Fact]
    public void JobKey_暂停后恢复不重新生成()
    {
        var tracker = new BambuStateTracker();
        var t0 = DateTimeOffset.FromUnixTimeSeconds(1_797_094_000);

        tracker.Apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf"}}""", t0);
        var running = tracker.Build(DeviceId).JobKey;

        tracker.Apply("""{"print":{"gcode_state":"PAUSE"}}""", t0.AddSeconds(100));
        tracker.Apply("""{"print":{"gcode_state":"RUNNING"}}""", t0.AddSeconds(500));

        Assert.Equal(running, tracker.Build(DeviceId).JobKey);
    }

    [Fact]
    public void JobKey_重连后仍在同一任务时沿用断线前的起点()
    {
        var tracker = new BambuStateTracker();
        var t0 = DateTimeOffset.FromUnixTimeSeconds(1_797_094_000);

        tracker.Apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf","mc_percent":20}}""", t0);
        var before = tracker.Build(DeviceId).JobKey;

        // 断线：清空合并镜像，但任务起点必须保留。
        tracker.Reset();
        tracker.Apply("""{"print":{"gcode_state":"RUNNING","subtask_name":"a.3mf","mc_percent":35}}""", t0.AddSeconds(300));

        var after = tracker.Build(DeviceId).JobKey;
        Assert.Equal(before, after);
    }

    [Fact]
    public void JobKey_未识别到任务起点时为_null()
    {
        var tracker = new BambuStateTracker();
        tracker.Apply("""{"print":{"gcode_state":"IDLE","subtask_name":"a.3mf"}}""");

        Assert.Null(tracker.Build(DeviceId).JobKey);
    }

    [Fact]
    public void 错误码_hms_数组与_print_error()
    {
        var tracker = new BambuStateTracker();
        tracker.Apply("""{"print":{"gcode_state":"FAILED","hms":[{"attr":3,"code":117441536}],"print_error":117441536}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Failed, status.State);
        Assert.Equal("HMS_07000400_00000003;print_error=117441536", status.ErrorCode);
    }
}
