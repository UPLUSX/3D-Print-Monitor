using System;
using PrintMonitor.Adapters;
using PrintMonitor.Contracts;
using Xunit;

namespace PrintMonitor.Adapters.Tests;

public class ReadOnlyGuardTests
{
    [Fact]
    public void 允许_pushall()
    {
        ReadOnlyGuard.EnsureBambuPayload(ReadOnlyGuard.BambuPushAll);
    }

    [Fact]
    public void 允许_pushing_start()
    {
        ReadOnlyGuard.EnsureBambuPayload(ReadOnlyGuard.BambuPushingStart);
    }

    [Theory]
    [InlineData("""{"print":{"command":"pause"}}""")]
    [InlineData("""{"pushing":{"command":"pause"}}""")]
    [InlineData("""{"pushing":{"command":"stop","sequence_id":"0"}}""")]
    [InlineData("""{"system":{"command":"led","mode":"on"}}""")]
    [InlineData("""{"pushing":{"command":"pushall","version":1},"print":{"command":"stop"}}""")]
    [InlineData("""{"pushing":{"command":"pushall","sequence_id":"0","extra":"x"}}""")]
    [InlineData("不是 JSON")]
    public void 拒绝拓竹白名单以外的报文(string payload)
    {
        Assert.Throws<InvalidOperationException>(() => ReadOnlyGuard.EnsureBambuPayload(payload));
    }

    [Fact]
    public void 允许创想心跳与_ok()
    {
        ReadOnlyGuard.EnsureCrealityPayload(ReadOnlyGuard.CrealityHeartbeat(DateTimeOffset.Now));
        ReadOnlyGuard.EnsureCrealityPayload(ReadOnlyGuard.CrealityOk);
    }

    [Theory]
    [InlineData("""{"ModeCode":"pause","msg":"x"}""")]
    [InlineData("""{"ModeCode":"stop"}""")]
    [InlineData("""{"cmd":"gcode","data":"M104 S0"}""")]
    [InlineData("""{"ModeCode":"heart_beat","msg":"x","extra":1}""")]
    [InlineData("ok!")]
    public void 拒绝创想白名单以外的报文(string payload)
    {
        Assert.Throws<InvalidOperationException>(() => ReadOnlyGuard.EnsureCrealityPayload(payload));
    }

    [Fact]
    public void 允许_Moonraker_订阅()
    {
        ReadOnlyGuard.EnsureMoonrakerPayload(ReadOnlyGuard.MoonrakerSubscribe);
    }

    [Theory]
    [InlineData("""{"jsonrpc":"2.0","method":"printer.print.pause","params":{},"id":2}""")]
    [InlineData("""{"jsonrpc":"2.0","method":"printer.gcode.script","params":{"script":"M104 S0"},"id":2}""")]
    [InlineData("""{"jsonrpc":"2.0","method":"printer.objects.subscribe","params":{},"id":1,"extra":1}""")]
    public void 拒绝_Moonraker_白名单以外的报文(string payload)
    {
        Assert.Throws<InvalidOperationException>(() => ReadOnlyGuard.EnsureMoonrakerPayload(payload));
    }
}

public class AdapterFactoryTests
{
    private static Device Make(string brand) => new()
    {
        Id = "AA:BB:CC:DD:EE:FF",
        Brand = brand,
        Host = "192.168.88.10",
        Serial = "0300AA000000001",
    };

    [Fact]
    public void 按品牌创建对应适配器()
    {
        var factory = new AdapterFactory();

        Assert.IsType<Adapters.Bambu.BambuMqttAdapter>(factory.Create(Make(Brands.Bambu), "12345678"));
        Assert.IsType<Adapters.Creality.CrealityWsAdapter>(factory.Create(Make(Brands.Creality), null));
        Assert.IsType<Adapters.Snapmaker.MoonrakerAdapter>(factory.Create(Make(Brands.Snapmaker), null));
    }

    [Fact]
    public void 拓竹缺少访问码时抛异常()
    {
        var factory = new AdapterFactory();
        Assert.Throws<ArgumentException>(() => factory.Create(Make(Brands.Bambu), null));
    }

    [Fact]
    public void 未知品牌抛异常()
    {
        var factory = new AdapterFactory();
        Assert.Throws<NotSupportedException>(() => factory.Create(Make("prusa"), null));
    }
}
