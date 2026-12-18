using System.Collections.Concurrent;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Services;

/// <summary>
/// 汇总各设备状态，给托盘图标与主窗口用。
/// 规则：失败/取消/离线 => 异常；准备中/打印中/暂停 => 打印中；其余 => 空闲。
/// 异常被用户「已读」后不再算异常（<see cref="IsAnomalyAcknowledged"/>），托盘与顶部胶囊随之恢复正常。
/// </summary>
public sealed class StatusTracker : IDisposable
{
    private readonly IMonitorService _monitor;
    private readonly ConcurrentDictionary<string, PrinterStatus> _statuses = new(StringComparer.OrdinalIgnoreCase);
    private int _lastOverall = -1;
    private bool _disposed;

    public StatusTracker(IMonitorService monitor)
    {
        _monitor = monitor;
        _monitor.StatusUpdated += OnStatusUpdated;
    }

    /// <summary>
    /// 查询某台设备的某种异常状态是否已被用户「已读」掉：返回 true 时不计入整体「有异常」。
    /// 由界面层（MainViewModel + AlertCenter）注入；为空表示按原始状态判断。
    /// </summary>
    public Func<string, JobState, bool>? IsAnomalyAcknowledged { get; set; }

    /// <summary>某台设备状态更新（在监控线程触发）。</summary>
    public event Action<PrinterStatus>? StatusUpdated;

    /// <summary>整体状态变化（0=全部空闲，1=有机器在打印，2=有异常）。</summary>
    public event Action<int>? OverallChanged;

    public PrinterStatus? Get(string deviceId)
        => _statuses.TryGetValue(deviceId, out var s) ? s : null;

    public int Overall => ComputeOverall();

    /// <summary>异常已读 / 恢复后由界面层调用：重新计算整体状态，让托盘图标与提示及时更新。</summary>
    public void Recompute() => Publish();

    private void OnStatusUpdated(object? sender, PrinterStatus e)
    {
        _statuses[e.DeviceId] = e;
        StatusUpdated?.Invoke(e);
        Publish();
    }

    /// <summary>设备增删后由界面调用，清掉已不存在设备的状态并重新计算整体状态。</summary>
    public void Refresh()
    {
        var alive = _monitor.Devices.Select(d => d.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
        foreach (var key in _statuses.Keys.ToList())
        {
            if (!alive.Contains(key))
            {
                _statuses.TryRemove(key, out _);
            }
        }

        Publish();
    }

    private void Publish()
    {
        var overall = ComputeOverall();
        if (overall == _lastOverall)
        {
            return;
        }

        _lastOverall = overall;
        OverallChanged?.Invoke(overall);
    }

    private int ComputeOverall()
    {
        var anyAlert = false;
        var anyActive = false;
        foreach (var device in _monitor.Devices)
        {
            var s = Get(device.Id);
            if (s is null)
            {
                continue;
            }

            switch (s.State)
            {
                case JobState.Failed:
                case JobState.Cancelled:
                case JobState.Offline:
                    // 用户已读掉、且设备还没恢复的异常不再算「有异常」，否则点完已读托盘还是红的。
                    if (IsAnomalyAcknowledged?.Invoke(device.Id, s.State) != true)
                    {
                        anyAlert = true;
                    }

                    break;
                case JobState.Preparing:
                case JobState.Printing:
                case JobState.Paused:
                    anyActive = true;
                    break;
            }
        }

        if (anyAlert)
        {
            return 2;
        }

        return anyActive ? 1 : 0;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _monitor.StatusUpdated -= OnStatusUpdated;
    }
}
