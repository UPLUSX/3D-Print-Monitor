using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using PrintMonitor.Adapters;
using PrintMonitor.Adapters.Bambu;
using PrintMonitor.Contracts;

namespace PrintMonitor.ProbeCli;

/// <summary>
/// 只读探测命令行：连一台打印机，打印每次状态变化和归一化后的 PrinterStatus。
/// 用法示例：
///   dotnet run --project tools/PrintMonitor.ProbeCli -- --brand bambu --host 192.168.88.77 \
///       --serial 0300AA000000001 --secret &lt;访问码&gt; --duration 30
/// 访问码也可以用 --studio-conf 从 BambuStudio.conf 里按序列号读取（不会打印出来）。
/// </summary>
public static class Program
{
    public static async Task<int> Main(string[] args)
    {
        Dictionary<string, string> options;
        try
        {
            options = ParseArgs(args);
        }
        catch (ArgumentException ex)
        {
            Console.Error.WriteLine("参数错误：" + ex.Message);
            PrintUsage();
            return 2;
        }

        if (options.ContainsKey("help") || options.Count == 0)
        {
            PrintUsage();
            return 0;
        }

        // 离线回放：用抓包文件驱动拓竹解析器，验证状态迁移与 JobKey 变化（不联网）。
        if (options.TryGetValue("replay", out var replayPath) && !string.IsNullOrWhiteSpace(replayPath))
        {
            return Replay(replayPath);
        }

        var brand = Get(options, "brand")?.Trim().ToLowerInvariant();
        var host = Get(options, "host");
        if (string.IsNullOrWhiteSpace(brand) || string.IsNullOrWhiteSpace(host))
        {
            Console.Error.WriteLine("必须提供 --brand 和 --host");
            PrintUsage();
            return 2;
        }

        var serial = Get(options, "serial");
        var secret = Get(options, "secret");

        if (string.IsNullOrEmpty(secret) && options.TryGetValue("studio-conf", out var confPath))
        {
            var path = string.IsNullOrWhiteSpace(confPath) || confPath == "1"
                ? Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                    "BambuStudio",
                    "BambuStudio.conf")
                : confPath;

            secret = ReadAccessCode(path, serial);
            if (secret is null)
            {
                Console.Error.WriteLine("未能从 " + path + " 读取到序列号 " + serial + " 的访问码");
                return 2;
            }

            Console.WriteLine("已从 BambuStudio 配置读取访问码（内容不打印）");
        }

        var duration = 30;
        if (options.TryGetValue("duration", out var durationText) &&
            int.TryParse(durationText, NumberStyles.Integer, CultureInfo.InvariantCulture, out var parsed) &&
            parsed > 0)
        {
            duration = parsed;
        }

        var port = 0;
        if (options.TryGetValue("port", out var portText) &&
            int.TryParse(portText, NumberStyles.Integer, CultureInfo.InvariantCulture, out var parsedPort))
        {
            port = parsedPort;
        }

        var device = new Device
        {
            Id = Get(options, "device-id") ?? ("PROBE:" + host),
            Brand = brand,
            Host = host,
            Serial = serial,
            Port = port > 0 ? port : null,
            DisplayName = host,
        };

        IPrinterAdapter adapter;
        try
        {
            adapter = new AdapterFactory().Create(device, secret);
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("创建适配器失败：" + ex.Message);
            return 2;
        }

        var count = 0;

        adapter.StatusChanged += (_, status) =>
        {
            count++;
            Console.WriteLine(Format(status, count));
        };

        adapter.ErrorOccurred += (_, message) =>
            Console.Error.WriteLine("[" + DateTimeOffset.Now.ToString("HH:mm:ss") + "] 诊断：" + message);

