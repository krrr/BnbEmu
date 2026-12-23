using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;
using System.Text.RegularExpressions;
using BnbLauncher.Models;

namespace BnbLauncher.Services;

/// <summary>一次构建判定的结果：这次到底编没编、为什么、花了多久。</summary>
public sealed record BuildOutcome(bool Compiled, string Reason, TimeSpan Elapsed);

/// <summary>
/// 服务端编译：只在必要时调用 Maven，编译成功后在 runtime\build 里留下凭证，
/// 之后启动直接走 java -cp（见 ServerRunner），不再让 Maven 参与运行时。
///
/// 判定原则是「宁可多编一次，绝不跑旧代码」：任何一项对不上就重编，
/// 而编译失败、被中途杀掉时不会留下凭证，所以下一次启动一定会重来。
/// </summary>
public static class ServerBuild
{
    private static readonly TimeSpan BuildTimeout = TimeSpan.FromMinutes(10);

    /// <summary>一次构建判定的内部结论：是否要编、原因、是否必须全量清理、是否需要重算 classpath。</summary>
    private readonly record struct BuildDecision(bool Needed, string Reason, bool Clean, bool ResolveClasspath);

    // ── 判定 ────────────────────────────────────────────────────────────

    /// <summary>编译产物是否可以直接用；不能则给出人能看懂的原因。</summary>
    public static bool NeedsBuild(JdkInfo jdk, out string reason)
    {
        var decision = EvaluateBuild(jdk);
        reason = decision.Reason;
        return decision.Needed;
    }

    private static BuildDecision EvaluateBuild(JdkInfo jdk)
    {
        // 便宜的检查放前面：产物缺失、无凭证、pom/仓库/JDK 变动或 class 数量对不上时，
        // 必须全量清理（同时删 target\classes 与 target\kotlin-ic），避免增量缓存与输出目录失步。
        if (!Directory.Exists(AppPaths.ServerClassesDir))
            return new BuildDecision(true, "compiled classes are missing", Clean: true, ResolveClasspath: true);

        if (!File.Exists(AppPaths.ServerMainClassFile))
            return new BuildDecision(true, "main class was not compiled", Clean: true, ResolveClasspath: true);

        var stamp = ReadStamp();
        if (stamp is null)
            return new BuildDecision(true, "no build record", Clean: true, ResolveClasspath: true);

        if (!string.Equals(stamp.PomHash, HashFile(AppPaths.PomFile), StringComparison.OrdinalIgnoreCase))
            return new BuildDecision(true, "pom.xml changed", Clean: true, ResolveClasspath: true);

        // 用户 .m2 与 runtime\m2repo 之间切换后，server-cp.txt 里每一条依赖路径都换成了另一份仓库的 jar，
        // 旧快照要么指向过期版本、要么指向已经不存在的文件，必须重编。
        if (!string.Equals(stamp.MavenRepo, AppPaths.MavenRepoDir, StringComparison.OrdinalIgnoreCase))
        {
            var reason = stamp.MavenRepo is null
                ? "maven repo was not recorded"
                : "maven repo changed";
            return new BuildDecision(true, reason, Clean: true, ResolveClasspath: true);
        }

        if (!string.Equals(stamp.JdkVersion, jdk.Version, StringComparison.OrdinalIgnoreCase))
            return new BuildDecision(true, $"JDK changed ({stamp.JdkVersion} -> {jdk.Version})", Clean: true, ResolveClasspath: true);

        var classCount = CountClasses();
        if (classCount != stamp.ClassCount)
            return new BuildDecision(true, $"compiled output incomplete ({classCount}/{stamp.ClassCount} classes)", Clean: true, ResolveClasspath: true);

        var head = GitSource.TryReadHead();
        if (head is null)
            return new BuildDecision(true, "git HEAD is unreadable", Clean: true, ResolveClasspath: true);

        // 到这里为止，产物、凭证、pom、仓库、JDK 都一致，后续仅因源码或 classpath 快照触发的构建可走增量。
        var needClasspath = !File.Exists(AppPaths.ServerClasspathFile) || FirstMissingDependency() is not null;

        if (!string.Equals(stamp.Sha, head.Sha, StringComparison.OrdinalIgnoreCase))
            return new BuildDecision(true, $"source updated ({Short(stamp.Sha)} -> {head.ShortSha})", Clean: false, ResolveClasspath: needClasspath);

        var work = GitSource.ReadWorkTree();
        if (!string.Equals(stamp.WorkTreeHash, work.Fingerprint, StringComparison.OrdinalIgnoreCase))
            return new BuildDecision(true, work.Dirty ? "local source modifications" : "working tree changed", Clean: false, ResolveClasspath: needClasspath);

        if (!File.Exists(AppPaths.ServerClasspathFile))
            return new BuildDecision(true, "no classpath snapshot", Clean: false, ResolveClasspath: true);

        var missing = FirstMissingDependency();
        if (missing is not null)
            return new BuildDecision(true, "dependency missing: " + Path.GetFileName(missing), Clean: false, ResolveClasspath: true);

        return new BuildDecision(false, $"sources unchanged ({head.ShortSha}, {(work.Dirty ? "local edits built" : "clean")})", Clean: false, ResolveClasspath: false);
    }

