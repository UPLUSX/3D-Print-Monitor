using System;
using PrintMonitor.Adapters;
using PrintMonitor.Adapters.Creality;
using PrintMonitor.Contracts;
using Xunit;

namespace PrintMonitor.Adapters.Tests;

public class CrealityStateTrackerTests
{
    private const string DeviceId = "AA:BB:CC:DD:EE:02";

    // 实测完整快照里的关键字段（温度是字符串）
    private const string FullSnapshot = """
        { "TotalLayer": 33, "bedTemp0": "69.620000", "boxTemp": 28, "deviceState": 1,
          "err": { "errcode": 0, "key": 0, "value": "" },
          "hostname": "K2 Pro-3A94", "layer": 4, "model": "F012",
          "nozzleTemp": "250.050000", "targetNozzleTemp": 250,
          "printFileName": "/mnt/UDISK/printer_data/gcodes/吊坠C.stl_PETG_2h59m7s.gcode",
          "printJobTime": 2570, "printLeftTime": 8177, "printProgress": 12,
          "printStartTime": 1797094565, "state": 1 }
        """;

    [Theory]
    [InlineData(0, JobState.Idle)]
    [InlineData(1, JobState.Printing)]
    [InlineData(2, JobState.Finished)]
    [InlineData(3, JobState.Failed)]
    [InlineData(4, JobState.Cancelled)]
    [InlineData(5, JobState.Paused)]
    [InlineData(6, JobState.Paused)]
    [InlineData(7, JobState.Paused)]
    [InlineData(8, JobState.Printing)]
    [InlineData(9, JobState.Preparing)]
    [InlineData(99, JobState.Unknown)]
    [InlineData(null, JobState.Unknown)]
    public void 状态码映射(int? code, JobState expected)
    {
        Assert.Equal(expected, CrealityStateTracker.MapState(code));
    }

    [Fact]
    public void 完整快照_归一化()
    {
        var tracker = new CrealityStateTracker();
        Assert.True(tracker.Apply(FullSnapshot));

        var status = tracker.Build(DeviceId);

        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(2570d / (2570d + 8177d) * 100d, status.ProgressPercent);
        Assert.Equal(137, status.RemainingMinutes);
        Assert.Equal(2570, status.ElapsedSeconds);
        Assert.Equal(4, status.Layer);
        Assert.Equal(33, status.TotalLayers);
        Assert.Equal(250.05d, status.NozzleTemp);
        Assert.Equal(69.62d, status.BedTemp);
        Assert.Equal("吊坠C.stl_PETG_2h59m7s.gcode", status.FileName);
        Assert.Equal("1797094565|/mnt/UDISK/printer_data/gcodes/吊坠C.stl_PETG_2h59m7s.gcode", status.JobKey);
        Assert.Null(status.ErrorCode);
    }

    [Fact]
    public void 进度不用_printProgress()
    {
        // printProgress 是 G-code 文件位置，实测明显滞后（这里只有 12）。
        var tracker = new CrealityStateTracker();
        tracker.Apply(FullSnapshot);

        var status = tracker.Build(DeviceId);
        Assert.NotEqual(12d, status.ProgressPercent);
        Assert.Equal(23.9d, Math.Round(status.ProgressPercent!.Value, 1));
    }

    [Fact]
    public void 增量报文_只带温度时其余字段沿用()
    {
        var tracker = new CrealityStateTracker();
        tracker.Apply(FullSnapshot);

        tracker.Apply("""{"nozzleTemp":"251.000000","layer":5}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Printing, status.State);
        Assert.Equal(5, status.Layer);
        Assert.Equal(251d, status.NozzleTemp);
        Assert.Equal(2570, status.ElapsedSeconds);
    }

    [Fact]
    public void 子对象做浅合并()
    {
        var tracker = new CrealityStateTracker();
        tracker.Apply("""{"err":{"errcode":0,"key":0,"value":""},"state":1}""");
        tracker.Apply("""{"err":{"errcode":402}}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal("errcode=402", status.ErrorCode);
    }

    [Fact]
    public void 纯文本与数组不参与合并()
    {
        var tracker = new CrealityStateTracker();
        Assert.False(tracker.Apply("ok"));
        Assert.False(tracker.Apply("[1,2,3]"));
        Assert.False(tracker.Apply("not json"));

        Assert.Equal(JobState.Unknown, tracker.Build(DeviceId).State);
    }

    [Fact]
    public void 完成态_状态码2()
    {
        var tracker = new CrealityStateTracker();
        tracker.Apply(FullSnapshot);
        tracker.Apply("""{"state":2,"printJobTime":10747,"printLeftTime":0}""");

        var status = tracker.Build(DeviceId);
        Assert.Equal(JobState.Finished, status.State);
        Assert.Equal(100d, status.ProgressPercent);
        Assert.Equal(0, status.RemainingMinutes);
    }

    [Fact]
    public void printStartTime_按整数读()
    {
        var tracker = new CrealityStateTracker();
        tracker.Apply("""{"state":1,"printStartTime":1797094565.0,"printFileName":"a.gcode"}""");

        Assert.Equal("1797094565|a.gcode", tracker.Build(DeviceId).JobKey);
    }

    [Fact]
    public void 进度分母为0时返回null()
    {
        Assert.Null(CrealityStateTracker.ComputeProgress(0, 0));
        Assert.Null(CrealityStateTracker.ComputeProgress(null, 10));
        Assert.Null(CrealityStateTracker.ComputeProgress(10, null));
    }
}
