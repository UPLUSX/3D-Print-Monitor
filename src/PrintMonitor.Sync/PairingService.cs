using System.Security.Cryptography;
using System.Text;

namespace PrintMonitor.Sync;

/// <summary>配对确认窗的抽象：App 层用 WPF 弹窗实现，测试用假的实现。</summary>
public interface IPairingPrompt
{
    /// <summary>弹出确认窗并等待用户选择。取消（<paramref name="ct"/>）时应关闭窗口；返回 Allow / Reject / Timeout。</summary>
    Task<PairingDecision> ConfirmAsync(PairingRequest request, CancellationToken ct);
}

public sealed record PairingRequest(
    string DeviceName,
    string DeviceId,
    string? AppVersion,
    string RemoteIp,
    DateTimeOffset RequestedAt);

public enum PairingDecision
{
    Allow,
    Reject,
    Timeout,
}

public enum PairingStatus
{
    /// <summary>用户允许，已签发令牌。</summary>
    Allowed,

    /// <summary>用户拒绝（403 rejected）。</summary>
    Rejected,

    /// <summary>60 秒内未操作（408 timeout）。</summary>
    Timeout,

    /// <summary>请求缺少 deviceName / deviceId（400 bad_request）。</summary>
    InvalidRequest,

    /// <summary>令牌表写入失败等内部错误（500 internal_error）。</summary>
    Error,
}

public sealed record PairingOutcome(PairingStatus Status, string? Token, string PcName, int ProtocolVersion);

/// <summary>
/// 协议 §2 配对：用户确认后签发 256 位随机令牌（base64url），DPAPI 保存令牌表，支持撤销与同设备重配替换。
/// 令牌明文只在签发响应里出现一次，不写日志、不进 URL、不落盘（落盘的是 SHA-256 摘要）。
/// </summary>
public sealed class PairingService
{
    private readonly IPairingPrompt _prompt;
    private readonly LanSyncTokenStore _store;
    private readonly Func<DateTimeOffset> _utcNow;
    private readonly Action<string>? _log;
    private readonly SemaphoreSlim _pairGate = new(1, 1);
    private readonly SemaphoreSlim _tableGate = new(1, 1);
    private readonly object _tableLock = new();

    private Dictionary<string, LanSyncTokenEntry>? _entries;

    public PairingService(
        IPairingPrompt prompt,
        LanSyncTokenStore store,
        string? pcName = null,
        TimeSpan? pairingTimeout = null,
        Func<DateTimeOffset>? utcNow = null,
        Action<string>? log = null)
    {
        _prompt = prompt ?? throw new ArgumentNullException(nameof(prompt));
        _store = store ?? throw new ArgumentNullException(nameof(store));
        _utcNow = utcNow ?? (() => DateTimeOffset.UtcNow);
        _log = log;
        PcName = string.IsNullOrWhiteSpace(pcName) ? Environment.MachineName : pcName.Trim();
        if (string.IsNullOrWhiteSpace(PcName))
        {
            PcName = "PC";
        }

        PairingTimeout = pairingTimeout is { } t && t > TimeSpan.Zero ? t : SyncProtocol.PairingTimeout;
    }

    public string PcName { get; }

    public TimeSpan PairingTimeout { get; }

    /// <summary>新令牌签发成功（含同设备重配）。事件参数不含令牌明文。</summary>
    public event EventHandler<PairedDeviceInfo>? Paired;

    /// <summary>某个设备的令牌失效（撤销或同 deviceId 重配替换）。宿主据此关闭该设备已建立的 WebSocket。</summary>
    public event EventHandler<string>? TokenInvalidated;

    public async Task<IReadOnlyList<PairedDeviceInfo>> ListDevicesAsync(CancellationToken ct = default)
    {
        await EnsureLoadedAsync(ct).ConfigureAwait(false);
        lock (GetSyncRoot())
        {
            return (_entries ?? new Dictionary<string, LanSyncTokenEntry>(StringComparer.OrdinalIgnoreCase))
                .Values
                .OrderByDescending(e => e.PairedAt)
                .Select(ToInfo)
                .ToList();
        }
    }

    /// <summary>校验 Bearer 令牌。无效 / 空 / 已撤销返回 null；不区分原因，也不用时间侧信道。</summary>
    public async Task<LanSyncTokenEntry?> ValidateTokenAsync(string? token, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(token))
        {
            return null;
        }

        await EnsureLoadedAsync(ct).ConfigureAwait(false);
        var computed = Encoding.UTF8.GetBytes(HashToken(token));
        LanSyncTokenEntry? matched = null;

