using System.Runtime.Versioning;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage;

/// <summary>
/// 凭证存储：credentials.bin。deviceId -> 凭证 的字典先用 JSON 序列化，
/// 再用 DPAPI（<see cref="DataProtectionScope.CurrentUser"/>）整体加密后落盘。
/// 明文凭证只在内存里出现，任何异常消息、日志都不会带上它。
/// </summary>
[SupportedOSPlatform("windows")]
public sealed class DpapiCredentialStore : ICredentialStore
{
    /// <summary>附加熵，进一步降低密文被其他程序解开的可能。</summary>
    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("PrintMonitor.Credentials.v1");

    private static readonly JsonSerializerOptions SerializerOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
    };

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly string _path;

    /// <param name="dataDirectory">数据目录；传 null 时用 <see cref="StorageDefaults.DefaultDirectory"/>。</param>
    public DpapiCredentialStore(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), "credentials.bin");
    }

    /// <summary>实际使用的文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task<string?> GetAsync(string deviceId, CancellationToken ct = default)
    {
        EnsureDeviceId(deviceId);

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var map = await LoadCoreAsync(ct).ConfigureAwait(false);
            return map.TryGetValue(deviceId, out var secret) ? secret : null;
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task SetAsync(string deviceId, string? secret, CancellationToken ct = default)
    {
        EnsureDeviceId(deviceId);

        if (secret is null)
        {
            await DeleteAsync(deviceId, ct).ConfigureAwait(false);
            return;
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var map = await LoadCoreAsync(ct).ConfigureAwait(false);
            map[deviceId] = secret;
            await SaveCoreAsync(map, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task DeleteAsync(string deviceId, CancellationToken ct = default)
    {
        EnsureDeviceId(deviceId);

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var map = await LoadCoreAsync(ct).ConfigureAwait(false);
            if (!map.Remove(deviceId))
            {
                return;
            }

            await SaveCoreAsync(map, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    private static void EnsureDeviceId(string deviceId)
    {
        // 注意：这里只引用 deviceId，绝不能把凭证内容放进异常消息。
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }
    }

    private async Task<Dictionary<string, string>> LoadCoreAsync(CancellationToken ct)
    {
        if (!File.Exists(_path))
        {
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }

        byte[] cipher;
        try
        {
            cipher = await File.ReadAllBytesAsync(_path, ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }

        if (cipher.Length == 0)
        {
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }

        try
        {
            var plain = ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser);
            var json = Encoding.UTF8.GetString(plain);
            var map = JsonSerializer.Deserialize<Dictionary<string, string>>(json, SerializerOptions);
            return map is null
                ? new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
                : new Dictionary<string, string>(map, StringComparer.OrdinalIgnoreCase);
        }
        catch (Exception)
        {
            // 解密失败（换了用户、被篡改、内容损坏）：备份后当空处理，不向外抛，也不带上任何明文。
            StorageDefaults.BackupCorrupt(_path);
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }
    }

    private async Task SaveCoreAsync(Dictionary<string, string> map, CancellationToken ct)
    {
        var json = JsonSerializer.Serialize(map, SerializerOptions);
        byte[] cipher;
        try
        {
            var plain = Encoding.UTF8.GetBytes(json);
            cipher = ProtectedData.Protect(plain, Entropy, DataProtectionScope.CurrentUser);
            CryptographicOperations.ZeroMemory(plain);
        }
        catch (CryptographicException ex)
        {
            // 只保留原因类型，不带任何数据。
            throw new InvalidOperationException(
                $"凭证加密失败（{ex.GetType().Name}），请确认当前 Windows 用户可以正常使用 DPAPI。");
        }

        await StorageDefaults.WriteAllBytesAtomicAsync(_path, cipher, ct).ConfigureAwait(false);
    }
}
