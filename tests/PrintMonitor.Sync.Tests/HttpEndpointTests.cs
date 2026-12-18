using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>HTTP 端点：§2 配对、§3 快照、§4 ack、§5 补交、§1 私有来源过滤、访问码/令牌不进日志。</summary>
public class HttpEndpointTests
{
    private const string BambuId = "AA:BB:CC:DD:EE:FF";
    private const string CrealityId = "11:22:33:44:55:66";
    private const string BambuCode = "BAMBU-ACCESS-CODE-9f3a2b7c";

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
        credentials.Seed(CrealityId, "CREALITY-SECRET-NOT-IN-ACCESS-CODES");
    }


    // ———————————————————————— §1 私有来源过滤 ————————————————————————

    [Fact]
    public async Task 非私有来源_配对与快照一律403forbidden()
    {
        // 绑定回环但关闭测试开关：模拟"来源不在 10/8、172.16/12、192.168/16"。
        await using var ctx = await SyncTestContext.StartAsync(allowLoopback: false);

        var (pairStatus, pairBody) = await ctx.PairRawAsync();
        Assert.Equal(HttpStatusCode.Forbidden, pairStatus);
        Assert.Equal("forbidden", JsonDocument.Parse(pairBody).RootElement.GetProperty("error").GetString());
        Assert.Equal(0, ctx.Prompt.CallCount); // 公网/非私有来源根本不会弹确认窗

        using var client = ctx.NewClient();
        using var response = await client.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.Forbidden, response.StatusCode);
        Assert.Equal("forbidden", JsonDocument.Parse(await response.Content.ReadAsStringAsync()).RootElement.GetProperty("error").GetString());

        // 写操作同样被拒
        using var ack = new HttpRequestMessage(HttpMethod.Post, "/alerts/whatever/ack");
        ack.Content = new StringContent("{\"source\":\"android\"}", System.Text.Encoding.UTF8, "application/json");
        using var ackResponse = await client.SendAsync(ack);
        Assert.Equal(HttpStatusCode.Forbidden, ackResponse.StatusCode);

        // 且没有监听公网/回环请求的副作用：没有任何设备/配对记录
        Assert.Empty(await ctx.Host.Pairing.ListDevicesAsync());
    }

    // ———————————————————————— §2 配对 ————————————————————————

    [Fact]
    public async Task 配对允许_返回token_pcName_protocolVersion_确认窗带设备名与IP()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;

        var (status, body) = await ctx.PairRawAsync("Pixel 8", "7f3c0000-0000-4000-8000-000000000001", "1.0.0");

        Assert.Equal(HttpStatusCode.OK, status);
        using var doc = JsonDocument.Parse(body);
        Assert.Equal(new[] { "token", "pcName", "protocolVersion" }, doc.RootElement.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal("测试电脑", doc.RootElement.GetProperty("pcName").GetString());
        Assert.Equal(1, doc.RootElement.GetProperty("protocolVersion").GetInt32());
        var token = doc.RootElement.GetProperty("token").GetString()!;
        Assert.False(string.IsNullOrWhiteSpace(token));

        // 确认窗收到请求方设备名与 IP
        Assert.Equal("Pixel 8", ctx.Prompt.LastRequest!.DeviceName);
        Assert.Equal("7f3c0000-0000-4000-8000-000000000001", ctx.Prompt.LastRequest.DeviceId);
        Assert.Equal("1.0.0", ctx.Prompt.LastRequest.AppVersion);
        Assert.Equal("127.0.0.1", ctx.Prompt.LastRequest.RemoteIp);

        // 令牌不进日志
        Assert.DoesNotContain(token, ctx.LogText, StringComparison.Ordinal);

        // 已配对的设备出现在设置页列表
        var paired = await ctx.Host.Pairing.ListDevicesAsync();
        Assert.Single(paired);
        Assert.Equal("Pixel 8", paired[0].DeviceName);
        Assert.Equal("127.0.0.1", paired[0].RemoteIp);
    }

    [Fact]
    public async Task 配对拒绝_403rejected()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Reject;

        var (status, body) = await ctx.PairRawAsync();

        Assert.Equal(HttpStatusCode.Forbidden, status);
        Assert.Equal("rejected", JsonDocument.Parse(body).RootElement.GetProperty("error").GetString());
        Assert.Empty(await ctx.Host.Pairing.ListDevicesAsync());
    }

    [Fact]
    public async Task 配对60秒未操作_408timeout()
    {
        await using var ctx = await SyncTestContext.StartAsync(pairingTimeout: TimeSpan.FromMilliseconds(250));
        ctx.Prompt.WaitForCancellation = true;

        var (status, body) = await ctx.PairRawAsync();

        Assert.Equal(HttpStatusCode.RequestTimeout, status);
        Assert.Equal("timeout", JsonDocument.Parse(body).RootElement.GetProperty("error").GetString());
        Assert.Empty(await ctx.Host.Pairing.ListDevicesAsync());
    }

    [Fact]
    public async Task 配对缺字段_400bad_request_且不弹确认窗()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        var (status, body) = await ctx.PairRawAsync(deviceName: "", deviceId: "");

        Assert.Equal(HttpStatusCode.BadRequest, status);
        Assert.Equal("bad_request", JsonDocument.Parse(body).RootElement.GetProperty("error").GetString());
        Assert.Equal(0, ctx.Prompt.CallCount);
    }

    [Fact]
    public async Task 同一deviceId重复配对_旧令牌立即401_新令牌可用()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        const string deviceId = "7f3c0000-0000-4000-8000-000000000001";
        var first = await ctx.PairAsync("Pixel 8", deviceId);

        var (_, secondBody) = await ctx.PairRawAsync("Pixel 8 新名字", deviceId);
        var second = JsonDocument.Parse(secondBody).RootElement.GetProperty("token").GetString()!;
        Assert.NotEqual(first, second);

        using var oldClient = ctx.NewClient(first);
        using var oldResponse = await oldClient.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.Unauthorized, oldResponse.StatusCode);

        using var newClient = ctx.NewClient(second);
        using var newResponse = await newClient.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.OK, newResponse.StatusCode);

        var paired = await ctx.Host.Pairing.ListDevicesAsync();
        Assert.Single(paired);
        Assert.Equal("Pixel 8 新名字", paired[0].DeviceName);
    }

    [Fact]
    public async Task 撤销配对_令牌立即401且从列表移除()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        const string deviceId = "7f3c0000-0000-4000-8000-000000000001";
        var token = await ctx.PairAsync("Pixel 8", deviceId);
        using var client = ctx.NewClient(token);
        using (var ok = await client.GetAsync("/snapshot"))
        {
            Assert.Equal(HttpStatusCode.OK, ok.StatusCode);
        }

        Assert.True(await ctx.Host.Pairing.RevokeAsync(deviceId));
        Assert.Empty(await ctx.Host.Pairing.ListDevicesAsync());

        using var response = await client.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.Unauthorized, response.StatusCode);
        Assert.Equal("unauthorized", JsonDocument.Parse(await response.Content.ReadAsStringAsync()).RootElement.GetProperty("error").GetString());
    }

    // ———————————————————————— §3 快照 ————————————————————————

    [Fact]
    public async Task 快照_未带或带错令牌401_查询串里的令牌不被接受()
    {
        await using var ctx = await SyncTestContext.StartAsync();
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();

        // 没有 Authorization
        using var anon = ctx.NewClient();
        using (var r = await anon.GetAsync("/snapshot"))
        {
            Assert.Equal(HttpStatusCode.Unauthorized, r.StatusCode);
            Assert.Equal("unauthorized", JsonDocument.Parse(await r.Content.ReadAsStringAsync()).RootElement.GetProperty("error").GetString());
        }

        // 错令牌
        using var wrong = ctx.NewClient("wrong-token");
        using (var r = await wrong.GetAsync("/snapshot"))
        {
            Assert.Equal(HttpStatusCode.Unauthorized, r.StatusCode);
        }

        // 非 Bearer 方案
        using var basic = ctx.NewClient();
        basic.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Basic", Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes("a:b")));
        using (var r = await basic.GetAsync("/snapshot"))
        {
            Assert.Equal(HttpStatusCode.Unauthorized, r.StatusCode);
        }

        // 令牌只走 Authorization 头：放 URL 查询串不生效（§2 令牌不出现在 URL 中）
        using var query = ctx.NewClient();
        using (var r = await query.GetAsync($"/snapshot?token={token}"))
        {
            Assert.Equal(HttpStatusCode.Unauthorized, r.StatusCode);
        }
    }

    [Fact]
    public async Task 快照_设备状态访问码警报字段与协议一致_响应禁缓存()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();

        // 触发一条已读警报（不应出现在快照里）和一条未读警报（应出现）
        var acked = ctx.Host.RegisterAlert(SyncAlertKind.Failed, BambuId, "打印失败", "书房 P1S · 喷嘴堵头", DateTimeOffset.UtcNow.AddSeconds(-60));
        var active = ctx.Host.RegisterAlert(SyncAlertKind.Offline, CrealityId, "设备离线", "车间 K2 · 连接超时", DateTimeOffset.UtcNow.AddSeconds(-30));
        ctx.Host.AcknowledgeByPc(acked);

        var status = new PrinterStatus
        {
            DeviceId = BambuId,
            Online = true,
            State = JobState.Printing,
            ProgressPercent = 45.2,
            RemainingMinutes = 30,
            Layer = 12,
            TotalLayers = 200,
            FileName = "benchy.3mf",
            NozzleTemp = 240.1,
            BedTemp = 60.0,
            ErrorCode = null,
            Timestamp = DateTimeOffset.UtcNow.AddSeconds(-2),
        };
        ctx.Monitor.RaiseStatus(status);

        using var client = ctx.NewClient(token);
        using var response = await client.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        Assert.Contains("no-store", response.Headers.CacheControl?.ToString() ?? string.Empty);
        var body = await response.Content.ReadAsStringAsync();
        using var doc = JsonDocument.Parse(body);
        var root = doc.RootElement;

        // 顶层字段与顺序
        Assert.Equal(new[] { "protocolVersion", "generatedAt", "devices", "accessCodes", "alerts" }, root.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal(1, root.GetProperty("protocolVersion").GetInt32());
        Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", root.GetProperty("generatedAt").GetString());

        // 设备：含无状态设备（Unknown）
        var devices = root.GetProperty("devices");
        Assert.Equal(2, devices.GetArrayLength());
        var bambu = devices[0];
        Assert.Equal(new[]
        {
            "id", "brand", "displayName", "host", "port", "serial", "enabled", "state",
            "progressPercent", "remainingMinutes", "fileName", "layer", "totalLayers",
            "nozzleTemp", "bedTemp", "errorCode", "updatedAt",
        }, bambu.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal(BambuId, bambu.GetProperty("id").GetString());
        Assert.Equal("bambu", bambu.GetProperty("brand").GetString());
        Assert.Equal("书房 P1S", bambu.GetProperty("displayName").GetString());
        Assert.Equal("192.168.1.50", bambu.GetProperty("host").GetString());
        Assert.Equal(8883, bambu.GetProperty("port").GetInt32());
        Assert.Equal("01P00C123456789", bambu.GetProperty("serial").GetString());
        Assert.True(bambu.GetProperty("enabled").GetBoolean());
        Assert.Equal("Printing", bambu.GetProperty("state").GetString());
        Assert.Equal(45.2, bambu.GetProperty("progressPercent").GetDouble(), 3);
        Assert.Equal(30, bambu.GetProperty("remainingMinutes").GetInt32());
        Assert.Equal("benchy.3mf", bambu.GetProperty("fileName").GetString());
        Assert.Equal(12, bambu.GetProperty("layer").GetInt32());
        Assert.Equal(200, bambu.GetProperty("totalLayers").GetInt32());
        Assert.Equal(240.1, bambu.GetProperty("nozzleTemp").GetDouble(), 3);
        Assert.Equal(60.0, bambu.GetProperty("bedTemp").GetDouble(), 3);
        Assert.Equal(JsonValueKind.Null, bambu.GetProperty("errorCode").ValueKind);
        Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", bambu.GetProperty("updatedAt").GetString());

        var creality = devices[1];
        Assert.Equal(CrealityId, creality.GetProperty("id").GetString());
        Assert.Equal("Unknown", creality.GetProperty("state").GetString());
        Assert.Equal(JsonValueKind.Null, creality.GetProperty("serial").ValueKind);
        Assert.Equal(JsonValueKind.Null, creality.GetProperty("progressPercent").ValueKind);

        // 访问码：只有拓竹，且只有已保存访问码的拓竹设备
        var codes = root.GetProperty("accessCodes");
        Assert.Equal(new[] { BambuId }, codes.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal(BambuCode, codes.GetProperty(BambuId).GetString());
        Assert.False(codes.TryGetProperty(CrealityId, out _));

        // 警报：只有未读，字段完整
        var alerts = root.GetProperty("alerts");
        Assert.Equal(1, alerts.GetArrayLength());
        var alert = alerts[0];
        Assert.Equal(new[]
        {
            "alertId", "deviceId", "kind", "title", "detail", "createdAt",
            "acknowledged", "acknowledgedBy", "acknowledgedAt",
        }, alert.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal(active, alert.GetProperty("alertId").GetString());
        Assert.Equal(CrealityId, alert.GetProperty("deviceId").GetString());
        Assert.Equal("Offline", alert.GetProperty("kind").GetString());
        Assert.Equal("设备离线", alert.GetProperty("title").GetString());
        Assert.Equal("车间 K2 · 连接超时", alert.GetProperty("detail").GetString());
        Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", alert.GetProperty("createdAt").GetString());
        Assert.False(alert.GetProperty("acknowledged").GetBoolean());
        Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedBy").ValueKind);
        Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedAt").ValueKind);
    }

    // ———————————————————————— §4 单条已读 ————————————————————————

    [Fact]
    public async Task 单条ack_200再次409_未知404_未鉴权401()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);
        var alertId = ctx.Host.RegisterAlert(SyncAlertKind.Failed, BambuId, "打印失败", "书房 P1S · 喷嘴堵头", DateTimeOffset.UtcNow.AddSeconds(-5));

        // 未鉴权
        using (var anon = ctx.NewClient())
        {
            var (status, body) = await ctx.PostRawAsync(anon, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
            Assert.Equal(HttpStatusCode.Unauthorized, status);
            Assert.Equal("unauthorized", JsonDocument.Parse(body).RootElement.GetProperty("error").GetString());
        }

        // 第一次 ack → 200
        var (firstStatus, firstBody) = await ctx.PostRawAsync(client, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.OK, firstStatus);
        using (var doc = JsonDocument.Parse(firstBody))
        {
            Assert.Equal(new[] { "alertId", "acknowledged", "acknowledgedBy", "acknowledgedAt" }, doc.RootElement.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(alertId, doc.RootElement.GetProperty("alertId").GetString());
            Assert.True(doc.RootElement.GetProperty("acknowledged").GetBoolean());
            Assert.Equal("android", doc.RootElement.GetProperty("acknowledgedBy").GetString());
            Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", doc.RootElement.GetProperty("acknowledgedAt").GetString());
        }

        // 幂等：再次 ack → 409 already_acked，不覆盖确认方
        var (secondStatus, secondBody) = await ctx.PostRawAsync(client, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.Conflict, secondStatus);
        Assert.Equal("already_acked", JsonDocument.Parse(secondBody).RootElement.GetProperty("error").GetString());

        // 不存在的警报 → 404 not_found
        var (missingStatus, missingBody) = await ctx.PostRawAsync(client, "/alerts/no-such-alert/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.NotFound, missingStatus);
        Assert.Equal("not_found", JsonDocument.Parse(missingBody).RootElement.GetProperty("error").GetString());

        // 已读后从快照消失
        var snapshot = await ctx.GetJsonAsync(client, "/snapshot");
        Assert.Equal(0, snapshot.RootElement.GetProperty("alerts").GetArrayLength());
    }

    [Fact]
    public async Task PC端已读_广播alert_acked后安卓ack得到409()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);
        var alertId = ctx.Host.RegisterAlert(SyncAlertKind.Cancelled, BambuId, "任务被取消", "书房 P1S · benchy.3mf", DateTimeOffset.UtcNow.AddSeconds(-5));

        var ws = await ctx.ConnectWsAsync(token);
        using var _ = ws;
        await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");

        ctx.Host.AcknowledgeByPc(alertId);

        var frame = await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");
        using (var doc = JsonDocument.Parse(frame))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "type", "alertId", "acknowledgedBy", "acknowledgedAt" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(alertId, root.GetProperty("alertId").GetString());
            Assert.Equal("pc", root.GetProperty("acknowledgedBy").GetString());
            Assert.Matches(@"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$", root.GetProperty("acknowledgedAt").GetString());
        }

        // 安卓端再来 ack：409 already_acked，确认方仍是 pc
        var (status, body) = await ctx.PostRawAsync(client, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.Conflict, status);
        Assert.Equal("already_acked", JsonDocument.Parse(body).RootElement.GetProperty("error").GetString());
    }

    [Fact]
    public async Task 安卓端ack_广播alert_acked_并返回200()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);
        var alertId = ctx.Host.RegisterAlert(SyncAlertKind.Offline, BambuId, "设备离线", "书房 P1S · 连接超时", DateTimeOffset.UtcNow.AddSeconds(-5));

        var ws = await ctx.ConnectWsAsync(token);
        using var _ = ws;
        // 初始快照里已包含这条未读警报（alert.raised 发生在连接建立之前，不会补发）。
        var snapshotJson = await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");
        Assert.Contains(alertId, snapshotJson);

        var (status, body) = await ctx.PostRawAsync(client, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.OK, status);
        Assert.Equal("android", JsonDocument.Parse(body).RootElement.GetProperty("acknowledgedBy").GetString());

        var frame = await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");
        using var doc = JsonDocument.Parse(frame);
        Assert.Equal(alertId, doc.RootElement.GetProperty("alertId").GetString());
        Assert.Equal("android", doc.RootElement.GetProperty("acknowledgedBy").GetString());

        // PC 側的 Acknowledged 事件（App 层据此移除列表项/停提示音）只对第一次确认触发
        // （测试里没有订阅，此处仅验证再次 ack 409）
        var (again, _) = await ctx.PostRawAsync(client, $"/alerts/{alertId}/ack", "{\"source\":\"android\"}");
        Assert.Equal(HttpStatusCode.Conflict, again);
    }

    // ———————————————————————— §5 离线补交 ————————————————————————

    [Fact]
    public async Task 离线补交_分类与较早时间_并广播两次alert_acked()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);

        var earlierId = ctx.Host.RegisterAlert(SyncAlertKind.Failed, BambuId, "打印失败", "书房 P1S · 喷嘴堵头", DateTimeOffset.UtcNow.AddMinutes(-10));
        var pcAckedId = ctx.Host.RegisterAlert(SyncAlertKind.Offline, CrealityId, "设备离线", "车间 K2 · 连接超时", DateTimeOffset.UtcNow.AddMinutes(-10));
        var nowId = ctx.Host.RegisterAlert(SyncAlertKind.Cancelled, BambuId, "任务被取消", "书房 P1S · benchy.3mf", DateTimeOffset.UtcNow.AddMinutes(-10));
        ctx.Host.AcknowledgeByPc(pcAckedId); // 先被 PC 确认

        var ws = await ctx.ConnectWsAsync(token);
        using var _ = ws;
        await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");
        // 跳过前面 RegisterAlert / PC ack 的广播帧（它们发生在 WS 连接前，不会收到；这里读下一帧应为补交广播）。
        var earlierAckAt = SyncProtocol.FormatUtc(DateTimeOffset.UtcNow.AddMinutes(-7));
        var request = JsonSerializer.Serialize(new
        {
            acked = new object[]
            {
                new { alertId = earlierId, ackedAt = earlierAckAt },
                new { alertId = pcAckedId, ackedAt = earlierAckAt },
                new { alertId = "ghost-alert", ackedAt = earlierAckAt },
                new { alertId = nowId },
            },
        }, SyncJson.Options);

        var (status, body) = await ctx.PostRawAsync(client, "/alerts/sync", request);
        Assert.Equal(HttpStatusCode.OK, status);
        using (var doc = JsonDocument.Parse(body))
        {
            var root = doc.RootElement;
            Assert.Equal(new[] { "applied", "alreadyAcked", "unknown" }, root.EnumerateObject().Select(p => p.Name).ToArray());
            Assert.Equal(new[] { earlierId, nowId }, root.GetProperty("applied").EnumerateArray().Select(e => e.GetString()).ToArray());
            Assert.Equal(new[] { pcAckedId }, root.GetProperty("alreadyAcked").EnumerateArray().Select(e => e.GetString()).ToArray());
            Assert.Equal(new[] { "ghost-alert" }, root.GetProperty("unknown").EnumerateArray().Select(e => e.GetString()).ToArray());
        }

        // applied 的两条各广播一次 alert.acked；acknowledgedAt：一条取客户端更早时间，一条取 PC 收到时间
        var frames = new Dictionary<string, JsonElement>();
        var expectedOrder = new[] { earlierId, nowId };
        for (var i = 0; i < 2; i++)
        {
            var frame = await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");
            using var doc = JsonDocument.Parse(frame);
            frames[expectedOrder[i]] = doc.RootElement.Clone();
        }

        Assert.Equal("android", frames[earlierId].GetProperty("acknowledgedBy").GetString());
        Assert.Equal(earlierAckAt, frames[earlierId].GetProperty("acknowledgedAt").GetString());
        Assert.Equal("android", frames[nowId].GetProperty("acknowledgedBy").GetString());
        var nowAck = SyncProtocol.TryParseUtc(frames[nowId].GetProperty("acknowledgedAt").GetString());
        Assert.NotNull(nowAck);
        Assert.True(Math.Abs((DateTimeOffset.UtcNow - nowAck!.Value).TotalSeconds) < 30, "缺省 ackedAt 应取 PC 收到时间。");

        // 补交后快照为空
        var snapshot = await ctx.GetJsonAsync(client, "/snapshot");
        Assert.Equal(0, snapshot.RootElement.GetProperty("alerts").GetArrayLength());

        // 同一批再补交一次：全部 alreadyAcked，不重复广播
        var (secondStatus, secondBody) = await ctx.PostRawAsync(client, "/alerts/sync", request);
        Assert.Equal(HttpStatusCode.OK, secondStatus);
        using (var doc = JsonDocument.Parse(secondBody))
        {
            Assert.Equal(0, doc.RootElement.GetProperty("applied").GetArrayLength());
            // earlierId、pcAckedId、nowId 都已是已读（前者本批第一次 applied，后两者更早）；ghost 仍 unknown
            Assert.Equal(3, doc.RootElement.GetProperty("alreadyAcked").GetArrayLength());
            Assert.Equal(1, doc.RootElement.GetProperty("unknown").GetArrayLength());
        }
    }

    [Fact]
    public async Task 离线补交_缺ackedAt按PC时间_客户端时钟超前也按PC时间()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);

        var futureId = ctx.Host.RegisterAlert(SyncAlertKind.Failed, BambuId, "打印失败", "A", DateTimeOffset.UtcNow.AddMinutes(-10));
        var noAtId = ctx.Host.RegisterAlert(SyncAlertKind.Failed, CrealityId, "打印失败", "B", DateTimeOffset.UtcNow.AddMinutes(-10));

        var ws = await ctx.ConnectWsAsync(token);
        using var _ = ws;
        await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");

        var future = SyncProtocol.FormatUtc(DateTimeOffset.UtcNow.AddHours(2));

        var request = JsonSerializer.Serialize(new
        {
            acked = new object[]
            {
                new { alertId = futureId, ackedAt = future },
                new { alertId = noAtId },
            },
        }, SyncJson.Options);
        var before = DateTimeOffset.UtcNow;
        var (status, body) = await ctx.PostRawAsync(client, "/alerts/sync", request);
        var after = DateTimeOffset.UtcNow;
        Assert.Equal(HttpStatusCode.OK, status);

        using (var doc = JsonDocument.Parse(body))
        {
            Assert.Equal(2, doc.RootElement.GetProperty("applied").GetArrayLength());
        }

        // 两条 applied 的 alert.acked：客户端时钟超前 / 没带时间，acknowledgedAt 都必须取 PC 收到时间（≈ 现在），
        // 绝不出现 2 小时后的未来时间。
        var expectedOrder = new[] { futureId, noAtId };
        for (var i = 0; i < 2; i++)
        {
            var frame = await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");
            using var doc = JsonDocument.Parse(frame);
            Assert.Equal(expectedOrder[i], doc.RootElement.GetProperty("alertId").GetString());
            var at = SyncProtocol.TryParseUtc(doc.RootElement.GetProperty("acknowledgedAt").GetString());
            Assert.NotNull(at);
            Assert.True(at!.Value >= before.AddSeconds(-1) && at.Value <= after.AddSeconds(1),
                $"acknowledgedAt={at:O} 应落在 PC 收到时间 [{before:O}, {after:O}] 内。");
        }

        var snapshot = await ctx.GetJsonAsync(client, "/snapshot");
        Assert.Equal(0, snapshot.RootElement.GetProperty("alerts").GetArrayLength());
    }

    [Fact]
    public async Task 离线补交_非法JSON或坏时间_400bad_request()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);

        var (badJson, _) = await ctx.PostRawAsync(client, "/alerts/sync", "{not json");
        Assert.Equal(HttpStatusCode.BadRequest, badJson);

        var (badTime, _) = await ctx.PostRawAsync(client, "/alerts/sync", "{\"acked\":[{\"alertId\":\"x\",\"ackedAt\":\"not-a-date\"}]}");
        Assert.Equal(HttpStatusCode.BadRequest, badTime);

        var (badAckBody, _) = await ctx.PostRawAsync(client, "/alerts/x/ack", "{not json");
        Assert.Equal(HttpStatusCode.BadRequest, badAckBody);
    }

    // ———————————————————————— §8 访问码 / 令牌不进日志 ————————————————————————

    [Fact]
    public async Task 访问码与令牌不出现在日志_且只在已鉴权快照与WS快照中出现()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();

        using var client = ctx.NewClient(token);
        var snapshot = await ctx.GetJsonAsync(client, "/snapshot");
        Assert.Equal(BambuCode, snapshot.RootElement.GetProperty("accessCodes").GetProperty(BambuId).GetString());

        // WebSocket 首帧快照也带访问码
        var ws = await ctx.ConnectWsAsync(token);
        using var _ = ws;
        var wsSnapshot = await SyncTestContext.ReceiveTypeAsync(ws, "snapshot");
        Assert.Contains(BambuCode, wsSnapshot);

        // device.state / alert.raised / alert.acked 帧都不带访问码
        ctx.Monitor.RaiseStatus(new PrinterStatus
        {
            DeviceId = BambuId,
            Online = true,
            State = JobState.Printing,
            ProgressPercent = 10,
            Timestamp = DateTimeOffset.UtcNow,
        });
        var stateFrame = await SyncTestContext.ReceiveTypeAsync(ws, "device.state");
        Assert.DoesNotContain(BambuCode, stateFrame, StringComparison.Ordinal);

        var alertId = ctx.Host.RegisterAlert(SyncAlertKind.Failed, BambuId, "打印失败", "书房 P1S · 喷嘴堵头", DateTimeOffset.UtcNow);
        var raisedFrame = await SyncTestContext.ReceiveTypeAsync(ws, "alert.raised");
        Assert.DoesNotContain(BambuCode, raisedFrame, StringComparison.Ordinal);

        ctx.Host.AcknowledgeByPc(alertId);
        await SyncTestContext.ReceiveTypeAsync(ws, "alert.acked");

        // 日志：不含访问码、不含令牌；非拓竹的凭证也不应出现在日志
        var logs = ctx.LogText;
        Assert.DoesNotContain(BambuCode, logs, StringComparison.Ordinal);
        Assert.DoesNotContain(token, logs, StringComparison.Ordinal);
        Assert.DoesNotContain("CREALITY-SECRET", logs, StringComparison.Ordinal);
    }

    [Fact]
    public async Task 读取访问码异常_消息含访问码也不进日志_快照仍200且省略该访问码()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);

        ctx.Credentials.ThrowForDeviceId = BambuId;
        ctx.Credentials.ThrowException = new InvalidOperationException($"DPAPI 失败，明文={BambuCode}");

        using var response = await client.GetAsync("/snapshot");
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        var body = await response.Content.ReadAsStringAsync();
        using var doc = JsonDocument.Parse(body);
        Assert.Empty(doc.RootElement.GetProperty("accessCodes").EnumerateObject());
        Assert.DoesNotContain(BambuCode, body, StringComparison.Ordinal);
        Assert.DoesNotContain("DPAPI 失败", body, StringComparison.Ordinal);

        var logs = ctx.LogText;
        Assert.DoesNotContain(BambuCode, logs, StringComparison.Ordinal);
        Assert.DoesNotContain(token, logs, StringComparison.Ordinal);
        Assert.Contains("读取设备访问码失败", logs);
    }

    [Fact]
    public async Task 未知路径与错误方法_返回JSON错误()
    {
        await using var ctx = await SyncTestContext.StartAsync(setupMonitor: SeedDevices, setupCredentials: SeedCredentials);
        ctx.Prompt.Decision = PairingDecision.Allow;
        var token = await ctx.PairAsync();
        using var client = ctx.NewClient(token);

        using (var r = await client.GetAsync("/nope"))
        {
            Assert.Equal(HttpStatusCode.NotFound, r.StatusCode);
            Assert.Equal("not_found", JsonDocument.Parse(await r.Content.ReadAsStringAsync()).RootElement.GetProperty("error").GetString());
        }

        using (var r = await client.GetAsync("/pair"))
        {
            Assert.Equal(HttpStatusCode.MethodNotAllowed, r.StatusCode);
        }

        using (var r = await client.PostAsync("/snapshot", new StringContent("{}", System.Text.Encoding.UTF8, "application/json")))
        {
            Assert.Equal(HttpStatusCode.MethodNotAllowed, r.StatusCode);
        }

        using (var r = await client.GetAsync("/ws"))
        {
            Assert.Equal(HttpStatusCode.BadRequest, r.StatusCode);
        }
    }
}
