using System.Globalization;
using System.Text.Json;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>§3 快照字段、时间格式、访问码范围与脱敏。</summary>
public class SnapshotBuilderTests
{
    private static readonly DateTimeOffset T0 = new(2026, 12, 15, 12, 0, 0, TimeSpan.Zero);
    private const string BambuId = "AA:BB:CC:DD:EE:FF";
    private const string CrealityId = "11:22:33:44:55:66";
    private const string BambuCode = "BAMBU-ACCESS-CODE-9f3a2b7c";

    private static Device BambuDevice() => new()
    {
        Id = BambuId,
        Brand = Brands.Bambu,
        DisplayName = "书房 P1S",
        Host = "192.168.1.50",
        Port = 8883,
        Serial = "01P00C123456789",
        Enabled = true,
    };

    private static Device CrealityDevice() => new()
    {
        Id = CrealityId,
        Brand = Brands.Creality,
        DisplayName = "车间 K2",
        Host = "192.168.1.60",
        Port = 9999,
        Serial = null,
        Enabled = false,
    };

    private static (SnapshotBuilder Builder, FakeMonitor Monitor, FakeCredentialStore Credentials, SyncAlertStore Alerts, LatestStatusCache Statuses)
        Create()
    {
        var monitor = new FakeMonitor();
        monitor.SetDevices(BambuDevice(), CrealityDevice());
        var credentials = new FakeCredentialStore();
        credentials.Seed(BambuId, BambuCode);
        credentials.Seed(CrealityId, "CREALITY-SECRET-SHOULD-NOT-LEAK");
        var alerts = new SyncAlertStore();
        var statuses = new LatestStatusCache();
        var builder = new SnapshotBuilder(monitor, credentials, alerts, statuses, () => T0);
        return (builder, monitor, credentials, alerts, statuses);
    }

    [Fact]
    public async Task 快照字段与协议一致_访问码只含拓竹()
    {
        var (builder, _, _, alerts, statuses) = Create();
        statuses.Set(new PrinterStatus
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
            Timestamp = T0.AddSeconds(-3),
        });
        var alertId = alerts.Register(BambuId, SyncAlertKind.Failed, "打印失败", "书房 P1S · 喷嘴堵头", T0.AddSeconds(-60));
        alerts.Register(CrealityId, SyncAlertKind.Offline, "设备离线", "车间 K2", T0.AddSeconds(-30)); // 未读，两条都在
        alerts.Acknowledge(alertId, "android", T0.AddSeconds(-10)); // 已读的不进快照

        var snapshot = await builder.BuildAsync();

