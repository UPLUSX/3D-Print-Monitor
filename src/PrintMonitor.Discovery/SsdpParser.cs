// SSDP 报文解析：把 UDP 收到的原始文本解析成拓竹设备信息。
using System.Text.RegularExpressions;
using PrintMonitor.Contracts;

namespace PrintMonitor.Discovery;

/// <summary>解析后的 SSDP 报文。</summary>
public sealed class SsdpPacket
{
    /// <summary>首行，例如 "NOTIFY * HTTP/1.1" 或 "M-SEARCH * HTTP/1.1"。</summary>
    public string FirstLine { get; init; } = string.Empty;

    /// <summary>头部字典，键统一小写。</summary>
    public IReadOnlyDictionary<string, string> Headers { get; init; } =
        new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

    /// <summary>是否是 M-SEARCH 请求（本机自己发出的组播回环需要过滤掉）。</summary>
    public bool IsSearchRequest { get; init; }
}

/// <summary>SSDP 解析与型号映射的纯函数集合，便于单元测试。</summary>
public static class SsdpParser
{
    /// <summary>组播地址。</summary>
    public const string MulticastAddress = "239.255.255.250";

    /// <summary>拓竹使用的两个 UDP 端口。</summary>
    public static readonly IReadOnlyList<int> Ports = new[] { 1990, 2021 };

    /// <summary>拓竹的 ST / NT 取值。</summary>
    public const string SearchTarget = "urn:bambulab-com:device:3dprinter:1";

