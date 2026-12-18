using PrintMonitor.Contracts;

namespace PrintMonitor.Sync;

/// <summary>每台设备最近一次 PrinterStatus（由宿主订阅 IMonitorService.StatusUpdated 维护），快照与 device.state 共用。</summary>
public sealed class LatestStatusCache
{
    private readonly object _gate = new();
    private readonly Dictionary<string, PrinterStatus> _byId = new(StringComparer.OrdinalIgnoreCase);

    public void Set(PrinterStatus status)
    {
        if (status is null || string.IsNullOrEmpty(status.DeviceId))
        {
            return;
        }

        lock (_gate)
        {
            _byId[status.DeviceId] = status;
        }
    }

    public PrinterStatus? Get(string deviceId)
    {
        lock (_gate)
        {
            return _byId.TryGetValue(deviceId, out var status) ? status : null;
        }
    }

    public void Remove(string deviceId)
    {
        lock (_gate)
        {
            _byId.Remove(deviceId);
        }
    }

    public void Clear()
    {
        lock (_gate)
        {
            _byId.Clear();
        }
    }
}

/// <summary>
/// 协议 §3 快照构造器：设备（来自 IMonitorService.Devices + 最近状态）、访问码（仅拓竹，只从
/// <see cref="ICredentialStore"/> 读取）、未读警报（来自 SyncAlertStore）。
/// 访问码只进入返回对象；本类绝不把访问码写进日志或异常消息。
/// </summary>
public sealed class SnapshotBuilder
{
    private readonly IMonitorService _monitor;
    private readonly ICredentialStore _credentials;
    private readonly SyncAlertStore _alerts;
    private readonly LatestStatusCache _statuses;
    private readonly Func<DateTimeOffset> _utcNow;
    private readonly Action<string>? _log;

    public SnapshotBuilder(
        IMonitorService monitor,
        ICredentialStore credentials,
        SyncAlertStore alerts,
        LatestStatusCache statuses,
        Func<DateTimeOffset>? utcNow = null,
        Action<string>? log = null)
    {
        _monitor = monitor ?? throw new ArgumentNullException(nameof(monitor));
        _credentials = credentials ?? throw new ArgumentNullException(nameof(credentials));
        _alerts = alerts ?? throw new ArgumentNullException(nameof(alerts));
        _statuses = statuses ?? throw new ArgumentNullException(nameof(statuses));
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
        _log = log;
    }

    public async Task<SnapshotDto> BuildAsync(CancellationToken ct = default)
    {
        var now = _utcNow();
        var devices = BuildDevices(now);
        var accessCodes = await BuildAccessCodesAsync(ct).ConfigureAwait(false);
        var alerts = _alerts.GetActive().Select(a => a.ToDto()).ToList();

        return new SnapshotDto
        {
            ProtocolVersion = SyncProtocol.Version,
            GeneratedAt = now,
            Devices = devices,
            AccessCodes = accessCodes,
            Alerts = alerts,
        };
    }

    /// <summary>按当前设备清单构造 DeviceDto 列表（按设备清单顺序）。</summary>
    public IReadOnlyList<DeviceDto> BuildDevices(DateTimeOffset? at = null)
    {
        var now = at ?? _utcNow();
        var result = new List<DeviceDto>();
        foreach (var device in _monitor.Devices)
        {
            result.Add(BuildDeviceDto(device, _statuses.Get(device.Id), now));
        }

        return result;
    }

    /// <summary>
    /// 单台设备 → DeviceDto。没有收到过状态时 state=Unknown、其余状态字段为 null、updatedAt=当前时间。
    /// </summary>
    public static DeviceDto BuildDeviceDto(Device device, PrinterStatus? status, DateTimeOffset now)
    {
        ArgumentNullException.ThrowIfNull(device);

        var displayName = !string.IsNullOrWhiteSpace(device.DisplayName)
            ? device.DisplayName!
            : !string.IsNullOrWhiteSpace(device.Model)
                ? device.Model!
                : device.Id;

        var hasStatus = status is not null;
        var updatedAt = hasStatus && status!.Timestamp != default ? status.Timestamp : now;

        return new DeviceDto
        {
            Id = device.Id,
            Brand = device.Brand,
            DisplayName = displayName,
            Host = device.Host,
            Port = device.Port,
            Serial = device.Serial,
            Enabled = device.Enabled,
            State = hasStatus ? SyncProtocol.ToWire(status!.State) : "Unknown",
            ProgressPercent = status?.ProgressPercent,
            RemainingMinutes = status?.RemainingMinutes,
            FileName = status?.FileName,
            Layer = status?.Layer,
            TotalLayers = status?.TotalLayers,
            NozzleTemp = status?.NozzleTemp,
            BedTemp = status?.BedTemp,
            ErrorCode = status?.ErrorCode,
            UpdatedAt = updatedAt,
        };
    }

    /// <summary>
    /// 访问码表：只包含拓竹（bambu）且已保存访问码的设备。读取失败时仅记录异常类型（不含访问码），跳过该设备。
    /// </summary>
    public async Task<IReadOnlyDictionary<string, string>> BuildAccessCodesAsync(CancellationToken ct = default)
    {
        var result = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var device in _monitor.Devices)
        {
            if (!string.Equals(device.Brand, Brands.Bambu, StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            string? code;
            try
            {
                code = await _credentials.GetAsync(device.Id, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex)
            {
                // 只记异常类型；DPAPI 异常消息本身也不该带访问码，这里再兜一层。
                _log?.Invoke($"读取设备访问码失败（{ex.GetType().Name}），快照中省略该设备的访问码。");
                continue;
            }

            if (!string.IsNullOrEmpty(code))
            {
                result[device.Id] = code;
            }
        }

        return result;
    }
}
