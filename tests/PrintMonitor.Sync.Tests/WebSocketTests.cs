using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>§6 WebSocket：首帧鉴权 4001、初始快照、ping/pong、心跳超时、事件帧、撤销/重配/停机。</summary>
public class WebSocketTests
{
    private const string BambuId = "AA:BB:CC:DD:EE:FF";
    private const string CrealityId = "11:22:33:44:55:66";
    private const string BambuCode = "BAMBU-ACCESS-CODE-9f3a2b7c";
    private const string DeviceId = "7f3c0000-0000-4000-8000-000000000001";

    private static void SeedDevices(FakeMonitor monitor)
    {
        monitor.SetDevices(
            new Device
            {
                Id = BambuId,
                Brand = Brands.Bambu,
                DisplayName = "书房 P1S",
                Host = "192.168.1.50",
                Port = 8883,
                Serial = "01P00C123456789",
                Enabled = true,
            },
            new Device
            {
                Id = CrealityId,
                Brand = Brands.Creality,
                DisplayName = "车间 K2",
                Host = "192.168.1.60",
                Port = 9999,
                Enabled = true,
            });
    }

    private static void SeedCredentials(FakeCredentialStore credentials)
    {
        credentials.Seed(BambuId, BambuCode);
    }

    private static async Task<ClientWebSocket> ConnectAndSnapshotAsync(SyncTestContext ctx, string token)
    {
        var ws = await ctx.ConnectWsAsync(token);
        var snapshot = await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");
        Assert.Contains("\"type\":\"snapshot\"", snapshot);
        return ws;
    }

    [Fact]
    public async Task 首帧令牌无效_不推任何帧_直接4001关闭()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        await ctx.PairAsync();