    /// <summary>型号代码 -> 友好名称。实测映射，未知代码保留原值。</summary>
    private static readonly IReadOnlyDictionary<string, string> ModelMap =
        new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["N1"] = "A1 mini",
            ["N2S"] = "A1",
            ["C12"] = "P1S",
        };

    private static readonly Regex IpRegex =
        new(@"(\d{1,3}(?:\.\d{1,3}){3})", RegexOptions.Compiled);

    /// <summary>解析原始报文文本。</summary>
    public static SsdpPacket Parse(string payload)
    {
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        var firstLine = string.Empty;

        if (string.IsNullOrWhiteSpace(payload))
        {
            return new SsdpPacket { Headers = headers };
        }

        using var reader = new StringReader(payload);
        string? line;
        var isFirst = true;
        while ((line = reader.ReadLine()) is not null)
        {
            var trimmed = line.Trim();
            if (isFirst)
            {
                if (trimmed.Length > 0)
                {
                    firstLine = trimmed;
                }

                // 首行若是头部行（个别设备不带状态行），仍继续按头部解析
                if (trimmed.Contains(':') && !trimmed.StartsWith("M-SEARCH", StringComparison.OrdinalIgnoreCase)
                    && !trimmed.StartsWith("NOTIFY", StringComparison.OrdinalIgnoreCase)
                    && !trimmed.StartsWith("HTTP/", StringComparison.OrdinalIgnoreCase))
                {
                    AddHeader(headers, trimmed);
                }

                isFirst = false;
                continue;
            }

            if (trimmed.Length == 0)
            {
                continue;
            }

            AddHeader(headers, trimmed);
        }

        var isSearch = firstLine.StartsWith("M-SEARCH", StringComparison.OrdinalIgnoreCase);
        return new SsdpPacket
        {
            FirstLine = firstLine,
            Headers = headers,
            IsSearchRequest = isSearch,
        };
    }

    private static void AddHeader(IDictionary<string, string> headers, string line)
    {
        var idx = line.IndexOf(':');
        if (idx <= 0)
        {
            return;
        }

        var key = line[..idx].Trim();
        var value = line[(idx + 1)..].Trim();
        if (key.Length == 0)
        {
            return;
        }

        headers[key] = value;
    }

    /// <summary>判断报文是否来自拓竹打印机。</summary>
    public static bool IsBambuDevice(IReadOnlyDictionary<string, string> headers)
    {
        if (headers.Count == 0)
        {
            return false;
        }

        if (headers.ContainsKey("devmodel.bambu.com") || headers.ContainsKey("devserial.bambu.com"))
        {
            return true;
        }

        foreach (var key in new[] { "usn", "st", "nt" })
        {
            if (headers.TryGetValue(key, out var value) && value.Contains("bambu", StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>从 DevSerial / USN 头部提取序列号。</summary>
    public static string? ExtractSerial(IReadOnlyDictionary<string, string> headers)
    {
        foreach (var key in new[] { "devserial.bambu.com", "usn" })
        {
            if (!headers.TryGetValue(key, out var raw) || string.IsNullOrWhiteSpace(raw))
            {
                continue;
            }

            var token = raw.Split("::")[0].Trim();
            if (token.StartsWith("uuid:", StringComparison.OrdinalIgnoreCase))
            {
                token = token[5..].Trim();
            }

            // 兼容 USN 形如 "uuid:xxx::urn:bambulab-com:device:3dprinter:1" 的写法
            if (token.Length > 0)
            {
                return token;
            }
        }

        return null;
    }

    /// <summary>优先从 Location 取 IP，取不到则用报文来源地址。</summary>
    public static string? ExtractIp(IReadOnlyDictionary<string, string> headers, string? sourceIp)
    {
        foreach (var key in new[] { "location", "alocation" })
        {
            if (!headers.TryGetValue(key, out var location) || string.IsNullOrWhiteSpace(location))
            {
                continue;
            }

            var match = IpRegex.Match(location);
            if (match.Success)
            {
                return match.Groups[1].Value;
            }
        }

        return string.IsNullOrWhiteSpace(sourceIp) ? null : sourceIp;
    }

    /// <summary>型号代码映射：N1→A1 mini，N2S→A1，C12→P1S，其余保留原值。</summary>
    public static string? MapModel(string? modelCode)
    {
        if (string.IsNullOrWhiteSpace(modelCode))
        {
            return null;
        }

        var code = modelCode.Trim();
        return ModelMap.TryGetValue(code, out var friendly) ? friendly : code;
    }

    /// <summary>
    /// 把一条原始报文转成发现结果；不是拓竹设备、或是本机发出的 M-SEARCH 回环时返回 null。
    /// </summary>
    public static DiscoveredDevice? ToDevice(string payload, string? sourceIp)
    {
        var packet = Parse(payload);
        return ToDevice(packet, sourceIp);
    }

    /// <summary>把已解析的报文转成发现结果。</summary>
    public static DiscoveredDevice? ToDevice(SsdpPacket packet, string? sourceIp)
    {
        // 过滤自己发出的 M-SEARCH 组播回环
        if (packet.IsSearchRequest || packet.Headers.Count == 0)
        {
            return null;
        }

        if (!IsBambuDevice(packet.Headers))
        {
            return null;
        }

        packet.Headers.TryGetValue("devmodel.bambu.com", out var modelCode);
        packet.Headers.TryGetValue("devname.bambu.com", out var name);
        packet.Headers.TryGetValue("devconnect.bambu.com", out var connectMode);

        return new DiscoveredDevice
        {
            Ip = ExtractIp(packet.Headers, sourceIp),
            Brand = Brands.Bambu,
            Model = MapModel(modelCode),
            Serial = ExtractSerial(packet.Headers),
            Hostname = string.IsNullOrWhiteSpace(name) ? null : name.Trim(),
            ConnectionMode = string.IsNullOrWhiteSpace(connectMode) ? null : connectMode.Trim().ToLowerInvariant(),
            Source = "ssdp",
        };
    }

    /// <summary>构造 M-SEARCH 请求报文。</summary>
    public static byte[] BuildSearchPacket(int targetPort, string searchTarget = SearchTarget)
    {
        var text = string.Join("\r\n", new[]
        {
            "M-SEARCH * HTTP/1.1",
            $"HOST: {MulticastAddress}:{targetPort}",
            "MAN: \"ssdp:discover\"",
            "MX: 3",
            $"ST: {searchTarget}",
            string.Empty,
            string.Empty,
        });

        return System.Text.Encoding.ASCII.GetBytes(text);
    }
}
