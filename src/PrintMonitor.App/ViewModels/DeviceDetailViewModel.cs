using System.Collections.ObjectModel;
using System.Windows.Media;
using PrintMonitor.App.Common;
using PrintMonitor.App.Models;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.ViewModels;

/// <summary>
/// 选中某台设备后的详情面板：当前任务 + 最近任务历史 + 最近状态变化。
/// History / Transitions 为 null 时显示「暂无记录」，不崩。
/// </summary>
public sealed class DeviceDetailViewModel : ObservableObject
{
    private const int HistoryLimit = 20;
    private const int TransitionLimit = 50;

    private readonly ITaskHistoryStore? _history;
    private readonly IStateTransitionLog? _transitions;

    private int _version;
    private bool _disposed;

    private string _deviceName = string.Empty;
    private string _deviceId = string.Empty;
    private string _currentFileName = "—";
    private string _currentStartedText = "—";
    private string _currentElapsedText = "—";
    private string _currentProgressText = "—";
    private string _currentLayerText = "—";
    private bool _hasCurrentJob;
    private double _currentProgressValue;
    private bool _hasCurrentProgress;
    private JobState _state = JobState.Unknown;

    public DeviceDetailViewModel(ITaskHistoryStore? history, IStateTransitionLog? transitions)
    {
        _history = history;
        _transitions = transitions;
    }

    public ObservableCollection<TaskHistoryRowViewModel> History { get; } = new();

    public ObservableCollection<TransitionRowViewModel> Transitions { get; } = new();

    public bool HasHistory => History.Count > 0;

    public bool HasTransitions => Transitions.Count > 0;

    /// <summary>存储没接上时，界面给一句说明。</summary>
    public bool HistoryAvailable => _history is not null;

    public bool TransitionsAvailable => _transitions is not null;

    public string HistoryEmptyText => _history is null ? "暂无记录（未接入历史存储）" : "暂无记录";

    public string TransitionsEmptyText => _transitions is null ? "暂无记录（未接入状态日志）" : "暂无记录";

    public string DeviceName
    {
        get => _deviceName;
        private set => Set(ref _deviceName, value);
    }

    /// <summary>改名后同步面板标题。</summary>
    public void SetDeviceName(string name) => DeviceName = name;

    public string DeviceId
    {
        get => _deviceId;
        private set => Set(ref _deviceId, value);
    }

    public bool HasCurrentJob
    {
        get => _hasCurrentJob;
        private set => Set(ref _hasCurrentJob, value);
    }

    public string CurrentFileName
    {
        get => _currentFileName;
        private set => Set(ref _currentFileName, value);
    }

    public string CurrentStartedText
    {
        get => _currentStartedText;
        private set => Set(ref _currentStartedText, value);
    }

    public string CurrentElapsedText
    {
        get => _currentElapsedText;
        private set => Set(ref _currentElapsedText, value);
    }

    public string CurrentProgressText
    {
        get => _currentProgressText;
        private set => Set(ref _currentProgressText, value);
    }

    public string CurrentLayerText
    {
        get => _currentLayerText;
        private set => Set(ref _currentLayerText, value);
    }

    /// <summary>当前任务进度值（0-100），详情面板的进度条用。</summary>
    public double CurrentProgressValue
    {
        get => _currentProgressValue;
        private set => Set(ref _currentProgressValue, value);
    }

    /// <summary>是否知道当前任务进度（不知道时隐藏进度条，避免显示一根空条）。</summary>
    public bool HasCurrentProgress
    {
        get => _hasCurrentProgress;
        private set => Set(ref _hasCurrentProgress, value);
    }

    /// <summary>进度条颜色跟设备状态走：打印中蓝、暂停橙、完成绿、失败红…（按当前主题解析）。</summary>
    public Brush CurrentStateBrush => ThemeService.GetBrush(DeviceRowViewModel.StateBrushKeyOf(_state), Brushes.Gray);

    /// <summary>换肤后重新取进度条颜色（画刷按主题解析，不是快照）。</summary>
    public void RefreshTheme() => Raise(nameof(CurrentStateBrush));

