using System;
using PrintMonitor.Adapters.Bambu;
using PrintMonitor.Adapters.Creality;
using PrintMonitor.Adapters.Snapmaker;
using PrintMonitor.Contracts;

namespace PrintMonitor.Adapters;

/// <summary>按品牌创建适配器。</summary>
public sealed class AdapterFactory : IAdapterFactory
{
    public IPrinterAdapter Create(Device device, string? secret)
    {
        if (device is null)
        {
            throw new ArgumentNullException(nameof(device));
        }

        var brand = device.Brand?.Trim().ToLowerInvariant();

        return brand switch
        {
            Brands.Bambu => new BambuMqttAdapter(device, secret ?? string.Empty),
            Brands.Creality => new CrealityWsAdapter(device),
            Brands.Snapmaker => new MoonrakerAdapter(device),
            _ => throw new NotSupportedException("不支持的品牌：" + device.Brand),
        };
    }
}
