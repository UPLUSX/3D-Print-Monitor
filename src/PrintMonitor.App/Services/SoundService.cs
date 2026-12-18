using System.IO;
using System.Media;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Services;

/// <summary>
/// 提示音服务。提示音由程序自己合成为 wav（放在 %LocalAppData%\PrintMonitor\sounds）。
/// 循环次数由设置决定（<see cref="SoundRepeatMode"/>）：
///   1 次 → 响一遍就停；3 次 → 每 1.5 秒响一遍、共 3 遍；无限循环 → 一直响到用户点「知道了」。
/// 用户点「知道了」时调用 <see cref="Stop"/> 立即停止；中途改设置由 <see cref="ApplySettings"/> 立刻生效。
/// 所有播放与定时器都在 <c>_gate</c> 内操作，保证同一时刻只有一轮提醒。
/// </summary>
public sealed class SoundService : IDisposable
{
    /// <summary>两次播放之间的间隔：给旋律留一点呼吸，避免连成一团。</summary>
    private static readonly TimeSpan RepeatGap = TimeSpan.FromSeconds(1.5);

    private readonly AppSettings _settings;
    private readonly object _gate = new();
    private SoundPlayer? _player;
    private string? _currentFile;
    private Timer? _timer;
    private int _playsLeft;
    private int _playCount;
    private SoundRepeatMode _activeMode = SoundRepeatMode.ThreeTimes;
    private bool _active;
    private bool _disposed;

    public SoundService(AppSettings settings)
    {
        _settings = settings;
    }

    /// <summary>
    /// 当前是否还有提示音在按计划继续（3 次播完 / 1 次播完后为 false；无限循环直到 <see cref="Stop"/>）。
    /// 仅用于诊断与验证。
    /// </summary>
    public bool IsPlaying
    {
        get
        {
            lock (_gate)
            {
                return _active;
            }
        }
    }

    /// <summary>提示音开关当前是否打开。</summary>
    public bool Enabled => _settings.SoundEnabled;

    /// <summary>提醒弹窗里显示的提示音说明，跟随「提示音开关 + 循环次数」。</summary>
    public string DescribeHint()
    {
        if (!_settings.SoundEnabled)
        {
            return "提示音已关闭。";
        }

        return _settings.SoundRepeat switch
        {
            SoundRepeatMode.Once => "提示音会响 1 次。",
            SoundRepeatMode.ThreeTimes => "提示音会响 3 次。",
            _ => "提示音会无限循环，直到你确认。",
        };
    }

    /// <summary>开始一轮提醒：按设置播放 1 次 / 3 次 / 无限循环。</summary>
    public void StartReminder(NotificationKind kind)
    {
        if (!_settings.SoundEnabled)
        {
            RunLog.Write("提示音已关闭，跳过播放。");
            return;
        }

        string file;
        try
        {
            file = EnsureFile(kind);
        }
        catch (Exception ex)
        {
            RunLog.Write($"播放提示音失败：{ex.Message}");
            return;
        }

        var mode = _settings.SoundRepeat;

        lock (_gate)
        {
            // 切换音效时必须清掉上一轮的定时器，否则两条提醒的节奏会叠加。
            StopCore();

            try
            {
                _player = new SoundPlayer(file);
                _player.Load();
                _player.Play();
            }
            catch (Exception ex)
            {
                StopCore();
                RunLog.Write($"播放提示音失败：{ex.Message}。");
                return;
            }

            _currentFile = file;
            _activeMode = mode;
            _playCount = 1;
            _playsLeft = mode switch
            {
                SoundRepeatMode.Once => 0,
                SoundRepeatMode.ThreeTimes => 2,
                _ => -1,
            };
            _active = _playsLeft != 0;
            if (_active)
            {
                _timer = new Timer(OnRepeatTimer, null, RepeatGap, Timeout.InfiniteTimeSpan);
            }
        }

        RunLog.Write(mode switch
        {
            SoundRepeatMode.Once => $"开始播放提示音（1 次）：{kind} -> {file}。",
            SoundRepeatMode.ThreeTimes => $"开始播放提示音（3 次，间隔 {RepeatGap.TotalSeconds:0.#} 秒）：{kind} -> {file}。",
            _ => $"开始循环播放提示音（无限循环，间隔 {RepeatGap.TotalSeconds:0.#} 秒，直到确认）：{kind} -> {file}。",
        });
    }