    /// <summary>判定 + 按需编译。force 用于界面上的「重新编译」（全量清理后重编）。</summary>
    public static async Task<BuildOutcome> EnsureAsync(JdkInfo jdk, MavenInfo maven, Action<string> log,
        bool force, CancellationToken ct)
    {
        if (force)
        {
            return await BuildAsync(jdk, maven, "rebuild requested", log, ct, clean: true, resolveClasspath: true);
        }

        var decision = await Task.Run(() => EvaluateBuild(jdk), ct);
        if (!decision.Needed) return new BuildOutcome(false, decision.Reason, TimeSpan.Zero);

        return await BuildAsync(jdk, maven, decision.Reason, log, ct, decision.Clean, decision.ResolveClasspath);
    }

    // ── 编译 ────────────────────────────────────────────────────────────

    public static async Task<BuildOutcome> BuildAsync(JdkInfo jdk, MavenInfo maven, string reason,
        Action<string> log, CancellationToken ct, bool clean = true, bool resolveClasspath = true)
    {
        var sw = Stopwatch.StartNew();
        await Task.Run(() => ResetArtifacts(clean, log), ct);
        log(clean
            ? "Build mode: full clean compile"
            : "Build mode: incremental compile (keeping target\\classes and target\\kotlin-ic)");
        log(AppPaths.UseUserMavenRepo
            ? $"Maven repo: {AppPaths.MavenRepoDir} (user .m2 detected)"
            : $"Maven repo: {AppPaths.MavenRepoDir} (no .m2, using bundled)");

        // 依赖从哪下，是「慢 20 秒」和「慢 2 秒」的差别，值得单独一行
        if (MavenSettings.Describe() is { } mirror) log(mirror);

        await RunMavenAsync(jdk, maven, "compile", log, "compile", ct);

        // 兜底保护：若增量编译因缓存异常未产出主类，自动清空 target\classes 和 target\kotlin-ic 并重试全量编译
        if (!clean && !File.Exists(AppPaths.ServerMainClassFile))
        {
            log($"Incremental compile finished without {AppPaths.ServerMainClass}; clearing target\\classes and target\\kotlin-ic for a full compile…");
            await Task.Run(() => ResetArtifacts(clean: true, log), ct);
            await RunMavenAsync(jdk, maven, "compile", log, "full compile", ct);
        }

        if (resolveClasspath)
        {
            var classpathGoals = "dependency:build-classpath -DincludeScope=runtime" +
                                 " -Dmdep.outputFile=\"" + AppPaths.ServerClasspathFile + "\"";
            await RunMavenAsync(jdk, maven, classpathGoals, log, "resolve dependencies", ct);
        }
        else
        {
            log("Skipping dependency resolution (pom.xml and Maven repo unchanged)");
        }

        await Task.Run(() =>
        {
            Validate();
            WriteStamp(jdk);
        }, ct);
        return new BuildOutcome(true, reason, sw.Elapsed);
    }

    /// <summary>
    /// 准备构建产物：无论全量还是增量，都先删凭证。
    /// 中途崩溃或取消时留在磁盘上的状态必须是「没有凭证」（下次必然退回全量清理重编），
    /// 而不是「有凭证 + 半成品」。
    ///
    /// 全量重建（clean = true）时必须**同时**删除 target\classes 与 target\kotlin-ic：
    /// 开启 kotlin.compiler.incremental 后，增量状态保存在 target\kotlin-ic\compile，
    /// 若只删 target\classes 而不删缓存，Kotlin 增量编译器会认为源码无变更而跳过编译，
    /// 留下空壳 classes 目录并导致后续编译一直报 MainKt 缺失。
    /// </summary>
    private static void ResetArtifacts(bool clean, Action<string> log)
    {
        FileOps.TryDeleteFile(AppPaths.BuildStampFile);

        if (!clean) return;

        DeleteBuildDirectory(AppPaths.ServerClassesDir, log);
        DeleteBuildDirectory(AppPaths.ServerKotlinIcDir, log);
    }

