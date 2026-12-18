using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using PrintMonitor.Contracts;
using PrintMonitor.Sync;

namespace PrintMonitor.Sync.Tests;

/// <summary>测试用临时目录，Dispose 时删除。</summary>
public sealed class TempDirectory : IDisposable
{
    public TempDirectory()
    {
        Path = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "pm-sync-tests", Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(Path);
    }

    public string Path { get; }

    public void Dispose()
    {
        try
        {
            if (Directory.Exists(Path))
            {
                Directory.Delete(Path, recursive: true);
            }
        }
        catch (Exception)
        {
            // 测试清理失败不影响结果。
        }
    }
}

/// <summary>可编程的配对确认（不弹窗）。</summary>
public sealed class FakePairingPrompt : IPairingPrompt
{
    public PairingDecision Decision { get; set; } = PairingDecision.Allow;

    /// <summary>true 时模拟用户始终不操作：一直等到取消（PairingService 的 60 秒超时）。</summary>
    public bool WaitForCancellation { get; set; }

    public TimeSpan Delay { get; set; } = TimeSpan.Zero;

    public int CallCount;

    public PairingRequest? LastRequest;

    public async Task<PairingDecision> ConfirmAsync(PairingRequest request, CancellationToken ct)
    {
        Interlocked.Increment(ref CallCount);
        LastRequest = request;

        if (WaitForCancellation)
        {
            try
            {
                await Task.Delay(Timeout.InfiniteTimeSpan, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return PairingDecision.Timeout;
            }

            return PairingDecision.Timeout;
        }

        if (Delay > TimeSpan.Zero)
        {
            try
            {
                await Task.Delay(Delay, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return PairingDecision.Timeout;
            }
        }

        return Decision;
    }
}

/// <summary>内存版监控服务：可手动设置设备清单与触发状态事件。</summary>
public sealed class FakeMonitor : IMonitorService
{
    private readonly object _gate = new();
    private readonly List<Device> _devices = new();

    public IReadOnlyList<Device> Devices
    {
        get
        {
            lock (_gate)
            {
                return _devices.ToArray();
            }
        }
    }

    public event EventHandler<PrinterStatus>? StatusUpdated;

    public event EventHandler<PrinterEvent>? EventRaised;

    public event EventHandler<string>? Diagnostic;

    public void SetDevices(params Device[] devices)
    {
        lock (_gate)
        {
            _devices.Clear();
            _devices.AddRange(devices);
        }
    }

    public void AddDevice(Device device)
    {
        lock (_gate)
        {
            _devices.RemoveAll(d => string.Equals(d.Id, device.Id, StringComparison.OrdinalIgnoreCase));
            _devices.Add(device);
        }
    }

    public void RemoveDevice(string deviceId)
    {
        lock (_gate)
        {
            _devices.RemoveAll(d => string.Equals(d.Id, deviceId, StringComparison.OrdinalIgnoreCase));
        }
    }

    public void RaiseStatus(PrinterStatus status) => StatusUpdated?.Invoke(this, status);

    public void RaiseEvent(PrinterEvent printerEvent) => EventRaised?.Invoke(this, printerEvent);

    public void RaiseDiagnostic(string message) => Diagnostic?.Invoke(this, message);

    public Task StartAsync(CancellationToken ct = default) => Task.CompletedTask;

    public Task StopAsync() => Task.CompletedTask;

    public Task AddOrUpdateDeviceAsync(Device device, string? secret = null, CancellationToken ct = default)
    {
        AddDevice(device);
        return Task.CompletedTask;
    }

    public Task RemoveDeviceAsync(string deviceId, CancellationToken ct = default)
    {
        RemoveDevice(deviceId);
        return Task.CompletedTask;
    }

    public Task<PrinterStatus?> TestDeviceAsync(Device device, string? secret, TimeSpan timeout, CancellationToken ct = default)
        => Task.FromResult<PrinterStatus?>(null);

    public Task ReloadAsync(CancellationToken ct = default) => Task.CompletedTask;

    public ValueTask DisposeAsync() => ValueTask.CompletedTask;
}

/// <summary>内存版凭证存储：可对指定设备模拟读取抛异常（异常消息里故意带访问码，验证不会进日志/响应）。</summary>
public sealed class FakeCredentialStore : ICredentialStore
{
    private readonly Dictionary<string, string?> _secrets = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _gate = new();

    public string? ThrowForDeviceId { get; set; }

    public Exception? ThrowException { get; set; }

    public void Seed(string deviceId, string? secret)
    {
        lock (_gate)
        {
            _secrets[deviceId] = secret;
        }
    }

    public Task<string?> GetAsync(string deviceId, CancellationToken ct = default)
    {
        if (ThrowForDeviceId is not null
            && string.Equals(ThrowForDeviceId, deviceId, StringComparison.OrdinalIgnoreCase)
            && ThrowException is not null)
        {
            throw ThrowException;
        }

        lock (_gate)
        {
            return Task.FromResult(_secrets.TryGetValue(deviceId, out var value) ? value : null);
        }
    }

    public Task SetAsync(string deviceId, string? secret, CancellationToken ct = default)
    {
        lock (_gate)
        {
            _secrets[deviceId] = secret;
        }

        return Task.CompletedTask;
    }

    public Task DeleteAsync(string deviceId, CancellationToken ct = default)
    {
        lock (_gate)
        {
            _secrets.Remove(deviceId);
        }

        return Task.CompletedTask;
    }
}

/// <summary>
/// 启动一个完整 LanSyncHost（绑定 127.0.0.1 + 随机端口 + 临时数据目录），提供 HTTP/WS 测试辅助。
/// 生产模式不允许回环；测试用 AllowLoopback=true 才能从本机访问 127.0.0.1。
/// </summary>
public sealed class SyncTestContext : IAsyncDisposable
{
    private readonly List<string> _logs = new();
    private readonly List<HttpClient> _clients = new();
    private bool _disposed;

    private SyncTestContext(
        TempDirectory dataDir,
        FakeMonitor monitor,
        FakeCredentialStore credentials,
        FakePairingPrompt prompt,
        int port,
        bool allowLoopback,
        TimeSpan? pairingTimeout,
        TimeSpan? authTimeout,
        TimeSpan? heartbeatTimeout)
    {
        DataDir = dataDir;
        Monitor = monitor;
        Credentials = credentials;
        Prompt = prompt;
        Options = new LanSyncOptions
        {
            Port = port,
            DataDirectory = dataDir.Path,
            PcName = "测试电脑",
            PairingTimeout = pairingTimeout ?? TimeSpan.FromSeconds(10),
            AuthTimeout = authTimeout ?? TimeSpan.FromSeconds(2),
            HeartbeatTimeout = heartbeatTimeout ?? TimeSpan.FromSeconds(10),
            BindAddresses = new[] { IPAddress.Loopback },
            AllowLoopback = allowLoopback,
            Log = message =>
            {
                lock (_logs)
                {
                    _logs.Add(message);
                }
            },
        };
        Host = new LanSyncHost(Options, monitor, credentials, prompt);
    }

    public LanSyncOptions Options { get; }

    public FakeMonitor Monitor { get; }

    public FakeCredentialStore Credentials { get; }

    public FakePairingPrompt Prompt { get; }

    public TempDirectory DataDir { get; }

    public LanSyncHost Host { get; }

    public string BaseUrl => $"http://127.0.0.1:{Host.Port}";

    public string WsUrl => $"ws://127.0.0.1:{Host.Port}/ws";

    public IReadOnlyList<string> Logs
    {
        get
        {
            lock (_logs)
            {
                return _logs.ToArray();
            }
        }
    }

    public string LogText
    {
        get
        {
            lock (_logs)
            {
                return string.Join("\n", _logs);
            }
        }
    }

    public static async Task<SyncTestContext> StartAsync(
        bool allowLoopback = true,
        TimeSpan? pairingTimeout = null,
        TimeSpan? authTimeout = null,
        TimeSpan? heartbeatTimeout = null,
        Action<FakeMonitor>? setupMonitor = null,
        Action<FakeCredentialStore>? setupCredentials = null,
        bool start = true)
    {
        var dataDir = new TempDirectory();
        var monitor = new FakeMonitor();
        setupMonitor?.Invoke(monitor);
        var credentials = new FakeCredentialStore();
        setupCredentials?.Invoke(credentials);
        var prompt = new FakePairingPrompt();

        // 回环被拒绝的测试需要固定端口（AllowLoopback=false 时宿主不接受 Port=0）。
        var port = allowLoopback ? 0 : GetFreePort();

        var ctx = new SyncTestContext(
            dataDir, monitor, credentials, prompt, port, allowLoopback, pairingTimeout, authTimeout, heartbeatTimeout);

        if (start)
        {
            var ok = await ctx.Host.StartAsync().ConfigureAwait(false);
            if (!ok)
            {
                throw new InvalidOperationException($"测试宿主启动失败：{ctx.Host.LastError}");
            }
        }

        return ctx;
    }

    private static int GetFreePort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        listener.Stop();
        return port;
    }

    public HttpClient NewClient(string? token = null)
    {
        var client = new HttpClient
        {
            BaseAddress = new Uri(BaseUrl),
            Timeout = TimeSpan.FromSeconds(15),
        };

        if (token is not null)
        {
            client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", token);
        }

        _clients.Add(client);
        return client;
    }

    /// <summary>POST /pair 并返回状态码 + 原始响应体。</summary>
    public async Task<(HttpStatusCode Status, string Body)> PairRawAsync(
        string deviceName = "Pixel 8",
        string deviceId = "7f3c0000-0000-4000-8000-000000000001",
        string appVersion = "1.0.0")
    {
        using var client = new HttpClient { BaseAddress = new Uri(BaseUrl), Timeout = TimeSpan.FromSeconds(30) };
        using var content = new StringContent(
            JsonSerializer.Serialize(new { deviceName, deviceId, appVersion }, SyncJson.Options),
            Encoding.UTF8,
            "application/json");
        using var response = await client.PostAsync("/pair", content).ConfigureAwait(false);
        return (response.StatusCode, await response.Content.ReadAsStringAsync().ConfigureAwait(false));
    }

    public async Task<string> PairAsync(
        string deviceName = "Pixel 8",
        string deviceId = "7f3c0000-0000-4000-8000-000000000001",
        string appVersion = "1.0.0")
    {
        var (status, body) = await PairRawAsync(deviceName, deviceId, appVersion).ConfigureAwait(false);
        Assert.Equal(HttpStatusCode.OK, status);
        using var doc = JsonDocument.Parse(body);
        return doc.RootElement.GetProperty("token").GetString()!;
    }

    public async Task<JsonDocument> GetJsonAsync(HttpClient client, string path, HttpStatusCode expected = HttpStatusCode.OK)
    {
        using var response = await client.GetAsync(path).ConfigureAwait(false);
        var body = await response.Content.ReadAsStringAsync().ConfigureAwait(false);
        Assert.True(expected == response.StatusCode, $"GET {path} 期望 {(int)expected} 实际 {(int)response.StatusCode}：{body}");
        return JsonDocument.Parse(body);
    }

    public async Task<(HttpStatusCode Status, string Body)> PostRawAsync(HttpClient client, string path, string? json)
    {
        using var content = json is null
            ? new StringContent(string.Empty, Encoding.UTF8, "application/json")
            : new StringContent(json, Encoding.UTF8, "application/json");
        using var response = await client.PostAsync(path, content).ConfigureAwait(false);
        return (response.StatusCode, await response.Content.ReadAsStringAsync().ConfigureAwait(false));
    }

    public async Task<ClientWebSocket> ConnectWsAsync(string? token, bool sendAuth = true)
    {
        var ws = new ClientWebSocket();
        await ws.ConnectAsync(new Uri(WsUrl), CancellationToken.None).ConfigureAwait(false);
        if (sendAuth)
        {
            await SendTextAsync(ws, SyncJson.Serialize(new { type = "auth", token = token ?? string.Empty })).ConfigureAwait(false);
        }

        return ws;
    }

    public static async Task SendTextAsync(WebSocket ws, string text)
    {
        var bytes = Encoding.UTF8.GetBytes(text);
        await ws.SendAsync(bytes, WebSocketMessageType.Text, endOfMessage: true, CancellationToken.None).ConfigureAwait(false);
    }

    /// <summary>收到下一条文本帧；收到关闭帧返回 null 并记录关闭码。</summary>
    public static async Task<(string? Text, int? CloseCode, string? CloseDescription)> ReceiveAsync(WebSocket ws, int timeoutMs = 5000)
    {
        using var cts = new CancellationTokenSource(timeoutMs);
        var buffer = new byte[8192];
        using var ms = new MemoryStream();
        while (true)
        {
            WebSocketReceiveResult result;
            try
            {
                result = await ws.ReceiveAsync(buffer, cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                throw new TimeoutException($"等待 WebSocket 帧超时（{timeoutMs} ms）。");
            }

            if (result.MessageType == WebSocketMessageType.Close)
            {
                return (null, ws.CloseStatus is { } status ? (int)status : null, ws.CloseStatusDescription);
            }

            ms.Write(buffer, 0, result.Count);
            if (result.EndOfMessage)
            {
                return (Encoding.UTF8.GetString(ms.ToArray()), null, null);
            }
        }
    }

    /// <summary>读取到指定 type 的帧为止（中间帧丢弃）；返回该帧 JSON 文本。</summary>
    public static async Task<string> ReceiveTypeAsync(WebSocket ws, string expectedType, int timeoutMs = 5000)
    {
        var deadline = DateTime.UtcNow.AddMilliseconds(timeoutMs);
        while (true)
        {
            var remaining = (int)Math.Max(1, (deadline - DateTime.UtcNow).TotalMilliseconds);
            var (text, closeCode, closeDescription) = await ReceiveAsync(ws, remaining).ConfigureAwait(false);
            if (text is null)
            {
                throw new Xunit.Sdk.XunitException($"期望收到 {expectedType}，但连接已关闭（code={closeCode}，desc={closeDescription}）。");
            }

            using var doc = JsonDocument.Parse(text);
            if (doc.RootElement.TryGetProperty("type", out var type)
                && string.Equals(type.GetString(), expectedType, StringComparison.Ordinal))
            {
                return text;
            }
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        foreach (var client in _clients)
        {
            client.Dispose();
        }

        try
        {
            await Host.DisposeAsync().ConfigureAwait(false);
        }
        catch (Exception)
        {
            // 忽略。
        }

        DataDir.Dispose();
    }
}