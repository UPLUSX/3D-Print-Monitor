using System.Windows.Media;
using PrintMonitor.App.Services;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Models;

/// <summary>详情面板「最近任务历史」里的一条。</summary>
public sealed class TaskHistoryRowViewModel
{
    public TaskHistoryRowViewModel(TaskRecord record)
    {
        FileName = string.IsNullOrWhiteSpace(record.FileName) ? "—" : record.FileName!;
        StartedText = record.StartedAt.LocalDateTime.ToString("MM-dd HH:mm:ss");
        EndedText = record.Outcome == TaskOutcome.Running
            ? "进行中"
            : record.EndedAt?.LocalDateTime.ToString("MM-dd HH:mm:ss") ?? "—";
        OutcomeText = OutcomeTextOf(record.Outcome);
        OutcomeBrush = OutcomeBrushOf(record.Outcome);
        OutcomeFillBrush = OutcomeFillBrushOf(record.Outcome);
        ProgressText = record.ProgressPercent is double p ? $"{p:0.#}%" : "—";

        if (record.Outcome == TaskOutcome.Running)
        {
            OutcomeText = "进行中";
        }
    }

    public string FileName { get; }

    public string StartedText { get; }

    public string EndedText { get; }

    public string OutcomeText { get; }

    public Brush OutcomeBrush { get; }

    /// <summary>结果徽章的淡色底（同色 12% 透明度）。</summary>
    public Brush OutcomeFillBrush { get; }

    public string ProgressText { get; }

    public static string OutcomeTextOf(TaskOutcome outcome) => outcome switch
    {
        TaskOutcome.Finished => "完成",
        TaskOutcome.Failed => "失败",
        TaskOutcome.Cancelled => "取消",
        TaskOutcome.Interrupted => "未记录结束",
        _ => "进行中",
    };

    public static Brush OutcomeBrushOf(TaskOutcome outcome)
        => ThemeService.GetBrush(OutcomeBrushKeyOf(outcome), Brushes.Gray);

    /// <summary>结果对应的文字色 key（浅色/深色各有一份）。</summary>
    public static string OutcomeBrushKeyOf(TaskOutcome outcome) => outcome switch
    {
        TaskOutcome.Finished => "BrushOutcomeFinished",
        TaskOutcome.Failed => "BrushOutcomeFailed",
        TaskOutcome.Cancelled => "BrushOutcomeCancelled",
        TaskOutcome.Interrupted => "BrushOutcomeInterrupted",
        _ => "BrushOutcomeRunning",
    };

    /// <summary>徽章淡色底：取当前主题里同色系的淡色画刷，令牌缺失时退化为灰色。</summary>
    public static Brush OutcomeFillBrushOf(TaskOutcome outcome)
        => ThemeService.GetBrush(OutcomeFillBrushKeyOf(outcome), Brushes.Gray);

    /// <summary>结果淡色底对应的 key（浅色/深色各有一份）。</summary>
    public static string OutcomeFillBrushKeyOf(TaskOutcome outcome) => outcome switch
    {
        TaskOutcome.Finished => "BrushOutcomeFinishedFill",
        TaskOutcome.Failed => "BrushOutcomeFailedFill",
        TaskOutcome.Cancelled => "BrushOutcomeCancelledFill",
        TaskOutcome.Interrupted => "BrushOutcomeInterruptedFill",
        _ => "BrushOutcomeRunningFill",
    };
}

/// <summary>详情面板「最近状态变化」里的一条。</summary>
public sealed class TransitionRowViewModel
{
    public TransitionRowViewModel(StateTransition transition)
    {
        TimeText = transition.At.LocalDateTime.ToString("MM-dd HH:mm:ss");
        ChangeText =
            $"{DeviceRowViewModel.StateTextOf(transition.FromState)} → {DeviceRowViewModel.StateTextOf(transition.ToState)}";
        DurationText = transition.PreviousStateSeconds is double s
            ? $"停留 {Models.DurationText.Format(s)}"
            : "首个状态";
        FileName = string.IsNullOrWhiteSpace(transition.FileName) ? string.Empty : transition.FileName!;
    }

    public string TimeText { get; }

    public string ChangeText { get; }

    public string DurationText { get; }

    public string FileName { get; }
}
