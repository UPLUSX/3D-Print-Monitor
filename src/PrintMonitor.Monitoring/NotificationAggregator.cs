using PrintMonitor.Contracts;

namespace PrintMonitor.Monitoring;

/// <summary>
/// 通知聚合器：把同一 <see cref="NotificationKind"/> 的事件在窗口内合并成一条 <see cref="Notification"/>
/// 再交给 <see cref="INotifier"/>。多台设备同时完成时只弹一次，Body 里列出各台。
/// 窗口从该 Kind 的第一条事件开始计时；也可以随时调用 <see cref="FlushAsync"/> 立即发出去。
/// </summary>
public sealed class NotificationAggregator : IAsyncDisposable
{
    /// <summary>默认聚合窗口：3 秒。</summary>
    public static readonly TimeSpan DefaultWindow = TimeSpan.FromSeconds(3);

    private readonly INotifier _notifier;
    private readonly TimeSpan _window;
    private readonly Func<string, string> _displayName;
    private readonly Action<string>? _onError;

    private readonly object _sync = new();
    private readonly Dictionary<NotificationKind, Bucket> _buckets = new();
    private bool _disposed;

    /// <param name="notifier">通知出口。</param>
    /// <param name="window">聚合窗口；传 null 用 <see cref="DefaultWindow"/>。</param>
    /// <param name="displayNameResolver">设备主键 → 显示名；传 null 直接用主键。</param>
    /// <param name="onError">发送失败时的回调（写日志），不会抛出去。</param>
    public NotificationAggregator(
        INotifier notifier,
        TimeSpan? window = null,
        Func<string, string>? displayNameResolver = null,
        Action<string>? onError = null)
    {
        _notifier = notifier ?? throw new ArgumentNullException(nameof(notifier));
        _window = window ?? DefaultWindow;
        if (_window < TimeSpan.Zero)
        {
            _window = TimeSpan.Zero;
        }

        _displayName = displayNameResolver ?? (id => id);
        _onError = onError;
    }

    /// <summary>当前还在窗口里等待合并的通知种类数。</summary>
    public int PendingCount
    {
        get
        {
            lock (_sync)
            {
                return _buckets.Count;
            }
        }
    }

    /// <summary>喂入一条状态机事件；不属于通知范围的（Started/Paused/Resumed/Online）直接忽略。</summary>
    public void Handle(PrinterEvent printerEvent)
    {
        if (printerEvent is null || _disposed)
        {
            return;
        }

        if (!TryMap(printerEvent.Kind, out var kind))
        {
            return;
        }

        lock (_sync)
        {
            if (_disposed)
            {
                return;
            }

            if (!_buckets.TryGetValue(kind, out var bucket))
            {
                bucket = new Bucket();
                _buckets[kind] = bucket;
                var captured = kind;
                bucket.Timer = new Timer(_ => _ = FlushKindAsync(captured), null, _window, Timeout.InfiniteTimeSpan);
            }

            bucket.Add(printerEvent);
        }
    }

    /// <summary>立即把所有还在窗口里的通知发出去。</summary>
    public async Task FlushAsync()
    {
        NotificationKind[] kinds;
        lock (_sync)
        {
            kinds = _buckets.Keys.ToArray();
        }

        foreach (var kind in kinds)
        {
            await FlushKindAsync(kind).ConfigureAwait(false);
        }
    }

    /// <summary>停止计时器并把剩余通知发出去。</summary>
    public async ValueTask DisposeAsync()
    {
        lock (_sync)
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
        }

        await FlushAsync().ConfigureAwait(false);

        lock (_sync)
        {
            foreach (var bucket in _buckets.Values)
            {
                bucket.DisposeTimer();
            }

            _buckets.Clear();
        }
    }

    private async Task FlushKindAsync(NotificationKind kind)
    {
        Bucket? bucket;
        lock (_sync)
        {
            if (!_buckets.TryGetValue(kind, out bucket))
            {
                return;
            }

            _buckets.Remove(kind);
            bucket.DisposeTimer();
        }

        if (bucket.Items.Count == 0)
        {
            return;
        }

        try
        {
            await _notifier.ShowAsync(Build(kind, bucket.Items)).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            // 通知层出错不能影响监控主流程。
            try
            {
                _onError?.Invoke($"发送{kind}通知失败：{ex.Message}");
            }
            catch (Exception)
            {
                // 忽略。
            }
        }
    }

    private Notification Build(NotificationKind kind, List<Item> items)
    {
        var ids = items.Select(i => i.DeviceId).ToArray();
        var names = items.Select(i => _displayName(i.DeviceId)).ToArray();

        string body;
        if (items.Count == 1)
        {
            body = items[0].Describe(names[0]);
        }
        else
        {
            var lines = items.Select((item, index) => item.Describe(names[index]));
            body = $"{items.Count} 台设备：{string.Join("；", lines)}";
        }

        return new Notification
        {
            Kind = kind,
            Title = TitleOf(kind),
            Body = body,
            DeviceIds = ids,
            Timestamp = DateTimeOffset.Now,
        };
    }

    private static string TitleOf(NotificationKind kind) => kind switch
    {
        NotificationKind.Finished => "打印完成",
        NotificationKind.Failed => "打印失败",
        NotificationKind.Cancelled => "打印已取消",
        NotificationKind.Offline => "设备离线",
        NotificationKind.Test => "连接测试",
        _ => "打印通知",
    };

    private static bool TryMap(PrinterEventKind kind, out NotificationKind notificationKind)
    {
        switch (kind)
        {
            case PrinterEventKind.Finished:
                notificationKind = NotificationKind.Finished;
                return true;
            case PrinterEventKind.Failed:
                notificationKind = NotificationKind.Failed;
                return true;
            case PrinterEventKind.Cancelled:
                notificationKind = NotificationKind.Cancelled;
                return true;
            case PrinterEventKind.Offline:
                notificationKind = NotificationKind.Offline;
                return true;
            default:
                notificationKind = default;
                return false;
        }
    }

    private sealed class Bucket
    {
        public List<Item> Items { get; } = new();

        public Timer? Timer { get; set; }

        public void Add(PrinterEvent printerEvent)
        {
            // 同一台设备在窗口内只保留第一条，避免重复弹。
            foreach (var existing in Items)
            {
                if (string.Equals(existing.DeviceId, printerEvent.DeviceId, StringComparison.OrdinalIgnoreCase))
                {
                    return;
                }
            }

            Items.Add(new Item(printerEvent));
        }

        public void DisposeTimer()
        {
            try
            {
                Timer?.Dispose();
            }
            catch (Exception)
            {
                // 忽略。
            }

            Timer = null;
        }
    }

    private sealed class Item
    {
        private readonly PrinterEvent _event;

        public Item(PrinterEvent printerEvent) => _event = printerEvent;

        public string DeviceId => _event.DeviceId;

        public string Describe(string displayName)
        {
            var suffix = _event.Inferred ? "（根据上次状态推断）" : string.Empty;
            return _event.Kind switch
            {
                PrinterEventKind.Finished => $"{displayName} 已完成打印{suffix}",
                PrinterEventKind.Failed => $"{displayName} 打印失败{suffix}"
                                           + (_event.Status?.ErrorCode is { } code ? $"（错误码 {code}）" : string.Empty),
                PrinterEventKind.Cancelled => $"{displayName} 打印已取消{suffix}",
                PrinterEventKind.Offline => $"{displayName} 已离线",
                _ => $"{displayName} 状态变化",
            };
        }
    }
}