        using var ws = await ctx.ConnectWsAsync("not-a-valid-token");
        var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws);

        Assert.Null(text); // 不给未鉴权连接推任何数据（连快照都没有）
        Assert.Equal(4001, closeCode);
    }

    [Fact]
    public async Task 首帧不是auth_4001关闭()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        await ctx.PairAsync();

        using var ws = await ctx.ConnectWsAsync("ignored", sendAuth: false);
        await SyncTestContext.SendTextAsync(ws, "{\"type\":\"ping\"}");
        var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws);

        Assert.Null(text);
        Assert.Equal(4001, closeCode);
    }

    [Fact]
    public async Task 首帧超时未发auth_4001关闭()
    {
        await using var ctx = await SyncTestContext.StartAsync(authTimeout: TimeSpan.FromMilliseconds(250));
        ctx.Prompt.Decision = PairingDecision.Allow;
        await ctx.PairAsync();

        using var ws = await ctx.ConnectWsAsync(null, sendAuth: false);
        var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws, 5000);

        Assert.Null(text);
        Assert.Equal(4001, closeCode);
    }

    [Fact]
    public async Task 鉴权成功_第一帧就是snapshot_不发auth_ok_并响应ping()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();

        using var ws = await ctx.ConnectWsAsync(token);
        var first = await SyncTestContext.ReceiveAsync(ws);
        Assert.NotNull(first.Text);
        using (var doc = JsonDocument.Parse(first.Text!))
        {
            var root = doc.RootElement;
            Assert.Equal("snapshot", root.GetProperty("type").GetString());
            Assert.Equal(1, root.GetProperty("protocolVersion").GetInt32());
            Assert.Equal(new[] { "type", "protocolVersion", "generatedAt", "devices", "accessCodes", "alerts" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(2, root.GetProperty("devices").GetArrayLength());
            Assert.Equal(BambuCode, root.GetProperty("accessCodes").GetProperty(BambuId).GetString());
            Assert.Equal(0, root.GetProperty("alerts").GetArrayLength());
        }

        // 客户端每 20 秒发 ping；服务端回 pong
        await SyncTestContext.SendTextAsync(ws, "{\"type\":\"ping\"}");
        var pong = await SyncTestContext.ReceiveAsync(ws);
        Assert.NotNull(pong.Text);
        using (var doc = JsonDocument.Parse(pong.Text!))
        {
            Assert.Equal("pong", doc.RootElement.GetProperty("type").GetString());
        }

        Assert.Equal(1, ctx.Host.OnlineConnectionCount);
    }

    [Fact]
    public async Task 心跳持续则连接保持_超过超时无帧则断开()
    {
        // 心跳超时 500ms；每 150ms 发一次 ping，连接保持
        await using var ctx = await SyncTestContext.StartAsync(heartbeatTimeout: TimeSpan.FromMilliseconds(500));
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var ws = await ConnectAndSnapshotAsync(ctx, token);

        for (var i = 0; i < 4; i++)
        {
            await Task.Delay(150);
            await SyncTestContext.SendTextAsync(ws, "{\"type\":\"ping\"}");
            var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws, 2000);
            Assert.Null(closeCode);
            Assert.NotNull(text);
            Assert.Contains("\"type\":\"pong\"", text);
        }

        // 停发 ping：超过 500ms 无任何帧，服务端断开（关闭码 1001）
        var (closeText, code, description) = await SyncTestContext.ReceiveAsync(ws, 5000);
        Assert.Null(closeText);
        Assert.Equal(1001, code);
        Assert.Contains("heartbeat", description ?? string.Empty, StringComparison.OrdinalIgnoreCase);

        // 服务端发完关闭帧后由接收循环清理连接（与客户端收到关闭帧之间有极短时间差）
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (DateTime.UtcNow < deadline && ctx.Host.OnlineConnectionCount != 0)
        {
            await Task.Delay(50);
        }

        Assert.Equal(0, ctx.Host.OnlineConnectionCount);
    }

    [Fact]
    public async Task 同deviceId重配_旧连接被4001关闭_旧令牌401()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        var firstToken = await ctx.PairAsync("Pixel 8", DeviceId);
        using var ws = await ConnectAndSnapshotAsync(ctx, firstToken);

        var (status, body) = await ctx.PairRawAsync("Pixel 8", DeviceId);
        Assert.Equal(HttpStatusCode.OK, status);
        var secondToken = JsonDocument.Parse(body).RootElement.GetProperty("token").GetString()!;
        Assert.NotEqual(firstToken, secondToken);

        var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws, 5000);
        Assert.Null(text);
        Assert.Equal(4001, closeCode);

        using var oldClient = ctx.NewClient(firstToken);
        using var oldResponse = await oldClient.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.Unauthorized, oldResponse.StatusCode);

        using var newClient = ctx.NewClient(secondToken);
        using var newResponse = await newClient.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.OK, newResponse.StatusCode);
    }

    [Fact]
    public async Task 撤销配对_在线连接被4001关闭()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        await ctx.PairAsync("Pixel 8", DeviceId);
        var token = await ctx.PairAsync("Pixel 8", DeviceId);
        using var ws = await ConnectAndSnapshotAsync(ctx, token);

        Assert.True(await ctx.Host.Pairing.RevokeAsync(DeviceId));

        var (text, closeCode, _) = await SyncTestContext.ReceiveAsync(ws, 5000);
        Assert.Null(text);
        Assert.Equal(4001, closeCode);
    }

    [Fact]
    public async Task 警报事件_raised_update_recovered_acked_同alertId()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var ws = await ConnectAndSnapshotAsync(ctx, token);

        // 新警报 → alert.raised
        var alertId = ctx.Host.RegisterAlert(SyncAlertKind.Offline, BambuId, "设备离线", "书房 P1S", DateTimeOffset.UtcNow.AddSeconds(-3));
        var raised = await SyncTestContext.ReceiveTypeAsync(ws, "alert.raised");
        using (var doc = JsonDocument.Parse(raised))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "type", "alert" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            var alert = root.GetProperty("alert");
            Assert.Equal(new[] { "alertId", "deviceId", "kind", "title", "detail", "createdAt", "acknowledged", "acknowledgedBy", "acknowledgedAt" }, alert.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(alertId, alert.GetProperty("alertId").GetString());
            Assert.Equal(BambuId, alert.GetProperty("deviceId").GetString());
            Assert.Equal("Offline", alert.GetProperty("kind").GetString());
            Assert.Equal("设备离线", alert.GetProperty("title").GetString());
            Assert.Equal("书房 P1S", alert.GetProperty("detail").GetString());
            Assert.False(alert.GetProperty("acknowledged").GetBoolean());
            Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedBy").ValueKind);
            Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedAt").ValueKind);
            Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", alert.GetProperty("createdAt").GetString());
        }

        // 补全 detail → 同 alertId 再发 alert.raised（Android 按 alertId upsert，不响铃、不新增）
        ctx.Host.UpdateAlert(alertId, SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时");
        var updated = await SyncTestContext.ReceiveTypeAsync(ws, "alert.raised");
        using (var doc = JsonDocument.Parse(updated))
        {
            var alert = doc.RootElement.GetProperty("alert");
            Assert.Equal(alertId, alert.GetProperty("alertId").GetString());
            Assert.Equal("书房 P1S · 连接超时", alert.GetProperty("detail").GetString());
            Assert.Equal("Offline", alert.GetProperty("kind").GetString());
        }

        // 设备恢复在线 → 同 alertId，kind=Recovered，title=设备恢复在线，不新增
        ctx.Host.MarkRecovered(alertId);
        var recovered = await SyncTestContext.ReceiveTypeAsync(ws, "alert.raised");
        using (var doc = JsonDocument.Parse(recovered))
        {
            var alert = doc.RootElement.GetProperty("alert");
            Assert.Equal(alertId, alert.GetProperty("alertId").GetString());
            Assert.Equal("Recovered", alert.GetProperty("kind").GetString());
            Assert.Equal("设备恢复在线", alert.GetProperty("title").GetString());
            Assert.Equal("书房 P1S · 连接超时", alert.GetProperty("detail").GetString());
            Assert.False(alert.GetProperty("acknowledged").GetBoolean());
        }

        // 快照里同一 alertId，kind=Recovered
        using (var snapshot = await ctx.GetJsonAsync(ctx.NewClient(token), "/snapshot"))
        {
            var alerts = snapshot.RootElement.GetProperty("alerts");
            Assert.Equal(1, alerts.GetArrayLength());
            Assert.Equal(alertId, alerts[0].GetProperty("alertId").GetString());
            Assert.Equal("Recovered", alerts[0].GetProperty("kind").GetString());
        }

        // 恢复后又被置为未读（同一异常再次发生/状态反复）→ 同 alertId 回到 Offline
        ctx.Host.UpdateAlert(alertId, SyncAlertKind.Offline, "设备离线", "书房 P1S · 连接超时");
        var back = await SyncTestContext.ReceiveTypeAsync(ws, "alert.raised");
        using (var doc = JsonDocument.Parse(back))
        {
            Assert.Equal(alertId, doc.RootElement.GetProperty("alert").GetProperty("alertId").GetString());
            Assert.Equal("Offline", doc.RootElement.GetProperty("alert").GetProperty("kind").GetString());
            Assert.Equal("设备离线", doc.RootElement.GetProperty("alert").GetProperty("title").GetString());
        }

        // 任一端确认 → alert.acked（仅第一次；重复不再广播）
        var (ackStatus, _) = await ctx.PostRawAsync(ctx.NewClient(token), $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.OK, ackStatus);
        var acked = await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");
        using (var doc = JsonDocument.Parse(acked))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "type", "alertId", "acknowledgedBy", "acknowledgedAt" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(alertId, root.GetProperty("alertId").GetString());
            Assert.Equal("android", root.GetProperty("acknowledgedBy").GetString());
            Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", root.GetProperty("acknowledgedAt").GetString());
        }

        // 已读后：Update / MarkRecovered 不再改变、不再广播；快照为空
        ctx.Host.MarkRecovered(alertId);
        ctx.Host.UpdateAlert(alertId, SyncAlertKind.Offline, "设备离线", "不应再出现");
        using (var snapshot = await ctx.GetJsonAsync(ctx.NewClient(token), "/snapshot"))
        {
            Assert.Equal(0, snapshot.RootElement.GetProperty("alerts").GetArrayLength());
        }
    }

    [Fact]
    public async Task 设备事件_state_removed_accessCodes()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var ws = await ConnectAndSnapshotAsync(ctx, token);

        // 状态更新 → device.state
        ctx.Monitor.RaiseStatus(new PrinterStatus
        {
            DeviceId = BambuId,
            Online = true,
            State = JobState.Paused,
            ProgressPercent = 61.5,
            RemainingMinutes = 12,
            Layer = 30,
            TotalLayers = 80,
            FileName = "bracket.3mf",
            NozzleTemp = 215.5,
            BedTemp = 65.0,
            Timestamp = DateTimeOffset.UtcNow,
        });
        var state = await SyncTestContext.ReceiveTypeAsync(ws, "device.state");
        using (var doc = JsonDocument.Parse(state))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "type", "device" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            var device = root.GetProperty("device");
            Assert.Equal(BambuId, device.GetProperty("id").GetString());
            Assert.Equal("Paused", device.GetProperty("state").GetString());
            Assert.Equal(61.5, device.GetProperty("progressPercent").GetDouble(), 3);
            Assert.Equal(30, device.GetProperty("layer").GetInt32());
            Assert.Equal("bracket.3mf", device.GetProperty("fileName").GetString());
            Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", device.GetProperty("updatedAt").GetString());
            // device.state 不带访问码
            Assert.DoesNotContain("accessCode", state, StringComparison.OrdinalIgnoreCase);
            Assert.DoesNotContain(BambuCode, state, StringComparison.Ordinal);
        }

        // 首次同步设备清单：登记已知设备（会为已有设备补发 device.state；访问码首次计算 → accessCodes 帧）
        ctx.Host.SyncDevices(ctx.Monitor.Devices);
        var codesFrame = await SyncTestContext.ReceiveTypeAsync(ws, "accessCodes");
        using (var doc = JsonDocument.Parse(codesFrame))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "type", "accessCodes" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(BambuCode, root.GetProperty("accessCodes").GetProperty(BambuId).GetString());
        }

        // 删除设备 → device.removed
        ctx.Monitor.RemoveDevice(CrealityId);
        ctx.Host.SyncDevices(ctx.Monitor.Devices);
        var removed = await SyncTestContext.ReceiveTypeAsync(ws, "device.removed");
        using (var doc = JsonDocument.Parse(removed))
        {
            Assert.Equal(new[] { "type", "deviceId" }, doc.RootElement.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(CrealityId, doc.RootElement.GetProperty("deviceId").GetString());
        }

        // 新增设备 → device.state（没收到状态 → Unknown）
        const string newDeviceId = "22:33:44:55:66:77";
        ctx.Monitor.AddDevice(new Device
        {
            Id = newDeviceId,
            Brand = Brands.Snapmaker,
            DisplayName = "A350",
            Host = "192.168.1.70",
            Port = 80,
            Enabled = true,
        });
        ctx.Host.SyncDevices(ctx.Monitor.Devices);
        string? addedState = null;
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (DateTime.UtcNow < deadline)
        {
            var frame = await SyncTestContext.ReceiveTypeAsync(ws, "device.state", 5000);
            using var doc = JsonDocument.Parse(frame);
            if (doc.RootElement.GetProperty("device").GetProperty("id").GetString() == newDeviceId)
            {
                addedState = frame;
                break;
            }
        }

        Assert.NotNull(addedState);
        using (var doc = JsonDocument.Parse(addedState!))
        {
            var device = doc.RootElement.GetProperty("device");
            Assert.Equal("snapmaker", device.GetProperty("brand").GetString());
            Assert.Equal("A350", device.GetProperty("displayName").GetString());
            Assert.Equal("Unknown", device.GetProperty("state").GetString());
            Assert.Equal(JsonValueKind.Null, device.GetProperty("serial").ValueKind);
        }

        // 改访问码 → accessCodes 全量帧，不进日志
        const string newCode = "NEW-BAMBU-CODE-777";
        ctx.Credentials.Seed(BambuId, newCode);
        ctx.Host.SyncDevices(ctx.Monitor.Devices);
        var changed = await SyncTestContext.ReceiveTypeAsync(ws, "accessCodes");
        using (var doc = JsonDocument.Parse(changed))
        {
            Assert.Equal(newCode, doc.RootElement.GetProperty("accessCodes").GetProperty(BambuId).GetString());
        }

        var logs = ctx.LogText;
        Assert.DoesNotContain(BambuCode, logs, StringComparison.Ordinal);
        Assert.DoesNotContain(newCode, logs, StringComparison.Ordinal);
        Assert.DoesNotContain(token, logs, StringComparison.Ordinal);
    }

    [Fact]
    public async Task 停机广播pc_shutdown后关闭连接()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var ws = await ConnectAndSnapshotAsync(ctx, token);

        var stopTask = ctx.Host.StopAsync();
        var shutdown = await SyncTestContext.ReceiveTypeAsync(ws, "pc.shutdown", 5000);
        using (var doc = JsonDocument.Parse(shutdown))
        {
            Assert.Equal(new[] { "type" }, doc.RootElement.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal("pc.shutdown", doc.RootElement.GetProperty("type").GetString());
        }

        try
        {
            await ws.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);
        }
        catch (Exception)
        {
            // 服务端可能已经关闭。
        }

        await stopTask.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.False(ctx.Host.IsRunning);
        Assert.Equal(0, ctx.Host.OnlineConnectionCount);
    }

    [Fact]
    public async Task 未鉴权连接不计入在线数_断开后清理()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();

        using (var bad = await ctx.ConnectWsAsync("bad-token"))
        {
            var (_, code, _) = await SyncTestContext.ReceiveAsync(bad);
            Assert.Equal(4001, code);
        }

        Assert.Equal(0, ctx.Host.OnlineConnectionCount);

        var ws = await ConnectAndSnapshotAsync(ctx, token);
        Assert.Equal(1, ctx.Host.OnlineConnectionCount);
        await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None);
        ws.Dispose();

        // 服务端收到 close 后清理连接
        var deadline = DateTime.UtcNow.AddSeconds(5);
        while (DateTime.UtcNow < deadline && ctx.Host.OnlineConnectionCount != 0)
        {
            await Task.Delay(50);
        }

        Assert.Equal(0, ctx.Host.OnlineConnectionCount);
    }
}
