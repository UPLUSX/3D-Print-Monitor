using System;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using MQTTnet;
using MQTTnet.Exceptions;
using MQTTnet.Formatter;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters.Bambu;

/// <summary>
/// 拓竹 Bambu Lab 本地 MQTT 适配器（mqtts://host:8883）。
/// 严格只读：只会发布 pushall 与 pushing.start 两种报文，且都经过 <see cref="ReadOnlyGuard"/> 校验。
/// </summary>
public sealed class BambuMqttAdapter : PrinterAdapterBase
{
    private const int DefaultPort = 8883;
    private const string UserName = "bblp";

    /// <summary>pushall 每台每分钟最多一次。</summary>
    private static readonly TimeSpan PushAllInterval = TimeSpan.FromMinutes(1);

    /// <summary>pushing.start 每 5 分钟最多一次。</summary>
    private static readonly TimeSpan PushingStartInterval = TimeSpan.FromMinutes(5);

    /// <summary>2 分钟没消息就发一次 pushing.start。</summary>
    private static readonly TimeSpan IdleThreshold = TimeSpan.FromMinutes(2);

    private readonly string _host;
    private readonly int _port;
    private readonly string _serial;
    private readonly string _secret;
    private readonly BambuStateTracker _tracker = new();

    private DateTimeOffset _lastPushAll = DateTimeOffset.MinValue;
    private DateTimeOffset _lastPushingStart = DateTimeOffset.MinValue;

    public BambuMqttAdapter(Device device, string secret)
        : base(device)
    {
        if (string.IsNullOrWhiteSpace(device.Host))
        {
            throw new ArgumentException("拓竹适配器需要 Host", nameof(device));
        }

        if (string.IsNullOrWhiteSpace(device.Serial))
        {
            throw new ArgumentException("拓竹适配器需要 Serial", nameof(device));
        }

        if (string.IsNullOrWhiteSpace(secret))
        {
            throw new ArgumentException("拓竹适配器需要局域网访问码", nameof(secret));
        }

        _host = device.Host!;
        _port = device.Port ?? DefaultPort;
        _serial = device.Serial!;
        _secret = secret;
    }

    private string ReportTopic => "device/" + _serial + "/report";

    private string RequestTopic => "device/" + _serial + "/request";

    protected override void ResetSessionState() => _tracker.Reset();