    private static void DeleteBuildDirectory(string dir, Action<string> log)
    {
        if (!Directory.Exists(dir)) return;

        log($"Clearing {dir}");
        try
        {
            Directory.Delete(dir, recursive: true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            throw new InvalidOperationException(
                $"Cannot clear {dir} — stop the running server (or the IDE run) and try again.", ex);
        }
    }

    /// <summary>
    /// 跑一次 mvn。默认先试离线（省掉仓库元数据检查），只有失败原因确实是「离线」时才联网重试，
    /// 否则编译错误会被白跑两遍。
    /// </summary>
    private static async Task RunMavenAsync(JdkInfo jdk, MavenInfo maven, string goals,
        Action<string> log, string phase, CancellationToken ct)
    {
        var comspec = Environment.GetEnvironmentVariable("COMSPEC") ?? "cmd.exe";
        var env = BuildMvnEnvironment(jdk, maven);
        var lines = new List<string>();

        void OnLine(string line)
        {
            lock (lines)
            {
                lines.Add(line);
                if (lines.Count > 500) lines.RemoveAt(0);
            }

            log(line);
        }

        log($"{phase}: mvn -o {goals}");
        var code = await ProcessUtil.RunStreamingAsync(comspec, BuildMvnArguments(maven, "-o " + goals),
            AppPaths.SourceDir, env, OnLine, BuildTimeout, ct);

        if (code != 0 && LooksOffline(lines))
        {
            log("offline build failed (missing artifacts), retrying with network access…");
            lock (lines) lines.Clear();
            code = await ProcessUtil.RunStreamingAsync(comspec, BuildMvnArguments(maven, goals),
                AppPaths.SourceDir, env, OnLine, BuildTimeout, ct);
        }

        if (code != 0)
        {
            string tail;
            lock (lines) tail = string.Join(Environment.NewLine, lines.TakeLast(12));
            throw new InvalidOperationException($"Maven {phase} failed (exit {code}).{Environment.NewLine}{tail}");
        }
    }

    private static bool LooksOffline(List<string> lines)
    {
        lock (lines)
        {
            return lines.Any(l =>
                l.Contains("offline", StringComparison.OrdinalIgnoreCase)
                || l.Contains("Cannot access", StringComparison.OrdinalIgnoreCase)
                || l.Contains("has not been downloaded", StringComparison.OrdinalIgnoreCase));
        }
    }

    /// <summary>编译完的最后一道关：产物真的能拿来启动。</summary>
    private static void Validate()
    {
        if (!File.Exists(AppPaths.ServerMainClassFile))
            throw new InvalidOperationException(
                $"Build finished but {AppPaths.ServerMainClass} is missing — check the Maven output above.");

        if (!File.Exists(AppPaths.ServerClasspathFile))
            throw new InvalidOperationException("Build finished but the classpath snapshot is missing.");

        var classpath = File.ReadAllText(AppPaths.ServerClasspathFile).Trim();
        if (classpath.Length == 0)
            throw new InvalidOperationException("Build finished but the classpath snapshot is empty.");

        var missing = FirstMissingDependency();
        if (missing is not null)
            throw new InvalidOperationException($"Resolved dependency is not on disk: {missing}");
    }

    // ── 凭证 ────────────────────────────────────────────────────────────

    public static BuildStamp? ReadStamp()
    {
        if (!File.Exists(AppPaths.BuildStampFile)) return null;

        var stamp = JsonStore.Load(AppPaths.BuildStampFile, () => new BuildStamp());
        return string.IsNullOrEmpty(stamp.Sha) ? null : stamp;
    }

    private static void WriteStamp(JdkInfo jdk)
    {
        var work = GitSource.ReadWorkTree();
        var stamp = new BuildStamp
        {
            Sha = GitSource.TryReadHead()?.Sha,
            Dirty = work.Dirty,
            WorkTreeHash = work.Fingerprint,
            PomHash = HashFile(AppPaths.PomFile),
            MavenRepo = AppPaths.MavenRepoDir,
            JdkVersion = jdk.Version,
            KotlinVersion = ReadKotlinVersion(),
            ClassCount = CountClasses(),
            BuiltAt = DateTime.Now.ToString("O"),
        };

        Directory.CreateDirectory(AppPaths.BuildDir);
        JsonStore.SaveStrict(AppPaths.BuildStampFile, stamp);
    }

    // ── 运行时用的 classpath ────────────────────────────────────────────

    /// <summary>target\classes + 依赖 jar，直接喂给 java -cp。</summary>
    public static string ClasspathArgument()
    {
        var deps = File.Exists(AppPaths.ServerClasspathFile)
            ? File.ReadAllText(AppPaths.ServerClasspathFile).Trim()
            : "";
        return deps.Length == 0 ? AppPaths.ServerClassesDir : AppPaths.ServerClassesDir + ";" + deps;
    }

    // ── mvn 的命令行（SelfTest 的探针也用这套，保证自检和真实编译一致）────────

    /// <summary>
    /// cmd 的 /s /c 引号规则：整条命令再包一层引号，mvn 路径单独包引号
    /// （路径里可能有空格）。最终形如：/d /s /c ""C:\...\mvn.cmd" "-Dmaven.repo.local=C:\..." "-s" "C:\...\maven-settings.xml" compile"
    /// </summary>
    public static string BuildMvnArguments(MavenInfo maven, string goals)
        => "/d /s /c \"" + "\"" + maven.MvnCmd + "\" " + MavenRepoArgument + SettingsArgument + " " + goals + "\"";

    /// <summary>
    /// 依赖走国内镜像时追加的 -s（见 MavenSettings）。-s 与路径必须各自包引号：
    /// cmd /s /c 只剥最外层那一对，内层引号原样交给 mvn.cmd，再由 java 的 argv 解析器去掉。
    /// </summary>
    private static string SettingsArgument
        => MavenSettings.ActivePath is { } path ? " \"-s\" \"" + path + "\"" : "";

    /// <summary>
    /// 本地仓库必须钉死在命令行上：不传时 mvn 一律用 %USERPROFILE%\.m2\repository，
    /// AppPaths 里「有 .m2 才用用户仓库」的判定就白做了（没 .m2 的机器还会被写一份用户目录）。
    /// 整段带引号是因为用户名/路径常有空格；cmd /s /c 会把引号原样交给 mvn.cmd，
    /// 再由 java 的 argv 解析器去掉，最终 mvn 收到的是 -Dmaven.repo.local=C:\...\repository。
    /// </summary>
    public static string MavenRepoArgument => "\"-Dmaven.repo.local=" + AppPaths.MavenRepoDir + "\"";

    public static Dictionary<string, string> BuildMvnEnvironment(JdkInfo jdk, MavenInfo maven)
    {
        var path = Environment.GetEnvironmentVariable("PATH") ?? "";
        return new Dictionary<string, string>
        {
            ["PATH"] = jdk.Home + "\\bin;" + maven.Home + "\\bin;" + path,
            ["JAVA_HOME"] = jdk.Home,
            // 只影响编译进程；服务端的堆由 ServerRunner 自己的 -Xmx 决定
            ["MAVEN_OPTS"] = "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Xmx1024m",
            ["MAVEN_SKIP_RC"] = "true",
        };
    }

    // ── 小工具 ──────────────────────────────────────────────────────────

    private static int CountClasses()
    {
        try
        {
            return Directory.Exists(AppPaths.ServerClassesDir)
                ? Directory.EnumerateFiles(AppPaths.ServerClassesDir, "*.class", SearchOption.AllDirectories).Count()
                : 0;
        }
        catch
        {
            return 0;
        }
    }

    private static string? FirstMissingDependency()
    {
        try
        {
            if (!File.Exists(AppPaths.ServerClasspathFile)) return "missing";
            var raw = File.ReadAllText(AppPaths.ServerClasspathFile).Trim();
            if (raw.Length == 0) return "empty";

            foreach (var entry in raw.Split(';', StringSplitOptions.RemoveEmptyEntries))
            {
                var path = entry.Trim().Trim('"');
                if (path.Length == 0) continue;
                if (!File.Exists(path)) return path;
            }

            return null;
        }
        catch
        {
            return null; // 读不出来就当没缺失，后面启动失败会有更明确的报错
        }
    }

    private static string HashFile(string path)
    {
        try
        {
            if (!File.Exists(path)) return "";
            using var stream = File.OpenRead(path);
            var hash = SHA256.HashData(stream);
            return Convert.ToHexString(hash)[..16].ToLowerInvariant();
        }
        catch
        {
            return "";
        }
    }

    private static string? ReadKotlinVersion()
    {
        try
        {
            var text = File.ReadAllText(AppPaths.PomFile);
            var match = Regex.Match(text, @"<kotlin\.version>([^<]+)</kotlin\.version>");
            return match.Success ? match.Groups[1].Value.Trim() : null;
        }
        catch
        {
            return null;
        }
    }

    private static string Short(string? sha)
        => string.IsNullOrEmpty(sha) ? "?" : sha.Length > 7 ? sha[..7] : sha;
}
