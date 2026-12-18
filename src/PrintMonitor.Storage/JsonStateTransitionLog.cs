using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage;

/// <summary>
/// 状态变化日志：transitions.json，一个 <see cref="StateTransition"/> 列表，只追加。
/// 写入原子化；文件损坏时改名成 transitions.json.bak 并当空处理，不抛异常。
/// 条数上限：每台设备最多 <see cref="MaxPerDevice"/> 条，全部设备合计最多 <see cref="MaxTotal"/> 条，
/// 超出时丢弃最旧的（按 At）。
/// </summary>
public sealed class JsonStateTransitionLog : IStateTransitionLog
{
    /// <summary>每台设备最多保留的状态变化条数。</summary>
    public const int MaxPerDevice = 300;

    /// <summary>全部设备合计最多保留的状态变化条数。</summary>
    public const int MaxTotal = 2000;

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
    public JsonStateTransitionLog(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), "transitions.json");
    }

    /// <summary>实际使用的文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task AppendAsync(StateTransition transition, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(transition);
        if (string.IsNullOrWhiteSpace(transition.DeviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(transition));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var list = await LoadCoreAsync(ct).ConfigureAwait(false);
            list.Add(transition);

            var trimmed = Trim(list);
            var json = JsonSerializer.Serialize(trimmed, SerializerOptions);
            await StorageDefaults.WriteAllTextAtomicAsync(_path, json, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<IReadOnlyList<StateTransition>> GetRecentAsync(
        string deviceId,
        int maxCount = 50,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }

        if (maxCount <= 0)
        {
            return Array.Empty<StateTransition>();
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var list = await LoadCoreAsync(ct).ConfigureAwait(false);
            return list
                .Where(t => string.Equals(t.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(t => t.At)
                .Take(maxCount)
                .ToArray();
        }
        finally
        {
            _gate.Release();
        }
    }

    /// <summary>裁剪：先按设备各留最新的 <see cref="MaxPerDevice"/> 条，再整体留最新的 <see cref="MaxTotal"/> 条。</summary>
    private static List<StateTransition> Trim(List<StateTransition> records)
    {
        var kept = records
            .GroupBy(t => t.DeviceId, StringComparer.OrdinalIgnoreCase)
            .SelectMany(g => g.OrderByDescending(t => t.At).Take(MaxPerDevice))
            .ToList();

        if (kept.Count > MaxTotal)
        {
            kept = kept.OrderByDescending(t => t.At).Take(MaxTotal).ToList();
        }

        return kept;
    }

    private async Task<List<StateTransition>> LoadCoreAsync(CancellationToken ct)
    {
        var empty = new List<StateTransition>();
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
            // 读不出来（被占用/无权限）时既不抛异常也不备份，避免误删数据。
            return empty;
        }

        if (string.IsNullOrWhiteSpace(text))
        {
            return empty;
        }

        try
        {
            var list = JsonSerializer.Deserialize<List<StateTransition>>(text, SerializerOptions);
            return list is null ? empty : list.Where(t => t is not null).ToList();
        }
        catch (JsonException)
        {
            StorageDefaults.BackupCorrupt(_path);
            return empty;
        }
    }
}
