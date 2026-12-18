using System;
using PrintMonitor.Adapters;
using PrintMonitor.Adapters.Snapmaker;
using PrintMonitor.Contracts;
using Xunit;

namespace PrintMonitor.Adapters.Tests;

public class MoonrakerStateTrackerTests
{
    private const string DeviceId = "AA:BB:CC:DD:EE:03";

    private const string SubscribeResult = """
        {"id":1,"result":{"status":{
          "print_stats":{"filename":"吊坠C.gcode","total_duration":2645.7,"print_duration":2568.5,
            "state":"printing","message":"","info":{"total_layer":33,"current_layer":12}},
          "virtual_sdcard":{"file_path":"/mnt/UDISK/吊坠C.gcode","progress":0.25,"is_active":true},
          "heater_bed":{"temperature":70.0,"target":70.0},
          "extruder":{"temperature":250.0,"target":250.0},
          "toolhead":{"extruder":"extruder"}}}}
        """;

    [Theory]
    [InlineData("standby", JobState.Idle)]
    [InlineData("printing", JobState.Printing)]
    [InlineData("paused", JobState.Paused)]
    [InlineData("complete", JobState.Finished)]
    [InlineData("error", JobState.Failed)]
    [InlineData("cancelled", JobState.Cancelled)]
    [InlineData("weird", JobState.Unknown)]
    [InlineData(null, JobState.Unknown)]
    public void 状态映射(string? state, JobState expected)
    {
        Assert.Equal(expected, MoonrakerStateTracker.MapState(state));
    }

    [Fact]
    public void 订阅响应_归一化()
    {
        var tracker = new MoonrakerStateTracker();
        Assert.True(tracker.Apply(SubscribeResult));

        var status = tracker.Build(DeviceId);

        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(25d, status.ProgressPercent);
        Assert.Equal(2569, status.ElapsedSeconds);
        Assert.Equal(12, status.Layer);
        Assert.Equal(33, status.TotalLayers);
        Assert.Equal("吊坠C.gcode", status.FileName);
        Assert.Equal(250d, status.NozzleTemp);
        Assert.Equal(70d, status.BedTemp);
        Assert.NotNull(status.JobKey);
        Assert.StartsWith("吊坠C.gcode|", status.JobKey);
    }

    [Fact]
    public void 一次下发_JSON_数组_逐条处理()
    {
        var tracker = new MoonrakerStateTracker();
        var payload = """
            [{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"printing","filename":"a.gcode"}},1]},
             {"jsonrpc":"2.0","method":"notify_status_update","params":[{"virtual_sdcard":{"progress":0.5}}]},
             {"jsonrpc":"2.0","method":"notify_proc_stat_update","params":[{"cpu_temp":35.5}]}]
            """;

        Assert.True(tracker.Apply(payload));

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(50d, status.ProgressPercent);
    }

    [Fact]
    public void notify_status_update_params_是数组时逐条合并()
    {
        var tracker = new MoonrakerStateTracker();
        var payload = """
            {"jsonrpc":"2.0","method":"notify_status_update","params":[
              {"print_stats":{"state":"printing","filename":"a.gcode"}},
              {"heater_bed":{"temperature":65.0}},
              {"extruder1":{"temperature":210.0}}]}
            """;

        Assert.True(tracker.Apply(payload));

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(65d, status.BedTemp);
    }

    [Fact]
    public void 分支固件把对象表直接放在_params_里()
    {
        var tracker = new MoonrakerStateTracker();
        var payload = """
            {"jsonrpc":"2.0","method":"notify_status_update","params":{"print_stats":{"state":"complete"},"virtual_sdcard":{"progress":1.0}}}
            """;

        Assert.True(tracker.Apply(payload));
        Assert.Equal(JobState.Finished, tracker.Build(DeviceId).State);
    }

