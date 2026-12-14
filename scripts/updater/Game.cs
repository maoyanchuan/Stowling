using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Management;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

// Only the script path and its fingerprint are saved. Never log launch arguments.
internal sealed class Game
{
    public readonly string Script, Fingerprint, DirectoryPath, Version;
    public string Mods { get { return Path.Combine(DirectoryPath, "mods"); } }
    const string Client = "net.fabricmc.loader.impl.launch.knot.KnotClient";

    public static string Hash(Stream file)
    {
        file.Position = 0;
        using (var sha = SHA256.Create())
            return BitConverter.ToString(sha.ComputeHash(file)).Replace("-", "");
    }

    static string Argument(string line, string name, bool powershell)
    {
        var pattern = powershell
            ? @"(?:^|\s)'--" + name + @"'\s+'((?:[^']|'')*)'"
            : @"(?:^|\s)""?--" + name + @"""?(?:\s+|=)(?:""([^""]+)""|([^\s""]+))";
        var matches = Regex.Matches(line, pattern);
        if (matches.Count != 1) return "";
        var groups = matches[0].Groups;
        return powershell ? groups[1].Value.Replace("''", "'") :
            groups[1].Success ? groups[1].Value : groups[2].Value;
    }

    public Game(string script)
    {
        Script = Path.GetFullPath(script);
        bool ps = Script.EndsWith(".ps1", StringComparison.OrdinalIgnoreCase);
        if (!ps && !Script.EndsWith(".bat", StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("请选 HMCL 为该实例生成的启动脚本。");
        using (var input = File.OpenRead(Script))
        {
            Fingerprint = Hash(input);
            input.Position = 0;
            string[] lines;
            using (var reader = new StreamReader(input, ps ? Encoding.UTF8 : Encoding.Default, true))
                lines = reader.ReadToEnd().Split('\n').Where(s => s.Contains(Client) && s.Contains("--gameDir")).ToArray();
            if (lines.Length != 1) throw new InvalidDataException("无法识别 Fabric 实例，请重新生成 HMCL 启动脚本。");
            if (!ps && lines[0].Length > 8191)
                throw new InvalidDataException("此实例的启动命令超出批处理长度限制，请在 HMCL 中选择 PowerShell 格式（.ps1）重新生成。");
            var dir = Argument(lines[0], "gameDir", ps);
            Version = Argument(lines[0], "version", ps);
            if (!Regex.IsMatch(dir, @"^[a-zA-Z]:[\\/]") || Version.Length == 0)
                throw new InvalidDataException("启动脚本缺少实例名称或本地游戏目录。");
            DirectoryPath = Path.GetFullPath(dir).TrimEnd('\\');
            if (DirectoryPath.Length <= 2) throw new InvalidDataException("请使用独立的游戏目录。");
            if (!Directory.Exists(Mods))
                throw new DirectoryNotFoundException("找不到该实例的 mods 文件夹，请先用 HMCL 启动一次游戏。");
        }
    }

    public void CheckScript()
    {
        using (var file = File.OpenRead(Script))
            if (Hash(file) != Fingerprint)
                throw new IOException("启动脚本有变动，请重新选择并确认。");
    }

    // A different version sharing this directory can still have the same jar open.
    public Process Find()
    {
        int pid = 0;
        using (var query = new ManagementObjectSearcher(
            "SELECT ProcessId,CommandLine FROM Win32_Process WHERE Name='javaw.exe' OR Name='java.exe'"))
        using (var rows = query.Get())
        {
            foreach (ManagementObject row in rows)
            {
                string line = row["CommandLine"] as string;
                if (string.IsNullOrEmpty(line))
                    throw new IOException("有 Java 进程无法识别，请确保游戏与工具都以普通用户运行。");
                string dir = Argument(line, "gameDir", false);
                if (dir.Length == 0)
                {
                    if (line.Contains(Client)) throw new IOException("无法确认 Fabric 游戏目录，已停止更新。");
                    continue;
                }
                if (!string.Equals(Path.GetFullPath(dir).TrimEnd('\\'), DirectoryPath, StringComparison.OrdinalIgnoreCase))
                    continue;
                if (pid != 0 || !line.Contains(Client) || Argument(line, "version", false) != Version)
                    throw new IOException("有其他游戏使用同一目录，请先关闭共用该目录的实例。");
                pid = Convert.ToInt32(row["ProcessId"]);
            }
        }
        if (pid == 0) return null;
        try { return Process.GetProcessById(pid); }
        catch (ArgumentException) { return null; }
    }

    public void Close()
    {
        using (var process = Find())
        {
            if (process == null) return;
            if (process.HasExited) return;
            if (!process.CloseMainWindow() || !process.WaitForExit(120000))
                throw new IOException("游戏未正常退出，旧版未动。请手动退出后点「重试」。");
        }
    }

    public void EnsureStopped()
    {
        using (var process = Find())
            if (process != null) throw new IOException("游戏仍在运行，已暂停更新。");
    }

    public void Launch()
    {
        CheckScript();
        EnsureStopped();
        bool ps = Script.EndsWith(".ps1", StringComparison.OrdinalIgnoreCase);
        var system = Environment.SystemDirectory;
        var start = new ProcessStartInfo {
            FileName = Path.Combine(system, ps ? @"WindowsPowerShell\v1.0\powershell.exe" : "cmd.exe"),
            Arguments = ps ? "-NoProfile -NonInteractive -File \"" + Script + "\"" :
                "/d /v:off /s /c \"\"%STOWLING_LAUNCH%\" <nul\"",
            WorkingDirectory = Path.GetDirectoryName(Script),
            UseShellExecute = false, CreateNoWindow = true
        };
        start.EnvironmentVariables["STOWLING_LAUNCH"] = Script;
        using (var host = Process.Start(start))
        {
            var timer = Stopwatch.StartNew();
            while (timer.Elapsed.TotalSeconds < 120)
            {
                Thread.Sleep(1500);
                using (var game = Find())
                {
                    if (game != null)
                    {
                        if (game.WaitForExit(15000)) throw new IOException("游戏启动后立即退出。");
                        return;
                    }
                }
                if (host.HasExited) break;
            }
            throw new IOException("未检测到该实例启动，请用 HMCL 检查登录状态并重新生成启动脚本。");
        }
    }
}
