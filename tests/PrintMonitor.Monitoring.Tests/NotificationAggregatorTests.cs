using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

public class NotificationAggregatorTests
{
    private static PrinterEvent Event(
        PrinterEventKind kind,
        string deviceId = "AA:BB:CC:DD:EE:FF",
        bool inferred = false,
        string? errorCode = null) => new()
    {
        DeviceId = deviceId,
        Kind = kind,
        FromState = JobState.Printing,
        ToState = JobState.Finished,
        Inferred = inferred,
        Status = errorCode is null ? null : new PrinterStatus { DeviceId = deviceId, ErrorCode = errorCode },
    };

    [Fact]
    public async Task 窗口内同种事件合并成一条通知()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:01"));
        aggregator.Handle(Event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:02"));
        aggregator.Handle(Event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:03"));

        Assert.Empty(notifier.Items);
        Assert.Equal(1, aggregator.PendingCount);

        await aggregator.FlushAsync();

        var notification = Assert.Single(notifier.Items);
        Assert.Equal(NotificationKind.Finished, notification.Kind);
        Assert.Equal(3, notification.DeviceIds.Count);
        Assert.Contains("AA:BB:CC:DD:EE:01", notification.Body);
        Assert.Contains("AA:BB:CC:DD:EE:02", notification.Body);
        Assert.Contains("AA:BB:CC:DD:EE:03", notification.Body);
    }

    [Fact]
    public async Task 不同种类的事件分别通知()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Finished));
        aggregator.Handle(Event(PrinterEventKind.Failed));
        aggregator.Handle(Event(PrinterEventKind.Cancelled));
        aggregator.Handle(Event(PrinterEventKind.Offline));

        await aggregator.FlushAsync();

        Assert.Equal(4, notifier.Items.Count);
        Assert.Contains(notifier.Items, n => n.Kind == NotificationKind.Finished);
        Assert.Contains(notifier.Items, n => n.Kind == NotificationKind.Failed);
        Assert.Contains(notifier.Items, n => n.Kind == NotificationKind.Cancelled);
        Assert.Contains(notifier.Items, n => n.Kind == NotificationKind.Offline);
    }

    [Fact]
    public async Task 同一台设备在窗口内只算一次()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Finished));
        aggregator.Handle(Event(PrinterEventKind.Finished));

        await aggregator.FlushAsync();

        var notification = Assert.Single(notifier.Items);
        Assert.Single(notification.DeviceIds);
    }

    [Fact]
    public async Task 不需要通知的事件被忽略()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Started));
        aggregator.Handle(Event(PrinterEventKind.Paused));
        aggregator.Handle(Event(PrinterEventKind.Resumed));
        aggregator.Handle(Event(PrinterEventKind.Online));

        await aggregator.FlushAsync();

        Assert.Empty(notifier.Items);
        Assert.Equal(0, aggregator.PendingCount);
    }

    [Fact]
    public async Task 单台设备的通知文案带设备名()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(
            notifier,
            TimeSpan.FromSeconds(30),
            displayNameResolver: id => id == "AA:BB:CC:DD:EE:FF" ? "书房打印机" : id);

        aggregator.Handle(Event(PrinterEventKind.Finished));
        await aggregator.FlushAsync();

        var notification = Assert.Single(notifier.Items);
        Assert.Equal("打印完成", notification.Title);
        Assert.Contains("书房打印机", notification.Body);
    }

    [Fact]
    public async Task 推断出来的事件文案里会注明()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Finished, inferred: true));
        await aggregator.FlushAsync();

        Assert.Contains("推断", Assert.Single(notifier.Items).Body);
    }

    [Fact]
    public async Task 失败通知带错误码()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Failed, errorCode: "E001"));
        await aggregator.FlushAsync();

        Assert.Contains("E001", Assert.Single(notifier.Items).Body);
    }

    [Fact]
    public async Task 窗口到期后自动发送()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromMilliseconds(80));

        aggregator.Handle(Event(PrinterEventKind.Finished));

        var deadline = DateTime.UtcNow.AddSeconds(3);
        while (notifier.Items.Count == 0 && DateTime.UtcNow < deadline)
        {
            await Task.Delay(20);
        }

        Assert.Single(notifier.Items);
    }

    [Fact]
    public async Task Flush之后新事件会开启新的窗口()
    {
        var notifier = new FakeNotifier();
        await using var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:01"));
        await aggregator.FlushAsync();
        aggregator.Handle(Event(PrinterEventKind.Finished, "AA:BB:CC:DD:EE:02"));
        await aggregator.FlushAsync();

        Assert.Equal(2, notifier.Items.Count);
        Assert.Single(notifier.Items[0].DeviceIds);
        Assert.Single(notifier.Items[1].DeviceIds);
    }

    [Fact]
    public async Task 通知层抛异常不会影响聚合器()
    {
        var notifier = new FakeNotifier { ThrowOnShow = new InvalidOperationException("弹窗失败") };
        var errors = new List<string>();
        await using var aggregator = new NotificationAggregator(
            notifier,
            TimeSpan.FromSeconds(30),
            onError: message => errors.Add(message));

        aggregator.Handle(Event(PrinterEventKind.Finished));
        await aggregator.FlushAsync();

        Assert.Single(errors);
        Assert.Contains("弹窗失败", errors[0]);
        Assert.Equal(0, aggregator.PendingCount);
    }

    [Fact]
    public async Task 释放时会把剩余通知发出去()
    {
        var notifier = new FakeNotifier();
        var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));

        aggregator.Handle(Event(PrinterEventKind.Offline));
        await aggregator.DisposeAsync();

        Assert.Single(notifier.Items);
    }

    [Fact]
    public async Task 释放之后再喂事件不会抛异常()
    {
        var notifier = new FakeNotifier();
        var aggregator = new NotificationAggregator(notifier, TimeSpan.FromSeconds(30));
        await aggregator.DisposeAsync();

        aggregator.Handle(Event(PrinterEventKind.Finished));
        await aggregator.FlushAsync();

        Assert.Empty(notifier.Items);
    }

    [Fact]
    public void 通知器为空时抛异常()
    {
        Assert.Throws<ArgumentNullException>(() => new NotificationAggregator(null!));
    }
}
