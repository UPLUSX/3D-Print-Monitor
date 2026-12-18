using PrintMonitor.Contracts;

namespace PrintMonitor.App.Simulation;

/// <summary>内存版设备清单，仅用于 --sim 验证界面流程。</summary>
public sealed class InMemoryDeviceRegistry : IDeviceRegistry
{
    private readonly object _gate = new();
    private List<Device> _devices;

    public InMemoryDeviceRegistry(IEnumerable<Device>? seed = null)
        => _devices = seed?.ToList() ?? new List<Device>();

    public Task<IReadOnlyList<Device>> LoadAsync(CancellationToken ct = default)
    {
        lock (_gate)
        {
            IReadOnlyList<Device> snapshot = _devices.ToList();
            return Task.FromResult(snapshot);
        }
    }

    public Task SaveAsync(IEnumerable<Device> devices, CancellationToken ct = default)
    {
        lock (_gate)
        {
            _devices = devices.ToList();
        }

        return Task.CompletedTask;
    }
}

/// <summary>内存版凭证存储，仅用于 --sim 验证界面流程。</summary>
public sealed class InMemoryCredentialStore : ICredentialStore
{
    private readonly Dictionary<string, string> _secrets = new(StringComparer.OrdinalIgnoreCase);

    public InMemoryCredentialStore(IDictionary<string, string>? seed = null)
    {
        if (seed is not null)
        {
            foreach (var kv in seed)
            {
                _secrets[kv.Key] = kv.Value;
            }
        }
    }

    public Task<string?> GetAsync(string deviceId, CancellationToken ct = default)
        => Task.FromResult(_secrets.TryGetValue(deviceId, out var v) ? v : null);

    public Task SetAsync(string deviceId, string? secret, CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(secret))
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
