using System.IO;
using System.Text;

namespace BnbLauncher.Services;

/// <summary>
/// 共用的容错文件/目录操作：安全删除（含清只读属性）、原子落盘、目录替换。
/// 统一收口各个服务里重复的尽力而为清理逻辑。
/// </summary>
public static class FileOps
{
    public static readonly Encoding Utf8NoBom = new UTF8Encoding(encoderShouldEmitUTF8Identifier: false);

    public static void TryDeleteFile(string path)
    {
        try
        {
            if (!File.Exists(path)) return;
            ClearReadOnly(path);
            File.Delete(path);
        }
        catch
        {
            // 文件被占用时留到下次清理
        }
    }

    public static void TryDeleteDirectory(string path, bool clearReadOnly = false)
    {
        if (!Directory.Exists(path)) return;

        if (clearReadOnly)
        {
            try
            {
                foreach (var file in Directory.EnumerateFiles(path, "*", SearchOption.AllDirectories))
                {
                    try { ClearReadOnly(file); } catch { }
                }
            }
            catch
            {
                // 扫不动就交给下面的删除尽力而为
            }
        }

        try
        {
            Directory.Delete(path, recursive: true);
        }
        catch
        {
            // 目录被占用时留到下次清理
        }
    }

    public static void ClearReadOnly(string path)
    {
        var attrs = File.GetAttributes(path);
        if ((attrs & FileAttributes.ReadOnly) != 0)
        {
            File.SetAttributes(path, attrs & ~FileAttributes.ReadOnly);
        }
    }

    /// <summary>把 src 目录替换到 dest（dest 已存在时先删）。</summary>
    public static void ReplaceDirectory(string src, string dest)
    {
        if (Directory.Exists(dest))
        {
            Directory.Delete(dest, recursive: true);
        }

        Directory.CreateDirectory(Path.GetDirectoryName(dest)!);
        Directory.Move(src, dest);
    }

    /// <summary>先写临时文件再覆盖目标，避免中途崩溃留下半截文件内容。</summary>
    public static void WriteAllTextAtomic(string path, string content, Encoding? encoding = null)
    {
        var dir = Path.GetDirectoryName(path);
        if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);

        var temp = path + ".tmp-" + Guid.NewGuid().ToString("N")[..6];
        try
        {
            File.WriteAllText(temp, content, encoding ?? Utf8NoBom);
            File.Move(temp, path, overwrite: true);
        }
        catch
        {
            TryDeleteFile(temp);
            throw;
        }
    }
}