        Console.WriteLine("开始探测 " + brand + " " + host + (port > 0 ? ":" + port : string.Empty) +
                          "，时长 " + duration + " 秒");

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(duration));

        try
        {
            await adapter.StartAsync(cts.Token);
            try
            {
                await Task.Delay(Timeout.Infinite, cts.Token);
            }
            catch (OperationCanceledException)
            {
                // 到时结束
            }
        }
        finally
        {
            await adapter.StopAsync();
            await adapter.DisposeAsync();
        }

        Console.WriteLine("探测结束，共收到 " + count + " 次状态变化");
        return 0;
    }

    /// <summary>
    /// 离线回放抓包文件（每行一条 {"ts":..., "raw":"..."}），驱动拓竹解析器。
    /// 只用于验证状态迁移与 JobKey 变化，不联网、不发送任何报文。
    /// </summary>
    private static int Replay(string path)
    {
        if (!File.Exists(path))
        {
            Console.Error.WriteLine("回放文件不存在：" + path);
            return 2;
        }

        var tracker = new BambuStateTracker();
        var index = 0;
        string? lastKey = null;
        JobState? lastState = null;

        foreach (var line in File.ReadLines(path))
        {
            if (string.IsNullOrWhiteSpace(line))
            {
                continue;
            }

            JsonNode? record;
            try
            {
                record = JsonNode.Parse(line);
            }
            catch (System.Text.Json.JsonException)
            {
                continue;
            }

            var raw = JsonTool.ReadString(record?["raw"]);
            if (string.IsNullOrEmpty(raw))
            {
                continue;
            }

            var tsText = JsonTool.ReadString(record?["ts"]);
            DateTimeOffset? ts = DateTimeOffset.TryParse(
                tsText,
                CultureInfo.InvariantCulture,
                DateTimeStyles.None,
                out var parsed)
                ? parsed
                : null;

            if (!tracker.Apply(raw!, ts))
            {
                continue;
            }

            var status = tracker.Build("REPLAY", ts);

            // 只打印状态或 JobKey 变化，和真机探测的输出风格保持一致。
            if (status.State == lastState && status.JobKey == lastKey)
            {
                continue;
            }

            lastState = status.State;
            lastKey = status.JobKey;
            index++;
            Console.WriteLine(Format(status, index));
        }

        Console.WriteLine("回放结束，共 " + index + " 次状态或任务变化");
        return 0;
    }

    private static string Format(PrinterStatus s, int index)
    {
        var progress = s.ProgressPercent is null ? "--" : s.ProgressPercent.Value.ToString("0.0") + "%";
        var remaining = s.RemainingMinutes is null ? "--" : s.RemainingMinutes.Value + " 分钟";
        var elapsed = s.ElapsedSeconds is null ? "--" : s.ElapsedSeconds.Value + " 秒";
        var layer = s.Layer is null && s.TotalLayers is null
            ? "--"
            : (s.Layer?.ToString() ?? "?") + "/" + (s.TotalLayers?.ToString() ?? "?");
        var nozzle = s.NozzleTemp is null ? "--" : s.NozzleTemp.Value.ToString("0.0") + "℃";
        var bed = s.BedTemp is null ? "--" : s.BedTemp.Value.ToString("0.0") + "℃";

        return string.Join(
            " | ",
            "#" + index,
            s.Timestamp.ToString("HH:mm:ss"),
            s.Online ? "在线" : "离线",
            s.State.ToString(),
            "进度 " + progress,
            "剩余 " + remaining,
            "已打印 " + elapsed,
            "层 " + layer,
            "喷嘴 " + nozzle,
            "热床 " + bed,
            "文件 " + (s.FileName ?? "--"),
            "任务 " + (s.JobKey ?? "--"),
            "错误 " + (s.ErrorCode ?? "--"));
    }

    /// <summary>从 BambuStudio.conf 里按序列号取访问码。只在内存里返回，不写日志不打印。</summary>
    private static string? ReadAccessCode(string confPath, string? serial)
    {
        if (!File.Exists(confPath))
        {
            return null;
        }

        var text = File.ReadAllText(confPath);
        var block = Regex.Match(text, "\"access_code\"\\s*:\\s*\\{", RegexOptions.CultureInvariant);
        if (!block.Success)
        {
            return null;
        }

        var start = block.Index + block.Length;
        var depth = 1;
        var end = start;
        while (end < text.Length && depth > 0)
        {
            if (text[end] == '{')
            {
                depth++;
            }
            else if (text[end] == '}')
            {
                depth--;
            }

            end++;
        }

        var body = text[start..(end - 1)];
        foreach (Match m in Regex.Matches(body, "\"([A-Za-z0-9]+)\"\\s*:\\s*\"([^\"]*)\""))
        {
            if (string.Equals(m.Groups[1].Value, serial, StringComparison.OrdinalIgnoreCase))
            {
                return m.Groups[2].Value;
            }
        }

        return null;
    }

    private static string? Get(Dictionary<string, string> options, string key) =>
        options.TryGetValue(key, out var value) ? value : null;

    private static Dictionary<string, string> ParseArgs(string[] args)
    {
        var result = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        for (var i = 0; i < args.Length; i++)
        {
            var arg = args[i];
            if (!arg.StartsWith("--", StringComparison.Ordinal))
            {
                throw new ArgumentException("无法识别的参数 " + arg);
            }

            var key = arg[2..];
            if (key.Length == 0)
            {
                throw new ArgumentException("参数名为空");
            }

            if (i + 1 < args.Length && !args[i + 1].StartsWith("--", StringComparison.Ordinal))
            {
                result[key] = args[i + 1];
                i++;
            }
            else
            {
                result[key] = "1";
            }
        }

        return result;
    }

    private static void PrintUsage()
    {
        Console.WriteLine("用法：");
        Console.WriteLine("  dotnet run --project tools/PrintMonitor.ProbeCli -- \\");
        Console.WriteLine("      --brand bambu|creality|snapmaker --host <IP 或主机名> [--port <端口>] \\");
        Console.WriteLine("      [--serial <序列号>] [--secret <访问码> | --studio-conf [配置文件路径]] \\");
        Console.WriteLine("      [--duration <秒，默认 30>] [--device-id <设备主键>]");
        Console.WriteLine("离线回放（不联网）：");
        Console.WriteLine("  dotnet run --project tools/PrintMonitor.ProbeCli -- --replay <抓包 jsonl 路径>");
        Console.WriteLine("说明：本工具严格只读，不会向打印机发送任何控制指令。");
    }
}
