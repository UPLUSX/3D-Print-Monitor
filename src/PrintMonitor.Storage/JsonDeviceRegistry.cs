using System.Text.Json;
using System.Text.Json.Serialization;
using PrintMonitor.Contracts;

namespace PrintMonitor.Storage;

/// <summary>
/// 设备清单存储：devices.json。System.Text.Json 序列化，写入原子化。
/// 文件损坏（JSON 解析失败）时改名成 devices.json.bak 并返回空列表，不抛异常。
/// </summary>
public sealed class JsonDeviceRegistry : IDeviceRegistry
{
    internal static readonly JsonSerializerOptions SerializerOptions = new()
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
    public JsonDeviceRegistry(string? dataDirectory = null)
    {
        _path = Path.Combine(StorageDefaults.EnsureDirectory(dataDirectory), "devices.json");
    }

    /// <summary>实际使用的文件路径（测试与诊断用）。</summary>
    public string FilePath => _path;

    public async Task<IReadOnlyList<Device>> LoadAsync(CancellationToken ct = default)
    {
        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!File.Exists(_path))
            {
                return Array.Empty<Device>();
            }

            string text;
            try
            {
                text = await File.ReadAllTextAsync(_path, ct).ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // 读不出来（被占用/无权限）时既不抛异常也不备份，避免误删数据。
                return Array.Empty<Device>();
            }

            if (string.IsNullOrWhiteSpace(text))
            {
                return Array.Empty<Device>();
            }

            try
            {
                var list = JsonSerializer.Deserialize<List<Device>>(text, SerializerOptions);
                return list ?? (IReadOnlyList<Device>)Array.Empty<Device>();
            }
            catch (JsonException)
            {
                StorageDefaults.BackupCorrupt(_path);
                return Array.Empty<Device>();
            }
        }
        finally
        {
            _gate.Release();
        }
    }

    public async Task SaveAsync(IEnumerable<Device> devices, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(devices);

        var list = devices.ToList();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var device in list)
        {
            if (string.IsNullOrWhiteSpace(device.Id))
            {
                throw new ArgumentException("设备清单里存在主键为空的设备。", nameof(devices));
            }

            if (!seen.Add(device.Id))
            {
                throw new ArgumentException($"设备清单里存在重复主键：{device.Id}。", nameof(devices));
            }
        }

        var json = JsonSerializer.Serialize(list, SerializerOptions);

        await _gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            await StorageDefaults.WriteAllTextAtomicAsync(_path, json, ct).ConfigureAwait(false);
        }
        finally
        {
            _gate.Release();
        }
    }
}