        lock (GetSyncRoot())
        {
            if (_entries is null)
            {
                return null;
            }

            // 遍历全部条目并用固定时间比较，不因命中的位置不同而提前返回。
            foreach (var entry in _entries.Values)
            {
                var stored = Encoding.UTF8.GetBytes(entry.TokenHash);
                if (stored.Length == computed.Length && CryptographicOperations.FixedTimeEquals(stored, computed))
                {
                    matched = entry;
                }
            }
        }

        return matched;
    }

    /// <summary>处理一次 POST /pair。会先等待用户确认（最多 <see cref="PairingTimeout"/> 秒）。</summary>
    public async Task<PairingOutcome> PairAsync(PairingRequest request, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(request);

        var deviceName = CleanText(request.DeviceName, 100);
        var deviceId = request.DeviceId?.Trim() ?? string.Empty;
        var appVersion = CleanText(request.AppVersion, 40);

        if (string.IsNullOrEmpty(deviceName) || string.IsNullOrEmpty(deviceId) || deviceId.Length > 200)
        {
            return new PairingOutcome(PairingStatus.InvalidRequest, null, PcName, SyncProtocol.Version);
        }

        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(PairingTimeout);

        var gateTaken = false;
        try
        {
            // 同一时刻只弹一个确认窗：并发配对请求排队，等待时间也算在 60 秒内。
            await _pairGate.WaitAsync(timeoutCts.Token).ConfigureAwait(false);
            gateTaken = true;

            PairingDecision decision;
            try
            {
                // WaitAsync 再兜一层：即使注入的确认窗实现不响应取消，也在 60 秒截止时按超时返回。
                decision = await _prompt.ConfirmAsync(
                    new PairingRequest(deviceName, deviceId, appVersion, request.RemoteIp, _utcNow()),
                    timeoutCts.Token).WaitAsync(timeoutCts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return new PairingOutcome(PairingStatus.Timeout, null, PcName, SyncProtocol.Version);
            }
            catch (Exception ex)
            {
                _log?.Invoke($"配对确认窗出错（{ex.GetType().Name}），按拒绝处理。");
                return new PairingOutcome(PairingStatus.Rejected, null, PcName, SyncProtocol.Version);
            }

            // 超时后再点「允许」也不算：以 60 秒截止时间为准。
            if (timeoutCts.IsCancellationRequested)
            {
                return new PairingOutcome(PairingStatus.Timeout, null, PcName, SyncProtocol.Version);
            }

            switch (decision)
            {
                case PairingDecision.Allow:
                    break;
                case PairingDecision.Reject:
                    _log?.Invoke($"用户拒绝了配对请求：{SafeForLog(deviceName)}（{request.RemoteIp}）。");
                    return new PairingOutcome(PairingStatus.Rejected, null, PcName, SyncProtocol.Version);
                default:
                    _log?.Invoke($"配对请求超时未确认：{SafeForLog(deviceName)}（{request.RemoteIp}）。");
                    return new PairingOutcome(PairingStatus.Timeout, null, PcName, SyncProtocol.Version);
            }

            return await IssueTokenAsync(deviceName, deviceId, appVersion, request.RemoteIp).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            return new PairingOutcome(PairingStatus.Timeout, null, PcName, SyncProtocol.Version);
        }
        finally
        {
            if (gateTaken)
            {
                _pairGate.Release();
            }
        }
    }

    /// <summary>撤销某个设备的配对（设置窗口用）。撤销后旧令牌立即失效。</summary>
    public async Task<bool> RevokeAsync(string deviceId, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            return false;
        }

        await EnsureLoadedAsync(ct).ConfigureAwait(false);
        string? name = null;

        await _tableGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            Dictionary<string, LanSyncTokenEntry> next;
            lock (GetSyncRoot())
            {
                if (_entries is null || !_entries.TryGetValue(deviceId, out var existing))
                {
                    return false;
                }

                name = existing.DeviceName;
                next = new Dictionary<string, LanSyncTokenEntry>(_entries, StringComparer.OrdinalIgnoreCase);
                next.Remove(deviceId);
            }

            try
            {
                await _store.SaveAsync(next.Values, ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _log?.Invoke($"保存令牌表失败（{ex.GetType().Name}），撤销未生效。");
                return false;
            }

            lock (GetSyncRoot())
            {
                _entries = next;
            }
        }
        finally
        {
            _tableGate.Release();
        }

        _log?.Invoke($"已撤销配对：{SafeForLog(name ?? deviceId)}。");
        RaiseTokenInvalidated(deviceId);
        return true;
    }

    private async Task<PairingOutcome> IssueTokenAsync(string deviceName, string deviceId, string? appVersion, string remoteIp)
    {
        await EnsureLoadedAsync().ConfigureAwait(false);

        var token = GenerateToken();
        var now = _utcNow();
        var entry = new LanSyncTokenEntry
        {
            DeviceId = deviceId,
            DeviceName = deviceName,
            AppVersion = appVersion,
            TokenHash = HashToken(token),
            PairedAt = now,
            RemoteIp = remoteIp,
        };

        var replaced = false;
        await _tableGate.WaitAsync().ConfigureAwait(false);
        try
        {
            Dictionary<string, LanSyncTokenEntry> next;
            lock (GetSyncRoot())
            {
                next = _entries is null
                    ? new Dictionary<string, LanSyncTokenEntry>(StringComparer.OrdinalIgnoreCase)
                    : new Dictionary<string, LanSyncTokenEntry>(_entries, StringComparer.OrdinalIgnoreCase);
                replaced = next.ContainsKey(deviceId);
                next[deviceId] = entry;
            }

            try
            {
                await _store.SaveAsync(next.Values).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _log?.Invoke($"保存令牌表失败（{ex.GetType().Name}）。");
                return new PairingOutcome(PairingStatus.Error, null, PcName, SyncProtocol.Version);
            }

            lock (GetSyncRoot())
            {
                _entries = next;
            }
        }
        finally
        {
            _tableGate.Release();
        }

        _log?.Invoke(replaced
            ? $"设备重新配对：{SafeForLog(deviceName)}（{remoteIp}），旧令牌已失效。"
            : $"设备已配对：{SafeForLog(deviceName)}（{remoteIp}）。");

        if (replaced)
        {
            RaiseTokenInvalidated(deviceId);
        }

        try
        {
            Paired?.Invoke(this, ToInfo(entry));
        }
        catch (Exception)
        {
            // 事件订阅者出错不影响配对结果。
        }

        return new PairingOutcome(PairingStatus.Allowed, token, PcName, SyncProtocol.Version);
    }

    private async Task EnsureLoadedAsync(CancellationToken ct = default)
    {
        lock (GetSyncRoot())
        {
            if (_entries is not null)
            {
                return;
            }
        }

        await _tableGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            lock (GetSyncRoot())
            {
                if (_entries is not null)
                {
                    return;
                }
            }

            IReadOnlyList<LanSyncTokenEntry> loaded;
            try
            {
                loaded = await _store.LoadAsync(ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                _log?.Invoke($"读取令牌表失败（{ex.GetType().Name}），按空表处理。");
                loaded = Array.Empty<LanSyncTokenEntry>();
            }

            var map = new Dictionary<string, LanSyncTokenEntry>(StringComparer.OrdinalIgnoreCase);
            foreach (var entry in loaded)
            {
                if (!string.IsNullOrWhiteSpace(entry.DeviceId) && !string.IsNullOrWhiteSpace(entry.TokenHash))
                {
                    map[entry.DeviceId] = entry;
                }
            }

            lock (GetSyncRoot())
            {
                _entries = map;
            }
        }
        finally
        {
            _tableGate.Release();
        }
    }

    private object GetSyncRoot() => _tableLock;

    /// <summary>生成 256 位随机令牌（32 字节 → base64url 无填充，43 字符）。</summary>
    public static string GenerateToken()
    {
        Span<byte> bytes = stackalloc byte[32];
        RandomNumberGenerator.Fill(bytes);
        return Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
    }

    /// <summary>令牌摘要（SHA-256 小写十六进制）。令牌表里只存这个值。</summary>
    public static string HashToken(string token)
    {
        Span<byte> hash = stackalloc byte[32];
        SHA256.HashData(Encoding.UTF8.GetBytes(token), hash);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    private static PairedDeviceInfo ToInfo(LanSyncTokenEntry entry)
        => new(entry.DeviceId, entry.DeviceName, entry.AppVersion, entry.PairedAt, entry.RemoteIp);

    private void RaiseTokenInvalidated(string deviceId)
    {
        try
        {
            TokenInvalidated?.Invoke(this, deviceId);
        }
        catch (Exception)
        {
            // 订阅者出错不影响撤销/重配。
        }
    }

    private static string CleanText(string? value, int maxLength)
    {
        if (string.IsNullOrWhiteSpace(value))
        {
            return string.Empty;
        }

        var cleaned = value.Trim().Replace('\r', ' ').Replace('\n', ' ');
        return cleaned.Length <= maxLength ? cleaned : cleaned[..maxLength];
    }

    private static string SafeForLog(string text)
    {
        var single = text.Replace('\r', ' ').Replace('\n', ' ').Trim();
        return single.Length <= 60 ? single : single[..60] + "…";
    }
}
