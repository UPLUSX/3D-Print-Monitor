using System.Windows.Media;
using PrintMonitor.App.Common;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Models;

/// <summary>主窗口设备列表里的一行。</summary>
public sealed class DeviceRowViewModel : ObservableObject
{
    private Device _device;
    private string _displayName = string.Empty;
    private string _model = string.Empty;
    private JobState _state = JobState.Unknown;
    private double _progress;
    private bool _hasProgress;
    private string _remainingText = "—";
    private string _elapsedText = "—";
    private string _layerText = "—";
    private string _nozzleText = "—";
    private string _bedText = "—";
    private string _fileName = "—";

    public DeviceRowViewModel(Device device)
    {
        Id = device.Id;
        _device = device;
        ApplyDevice(device);
    }

    public string Id { get; }

    /// <summary>这一行对应的设备清单记录（改名时用它做基准）。</summary>
    public Device Device => _device;

    public string DisplayName
    {
        get => _displayName;
        private set => Set(ref _displayName, value);
    }

    public string Model
    {
        get => _model;
        private set => Set(ref _model, value);
    }

    public JobState State
    {
        get => _state;
        private set
        {
            if (Set(ref _state, value))
            {
                Raise(nameof(StateText));
                Raise(nameof(StateBrush));
                Raise(nameof(IsBusy));
            }
        }
    }

    /// <summary>最近一次收到的状态快照，详情面板用。</summary>
    public PrinterStatus? LastStatus { get; private set; }

    public string StateText => StateTextOf(_state);

    /// <summary>状态色：按当前主题取调色板里的语义画刷。</summary>
    public Brush StateBrush => ThemeService.GetBrush(StateBrushKeyOf(_state), Brushes.Gray);

    public double Progress
    {
        get => _progress;
        private set => Set(ref _progress, value);
    }

    public bool HasProgress
    {
        get => _hasProgress;
        private set => Set(ref _hasProgress, value);
    }

    public string RemainingText
    {
        get => _remainingText;
        private set => Set(ref _remainingText, value);
    }

    /// <summary>已打印时长。</summary>
    public string ElapsedText
    {
        get => _elapsedText;
        private set => Set(ref _elapsedText, value);
    }

    /// <summary>层数，形如 27/33。</summary>
    public string LayerText
    {
        get => _layerText;
        private set => Set(ref _layerText, value);
    }

    /// <summary>当前是否正在打印（删除时用来多提示一句）。</summary>
    public bool IsBusy => _state is JobState.Preparing or JobState.Printing or JobState.Paused;

    public string NozzleText
    {
        get => _nozzleText;
        private set => Set(ref _nozzleText, value);
    }

    public string BedText
    {
        get => _bedText;
        private set => Set(ref _bedText, value);
    }

    public string FileName
    {
        get => _fileName;
        private set => Set(ref _fileName, value);
    }

    /// <summary>
    /// 列表第二行的摘要：有任务时「文件名 · 层数 · 温度」，没有任务时只留温度，
    /// 避免界面上出现一排「—」。
    /// </summary>
    public string SummaryText => HasFileName
        ? $"{FileName} · {LayerText} · {NozzleText} / {BedText}"
        : $"喷嘴 {NozzleText} · 热床 {BedText}";

    private bool HasFileName => !string.IsNullOrEmpty(_fileName) && _fileName != "—";

    public void ApplyDevice(Device device)
    {
        _device = device;
        DisplayName = string.IsNullOrWhiteSpace(device.DisplayName)
            ? device.Model ?? device.Hostname ?? device.Id
            : device.DisplayName!;
        Model = device.Model ?? BrandText(device.Brand);
    }

    public void ApplyStatus(PrinterStatus status)
    {
        LastStatus = status;
        State = status.State;
        HasProgress = status.ProgressPercent.HasValue;
        Progress = status.ProgressPercent ?? 0;

        RemainingText = status.RemainingMinutes is int m ? FormatMinutes(m) : "—";

        ElapsedText = status.ElapsedSeconds is int s ? DurationText.Format(s) : "—";
        LayerText = status.Layer is int layer
            ? (status.TotalLayers is int total ? $"{layer}/{total}" : layer.ToString())
            : "—";

        NozzleText = status.NozzleTemp is double n ? $"{n:0.#} ℃" : "—";
        BedText = status.BedTemp is double b ? $"{b:0.#} ℃" : "—";
        FileName = string.IsNullOrWhiteSpace(status.FileName) ? "—" : status.FileName!;
        Raise(nameof(SummaryText));
    }

    private static string FormatMinutes(int minutes)
    {
        if (minutes <= 0)
        {
            return "即将完成";
        }

        var h = minutes / 60;
        var m = minutes % 60;
        return h > 0 ? $"{h} 小时 {m} 分" : $"{m} 分";
    }

    /// <summary>秒数转「1 小时 5 分 3 秒」这种可读形式。</summary>
    public static string FormatSeconds(int totalSeconds) => DurationText.Format(totalSeconds);

    public static string BrandText(string? brand) => brand switch
    {
        Brands.Bambu => "拓竹",
        Brands.Creality => "创想",
        Brands.Snapmaker => "快造",
        _ => brand ?? "未知",
    };

    public static string StateTextOf(JobState state) => state switch
    {
        JobState.Idle => "空闲",
        JobState.Preparing => "准备中",
        JobState.Printing => "打印中",
        JobState.Paused => "已暂停",
        JobState.Finished => "已完成",
        JobState.Failed => "失败",
        JobState.Cancelled => "已取消",
        JobState.Offline => "离线",
        _ => "未知",
    };

    /// <summary>换肤后通知界面重新取 <see cref="StateBrush"/>。</summary>
    public void RefreshTheme() => Raise(nameof(StateBrush));

    /// <summary>状态对应的调色板画刷 key（浅色/深色各有一份）。</summary>
    public static string StateBrushKeyOf(JobState state) => state switch
    {
        JobState.Idle => "BrushStateIdle",
        JobState.Preparing => "BrushStatePreparing",
        JobState.Printing => "BrushStatePrinting",
        JobState.Paused => "BrushStatePaused",
        JobState.Finished => "BrushStateFinished",
        JobState.Failed => "BrushStateFailed",
        JobState.Cancelled => "BrushStateCancelled",
        JobState.Offline => "BrushStateOffline",
        _ => "BrushStateUnknown",
    };

    /// <summary>状态颜色：取当前主题的语义画刷，令牌缺失时退化为灰色。</summary>
    public static Brush StateBrushOf(JobState state)
        => ThemeService.GetBrush(StateBrushKeyOf(state), Brushes.Gray);
}
