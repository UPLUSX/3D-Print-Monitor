// Bambu Studio 配置解析：只提取 access_code 段，值不得出现在任何日志或异常里。
using System.Text.RegularExpressions;

namespace PrintMonitor.Discovery;

/// <summary>BambuStudio.conf 里 access_code 段的解析。</summary>
public static class BambuStudioConfigParser
{
    // 精确匹配 "access_code": { ... }，前导负向断言避免误命中 "user_access_code"
    private static readonly Regex SectionRegex = new(
        @"(?<![A-Za-z0-9_])""access_code""\s*:\s*\{(?<body>[^{}]*)\}",
        RegexOptions.Compiled);

    private static readonly Regex EntryRegex = new(
        @"""(?<key>[^""]+)""\s*:\s*""(?<value>[^""]*)""",
        RegexOptions.Compiled);

    /// <summary>默认配置文件路径：%APPDATA%\BambuStudio\BambuStudio.conf。</summary>
    public static string DefaultPath =>
        Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "BambuStudio",
            "BambuStudio.conf");

    /// <summary>从配置文本里提取 序列号 -> 访问码。找不到该段时返回空字典。</summary>
    public static IReadOnlyDictionary<string, string> Parse(string? text)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrWhiteSpace(text))
        {
            return result;
        }

        var match = SectionRegex.Match(text);
        if (!match.Success)
        {
            return result;
        }

        foreach (Match entry in EntryRegex.Matches(match.Groups["body"].Value))
        {
            var key = entry.Groups["key"].Value.Trim();
            var value = entry.Groups["value"].Value;
            if (key.Length == 0)
            {
                continue;
            }

            result[key] = value;
        }

        return result;
    }

    /// <summary>读取配置文件并解析；文件不存在、读不到或格式不对都返回空字典，绝不抛异常。</summary>
    public static async Task<IReadOnlyDictionary<string, string>> ReadAsync(string? path, CancellationToken ct = default)
    {
        var target = string.IsNullOrWhiteSpace(path) ? DefaultPath : path;
        try
        {
            if (!File.Exists(target))
            {
                return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            }

            var text = await File.ReadAllTextAsync(target, ct).ConfigureAwait(false);
            return Parse(text);
        }
        catch (Exception)
        {
            // 吞掉异常：配置读取失败不应影响主流程；也避免访问码随异常消息泄漏
            return new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        }
    }
}