    /// <summary>只刷新「当前任务」这一块（状态高频更新时用，不重读存储）。</summary>
    public void ApplyStatus(PrinterStatus? status)
    {
        if (status is null)
        {
            HasCurrentJob = false;
            CurrentFileName = "—";
            CurrentElapsedText = "—";
            CurrentProgressText = "—";
            CurrentLayerText = "—";
            HasCurrentProgress = false;
            CurrentProgressValue = 0;
            SetState(JobState.Unknown);
            return;
        }

        var hasName = !string.IsNullOrWhiteSpace(status.FileName);
        HasCurrentJob = hasName || status.State is JobState.Preparing or JobState.Printing or JobState.Paused;
        CurrentFileName = hasName ? status.FileName! : "—";
        CurrentElapsedText = status.ElapsedSeconds is int s ? DurationText.Format(s) : "—";
        CurrentProgressText = status.ProgressPercent is double p ? $"{p:0.#}%" : "—";
        CurrentLayerText = status.Layer is int layer
            ? (status.TotalLayers is int total ? $"{layer}/{total}" : layer.ToString())
            : "—";

        // 详情面板的进度条：只有协议给出百分比时才显示，避免出现一根无法解释的空条。
        HasCurrentProgress = status.ProgressPercent.HasValue;
        CurrentProgressValue = status.ProgressPercent ?? 0;
        SetState(status.State);
    }

    /// <summary>状态变化时更新进度条颜色（颜色是按主题解析的画刷）。</summary>
    private void SetState(JobState state)
    {
        if (_state == state)
        {
            return;
        }

        _state = state;
        Raise(nameof(CurrentStateBrush));
    }

    /// <summary>重新读取该设备的历史与时间线并刷新面板。事件可能在非 UI 线程触发，调用方负责切回 Dispatcher。</summary>
    public async Task LoadAsync(string deviceId, string deviceName, PrinterStatus? status, CancellationToken ct = default)
    {
        var version = Interlocked.Increment(ref _version);

        DeviceId = deviceId;
        DeviceName = deviceName;
        ApplyStatus(status);

        IReadOnlyList<TaskRecord> records = Array.Empty<TaskRecord>();
        IReadOnlyList<StateTransition> transitions = Array.Empty<StateTransition>();

        if (_history is not null)
        {
            try
            {
                records = await _history.GetRecentAsync(deviceId, HistoryLimit, ct).ConfigureAwait(true);
            }
            catch (Exception ex)
            {
                RunLog.Write($"读取任务历史失败（{deviceId}）：{ex.Message}");
            }
        }

        if (_transitions is not null)
        {
            try
            {
                // 多取一些：程序每次重启都会写 Unknown → X，这些要在下面过滤掉。
                var loaded = await _transitions
                    .GetRecentAsync(deviceId, TransitionLimit * 3, ct)
                    .ConfigureAwait(true);

                // Unknown 是"程序刚启动、还不知道状态"，不是真实的设备状态变化，不显示。
                transitions = loaded
                    .Where(t => t.FromState != JobState.Unknown)
                    .Take(TransitionLimit)
                    .ToList();
            }
            catch (Exception ex)
            {
                RunLog.Write($"读取状态变化失败（{deviceId}）：{ex.Message}");
            }
        }

        // 加载期间又来了新的请求（或已经选中别的设备），丢弃这次结果。
        if (_disposed || version != Volatile.Read(ref _version))
        {
            return;
        }

        History.Clear();
        foreach (var record in records)
        {
            History.Add(new TaskHistoryRowViewModel(record));
        }

        Transitions.Clear();
        foreach (var transition in transitions)
        {
            Transitions.Add(new TransitionRowViewModel(transition));
        }

        Raise(nameof(HasHistory));
        Raise(nameof(HasTransitions));

        var running = records.FirstOrDefault(r => r.Outcome == TaskOutcome.Running);
        CurrentStartedText = running is null
            ? "—"
            : running.StartedAt.LocalDateTime.ToString("yyyy-MM-dd HH:mm:ss");
    }

    public void Clear()
    {
        Interlocked.Increment(ref _version);
        DeviceId = string.Empty;
        DeviceName = string.Empty;
        History.Clear();
        Transitions.Clear();
        Raise(nameof(HasHistory));
        Raise(nameof(HasTransitions));
        ApplyStatus(null);
        CurrentStartedText = "—";
    }

    public void Dispose()
    {
        _disposed = true;
        Interlocked.Increment(ref _version);
    }
}
