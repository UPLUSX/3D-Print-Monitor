// BambuStudio.conf 里 access_code 段的解析测试。样本里的访问码全是假的。
using PrintMonitor.Discovery;
using Xunit;

namespace PrintMonitor.Discovery.Tests;

public class BambuStudioConfigParserTests
{
    private const string Sample = @"{
    ""C12"": {
        ""bed_leveling"": ""on""
    },
    ""access_code"": {
        ""01P00A000000001"": ""00000001"",
        ""01P00A000000002"": ""00000002"",
        ""0300AA000000001"": ""00000003"",
        ""03900D000000001"": ""00000004"",
        ""03919D000000001"": ""00000005""
    },
    ""ams_filament_ids"": {
        ""01P00A000000001"": ""GFG99,GFG99,""
    },
    ""app"": {
        ""language"": ""zh_CN""
    },
    ""user_access_code"": {
        ""01P00A000000001"": ""99999999""
    }
}
# MD5 checksum 0123456789ABCDEF0123456789ABCDEF
";

    [Fact]
    public void 解析access_code段_序列号与访问码对应正确()
    {
        var codes = BambuStudioConfigParser.Parse(Sample);

        Assert.Equal(5, codes.Count);
        Assert.Equal("00000001", codes["01P00A000000001"]);
        Assert.Equal("00000002", codes["01P00A000000002"]);
        Assert.Equal("00000003", codes["0300AA000000001"]);
        Assert.Equal("00000004", codes["03900D000000001"]);
        Assert.Equal("00000005", codes["03919D000000001"]);
    }

    [Fact]
    public void 不会误命中user_access_code段()
    {
        var codes = BambuStudioConfigParser.Parse(Sample);
        Assert.DoesNotContain("99999999", codes.Values);
    }

    [Fact]
    public void 没有access_code段时返回空字典()
    {
        var codes = BambuStudioConfigParser.Parse(@"{ ""app"": { ""language"": ""zh_CN"" } }");
        Assert.Empty(codes);
    }

    [Theory]
    [InlineData("")]
    [InlineData("   ")]
    [InlineData("not json at all")]
    [InlineData("\"access_code\": \"oops\"")]
    public void 异常输入不抛异常并返回空字典(string text)
    {
        Assert.Empty(BambuStudioConfigParser.Parse(text));
        Assert.Empty(BambuStudioConfigParser.Parse(null));
    }

    [Fact]
    public void 序列号键大小写不敏感()
    {
        var codes = BambuStudioConfigParser.Parse(Sample);
        Assert.Equal("00000003", codes["0300aa000000001"]);
    }

    [Fact]
    public async Task 文件不存在返回空字典且不抛异常()
    {
        var path = Path.Combine(Path.GetTempPath(), $"pm-no-such-{Guid.NewGuid():N}.conf");
        var codes = await BambuStudioConfigParser.ReadAsync(path);
        Assert.Empty(codes);
    }

    [Fact]
    public async Task 读取真实格式文件()
    {
        var path = Path.Combine(Path.GetTempPath(), $"pm-{Guid.NewGuid():N}.conf");
        try
        {
            await File.WriteAllTextAsync(path, Sample);
            var codes = await BambuStudioConfigParser.ReadAsync(path);
            Assert.Equal(5, codes.Count);
            Assert.Equal("00000005", codes["03919D000000001"]);
        }
        finally
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
    }

    [Fact]
    public async Task 路径为目录时不抛异常()
    {
        var codes = await BambuStudioConfigParser.ReadAsync(Path.GetTempPath());
        Assert.Empty(codes);
    }

    [Fact]
    public void 默认路径位于AppData下()
    {
        Assert.EndsWith(Path.Combine("BambuStudio", "BambuStudio.conf"), BambuStudioConfigParser.DefaultPath);
    }
}
