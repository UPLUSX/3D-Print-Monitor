using System;
using System.IO;

namespace PrintMonitor.Storage;

/// <summary>存储层公共约定：默认数据目录与原子写入。</summary>
public static class StorageDefaults
{
    /// <summary>默认数据目录：%APPDATA%\PrintMonitor\。</summary>
    public static string DefaultDirectory => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "PrintMonitor");

    /// <summary>取目录，传入为空时用默认目录，并确保目录存在。</summary>
    public static string EnsureDirectory(string? directory)
    {
        var dir = string.IsNullOrWhiteSpace(directory) ? DefaultDirectory : directory!;
        Directory.CreateDirectory(dir);
        return dir;
    }

    /// <summary>把损坏的文件改名成 xxx.bak（已存在则覆盖）。失败不抛异常。</summary>
    public static void BackupCorrupt(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Move(path, path + ".bak", overwrite: true);
            }
        }
        catch (Exception)
        {
            // 备份失败不影响主流程：调用方会返回空数据。
        }
    }

    /// <summary>
    /// 原子写入：先完整写入同目录下的临时文件并刷盘，再用 <see cref="File.Move(string,string,bool)"/> 覆盖目标。
    /// 中途崩溃时目标文件要么是旧内容、要么是新内容，不会出现半截文件。
    /// </summary>
    public static async Task WriteAllBytesAtomicAsync(string path, byte[] content, CancellationToken ct = default)
    {
        var dir = Path.GetDirectoryName(path);
        if (!string.IsNullOrEmpty(dir))
        {
            Directory.CreateDirectory(dir);
        }

        var tmp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            await using (var fs = new FileStream(
                             tmp,
                             FileMode.CreateNew,
                             FileAccess.Write,
                             FileShare.None,
                             bufferSize: 4096,
                             useAsync: true))
            {
                await fs.WriteAsync(content.AsMemory(), ct).ConfigureAwait(false);
                await fs.FlushAsync(ct).ConfigureAwait(false);
            }

            File.Move(tmp, path, overwrite: true);
        }
        catch
        {
            try
            {
                if (File.Exists(tmp))
                {
                    File.Delete(tmp);
                }
            }
            catch (Exception)
            {
                // 清理临时文件失败无所谓。
            }

            throw;
        }
    }

    /// <summary>原子写入文本（UTF-8，无 BOM）。</summary>
    public static Task WriteAllTextAtomicAsync(string path, string content, CancellationToken ct = default)
        => WriteAllBytesAtomicAsync(path, System.Text.Encoding.UTF8.GetBytes(content), ct);
}
