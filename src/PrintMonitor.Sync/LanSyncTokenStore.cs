using System.Runtime.Versioning;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using PrintMonitor.Storage;

namespace PrintMonitor.Sync;

/// <summary>令牌表里的一条：只存令牌的 SHA-256 摘要，不存明文令牌（即使 DPAPI 被解开也拿不到可用令牌）。</summary>
public sealed record LanSyncTokenEntry
{
    public required string DeviceId { get; init; }

    public required string DeviceName { get; init; }

    public string? AppVersion { get; init; }

    /// <summary>SHA-256(token) 的小写十六进制。</summary>
    public required string TokenHash { get; init; }

    public DateTimeOffset PairedAt { get; init; }

    public string? RemoteIp { get; init; }
}

/// <summary>设置窗口「已配对设备」列表用的只读视图（不含令牌摘要）。</summary>
public sealed record PairedDeviceInfo(
    string DeviceId,
    string DeviceName,
    string? AppVersion,
    DateTimeOffset PairedAt,
    string? RemoteIp);

/// <summary>
/// 令牌表持久化：lan-sync-tokens.bin，JSON 后用 DPAPI（CurrentUser）整体加密，原子写入。
/// 与 <see cref="DpapiCredentialStore"/> 同一套做法；文件损坏时备份为 .bak 并当空表处理。
/// </summary>
[SupportedOSPlatform("windows")]
public sealed class LanSyncTokenStore
{
    public const string FileName = "lan-sync-tokens.bin";

    private static readonly byte[] Entropy = Encoding.UTF8.GetBytes("PrintMonitor.LanSync.Tokens.v1");

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly string _path;

    /// <param name="dataDirectory">数据目录；null 用 %APPDATA%\PrintMonitor。</param>
    public LanSyncTokenStore(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), FileName);
    }

    /// <summary>实际文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task<IReadOnlyList<LanSyncTokenEntry>> LoadAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!File.Exists(_path))
            {
                return Array.Empty<LanSyncTokenEntry>();
            }

            byte[] cipher;
            try
            {
                cipher = await File.ReadAllBytesAsync(_path, ct).ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                return Array.Empty<LanSyncTokenEntry>();
            }

            if (cipher.Length == 0)
            {
                return Array.Empty<LanSyncTokenEntry>();
            }

            try
            {
                var plain = ProtectedData.Unprotect(cipher, Entropy, DataProtectionScope.CurrentUser);
                try
                {
                    var json = Encoding.UTF8.GetString(plain);
                    var entries = JsonSerializer.Deserialize<List<LanSyncTokenEntry>>(json, SyncJson.Options);
                    return entries is null ? Array.Empty<LanSyncTokenEntry>() : entries.ToList();
                }
                finally
                {
                    CryptographicOperations.ZeroMemory(plain);
                }
            }
            catch (Exception)
            {
                // 解密失败（换用户 / 损坏 / 被篡改）：备份后当空表处理，不向外抛，也不带任何内容。
                StorageDefaults.BackupCorrupt(_path);
                return Array.Empty<LanSyncTokenEntry>();
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task SaveAsync(IEnumerable<LanSyncTokenEntry> entries, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(entries);
        var json = JsonSerializer.Serialize(entries.ToList(), SyncJson.Options);

        byte[] cipher;
        try
        {
            var plain = Encoding.UTF8.GetBytes(json);
            try
            {
                cipher = ProtectedData.Protect(plain, Entropy, DataProtectionScope.CurrentUser);
            }
            finally
            {
                CryptographicOperations.ZeroMemory(plain);
            }
        }
        catch (CryptographicException ex)
        {
            // 只保留原因类型，不带任何数据。
            throw new InvalidOperationException(
                $"令牌表加密失败（{ex.GetType().Name}），请确认当前 Windows 用户可以正常使用 DPAPI。");
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await StorageDefaults.WriteAllBytesAtomicAsync(_path, cipher, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }
}
