using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>宿主级行为：真实私有网段监听、端口占用失败的可读原因、启停幂等。</summary>
public class HostTests
{
    [Fact]
    public async Task 真实私有网段监听_私有地址访问可配对并拉快照_确认窗看到私有来源IP()
    {
        var privateAddresses = PrivateNetwork.GetPrivateIPv4Addresses();
        if (privateAddresses.Count == 0)
        {
            // 本机没有私有网段 IPv4（例如纯公网环境）：此测试无需断言；私有来源判定由 PrivateNetworkTests 覆盖。
            return;
        }

        var bind = privateAddresses[0];
        int port;
        using (var probe = new TcpListener(bind, 0))
        {
            probe.Start();
            port = ((IPEndPoint)probe.LocalEndpoint).Port;
            probe.Stop();
        }

        using var dataDir = new TempDirectory();
        var monitor = new FakeMonitor();
        monitor.SetDevices(new Device
        {
            Id = "AA:BB:CC:DD:EE:FF",
            Brand = Brands.Bambu,
            DisplayName = "书房 P1S",
            Host = "192.168.1.50",
            Port = 8883,
            Enabled = true,
        });
        var credentials = new FakeCredentialStore();
        credentials.Seed("AA:BB:CC:DD:EE:FF", "REAL-LAN-CODE-xyz");
        var prompt = new FakePairingPrompt { Decision = PairingDecision.Allow };
        var logs = new List<string>();

        var options = new LanSyncOptions
        {
            Port = port,
            DataDirectory = dataDir.Path,
            PcName = "测试电脑",
            PairingTimeout = TimeSpan.FromSeconds(5),
            BindAddresses = new[] { bind },
            AllowLoopback = false,
            Log = message =>
            {
                lock (logs)
                {
                    logs.Add(message);
                }
            },
        };

        await using var host = new LanSyncHost(options, monitor, credentials, prompt);
        Assert.True(await host.StartAsync(), host.LastError);
        try
        {
            Assert.Contains($"http://{bind}:{port}", string.Join(",", host.ListenEndpoints));

            using var client = new HttpClient { BaseAddress = new Uri($"http://{bind}:{port}"), Timeout = TimeSpan.FromSeconds(10) };
            using (var pairContent = new StringContent(
                       JsonSerializer.Serialize(new { deviceName = "Pixel 8", deviceId = "real-lan-device", appVersion = "1.0.0" }, SyncJson.Options),
                       Encoding.UTF8,
                       "application/json"))
            using (var pairResponse = await client.PostAsync("/pair", pairContent))
            {
                Assert.Equal(HttpStatusCode.OK, pairResponse.StatusCode);
                var body = await pairResponse.Content.ReadAsStringAsync();
                var token = JsonDocument.Parse(body).RootElement.GetProperty("token").GetString()!;

                // 确认窗收到请求方的真实私有 IP（不是回环）
                Assert.Equal(bind.ToString(), prompt.LastRequest!.RemoteIp);
                Assert.True(PrivateNetwork.IsPrivateAddress(IPAddress.Parse(prompt.LastRequest.RemoteIp)));

                using var snapshotRequest = new HttpRequestMessage(HttpMethod.Get, "/snapshot");
                snapshotRequest.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
                using var snapshotResponse = await client.SendAsync(snapshotRequest);
                Assert.Equal(HttpStatusCode.OK, snapshotResponse.StatusCode);
                var snapshotBody = await snapshotResponse.Content.ReadAsStringAsync();
                Assert.Contains("\"protocolVersion\":1", snapshotBody);
                using (var doc = JsonDocument.Parse(snapshotBody))
                {
                    Assert.Equal("REAL-LAN-CODE-xyz", doc.RootElement.GetProperty("accessCodes").GetProperty("AA:BB:CC:DD:EE:FF").GetString());
                }

                // 从私有地址连 WebSocket：鉴权成功，先收快照
                using var ws = new ClientWebSocket();
                await ws.ConnectAsync(new Uri($"ws://{bind}:{port}/ws"), CancellationToken.None);
                await SyncTestContext.SendTextAsync(ws, JsonSerializer.Serialize(new { type = "auth", token }));
                var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws, 5000);
                Assert.Null(closeCode);
                Assert.NotNull(text);
                Assert.Contains("\"type\":\"snapshot\"", text);

                lock (logs)
                {
                    var logText = string.Join("\n", logs);
                    Assert.DoesNotContain(token, logText, StringComparison.Ordinal);
                    Assert.DoesNotContain("REAL-LAN-CODE-xyz", logText, StringComparison.Ordinal);
                }
            }
        }
        finally
        {
            await host.StopAsync();
        }
    }

    [Fact]
    public async Task 端口被占用_StartAsync返回false并给出可读原因_不抛异常()
    {
        await using var first = await SyncTestContext.StartAsync();
        var takenPort = first.Host.Port;

        using var dataDir = new TempDirectory();
        var options = new LanSyncOptions
        {
            Port = takenPort,
            DataDirectory = dataDir.Path,
            BindAddresses = new[] { IPAddress.Loopback },
            AllowLoopback = true,
            PairingTimeout = TimeSpan.FromSeconds(5),
        };
        var prompt = new FakePairingPrompt();
        await using var second = new LanSyncHost(options, new FakeMonitor(), new FakeCredentialStore(), prompt);

        var started = await second.StartAsync();

        Assert.False(started);
        Assert.False(second.IsRunning);
        Assert.False(string.IsNullOrWhiteSpace(second.LastError));
        Assert.Contains("端口", second.LastError!);
        Assert.Contains(takenPort.ToString(), second.LastError!);
        // 第一次启动仍可用，不受影响
        Assert.True(first.Host.IsRunning);
    }

    [Fact]
    public async Task 重复启停幂等_默认不监听()
    {
        using var dataDir = new TempDirectory();
        var monitor = new FakeMonitor();
        var options = new LanSyncOptions
        {
            Port = 0,
            DataDirectory = dataDir.Path,
            BindAddresses = new[] { IPAddress.Loopback },
            AllowLoopback = true,
        };
        await using var host = new LanSyncHost(options, monitor, new FakeCredentialStore(), new FakePairingPrompt());

        // 构造后未 Start：不监听、不配对
        Assert.False(host.IsRunning);
        Assert.Empty(host.ListenEndpoints);
        Assert.Equal(0, host.OnlineConnectionCount);

        Assert.True(await host.StartAsync());
        var port = host.Port;
        Assert.True(host.IsRunning);
        Assert.True(port > 0);
        Assert.True(await host.StartAsync()); // 已在运行：幂等成功，端口不变
        Assert.Equal(port, host.Port);

        await host.StopAsync();
        Assert.False(host.IsRunning);
        await host.StopAsync(); // 幂等

        // 停止后端口不再接受连接
        using var client = new HttpClient { BaseAddress = new Uri($"http://127.0.0.1:{port}"), Timeout = TimeSpan.FromSeconds(2) };
        await Assert.ThrowsAnyAsync<Exception>(async () => await client.GetAsync("/snapshot"));
    }
}
