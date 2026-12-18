using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage;

/// <summary>
/// 任务状态存储：state.json，deviceId -> 上次任务状态 的字典。
/// 写入原子化；文件损坏时改名成 state.json.bak 并当空处理，不抛异常。
/// </summary>
public sealed class JsonStateStore : IStateStore
{
    private static readonly JsonSerializerOptions SerializerOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true,
        Converters = { new JsonStringEnumConverter() },
    };

    private readonly SemaphoreSlim _gate = new(1, 1);
    private readonly string _path;

    /// <param name="dataDirectory">数据目录；传 null 时用 <see cref="StorageDefaults.DefaultDirectory"/>。</param>
    public JsonStateStore(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), "state.json");
    }

    /// <summary>实际使用的文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task<PersistedJobState?> GetAsync(string deviceId, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var map = await LoadCoreAsync(ct).ConfigureAwait(false);
            return map.TryGetValue(deviceId, out var state) ? state : null;
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task SaveAsync(PersistedJobState state, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(state);
        if (string.IsNullOrWhiteSpace(state.DeviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(state));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var map = await LoadCoreAsync(ct).ConfigureAwait(false);
            map[state.DeviceId] = state;
            var json = JsonSerializer.Serialize(map, SerializerOptions);
            await StorageDefaults.WriteAllTextAtomicAsync(_path, json, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    private async Task<Dictionary<string, PersistedJobState>> LoadCoreAsync(CancellationToken ct)
    {
        var empty = new Dictionary<string, PersistedJobState>(StringComparer.OrdinalIgnoreCase);
        if (!File.Exists(_path))
        {
            return empty;
        }

        string text;
        try
        {
            text = await File.ReadAllTextAsync(_path, ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return empty;
        }

        if (string.IsNullOrWhiteSpace(text))
        {
            return empty;
        }

        try
        {
            var map = JsonSerializer.Deserialize<Dictionary<string, PersistedJobState>>(text, SerializerOptions);
            return map is null
                ? empty
                : new Dictionary<string, PersistedJobState>(map, StringComparer.OrdinalIgnoreCase);
        }
        catch (JsonException)
        {
            StorageDefaults.BackupCorrupt(_path);
            return empty;
        }
    }
}
