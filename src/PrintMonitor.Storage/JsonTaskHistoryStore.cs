using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage;

/// <summary>
/// 任务记录存储：history.json，一个 <see cref="TaskRecord"/> 列表。
/// 写入原子化；文件损坏时改名成 history.json.bak 并当空处理，不抛异常。
/// 条数上限：每台设备最多 <see cref="MaxPerDevice"/> 条，全部设备合计最多 <see cref="MaxTotal"/> 条，
/// 超出时丢弃最旧的（按 StartedAt）。
/// </summary>
public sealed class JsonTaskHistoryStore : ITaskHistoryStore
{
    /// <summary>每台设备最多保留的任务记录条数。</summary>
    public const int MaxPerDevice = 100;

    /// <summary>全部设备合计最多保留的任务记录条数。</summary>
    public const int MaxTotal = 500;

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
    public JsonTaskHistoryStore(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), "history.json");
    }

    /// <summary>实际使用的文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task<IReadOnlyList<TaskRecord>> GetRecentAsync(
        string deviceId,
        int maxCount = 20,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(deviceId));
        }

        if (maxCount <= 0)
        {
            return Array.Empty<TaskRecord>();
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var list = await LoadCoreAsync(ct).ConfigureAwait(false);
            return list
                .Where(r => string.Equals(r.DeviceId, deviceId, StringComparison.OrdinalIgnoreCase))
                .OrderByDescending(r => r.StartedAt)
                .Take(maxCount)
                .ToArray();
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task<IReadOnlyList<TaskRecord>> GetAllRecentAsync(int maxCount = 50, CancellationToken ct = default)
    {
        if (maxCount <= 0)
        {
            return Array.Empty<TaskRecord>();
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var list = await LoadCoreAsync(ct).ConfigureAwait(false);
            return list
                .OrderByDescending(r => r.StartedAt)
                .Take(maxCount)
                .ToArray();
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task AppendOrUpdateAsync(TaskRecord record, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(record);
        if (string.IsNullOrWhiteSpace(record.DeviceId))
        {
            throw new ArgumentException("设备主键不能为空。", nameof(record));
        }

        if (string.IsNullOrWhiteSpace(record.TaskKey))
        {
            throw new ArgumentException("任务标识不能为空。", nameof(record));
        }

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var list = await LoadCoreAsync(ct).ConfigureAwait(false);

            var index = list.FindIndex(r => IsSameTask(r, record));
            if (index >= 0)
            {
                list[index] = record;
            }
            else
            {
                list.Add(record);
            }

            var trimmed = Trim(list);
            var json = JsonSerializer.Serialize(trimmed, SerializerOptions);
            await StorageDefaults.WriteAllTextAtomicAsync(_path, json, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }

    private static bool IsSameTask(TaskRecord a, TaskRecord b)
        => string.Equals(a.DeviceId, b.DeviceId, StringComparison.OrdinalIgnoreCase)
           && string.Equals(a.TaskKey, b.TaskKey, StringComparison.Ordinal);

    /// <summary>裁剪：先按设备各留最新的 <see cref="MaxPerDevice"/> 条，再整体留最新的 <see cref="MaxTotal"/> 条。</summary>
    private static List<TaskRecord> Trim(List<TaskRecord> records)
    {
        var kept = records
            .GroupBy(r => r.DeviceId, StringComparer.OrdinalIgnoreCase)
            .SelectMany(g => g.OrderByDescending(r => r.StartedAt).Take(MaxPerDevice))
            .ToList();

        if (kept.Count > MaxTotal)
        {
            kept = kept.OrderByDescending(r => r.StartedAt).Take(MaxTotal).ToList();
        }

        return kept;
    }

    private async Task<List<TaskRecord>> LoadCoreAsync(CancellationToken ct)
    {
        var empty = new List<TaskRecord>();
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
            var list = JsonSerializer.Deserialize<List<TaskRecord>>(text, SerializerOptions);
            return list is null ? empty : list.Where(r => r is not null).ToList();
        }
        catch (JsonException)
        {
            StorageDefaults.BackupCorrupt(_path);
            return empty;
        }
    }
}