    [Fact]
    public void 缺失的挤出机对象不崩()
    {
        var tracker = new MoonrakerStateTracker();
        tracker.Apply("""{"id":1,"result":{"status":{"print_stats":{"state":"standby"},"heater_bed":{"temperature":20.0}}}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Idle, status.State);
        Assert.Null(status.NozzleTemp);
        Assert.Equal(20d, status.BedTemp);
    }

    [Fact]
    public void 活动挤出机缺失时退回第一个存在的挤出机()
    {
        var tracker = new MoonrakerStateTracker();
        tracker.Apply("""{"id":1,"result":{"status":{"print_stats":{"state":"printing"},"extruder2":{"temperature":215.0},"toolhead":{"extruder":"extruder3"}}}}""");

        Assert.Equal(215d, tracker.Build(DeviceId).NozzleTemp);
    }

    [Fact]
    public void info_层数为_null_时退回_virtual_sdcard()
    {
        var tracker = new MoonrakerStateTracker();
        tracker.Apply("""
            {"id":1,"result":{"status":{
              "print_stats":{"state":"printing","filename":"a.gcode","info":{"total_layer":null,"current_layer":null}},
              "virtual_sdcard":{"progress":0.12,"layer":4,"layer_count":33}}}}
            """);

        var status = tracker.Build(DeviceId);
        Assert.Equal(4, status.Layer);
        Assert.Equal(33, status.TotalLayers);
    }

    [Fact]
    public void 完成态_complete_保持时状态不变()
    {
        var tracker = new MoonrakerStateTracker();
        tracker.Apply("""{"id":1,"result":{"status":{"print_stats":{"state":"complete","filename":"a.gcode"},"virtual_sdcard":{"progress":1.0}}}}""");
        tracker.Apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"complete"}}]}""");

        Assert.Equal(JobState.Finished, tracker.Build(DeviceId).State);
    }

    [Fact]
    public void 换文件时_JobKey_变化()
    {
        var tracker = new MoonrakerStateTracker();
        var t0 = DateTimeOffset.FromUnixTimeSeconds(1_797_094_000);

        tracker.Apply("""{"id":1,"result":{"status":{"print_stats":{"state":"printing","filename":"a.gcode","print_duration":100}}}}""");
        var first = tracker.Build(DeviceId, t0).JobKey;

        tracker.Apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"complete"}}]}""");
        tracker.Apply("""{"jsonrpc":"2.0","method":"notify_status_update","params":[{"print_stats":{"state":"printing","filename":"b.gcode","print_duration":0}}]}""");
        var second = tracker.Build(DeviceId, t0.AddSeconds(600)).JobKey;

        Assert.NotNull(first);
        Assert.NotNull(second);
        Assert.NotEqual(first, second);
    }

    [Fact]
    public void 非_JSON_报文不崩()
    {
        var tracker = new MoonrakerStateTracker();
        Assert.False(tracker.Apply("不是 JSON"));
        Assert.False(tracker.Apply("[]"));
        Assert.Equal(JobState.Unknown, tracker.Build(DeviceId).State);
    }
    [Fact]
    public void HTTP_轮询响应形状与订阅响应一致()
    {
        // 降级轮询的响应本身是 {"result":{"status":{...}}}，和订阅响应同形，走同一条解析路径。
        var tracker = new MoonrakerStateTracker();
        var body = """
            {"result":{"eventtime":523560.4,"status":{
              "print_stats":{"filename":"a.gcode","state":"printing","print_duration":600.0,"info":{"total_layer":33,"current_layer":5}},
              "virtual_sdcard":{"progress":0.2},
              "heater_bed":{"temperature":60.0},
              "extruder":{"temperature":210.0}}}}
            """;
        Assert.True(tracker.Apply(body));
        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(20d, status.ProgressPercent);
        Assert.Equal(600, status.ElapsedSeconds);
        Assert.Equal(5, status.Layer);
        Assert.Equal(33, status.TotalLayers);
        Assert.Equal(210d, status.NozzleTemp);
        Assert.Equal(60d, status.BedTemp);
    }
}
