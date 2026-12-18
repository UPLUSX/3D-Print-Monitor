// arp -a 输出解析：把 IP 映射成大写带冒号的 MAC。
using System.Diagnostics;
using System.Text;
using System.Text.RegularExpressions;

namespace PrintMonitor.Discovery;

/// <summary>arp 表解析的纯函数集合。</summary>
public static class ArpTableParser
{
    // 形如 "192.168.88.77    1c-db-d4-44-d5-fc    动态"
    private static readonly Regex LineRegex = new(
        @"^\s*(?<ip>\d{1,3}(?:\.\d{1,3}){3})\s+(?<mac>(?:[0-9A-Fa-f]{2}[-:]){5}[0-9A-Fa-f]{2})\b",
        RegexOptions.Compiled);

    private static readonly Encoding Gbk = CreateGbk();

    /// <summary>中文 Windows 的控制台输出是 GBK（代码页 936），必须按它解码，否则正则会匹配失败。</summary>
    private static Encoding CreateGbk()
    {
        try
        {
            Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
            return Encoding.GetEncoding(936);
        }
        catch (Exception)
        {
            // 取不到 GBK 时退化为 Latin1：IP 与 MAC 本身是 ASCII，仍能正确解析
            return Encoding.Latin1;
        }
    }

    /// <summary>GBK（代码页 936）编码；取不到时退化为 Latin1。</summary>
    public static Encoding OutputEncoding => Gbk;

    /// <summary>把 arp -a 的原始字节按 GBK 解码后解析成 IP -> MAC 字典。</summary>
    public static IReadOnlyDictionary<string, string> Parse(byte[] raw)
    {
        if (raw is null || raw.Length == 0)
        {
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }

        return Parse(Gbk.GetString(raw));
    }

    /// <summary>解析 arp -a 的文本输出。</summary>
    public static IReadOnlyDictionary<string, string> Parse(string text)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrWhiteSpace(text))
        {
            return result;
        }

        using var reader = new StringReader(text);
        string? line;
        while ((line = reader.ReadLine()) is not null)
        {
            var match = LineRegex.Match(line);
            if (!match.Success)
            {
                continue;
            }

            var mac = Normalize(match.Groups["mac"].Value);
            if (mac is null)
            {
                continue;
            }

            result[match.Groups["ip"].Value] = mac;
        }

        return result;
    }

    /// <summary>从已解析的表里查某个 IP 的 MAC。</summary>
    public static string? Lookup(IReadOnlyDictionary<string, string> table, string ip)
    {
        if (table is null || string.IsNullOrWhiteSpace(ip))
        {
            return null;
        }

        return table.TryGetValue(ip.Trim(), out var mac) ? mac : null;
    }

    /// <summary>归一化为大写带冒号格式；全 0 与全 F 的无效项返回 null。</summary>
    public static string? Normalize(string raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        var parts = raw.Trim().Split(new[] { '-', ':' }, StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length != 6)
        {
            return null;
        }

        var builder = new StringBuilder(17);
        foreach (var part in parts)
        {
            if (part.Length != 2 || !Uri.IsHexDigit(part[0]) || !Uri.IsHexDigit(part[1]))
            {
                return null;
            }

            if (builder.Length > 0)
            {
                builder.Append(':');
            }

            builder.Append(part.ToUpperInvariant());
        }

        var mac = builder.ToString();
        if (mac == "00:00:00:00:00:00" || mac == "FF:FF:FF:FF:FF:FF")
        {
            return null;
        }

        return mac;
    }

    /// <summary>执行 arp -a 并读取原始字节。</summary>
    internal static async Task<byte[]> RunArpAsync(CancellationToken ct)
    {
        var psi = new ProcessStartInfo
        {
            FileName = "arp",
            Arguments = "-a",
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };

        using var process = new Process { StartInfo = psi };
        if (!process.Start())
        {
            return Array.Empty<byte>();
        }

        // 先读字节再自己按 GBK 解码，避免框架默认用 UTF-8 读中文控制台输出
        using var memory = new MemoryStream();
        var copyTask = process.StandardOutput.BaseStream.CopyToAsync(memory, ct);
        var errorTask = process.StandardError.ReadToEndAsync(ct);

        try
        {
            await process.WaitForExitAsync(ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            TryKill(process);
            throw;
        }

        await copyTask.ConfigureAwait(false);
        await errorTask.ConfigureAwait(false);
        return memory.ToArray();
    }

    private static void TryKill(Process process)
    {
        try
        {
            if (!process.HasExited)
            {
                process.Kill(true);
            }
        }
        catch (Exception)
        {
            // 进程已退出或无权限，忽略
        }
    }
}
