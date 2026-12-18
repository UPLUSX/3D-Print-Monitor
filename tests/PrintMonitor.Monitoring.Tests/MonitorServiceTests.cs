using System.Diagnostics;
using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

public class MonitorServiceTests
{
    private const string A = "AA:BB:CC:DD:EE:01";
    private const string B = "AA:BB:CC:DD:EE:02";

    private static Device Dev(string id, string brand = Brands.Creality, bool enabled = true, string? name = null) => new()
    {
        Id = id,
        Brand = brand,
        Host = "192.168.1.10",
        DisplayName = name,
        Enabled = enabled,
    };

    private static PrinterStatus St(string id, JobState state, DateTimeOffset? at = null, string? jobKey = "job-1") => new()
    {
        DeviceId = id,
        Online = true,
        State = state,
        JobKey = jobKey,
        Timestamp = at ?? DateTimeOffset.Now,
    };

    private static async Task WaitUntilAsync(Func<bool> predicate, string because, int timeoutMs = 5000)
    {
        var sw = Stopwatch.StartNew();
        while (!predicate())
        {
            if (sw.ElapsedMilliseconds > timeoutMs)
            {
                throw new TimeoutException($"等待超时：{because}");
            }

            await Task.Delay(20);
        }
    }

    private sealed class Harness
    {
        public Harness(params Device[] devices)
        {
            Registry = new FakeDeviceRegistry(devices);
            Notifier = new FakeNotifier();
            Service = new MonitorService(
                Registry,
                Credentials,
                States,
                Factory,
                Notifier,
                TimeSpan.FromMilliseconds(50));

            Service.EventRaised += (_, e) =>
            {
                lock (Events)
                {
                    Events.Add(e);
                }
            };
            Service.StatusUpdated += (_, s) =>
            {
                lock (Statuses)
                {
                    Statuses.Add(s);
                }
            };
            Service.Diagnostic += (_, m) =>
            {
                lock (Diagnostics)
                {
                    Diagnostics.Add(m);
                }
            };
        }

        public FakeDeviceRegistry Registry { get; }

        public FakeCredentialStore Credentials { get; } = new();

        public FakeStateStore States { get; } = new();

        public FakeAdapterFactory Factory { get; } = new();

        public FakeNotifier Notifier { get; }

        public MonitorService Service { get; }

        public List<PrinterEvent> Events { get; } = new();

        public List<PrinterStatus> Statuses { get; } = new();

        public List<string> Diagnostics { get; } = new();

        public bool HasEvent(string deviceId, PrinterEventKind kind)
        {
            lock (Events)
            {
                return Events.Any(e => e.DeviceId == deviceId && e.Kind == kind);
            }
        }

        public bool HasDiagnostic(string fragment)
        {
            lock (Diagnostics)
            {
                return Diagnostics.Any(d => d.Contains(fragment, StringComparison.Ordinal));
            }
        }
    }

    // ———————————————— 启动与隔离 ————————————————

