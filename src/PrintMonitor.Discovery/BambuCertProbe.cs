// 拓竹序列号兜底识别：8883 端口是自签证书，证书 Subject 的 CN 就是序列号。
// 严格只读：只做 TCP 连接 + TLS 握手读取对端证书，握手一完成立刻关闭连接，
// 绝不发送任何 MQTT 报文（不 CONNECT、不 SUBSCRIBE），不会触发打印机的任何行为。
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;

namespace PrintMonitor.Discovery;

/// <summary>通过 8883 端口的自签证书 CN 读取拓竹打印机序列号。</summary>
public static class BambuCertProbe
{
    /// <summary>拓竹本地 MQTT 端口。</summary>
    public const int BambuPort = 8883;

    /// <summary>TCP 连接超时。</summary>
    public static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(2);

    /// <summary>TLS 握手超时（连接成功之后）。</summary>
    public static readonly TimeSpan HandshakeTimeout = TimeSpan.FromSeconds(3);

    /// <summary>
    /// 连到 <paramref name="ip"/>:<paramref name="port"/> 做 TLS 握手，读证书 Subject 的 CN 作为序列号。
    /// 任何失败（连不上、握手失败、没有证书、没有 CN）都返回 null，绝不抛异常。
    /// 握手完成后立即关闭连接，不发送任何应用层数据。
    /// </summary>
    public static async Task<string?> ReadSerialAsync(
        string ip,
        int port = BambuPort,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(ip))
        {
            return null;
        }

        try
        {
            using var client = new TcpClient();
            using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            connectCts.CancelAfter(ConnectTimeout);

            try
            {
                await client.ConnectAsync(ip.Trim(), port, connectCts.Token).ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 连接超时/拒绝/不可达一律视为拿不到
                return null;
            }

            if (!client.Connected)
            {
                return null;
            }

            using var handshakeCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            handshakeCts.CancelAfter(HandshakeTimeout);

            // 目的只是读证书，不是建立可信连接：校验回调直接放行，不校验链与主机名。
            using var ssl = new SslStream(
                client.GetStream(),
                leaveInnerStreamOpen: false,
                userCertificateValidationCallback: static (_, _, _, _) => true);

            try
            {
                await ssl.AuthenticateAsClientAsync(
                    new SslClientAuthenticationOptions
                    {
                        TargetHost = ip.Trim(),
                        EnabledSslProtocols = SslProtocols.None,
                        CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                    },
                    handshakeCts.Token).ConfigureAwait(false);
            }
            catch (Exception)
            {
                // 握手失败（协议不匹配、被重置、超时）都返回 null
                return null;
            }

            // 只取证书，不读写任何应用层字节；using 结束即关闭连接。
            var serial = ExtractCommonName(ssl.RemoteCertificate?.Subject);

            try
            {
                ssl.Dispose();
                client.Dispose();
            }
            catch (Exception)
            {
                // 关闭异常与结果无关
            }

            return serial;
        }
        catch (Exception)
        {
            // 兜底：任何意外都不允许冒泡
            return null;
        }
    }

    /// <summary>
    /// 从证书 Subject 字符串（如 "CN=0300AA000000001, O=Bambu Lab"）解析出 CN 的值。
    /// 解析不到返回 null。
    /// </summary>
    public static string? ExtractCommonName(string? subject)
    {
        if (string.IsNullOrWhiteSpace(subject))
        {
            return null;
        }

        foreach (var part in SplitRdns(subject))
        {
            var idx = part.IndexOf('=');
            if (idx <= 0)
            {
                continue;
            }

            var key = part[..idx].Trim();
            if (!string.Equals(key, "CN", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            var value = part[(idx + 1)..].Trim().Trim('"').Trim();
            return value.Length == 0 ? null : value;
        }

        return null;
    }

    /// <summary>
    /// 按逗号切分 RDN，但跳过引号内与被反斜杠转义的逗号。
    /// </summary>
    private static IEnumerable<string> SplitRdns(string subject)
    {
        var buffer = new System.Text.StringBuilder();
        var inQuotes = false;
        var escaped = false;

        foreach (var c in subject)
        {
            if (escaped)
            {
                buffer.Append(c);
                escaped = false;
                continue;
            }

            if (c == '\\')
            {
                buffer.Append(c);
                escaped = true;
                continue;
            }

            if (c == '"')
            {
                inQuotes = !inQuotes;
                buffer.Append(c);
                continue;
            }

            if (c == ',' && !inQuotes)
            {
                yield return buffer.ToString();
                buffer.Clear();
                continue;
            }

            buffer.Append(c);
        }

        if (buffer.Length > 0)
        {
            yield return buffer.ToString();
        }
    }
}