    /// <summary>一次间隔到了：再响一遍。有限次数播完自动收尾；无限循环继续排下一次。</summary>
    private void OnRepeatTimer(object? state)
    {
        var logs = new List<string>(2);
        lock (_gate)
        {
            if (_disposed || _player is null || _currentFile is null)
            {
                StopCore();
                return;
            }

            if (_playsLeft == 0)
            {
                // 已被改成 1 次 / 已经播完：不再续播，当前这一轮自然响完。
                return;
            }

            if (_playsLeft > 0)
            {
                _playsLeft--;
            }

            _playCount++;
            PlayOnceCore();
            logs.Add($"提示音再播放一次（第 {_playCount} 次）。");

            if (_playsLeft == 0)
            {
                // 最后一轮已经开始播放：不再排定时器；播放器留到下一轮 / Stop，避免立刻 Dispose 把尾音掐掉。
                _active = false;
                var timer = _timer;
                _timer = null;
                try
                {
                    timer?.Dispose();
                }
                catch
                {
                    // 忽略。
                }

                logs.Add($"提示音已播放完成（共 {_playCount} 次）。");
            }
            else
            {
                _timer?.Change(RepeatGap, Timeout.InfiniteTimeSpan);
            }
        }

        foreach (var log in logs)
        {
            RunLog.Write(log);
        }
    }

    /// <summary>
    /// 设置里的提示音开关 / 循环次数变了：正在响的这一轮立刻跟着变——
    /// 关掉就停；改次数就按已播次数调整剩余次数（无限 ↔ 有限可以直接切换）。
    /// </summary>
    public void ApplySettings()
    {
        var log = string.Empty;
        lock (_gate)
        {
            if (_disposed || _player is null || _currentFile is null)
            {
                return;
            }

            if (!_settings.SoundEnabled)
            {
                StopCore();
                log = "提示音已关闭，停止当前播放。";
            }
            else if (_active && _settings.SoundRepeat != _activeMode)
            {
                _activeMode = _settings.SoundRepeat;

                var timer = _timer;
                _timer = null;
                try
                {
                    timer?.Dispose();
                }
                catch
                {
                    // 忽略。
                }

                switch (_activeMode)
                {
                    case SoundRepeatMode.Once:
                        _playsLeft = 0;
                        _active = false;
                        log = "提示音改为 1 次：当前这一轮播完即停。";
                        break;

                    case SoundRepeatMode.ThreeTimes:
                        _playsLeft = Math.Max(0, 3 - _playCount);
                        _active = _playsLeft > 0;
                        if (_active)
                        {
                            _timer = new Timer(OnRepeatTimer, null, RepeatGap, Timeout.InfiniteTimeSpan);
                        }

                        log = $"提示音改为 3 次：还会再响 {_playsLeft} 次。";
                        break;

                    default:
                        _playsLeft = -1;
                        _active = true;
                        _timer = new Timer(OnRepeatTimer, null, RepeatGap, Timeout.InfiniteTimeSpan);
                        log = "提示音改为无限循环：会一直响到你确认。";
                        break;
                }
            }
        }

        if (log.Length > 0)
        {
            RunLog.Write(log);
        }
    }

    /// <summary>再播放一遍当前音效（有限次数/无限循环的后续轮次）。调用方必须持有 <c>_gate</c>。</summary>
    private void PlayOnceCore()
    {
        if (_currentFile is null)
        {
            return;
        }

        try
        {
            _player?.Stop();
            _player?.Dispose();
            _player = new SoundPlayer(_currentFile);
            _player.Load();
            _player.Play();
        }
        catch (Exception ex)
        {
            RunLog.Write($"播放提示音失败：{ex.Message}。");
        }
    }

    /// <summary>用户点了「知道了」/ 关闭提醒：立即停掉声音并取消定时器。</summary>
    public void Stop()
    {
        bool wasPlaying;
        lock (_gate)
        {
            wasPlaying = _active;
            StopCore();
        }

        if (wasPlaying)
        {
            RunLog.Write("已停止提示音。");
        }
    }

    /// <summary>停播放并取消所有定时器。调用方必须持有 <c>_gate</c>。</summary>
    private void StopCore()
    {
        _active = false;
        _playsLeft = 0;
        _playCount = 0;

        var timer = _timer;
        _timer = null;
        try
        {
            timer?.Dispose();
        }
        catch
        {
            // 忽略。
        }

        try
        {
            _player?.Stop();
        }
        catch
        {
            // 忽略。
        }

        try
        {
            _player?.Dispose();
        }
        catch
        {
            // 忽略。
        }

        _player = null;
        _currentFile = null;
    }