    [Fact]
    public async Task 一台设备连接失败不影响另一台()
    {
        var harness = new Harness(Dev(A), Dev(B));
        harness.Factory.Configure[B] = adapter => adapter.StartException = new InvalidOperationException("连不上");

        await harness.Service.StartAsync();

        await WaitUntilAsync(() => harness.HasEvent(B, PrinterEventKind.Offline), "B 应当报离线");

        var adapterA = harness.Factory.Last(A);
        Assert.NotNull(adapterA);

        var t0 = DateTimeOffset.Now;
        adapterA!.Push(St(A, JobState.Printing, t0));
        adapterA.Push(St(A, JobState.Finished, t0.AddSeconds(1)));
        adapterA.Push(St(A, JobState.Finished, t0.AddSeconds(3)));

        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Finished), "A 应当报完成");
        await harness.Service.Aggregator.FlushAsync();

        Assert.Contains(harness.Notifier.Items, n => n.Kind == NotificationKind.Finished && n.DeviceIds.Contains(A));
        Assert.Contains(harness.Notifier.Items, n => n.Kind == NotificationKind.Offline && n.DeviceIds.Contains(B));
        Assert.True(harness.HasDiagnostic("连不上"));

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 适配器工厂抛异常时只影响该设备()
    {
        var harness = new Harness(Dev(A), Dev(B));
        harness.Factory.ThrowOnCreate.Add(B);

        await harness.Service.StartAsync();

        await WaitUntilAsync(() => harness.HasEvent(B, PrinterEventKind.Offline), "B 应当报离线");
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "A 应当照常连接");

        Assert.NotNull(harness.Factory.Last(A));

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 拓竹没有访问码时跳过连接并给出提示()
    {
        var harness = new Harness(Dev(A, Brands.Bambu));

        await harness.Service.StartAsync();
        await Task.Delay(100);

        Assert.Empty(harness.Factory.Created);
        Assert.True(harness.HasDiagnostic("访问码"));
        Assert.False(harness.HasEvent(A, PrinterEventKind.Offline));

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 拓竹有访问码时正常连接()
    {
        var harness = new Harness(Dev(A, Brands.Bambu));
        await harness.Credentials.SetAsync(A, "12345678");

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var adapter = harness.Factory.Last(A)!;
        Assert.Equal("12345678", adapter.Secret);

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 停用的设备不连接()
    {
        var harness = new Harness(Dev(A, enabled: false));

        await harness.Service.StartAsync();
        await Task.Delay(100);

        Assert.Empty(harness.Factory.Created);
        Assert.Single(harness.Service.Devices);

        await harness.Service.StopAsync();
    }

    // ———————————————— 状态、事件与持久化 ————————————————

    [Fact]
    public async Task 状态更新与事件都会对外抛出()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var adapter = harness.Factory.Last(A)!;
        adapter.Push(St(A, JobState.Idle));
        adapter.Push(St(A, JobState.Printing));

        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Started), "应当报开始");

        lock (harness.Statuses)
        {
            Assert.Equal(2, harness.Statuses.Count);
        }

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 状态机会把最新状态写进状态存储()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var adapter = harness.Factory.Last(A)!;
        var t0 = DateTimeOffset.Now;
        adapter.Push(St(A, JobState.Printing, t0));
        adapter.Push(St(A, JobState.Finished, t0.AddSeconds(1)));
        adapter.Push(St(A, JobState.Finished, t0.AddSeconds(3)));

        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Finished), "应当报完成");
        await WaitUntilAsync(
            () => harness.States.Peek(A)?.State == JobState.Finished,
            "状态存储应当是 Finished");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 重启后不会重复通知已经完成的任务()
    {
        var harness = new Harness(Dev(A));
        await harness.States.SaveAsync(new PersistedJobState
        {
            DeviceId = A,
            State = JobState.Finished,
            JobKey = "job-1",
        });

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var adapter = harness.Factory.Last(A)!;
        adapter.Push(St(A, JobState.Finished, DateTimeOffset.Now, "job-1"));
        adapter.Push(St(A, JobState.Finished, DateTimeOffset.Now.AddSeconds(5), "job-1"));

        await Task.Delay(200);
        await harness.Service.Aggregator.FlushAsync();

        Assert.DoesNotContain(harness.Notifier.Items, n => n.Kind == NotificationKind.Finished);

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 漏报兜底会补发一次完成通知()
    {
        var harness = new Harness(Dev(A));
        await harness.States.SaveAsync(new PersistedJobState
        {
            DeviceId = A,
            State = JobState.Printing,
            JobKey = "job-1",
        });

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        harness.Factory.Last(A)!.Push(St(A, JobState.Finished, DateTimeOffset.Now, "job-1"));

        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Finished), "应当补发完成");
        await harness.Service.Aggregator.FlushAsync();

        var notification = Assert.Single(harness.Notifier.Items);
        Assert.Equal(NotificationKind.Finished, notification.Kind);

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 适配器断线时产出离线状态()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var adapter = harness.Factory.Last(A)!;
        adapter.Push(St(A, JobState.Printing));
        adapter.Push(new PrinterStatus
        {
            DeviceId = A,
            Online = false,
            State = JobState.Offline,
            Timestamp = DateTimeOffset.Now,
        });

        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Offline), "应当报离线");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 适配器报错只记日志不崩溃()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        harness.Factory.Last(A)!.RaiseError("重连中");

        await WaitUntilAsync(() => harness.HasDiagnostic("重连中"), "应当记录诊断");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 停止后适配器被释放()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");
        var adapter = harness.Factory.Last(A)!;

        await harness.Service.StopAsync();

        Assert.True(adapter.Stopped);
        Assert.True(adapter.Disposed);
    }

    // ———————————————— 增删改 ————————————————

    [Fact]
    public async Task 新增设备后立刻开始监控()
    {
        var harness = new Harness();

        await harness.Service.StartAsync();
        Assert.Empty(harness.Service.Devices);

        await harness.Service.AddOrUpdateDeviceAsync(Dev(A, name: "新设备"));

        Assert.Single(harness.Service.Devices);
        Assert.Single(harness.Registry.Snapshot);
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 新增设备时会保存凭证()
    {
        var harness = new Harness();
        await harness.Service.StartAsync();

        await harness.Service.AddOrUpdateDeviceAsync(Dev(A, Brands.Bambu), "abcd1234");

        Assert.Equal("abcd1234", await harness.Credentials.GetAsync(A));
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 修改设备会重启该设备的连接()
    {
        var harness = new Harness(Dev(A));
        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        var first = harness.Factory.Last(A)!;
        await harness.Service.AddOrUpdateDeviceAsync(Dev(A, name: "改名了"));

        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true } && !ReferenceEquals(first, harness.Factory.Last(A)), "应当重建适配器");
        Assert.True(first.Disposed);

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 移除设备会停掉连接并删除凭证()
    {
        var harness = new Harness(Dev(A));
        await harness.Credentials.SetAsync(A, "secret");
        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");
        var adapter = harness.Factory.Last(A)!;

        await harness.Service.RemoveDeviceAsync(A);

        Assert.Empty(harness.Service.Devices);
        Assert.True(adapter.Stopped);
        Assert.True(adapter.Disposed);
        Assert.Null(await harness.Credentials.GetAsync(A));

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 重新加载会应用清单变化()
    {
        var harness = new Harness(Dev(A));
        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");

        await harness.Registry.SaveAsync(new[] { Dev(A), Dev(B) });
        await harness.Service.ReloadAsync();

        Assert.Equal(2, harness.Service.Devices.Count);
        await WaitUntilAsync(() => harness.Factory.Last(B) is { Started: true }, "B 应当已连接");

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 重新加载会停掉被移除的设备()
    {
        var harness = new Harness(Dev(A));
        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");
        var adapter = harness.Factory.Last(A)!;

        await harness.Registry.SaveAsync(Array.Empty<Device>());
        await harness.Service.ReloadAsync();

        Assert.True(adapter.Stopped);

        await harness.Service.StopAsync();
    }

    // ———————————————— 测试连接 ————————————————

    [Fact]
    public async Task 测试连接返回首帧状态并释放适配器()
    {
        var harness = new Harness();
        var device = Dev(A);
        harness.Factory.Configure[A] = adapter => adapter.FirstStatus = St(A, JobState.Printing);

        var status = await harness.Service.TestDeviceAsync(device, null, TimeSpan.FromSeconds(3));

        Assert.NotNull(status);
        Assert.Equal(JobState.Printing, status!.State);

        var adapter = harness.Factory.Last(A)!;
        Assert.True(adapter.Stopped);
        Assert.True(adapter.Disposed);
    }

    [Fact]
    public async Task 测试连接超时返回null并释放适配器()
    {
        var harness = new Harness();
        var device = Dev(A);
        harness.Factory.Configure[A] = adapter => adapter.BlockOnStart = true;

        var status = await harness.Service.TestDeviceAsync(device, null, TimeSpan.FromMilliseconds(150));

        Assert.Null(status);

        var adapter = harness.Factory.Last(A)!;
        Assert.True(adapter.Disposed);
    }

    [Fact]
    public async Task 测试连接连不上时返回null不抛异常()
    {
        var harness = new Harness();
        var device = Dev(A);
        harness.Factory.Configure[A] = adapter => adapter.StartException = new InvalidOperationException("拒绝连接");

        var status = await harness.Service.TestDeviceAsync(device, null, TimeSpan.FromSeconds(2));

        Assert.Null(status);
        Assert.True(harness.Factory.Last(A)!.Disposed);
    }

    [Fact]
    public async Task 测试连接会用已保存的凭证()
    {
        var harness = new Harness();
        await harness.Credentials.SetAsync(A, "saved-code");
        harness.Factory.Configure[A] = adapter => adapter.FirstStatus = St(A, JobState.Idle);

        await harness.Service.TestDeviceAsync(Dev(A, Brands.Bambu), null, TimeSpan.FromSeconds(3));

        Assert.Equal("saved-code", harness.Factory.Last(A)!.Secret);
    }

    [Fact]
    public async Task 诊断日志里不会出现明文凭证()
    {
        var harness = new Harness(Dev(A, Brands.Bambu));
        await harness.Credentials.SetAsync(A, "top-secret-code");
        harness.Factory.Configure[A] = adapter =>
        {
            adapter.FirstStatus = St(A, JobState.Idle);
            adapter.StartException = new InvalidOperationException("握手失败，访问码 top-secret-code");
        };

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.HasEvent(A, PrinterEventKind.Offline), "应当报离线");

        lock (harness.Diagnostics)
        {
            Assert.NotEmpty(harness.Diagnostics);
            Assert.DoesNotContain(harness.Diagnostics, d => d.Contains("top-secret-code", StringComparison.Ordinal));
        }

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 重复启动不会重复连接()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");
        await harness.Service.StartAsync();

        Assert.Single(harness.Factory.Created);

        await harness.Service.StopAsync();
    }

    [Fact]
    public async Task 释放服务会停掉所有连接()
    {
        var harness = new Harness(Dev(A));

        await harness.Service.StartAsync();
        await WaitUntilAsync(() => harness.Factory.Last(A) is { Started: true }, "应当已连接");
        var adapter = harness.Factory.Last(A)!;

        await harness.Service.DisposeAsync();

        Assert.True(adapter.Stopped);
        Assert.True(adapter.Disposed);
    }

    [Fact]
    public void 构造参数为空时抛异常()
    {
        var registry = new FakeDeviceRegistry();
        var credentials = new FakeCredentialStore();
        var states = new FakeStateStore();
        var factory = new FakeAdapterFactory();
        var notifier = new FakeNotifier();

        Assert.Throws<ArgumentNullException>(() => new MonitorService(null!, credentials, states, factory, notifier));
        Assert.Throws<ArgumentNullException>(() => new MonitorService(registry, null!, states, factory, notifier));
        Assert.Throws<ArgumentNullException>(() => new MonitorService(registry, credentials, null!, factory, notifier));
        Assert.Throws<ArgumentNullException>(() => new MonitorService(registry, credentials, states, null!, notifier));
        Assert.Throws<ArgumentNullException>(() => new MonitorService(registry, credentials, states, factory, null!));
    }
}
