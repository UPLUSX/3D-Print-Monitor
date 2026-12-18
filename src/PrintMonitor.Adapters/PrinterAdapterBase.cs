using System;
using System.Threading;
using System.Threading.Tasks;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters;

/// <summary>
/// 适配器公共部分：事件分发、断线 Offline 状态、指数退避重连。
/// 子类只需要实现"一次连接会话"，抛异常即视为本次会话结束并进入重连。
/// </summary>
public abstract class PrinterAdapterBase : IPrinterAdapter
{
    private readonly object _gate = new();
    private CancellationTokenSource? _cts;
    private Task? _loop;
    private string? _lastSignature;
    private bool _disposed;

    protected PrinterAdapterBase(Device device)
    {
        Device = device ?? throw new ArgumentNullException(nameof(device));
    }

    protected Device Device { get; }

    public string DeviceId => Device.Id;

    public bool IsConnected { get; protected set; }

    public event EventHandler<PrinterStatus>? StatusChanged;

    public event EventHandler<string>? ErrorOccurred;

    /// <summary>退避起始值。</summary>
    protected virtual TimeSpan MinBackoff => TimeSpan.FromSeconds(5);

    /// <summary>退避上限。</summary>
    protected virtual TimeSpan MaxBackoff => TimeSpan.FromMinutes(5);

    public Task StartAsync(CancellationToken ct = default)
    {
        lock (_gate)
        {
            if (_disposed)
            {
                throw new ObjectDisposedException(GetType().Name);
            }

            if (_loop is not null)
            {
                return Task.CompletedTask;
            }

            _cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            _loop = Task.Run(() => RunLoopAsync(_cts.Token), CancellationToken.None);
        }

        return Task.CompletedTask;
    }

    public async Task StopAsync()
    {
        CancellationTokenSource? cts;
        Task? loop;

        lock (_gate)
        {
            cts = _cts;
            loop = _loop;
            _cts = null;
            _loop = null;
        }

        if (cts is null)
        {
            return;
        }

        try
        {
            cts.Cancel();
        }
        catch (ObjectDisposedException)
        {
            // 已释放，忽略
        }

        if (loop is not null)
        {
            try
            {
                await loop.ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // 正常取消
            }
        }

        cts.Dispose();
    }

    public async ValueTask DisposeAsync()
    {
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
        }

        await StopAsync().ConfigureAwait(false);
        await DisposeCoreAsync().ConfigureAwait(false);
        GC.SuppressFinalize(this);
    }

    /// <summary>子类释放自己的资源（连接池、HttpClient 等）。</summary>
    protected virtual ValueTask DisposeCoreAsync() => ValueTask.CompletedTask;

    /// <summary>一次连接会话：连上、订阅、持续收报文。抛出异常表示本次会话结束。</summary>
    protected abstract Task RunSessionAsync(CancellationToken ct);

    /// <summary>会话结束（断线）时清空合并镜像，避免旧值残留。</summary>
    protected virtual void ResetSessionState()
    {
    }

    /// <summary>把连接异常翻译成中文原因。</summary>
    protected virtual string DescribeError(Exception ex) =>
        "连接异常：" + ex.GetType().Name + " " + ex.Message;

    private async Task RunLoopAsync(CancellationToken ct)
    {
        var attempt = 0;

        while (!ct.IsCancellationRequested)
        {
            try
            {
                await RunSessionAsync(ct).ConfigureAwait(false);

                // 会话正常结束（例如主动关闭），同样按断线处理。
                attempt = 0;
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                ReportError(DescribeError(ex));
                attempt++;
            }
            finally
            {
                if (IsConnected)
                {
                    IsConnected = false;
                    ResetSessionState();
                }

                // 无论本次会话是否连上过，结束后都先发一条 Offline 再重连。
                // 首次连接失败时也发，调用方才能知道机器当前不可达（相同内容不会重复触发）。
                PublishOffline();
            }

            if (ct.IsCancellationRequested)
            {
                break;
            }

            var delay = ComputeBackoff(attempt);
            try
            {
                await Task.Delay(delay, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }

        if (IsConnected)
        {
            IsConnected = false;
            PublishOffline();
        }
    }

    private TimeSpan ComputeBackoff(int attempt)
    {
        var min = MinBackoff.TotalMilliseconds;
        var max = MaxBackoff.TotalMilliseconds;
        if (attempt < 1)
        {
            attempt = 1;
        }

        var exp = min * Math.Pow(2, Math.Min(attempt - 1, 20));
        var baseMs = Math.Min(exp, max);

        // 抖动：±20%，避免多台设备同时重连。
        var jitter = 1.0 + (Random.Shared.NextDouble() * 0.4 - 0.2);
        var ms = Math.Max(min, Math.Min(max, baseMs * jitter));
        return TimeSpan.FromMilliseconds(ms);
    }

    /// <summary>上报一条状态；与上一条实质相同时不重复触发。</summary>
    protected void Publish(PrinterStatus status)
    {
        var signature = BuildSignature(status);
        if (signature == _lastSignature)
        {
            return;
        }

        _lastSignature = signature;
        StatusChanged?.Invoke(this, status);
    }

    /// <summary>断线时先发一条 Offline 状态，再进入重连。</summary>
    protected void PublishOffline()
    {
        var status = new PrinterStatus
        {
            DeviceId = DeviceId,
            Online = false,
            State = JobState.Offline,
            Timestamp = DateTimeOffset.Now,
        };

        // Offline 状态不做去重判断的例外：如果上一条已经是 Offline 且完全相同，则不重复发。
        Publish(status);
    }

    protected void ReportError(string message) => ErrorOccurred?.Invoke(this, message);

    private static string BuildSignature(PrinterStatus s)
    {
        // 进度按 0.1、温度按 1 度取整后比较，避免高频抖动刷屏。
        var progress = s.ProgressPercent is null ? "-" : Math.Round(s.ProgressPercent.Value, 1).ToString("0.0");
        var nozzle = s.NozzleTemp is null ? "-" : Math.Round(s.NozzleTemp.Value, 0).ToString("0");
        var bed = s.BedTemp is null ? "-" : Math.Round(s.BedTemp.Value, 0).ToString("0");

        return string.Join(
            "|",
            s.Online ? "1" : "0",
            s.State.ToString(),
            s.JobKey ?? "-",
            s.FileName ?? "-",
            s.ErrorCode ?? "-",
            progress,
            s.RemainingMinutes?.ToString() ?? "-",
            s.ElapsedSeconds?.ToString() ?? "-",
            s.Layer?.ToString() ?? "-",
            s.TotalLayers?.ToString() ?? "-",
            nozzle,
            bed);
    }
}