    public void Dispose()
    {
        lock (_gate)
        {
            _disposed = true;
            StopCore();
        }
    }

    private static string SoundDir
        => Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "PrintMonitor",
            "sounds");

    private static string EnsureFile(NotificationKind kind)
    {
        Directory.CreateDirectory(SoundDir);
        var name = kind switch
        {
            NotificationKind.Finished => "finished.wav",
            NotificationKind.Test => "test.wav",
            NotificationKind.Failed => "failed.wav",
            NotificationKind.Cancelled => "cancelled.wav",
            _ => "info.wav",
        };

        var path = Path.Combine(SoundDir, name);
        if (!File.Exists(path))
        {
            var pcm = kind switch
            {
                NotificationKind.Finished => Compose(new[] { Tone(880, 180), Tone(0, 60), Tone(1175, 180), Tone(0, 60), Tone(1568, 320) }, 0.45),
                NotificationKind.Test => Compose(new[] { Tone(1046, 160), Tone(0, 60), Tone(1318, 260) }, 0.45),
                NotificationKind.Failed => Compose(new[] { Tone(196, 260, harsh: true), Tone(0, 80), Tone(147, 420, harsh: true) }, 0.5),
                NotificationKind.Cancelled => Compose(new[] { Tone(660, 180), Tone(0, 60), Tone(494, 180), Tone(0, 60), Tone(392, 300) }, 0.42),
                _ => Compose(new[] { Tone(784, 200) }, 0.35),
            };

            File.WriteAllBytes(path, pcm);
        }

        return path;
    }

    /// <summary>一段单音。freq=0 表示静音。harsh 表示叠加方波，听感更"报错"。</summary>
    private static byte[] Tone(double freq, int ms, bool harsh = false)
    {
        const int sampleRate = 22050;
        var samples = (int)(sampleRate * ms / 1000.0);
        var buffer = new byte[samples * 2];
        for (var i = 0; i < samples; i++)
        {
            double value;
            if (freq <= 0)
            {
                value = 0;
            }
            else
            {
                var t = (double)i / sampleRate;
                var sine = Math.Sin(2 * Math.PI * freq * t);
                var square = Math.Sign(sine);
                value = harsh ? (0.6 * sine + 0.4 * square) : sine;
                // 简单包络，避免爆音。
                var env = Math.Min(1.0, i / 200.0) * Math.Min(1.0, (samples - i) / 400.0);
                value *= env;
            }

            var pcm = (short)Math.Clamp(value * 32767 * 0.8, short.MinValue, short.MaxValue);
            buffer[i * 2] = (byte)(pcm & 0xFF);
            buffer[(i * 2) + 1] = (byte)((pcm >> 8) & 0xFF);
        }

        return buffer;
    }

    private static byte[] Compose(IEnumerable<byte[]> segments, double volume)
    {
        using var ms = new MemoryStream();
        using var bw = new BinaryWriter(ms);

        var data = segments.SelectMany(s => s).ToArray();
        var amplitude = Math.Clamp(volume, 0.05, 1.0);
        if (Math.Abs(amplitude - 1.0) > 0.001)
        {
            for (var i = 0; i < data.Length; i += 2)
            {
                var pcm = (short)(data[i] | (data[i + 1] << 8));
                pcm = (short)(pcm * amplitude);
                data[i] = (byte)(pcm & 0xFF);
                data[i + 1] = (byte)((pcm >> 8) & 0xFF);
            }
        }

        bw.Write(new[] { 'R', 'I', 'F', 'F' });
        bw.Write(36 + data.Length);
        bw.Write(new[] { 'W', 'A', 'V', 'E' });
        bw.Write(new[] { 'f', 'm', 't', ' ' });
        bw.Write(16);      // 子块长度
        bw.Write((short)1); // PCM
        bw.Write((short)1); // 单声道
        bw.Write(22050);    // 采样率
        bw.Write(22050 * 2); // 每秒字节数
        bw.Write((short)2); // 块对齐
        bw.Write((short)16); // 位深
        bw.Write(new[] { 'd', 'a', 't', 'a' });
        bw.Write(data.Length);
        bw.Write(data);
        bw.Flush();
        return ms.ToArray();
    }
}
