using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring.Tests;

/// <summary>收集通知的假 INotifier。</summary>
public sealed class FakeNotifier : INotifier
{
    private readonly object _sync = new();
    private readonly List<Notification> _items = new();

    public Exception? ThrowOnShow { get; set; }

    public IReadOnlyList<Notification> Items
    {
        get
        {
            lock (_sync)
            {
                return _items.ToArray();
            }
        }
    }

    public Task ShowAsync(Notification notification, CancellationToken ct = default)
    {
        if (ThrowOnShow is not null)
        {
            throw ThrowOnShow;
        }

        lock (_sync)
        {
            _items.Add(notification);
        }

        return Task.CompletedTask;
    }

    public void Clear()
    {
        lock (_sync)
        {
            _items.Clear();
        }
    }
}

/// <summary>内存版设备清单。</summary>
public sealed class FakeDeviceRegistry : IDeviceRegistry
{
    private readonly object _sync = new();
    private List<Device> _devices = new();

    public FakeDeviceRegistry(params Device[] devices) => _devices = devices.ToList();

    public IReadOnlyList<Device> Snapshot
    {
        get
        {
            lock (_sync)
            {
                return _devices.ToArray();
            }
        }
    }

    public Task<IReadOnlyList<Device>> LoadAsync(CancellationToken ct = default)
    {
        lock (_sync)
        {
            return Task.FromResult<IReadOnlyList<Device>>(_devices.ToArray());
        }
    }

    public Task SaveAsync(IEnumerable<Device> devices, CancellationToken ct = default)
    {
        lock (_sync)
        {
            _devices = devices.ToList();
        }

        return Task.CompletedTask;
    }
}

/// <summary>内存版凭证存储。</summary>
public sealed class FakeCredentialStore : ICredentialStore
{
    private readonly Dictionary<string, string> _secrets = new(StringComparer.OrdinalIgnoreCase);

    public FakeCredentialStore(params (string DeviceId, string Secret)[] items)
    {
        foreach (var (deviceId, secret) in items)
        {
            _secrets[deviceId] = secret;
        }
    }

    public Task<string?> GetAsync(string deviceId, CancellationToken ct = default)
        => Task.FromResult(_secrets.TryGetValue(deviceId, out var secret) ? secret : null);

    public Task SetAsync(string deviceId, string? secret, CancellationToken ct = default)
    {
        if (secret is null)
        {
            _secrets.Remove(deviceId);
        }
        else
        {
            _secrets[deviceId] = secret;
        }

        return Task.CompletedTask;
    }

    public Task DeleteAsync(string deviceId, CancellationToken ct = default)
    {
        _secrets.Remove(deviceId);
        return Task.CompletedTask;
    }
}

/// <summary>内存版状态存储。</summary>
public sealed class FakeStateStore : IStateStore
{
    private readonly object _sync = new();
    private readonly Dictionary<string, PersistedJobState> _states = new(StringComparer.OrdinalIgnoreCase);

    public FakeStateStore(params PersistedJobState[] states)
    {
        foreach (var state in states)
        {
            _states[state.DeviceId] = state;
        }
    }

    public int SaveCount { get; private set; }

    /// <summary>同步看一眼当前存的状态（测试断言用）。</summary>
    public PersistedJobState? Peek(string deviceId)
    {
        lock (_sync)
        {
            return _states.TryGetValue(deviceId, out var state) ? state : null;
        }
    }

    public Task<PersistedJobState?> GetAsync(string deviceId, CancellationToken ct = default)
    {
        lock (_sync)
        {
            return Task.FromResult(_states.TryGetValue(deviceId, out var state) ? state : null);
        }
    }

    public Task SaveAsync(PersistedJobState state, CancellationToken ct = default)
    {
        lock (_sync)
        {
            _states[state.DeviceId] = state;
            SaveCount++;
        }

        return Task.CompletedTask;
    }
}

/// <summary>可控的假适配器：手动推送状态，可配置启动异常。</summary>
public sealed class FakeAdapter : IPrinterAdapter
{
    private readonly Device _device;

    public FakeAdapter(Device device, string? secret)
    {
        _device = device;
        Secret = secret;
    }

    public string? Secret { get; }

    public string DeviceId => _device.Id;

    public bool IsConnected { get; private set; }

    public bool Started { get; private set; }

    public bool Stopped { get; private set; }

    public bool Disposed { get; private set; }

    /// <summary>StartAsync 时抛出的异常。</summary>
    public Exception? StartException { get; set; }

    /// <summary>StartAsync 时是否阻塞（模拟连不上）。</summary>
    public bool BlockOnStart { get; set; }

    /// <summary>StartAsync 成功后立刻推送的状态。</summary>
    public PrinterStatus? FirstStatus { get; set; }

    public event EventHandler<PrinterStatus>? StatusChanged;

    public event EventHandler<string>? ErrorOccurred;

    public async Task StartAsync(CancellationToken ct = default)
    {
        Started = true;

        if (BlockOnStart)
        {
            await Task.Delay(Timeout.Infinite, ct).ConfigureAwait(false);
        }

        if (StartException is not null)
        {
            throw StartException;
        }

        IsConnected = true;

        if (FirstStatus is not null)
        {
            Push(FirstStatus);
        }
    }

    public Task StopAsync()
    {
        Stopped = true;
        IsConnected = false;
        return Task.CompletedTask;
    }

    public ValueTask DisposeAsync()
    {
        Disposed = true;
        return ValueTask.CompletedTask;
    }

    public void Push(PrinterStatus status) => StatusChanged?.Invoke(this, status);

    public void RaiseError(string message) => ErrorOccurred?.Invoke(this, message);
}

/// <summary>假适配器工厂：记录创建过的适配器，可按设备配置行为。</summary>
public sealed class FakeAdapterFactory : IAdapterFactory
{
    private readonly object _sync = new();
    private readonly List<FakeAdapter> _created = new();

    /// <summary>按设备主键配置适配器行为。</summary>
    public Dictionary<string, Action<FakeAdapter>> Configure { get; } = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>创建时抛异常的设备主键。</summary>
    public HashSet<string> ThrowOnCreate { get; } = new(StringComparer.OrdinalIgnoreCase);

    public IReadOnlyList<FakeAdapter> Created
    {
        get
        {
            lock (_sync)
            {
                return _created.ToArray();
            }
        }
    }

    public FakeAdapter? Last(string deviceId)
        => Created.LastOrDefault(a => string.Equals(a.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase));

    public IPrinterAdapter Create(Device device, string? secret)
    {
        if (ThrowOnCreate.Contains(device.Id))
        {
            throw new InvalidOperationException($"工厂无法为 {device.Id} 创建适配器");
        }

        var adapter = new FakeAdapter(device, secret);
        if (Configure.TryGetValue(device.Id, out var configure))
        {
            configure(adapter);
        }

        lock (_sync)
        {
            _created.Add(adapter);
        }

        return adapter;
    }
}