    protected override async Task RunSessionAsync(CancellationToken ct)
    {
        var factory = new MqttClientFactory();
        using var client = factory.CreateMqttClient();

        var disconnected = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        DateTimeOffset lastMessage = DateTimeOffset.Now;

        client.ApplicationMessageReceivedAsync += e =>
        {
            lastMessage = DateTimeOffset.Now;

            var topic = e.ApplicationMessage.Topic;
            if (!string.Equals(topic, ReportTopic, StringComparison.OrdinalIgnoreCase))
            {
                return Task.CompletedTask;
            }

            string payload;
            try
            {
                payload = e.ApplicationMessage.ConvertPayloadToString();
            }
            catch (Exception)
            {
                return Task.CompletedTask;
            }

            if (_tracker.Apply(payload))
            {
                Publish(_tracker.Build(DeviceId));
            }

            return Task.CompletedTask;
        };

        client.DisconnectedAsync += e =>
        {
            // 主动停止时不算故障，只在非预期断开时报告原因。
            if (!ct.IsCancellationRequested)
            {
                ReportError("MQTT 连接断开：" + e.Reason +
                            (e.Exception is null ? string.Empty : "（" + e.Exception.Message + "）"));
            }

            disconnected.TrySetResult(true);
            return Task.CompletedTask;
        };

        var options = new MqttClientOptionsBuilder()
            .WithClientId("printmonitor-" + Guid.NewGuid().ToString("N"))
            .WithTcpServer(_host, _port)
            .WithCredentials(UserName, _secret)
            .WithProtocolVersion(MqttProtocolVersion.V311)
            .WithKeepAlivePeriod(TimeSpan.FromSeconds(30))
            .WithCleanSession()
            .WithTlsOptions(tls =>
            {
                tls.UseTls();
                // 打印机证书是自签 X.509 v1，必须跳过校验，否则握手失败。
                tls.WithAllowUntrustedCertificates();
                tls.WithIgnoreCertificateChainErrors();
                tls.WithIgnoreCertificateRevocationErrors();
                tls.WithCertificateValidationHandler(_ => true);
                tls.WithSslProtocols(SslProtocols.Tls12 | SslProtocols.Tls13);
            })
            .Build();

        using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        connectCts.CancelAfter(TimeSpan.FromSeconds(15));

        try
        {
            await client.ConnectAsync(options, connectCts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new TimeoutException("连接超时（15 秒内没有完成 MQTT 握手）");
        }

        IsConnected = true;

        try
        {
            await client.SubscribeAsync(
                new MqttTopicFilterBuilder().WithTopic(ReportTopic).Build(),
                ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException("订阅 " + ReportTopic + " 失败：" + ex.Message, ex);
        }

        await TryPushAllAsync(client, ct).ConfigureAwait(false);

        // 会话主循环：等断线，同时做"长时间没消息"的看门狗。
        while (!ct.IsCancellationRequested && !disconnected.Task.IsCompleted)
        {
            var completed = await Task.WhenAny(
                disconnected.Task,
                Task.Delay(TimeSpan.FromSeconds(5), ct)).ConfigureAwait(false);

            if (completed == disconnected.Task)
            {
                break;
            }

            if (DateTimeOffset.Now - lastMessage > IdleThreshold)
            {
                await TryPushingStartAsync(client, ct).ConfigureAwait(false);
            }
        }

        try
        {
            if (client.IsConnected)
            {
                await client.DisconnectAsync().ConfigureAwait(false);
            }
        }
        catch (Exception)
        {
            // 断开失败不影响重连
        }
    }

    private async Task TryPushAllAsync(IMqttClient client, CancellationToken ct)
    {
        var now = DateTimeOffset.Now;
        if (now - _lastPushAll < PushAllInterval)
        {
            return;
        }

        _lastPushAll = now;
        await PublishSafeAsync(client, ReadOnlyGuard.BambuPushAll, ct).ConfigureAwait(false);
    }

    private async Task TryPushingStartAsync(IMqttClient client, CancellationToken ct)
    {
        var now = DateTimeOffset.Now;
        if (now - _lastPushingStart < PushingStartInterval)
        {
            return;
        }

        _lastPushingStart = now;
        await PublishSafeAsync(client, ReadOnlyGuard.BambuPushingStart, ct).ConfigureAwait(false);
    }

    private async Task PublishSafeAsync(IMqttClient client, string payload, CancellationToken ct)
    {
        // 白名单闸门：不在白名单里的报文在这里就会被拦下，根本发不出去。
        ReadOnlyGuard.EnsureBambuPayload(payload);

        var message = new MqttApplicationMessageBuilder()
            .WithTopic(RequestTopic)
            .WithPayload(Encoding.UTF8.GetBytes(payload))
            .Build();

        await client.PublishAsync(message, ct).ConfigureAwait(false);
    }

    protected override string DescribeError(Exception ex)
    {
        // MQTTnet 的握手失败异常类型在不同小版本里命名空间不稳定，按类型名兜底识别。
        if (ex.GetType().Name.Contains("ConnectingFailed", StringComparison.Ordinal))
        {
            return "MQTT 握手被拒绝（访问码或序列号可能不正确）：" + ex.Message;
        }

        return ex switch
        {
            MqttCommunicationException mqtt => "MQTT 通信失败：" + mqtt.Message,
            AuthenticationException tls => "TLS 握手失败：" + tls.Message,
            SocketException socket => socket.SocketErrorCode switch
            {
                SocketError.ConnectionRefused => "TCP 连接被拒绝（8883 端口无服务或机器不在线）",
                SocketError.TimedOut => "TCP 连接超时（主机不可达或被防火墙丢弃）",
                SocketError.HostUnreachable or SocketError.NetworkUnreachable => "网络不可达",
                SocketError.HostNotFound => "主机名无法解析：" + _host,
                _ => "网络错误：" + socket.SocketErrorCode,
            },
            TimeoutException timeout => timeout.Message,
            _ => base.DescribeError(ex),
        };
    }
}