        Assert.Equal(1, snapshot.ProtocolVersion);
        Assert.Equal(T0, snapshot.GeneratedAt);
        Assert.Equal(new[] { BambuId, CrealityId }, snapshot.Devices.Select(d => d.Id).ToArray());
        Assert.Equal(new[] { BambuId }, snapshot.AccessCodes.Keys.ToArray());
        Assert.Equal(BambuCode, snapshot.AccessCodes[BambuId]);
        Assert.DoesNotContain(CrealityId, snapshot.AccessCodes.Keys);
        Assert.Single(snapshot.Alerts);
        Assert.Equal(CrealityId, snapshot.Alerts[0].DeviceId);
        Assert.Equal("Offline", snapshot.Alerts[0].Kind);
        Assert.False(snapshot.Alerts[0].Acknowledged);
        Assert.Null(snapshot.Alerts[0].AcknowledgedBy);
        Assert.Null(snapshot.Alerts[0].AcknowledgedAt);
    }

    [Fact]
    public async Task DeviceDto_有状态时逐字段映射_空值保留为null()
    {
        var (builder, _, _, _, statuses) = Create();
        statuses.Set(new PrinterStatus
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
            Timestamp = T0.AddSeconds(-3),
        });

        var snapshot = await builder.BuildAsync();
        var dto = snapshot.Devices[0];
        Assert.Equal(BambuId, dto.Id);
        Assert.Equal("bambu", dto.Brand);
        Assert.Equal("书房 P1S", dto.DisplayName);
        Assert.Equal("192.168.1.50", dto.Host);
        Assert.Equal(8883, dto.Port);
        Assert.Equal("01P00C123456789", dto.Serial);
        Assert.True(dto.Enabled);
        Assert.Equal("Printing", dto.State);
        Assert.Equal(45.2, dto.ProgressPercent);
        Assert.Equal(30, dto.RemainingMinutes);
        Assert.Equal("benchy.3mf", dto.FileName);
        Assert.Equal(12, dto.Layer);
        Assert.Equal(200, dto.TotalLayers);
        Assert.Equal(240.1, dto.NozzleTemp);
        Assert.Equal(60.0, dto.BedTemp);
        Assert.Null(dto.ErrorCode);
        Assert.Equal(T0.AddSeconds(-3), dto.UpdatedAt);

        // 第二台：没收到过状态 → Unknown，其余状态字段 null，updatedAt = 快照时间
        var other = snapshot.Devices[1];
        Assert.Equal(CrealityId, other.Id);
        Assert.Equal("creality", other.Brand);
        Assert.Equal("车间 K2", other.DisplayName);
        Assert.Null(other.Serial);
        Assert.False(other.Enabled);
        Assert.Equal("Unknown", other.State);
        Assert.Null(other.ProgressPercent);
        Assert.Null(other.RemainingMinutes);
        Assert.Null(other.FileName);
        Assert.Null(other.Layer);
        Assert.Null(other.TotalLayers);
        Assert.Null(other.NozzleTemp);
        Assert.Null(other.BedTemp);
        Assert.Null(other.ErrorCode);
        Assert.Equal(T0, other.UpdatedAt);
    }

    [Theory]
    [InlineData(JobState.Unknown, "Unknown")]
    [InlineData(JobState.Idle, "Idle")]
    [InlineData(JobState.Preparing, "Preparing")]
    [InlineData(JobState.Printing, "Printing")]
    [InlineData(JobState.Paused, "Paused")]
    [InlineData(JobState.Finished, "Finished")]
    [InlineData(JobState.Failed, "Failed")]
    [InlineData(JobState.Cancelled, "Cancelled")]
    [InlineData(JobState.Offline, "Offline")]
    public void 状态枚举线上字符串与协议一致(JobState state, string expected)
    {
        Assert.Equal(expected, SyncProtocol.ToWire(state));
        var dto = SnapshotBuilder.BuildDeviceDto(
            new Device { Id = "AA:BB:CC:DD:EE:FF", Brand = Brands.Bambu },
            new PrinterStatus { DeviceId = "AA:BB:CC:DD:EE:FF", State = state, Timestamp = T0 },
            T0);
        Assert.Equal(expected, dto.State);
        // DisplayName 缺省时退回 Model，再退回 Id
        Assert.Equal("AA:BB:CC:DD:EE:FF", dto.DisplayName);
    }

    [Fact]
    public void 警报种类线上字符串与协议一致()
    {
        Assert.Equal("Offline", SyncProtocol.ToWire(SyncAlertKind.Offline));
        Assert.Equal("Failed", SyncProtocol.ToWire(SyncAlertKind.Failed));
        Assert.Equal("Cancelled", SyncProtocol.ToWire(SyncAlertKind.Cancelled));
        Assert.Equal("Recovered", SyncProtocol.ToWire(SyncAlertKind.Recovered));
    }

    [Fact]
    public async Task 读取访问码抛异常_快照仍成功且不泄漏异常消息_日志无访问码()
    {
        var logs = new List<string>();
        var monitor = new FakeMonitor();
        monitor.SetDevices(BambuDevice(), CrealityDevice());
        var credentials = new FakeCredentialStore();
        credentials.Seed(BambuId, BambuCode);
        credentials.Seed(CrealityId, "CREALITY-SECRET-SHOULD-NOT-LEAK");
        credentials.ThrowForDeviceId = BambuId;
        credentials.ThrowException = new InvalidOperationException($"DPAPI 解密失败，内容={BambuCode}");
        var builder2 = new SnapshotBuilder(
            monitor, credentials, new SyncAlertStore(), new LatestStatusCache(),
            () => T0, message => logs.Add(message));

        var snapshot = await builder2.BuildAsync();

        Assert.Empty(snapshot.AccessCodes); // 读取失败的设备被省略，但整体快照成功
        Assert.NotEmpty(logs);
        Assert.DoesNotContain(BambuCode, string.Join("\n", logs), StringComparison.Ordinal);
        Assert.DoesNotContain("CREALITY-SECRET", string.Join("\n", logs), StringComparison.Ordinal);
    }


    [Fact]
    public void JSON字段名严格按协议_时间为UTC到秒_空值不省略()
    {
        var snapshot = new SnapshotDto
        {
            GeneratedAt = new DateTimeOffset(2026, 12, 15, 20, 0, 0, TimeSpan.FromHours(8)),
            Devices = new[]
            {
                new DeviceDto
                {
                    Id = BambuId,
                    Brand = "bambu",
                    DisplayName = "书房 P1S",
                    Host = "192.168.1.50",
                    Port = 8883,
                    Serial = null,
                    Enabled = true,
                    State = "Idle",
                    ProgressPercent = null,
                    RemainingMinutes = null,
                    FileName = null,
                    Layer = null,
                    TotalLayers = null,
                    NozzleTemp = null,
                    BedTemp = null,
                    ErrorCode = null,
                    UpdatedAt = new DateTimeOffset(2026, 12, 15, 20, 0, 0, TimeSpan.FromHours(8)),
                },
            },
            AccessCodes = new Dictionary<string, string> { [BambuId] = BambuCode },
            Alerts = new[]
            {
                new AlertDto
                {
                    AlertId = "c1f0a9",
                    DeviceId = BambuId,
                    Kind = "Offline",
                    Title = "设备离线",
                    Detail = "书房 P1S · 连接超时",
                    CreatedAt = new DateTimeOffset(2026, 12, 15, 20, 0, 0, TimeSpan.FromHours(8)),
                    Acknowledged = false,
                    AcknowledgedBy = null,
                    AcknowledgedAt = null,
                },
            },
        };

        var json = SyncJson.Serialize(snapshot);
        using var doc = JsonDocument.Parse(json);
        var root = doc.RootElement;

        Assert.Equal(
            new[] { "protocolVersion", "generatedAt", "devices", "accessCodes", "alerts" },
            root.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal(1, root.GetProperty("protocolVersion").GetInt32());
        Assert.Equal("2026-12-15T12:00:00Z", root.GetProperty("generatedAt").GetString());

        var device = root.GetProperty("devices")[0];
        Assert.Equal(
            new[]
            {
                "id", "brand", "displayName", "host", "port", "serial", "enabled", "state",
                "progressPercent", "remainingMinutes", "fileName", "layer", "totalLayers",
                "nozzleTemp", "bedTemp", "errorCode", "updatedAt",
            },
            device.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal("2026-12-15T12:00:00Z", device.GetProperty("updatedAt").GetString());
        // 可为 null 的字段必须出现且为 null，而不是被省略
        Assert.Equal(JsonValueKind.Null, device.GetProperty("serial").ValueKind);
        Assert.Equal(JsonValueKind.Null, device.GetProperty("progressPercent").ValueKind);
        Assert.Equal(JsonValueKind.Null, device.GetProperty("errorCode").ValueKind);

        var alert = root.GetProperty("alerts")[0];
        Assert.Equal(
            new[]
            {
                "alertId", "deviceId", "kind", "title", "detail", "createdAt",
                "acknowledged", "acknowledgedBy", "acknowledgedAt",
            },
            alert.EnumerateObject().Select(p => p.Name).ToArray());
        Assert.Equal("2026-12-15T12:00:00Z", alert.GetProperty("createdAt").GetString());
        Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedBy").ValueKind);
        Assert.Equal(JsonValueKind.Null, alert.GetProperty("acknowledgedAt").ValueKind);
        Assert.False(alert.GetProperty("acknowledged").GetBoolean());

        // 中文不转义（UTF-8 直出）
        Assert.Contains("书房 P1S", json);
        Assert.Contains("设备离线", json);
    }

    [Fact]
    public void 时间解析兼容Z与偏移_输出统一UTC()
    {
        Assert.Equal("2026-12-15T12:00:00Z", SyncProtocol.FormatUtc(new DateTimeOffset(2026, 12, 15, 12, 0, 0, TimeSpan.Zero)));
        Assert.Equal("2026-12-15T12:00:00Z", SyncProtocol.FormatUtc(new DateTimeOffset(2026, 12, 15, 20, 0, 0, TimeSpan.FromHours(8))));

        Assert.Equal(new DateTimeOffset(2026, 12, 15, 12, 0, 0, TimeSpan.Zero), SyncProtocol.TryParseUtc("2026-12-15T12:00:00Z"));
        Assert.Equal(new DateTimeOffset(2026, 12, 15, 12, 0, 0, TimeSpan.Zero), SyncProtocol.TryParseUtc("2026-12-15T20:00:00+08:00"));
        Assert.Equal(new DateTimeOffset(2026, 12, 15, 12, 0, 0, TimeSpan.Zero), SyncProtocol.TryParseUtc("2026-12-15T12:00:00.000Z"));
        Assert.Null(SyncProtocol.TryParseUtc("2026-13-45T99:99:99Z"));
        Assert.Null(SyncProtocol.TryParseUtc("not-a-date"));
        Assert.Null(SyncProtocol.TryParseUtc(null));
    }
}
