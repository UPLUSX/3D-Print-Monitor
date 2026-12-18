using PrintMonitor.App.Common;
using PrintMonitor.Contracts;

namespace PrintMonitor.App.Models;

/// <summary>添加设备对话框里的一行（一个被发现的设备）。</summary>
public sealed class DiscoveredRowViewModel : ObservableObject
{
    private bool _isSelected;
    private string _accessCode = string.Empty;

    public DiscoveredRowViewModel(DiscoveredDevice device, bool alreadyAdded)
    {
        Device = device;
        AlreadyAdded = alreadyAdded;
        _isSelected = false;
    }

    public DiscoveredDevice Device { get; }

    /// <summary>设备清单里已经有了，界面上要标记出来并禁止重复添加。</summary>
    public bool AlreadyAdded { get; }

    public string Ip => Device.Ip ?? "—";

    public string BrandText => DeviceRowViewModel.BrandText(Device.Brand);

    public string Model => Device.Model ?? "—";

    /// <summary>品牌 + 型号，界面上合并成一列。</summary>
    public string BrandModel => Device.Model is null
        ? BrandText
        : $"{BrandText} {Device.Model}";

    public string Serial => string.IsNullOrWhiteSpace(Device.Serial) ? "—" : Device.Serial!;

    public string Mac => string.IsNullOrWhiteSpace(Device.Mac) ? "—" : Device.Mac!;

    public string SourceText => Device.Source switch
    {
        "ssdp" => "SSDP",
        "portscan" => "端口扫描",
        "studio-config" => "切片软件配置",
        _ => Device.Source ?? "—",
    };

    /// <summary>是否需要访问码（目前只有拓竹需要）。</summary>
    public bool NeedsCredential
        => string.Equals(Device.Brand, Brands.Bambu, StringComparison.OrdinalIgnoreCase);

    /// <summary>拓竹访问码是否已经从 Bambu Studio 自动匹配到。</summary>
    public bool HasAutoCode { get; private set; }

    /// <summary>自动匹配到的访问码提示文字。</summary>
    public string AutoCodeHint => AlreadyAdded
        ? "已添加，留空表示不修改访问码"
        : (HasAutoCode ? "已从 Bambu Studio 匹配访问码" : "未找到访问码，请手动填写");

    public string AccessCode
    {
        get => _accessCode;
        set
        {
            if (Set(ref _accessCode, value))
            {
                Raise(nameof(CanConfirm));
            }
        }
    }

    /// <summary>是否允许勾选：已添加的设备也能勾选，用于更新 IP、型号和访问码。</summary>
    public bool CanSelect => true;

    /// <summary>确认时是否必须填访问码：新设备必须填，已添加的留空表示不改。</summary>
    public bool RequiresCredential => NeedsCredential && !AlreadyAdded;

    /// <summary>状态列文字。</summary>
    public string AddedText => AlreadyAdded ? "已添加" : "未添加";

    public bool IsSelected
    {
        get => _isSelected;
        set
        {
            if (Set(ref _isSelected, value))
            {
                Raise(nameof(CanConfirm));
            }
        }
    }

    /// <summary>需要凭证但没填访问码时不允许确认。</summary>
    public bool CanConfirm => !RequiresCredential || !string.IsNullOrWhiteSpace(AccessCode);

    public void SetAutoAccessCode(string code)
    {
        _accessCode = code;
        HasAutoCode = true;
        Raise(nameof(AccessCode));
        Raise(nameof(HasAutoCode));
        Raise(nameof(AutoCodeHint));
        Raise(nameof(CanConfirm));
    }
}
