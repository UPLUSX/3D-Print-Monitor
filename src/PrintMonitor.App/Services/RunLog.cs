using System.Globalization;
using System.IO;
using System.Text;

namespace PrintMonitor.App.Services;

/// <summary>
/// 运行日志。默认写到 %APPDATA%\PrintMonitor\runtime.log（不带 --log 也写），
/// 追加写入并在超过 2 MB 时轮转，保留上一份为 runtime.log.1。
/// 排查闪退时，日志必须"每次都写、且不覆盖历史"，否则出事时什么都看不到。
/// </summary>
public static class RunLog
{
    private static readonly object Gate = new();
    private static string? _path;
    private const long MaxBytes = 2L * 1024 * 1024;

    public static string? CurrentPath => _path;

    public static void Init(string[] args)
    {
        var arg = args.FirstOrDefault(a => a.StartsWith("--log=", StringComparison.OrdinalIgnoreCase));
        var path = arg is not null
            ? arg.Substring("--log=".Length).Trim('"')
            : Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "PrintMonitor",
                "runtime.log");

        if (string.IsNullOrWhiteSpace(path))
        {
            return;
        }

        try
        {
            var full = Path.GetFullPath(path);
            var dir = Path.GetDirectoryName(full);
            if (!string.IsNullOrEmpty(dir))
            {
                Directory.CreateDirectory(dir);
            }

            Rotate(full);
            _path = full;
            WarnIfPreviousRunCrashed(full);
            Write($"==== 程序启动。PID={Environment.ProcessId} 路径={Environment.ProcessPath} " +
                  $"系统={Environment.OSVersion} 64位={Environment.Is64BitProcess} ====");
        }
        catch
        {
            _path = null;
        }
    }

    /// <summary>注册进程级异常与退出标记：区分"正常退出"和"被强杀/崩溃"。</summary>
    public static void RegisterGlobalHandlers()
    {
        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
            Write("进程退出（ProcessExit 触发）：正常退出或 Environment.Exit。");

        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            Write($"未观察到的任务异常：{e.Exception}");
            e.SetObserved();
        };
    }

    private static void Rotate(string path)
    {
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists || info.Length < MaxBytes)
            {
                return;
            }

            var backup = path + ".1";
            if (File.Exists(backup))
            {
                File.Delete(backup);
            }

            File.Move(path, backup);
        }
        catch
        {
            // 轮转失败不影响主流程。
        }
    }

    /// <summary>
    /// 上一次运行如果没有留下 ProcessExit 标记，说明它不是正常退出的（被强杀或原生崩溃）。
    /// 这条记录是判断"闪退"性质的关键证据。
    /// </summary>
    private static void WarnIfPreviousRunCrashed(string path)
    {
        try
        {
            if (!File.Exists(path))
            {
                return;
            }

            var tail = ReadTail(path, 8192);
            var lastStart = tail.LastIndexOf("==== 程序启动", StringComparison.Ordinal);
            if (lastStart < 0)
            {
                return;
            }

            var exitMarker = tail.IndexOf("进程退出（ProcessExit", lastStart, StringComparison.Ordinal);
            if (exitMarker >= 0)
            {
                return;
            }

            // 关机/注销时 CLR 不触发 ProcessExit，这是正常结束，不是崩溃。
            if (tail.IndexOf("系统即将关机", lastStart, StringComparison.Ordinal) >= 0 ||
                tail.IndexOf("SessionEnding", lastStart, StringComparison.Ordinal) >= 0)
            {
                return;
            }

            Write("!! 上一次运行没有正常结束（没有 ProcessExit 标记）：可能被强制终止，或发生了原生崩溃。");
        }
        catch
        {
            // 读不到旧日志不影响主流程。
        }
    }

    private static string ReadTail(string path, int bytes)
    {
        using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
        var take = (int)Math.Min(bytes, stream.Length);
        stream.Seek(-take, SeekOrigin.End);
        var buffer = new byte[take];
        var read = stream.Read(buffer, 0, take);
        return Encoding.UTF8.GetString(buffer, 0, read);
    }

    public static void Write(string message)
    {
        var line = $"[{DateTime.Now:HH:mm:ss.fff}] {message}";
        lock (Gate)
        {
            if (_path is null)
            {
                return;
            }

            try
            {
                // AppendAllText 每次都落盘，进程被强杀时也不会丢最后几行。
                File.AppendAllText(_path, line + Environment.NewLine, Encoding.UTF8);
            }
            catch
            {
                // 日志写不进去不影响主流程。
            }
        }
    }

    /// <summary>把参数里的开关解析成键值字典，例如 --sim、--exit-after=30。</summary>
    public static Dictionary<string, string> ParseArgs(string[] args)
    {
        var dict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var a in args)
        {
            if (!a.StartsWith("--", StringComparison.Ordinal))
            {
                continue;
            }

            var body = a.Substring(2);
            var idx = body.IndexOf('=');
            if (idx < 0)
            {
                dict[body] = "true";
            }
            else
            {
                dict[body.Substring(0, idx)] = body.Substring(idx + 1);
            }
        }

        return dict;
    }

    public static int GetInt(Dictionary<string, string> args, string key, int fallback)
        => args.TryGetValue(key, out var v) && int.TryParse(v, NumberStyles.Integer, CultureInfo.InvariantCulture, out var n)
            ? n
            : fallback;

    public static bool GetBool(Dictionary<string, string> args, string key)
        => args.ContainsKey(key);
}
