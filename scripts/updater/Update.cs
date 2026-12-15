using System;
using System.IO;
using System.Linq;

internal sealed class Update
{
    readonly Game game;
    readonly Action<string> status;
    public Update(Game game, Action<string> status)
    {
        this.game = game;
        this.status = status;
    }

    public static string[] Pending(string folder)
    {
        return Directory.GetFiles(folder, "*.jar")
            .Where(f => !f.EndsWith("-sources.jar", StringComparison.OrdinalIgnoreCase)
                && Path.GetExtension(f).Equals(".jar", StringComparison.OrdinalIgnoreCase))
            .OrderBy(f => f).ToArray();
    }

    Package Installed()
    {
        Package found = null;
        foreach (string path in Pending(game.Mods))
        {
            var mod = Package.Read(path, false);
            if (mod == null) continue;
            if (found != null) throw new IOException("发现多份 Stowling，请先在实例里只保留一份。");
            found = mod;
        }
        return found;
    }

    static void Verify(string path, string digest)
    {
        using (var input = File.OpenRead(path))
            if (Game.Hash(input) != digest) throw new IOException("文件已变化，请等复制完成后重试。");
    }

    public string Apply(string[] files)
    {
        status("正在检查更新包");
        var packages = files.Select(path => Package.Read(path, true)).OrderByDescending(p => p.Number).ToArray();
        var incoming = packages.First();
        if (packages.Any(p => p.Number == incoming.Number && p.Digest != incoming.Digest))
            throw new IOException("有两份内容不同的同版本更新包，请只留一份。");
        var old = Installed();
        if (old != null && incoming.Number <= old.Number)
            return "已安装 " + old.version + "，跳过相同或更早的版本";
        string dest = Path.Combine(game.Mods, incoming.Jar);
        if (File.Exists(dest) && (old == null || !Same(dest, old.FileName)))
            throw new IOException("目标文件名被其他 Mod 占用，已停止更新。");
        string work = Path.Combine(game.DirectoryPath, ".stowling-update");
        Directory.CreateDirectory(work);
        string stage = Path.Combine(work, Guid.NewGuid().ToString("N") + ".tmp");
        string backup = Path.Combine(work, "previous.jar");
        try
        {
            File.Copy(incoming.FileName, stage);
            File.SetAttributes(stage, FileAttributes.Normal);
            Verify(stage, incoming.Digest);
            game.CheckScript();
            status("正在等待游戏保存并退出");
            game.Close();
            game.EnsureStopped();
            var current = Installed();
            if (old == null ? current != null : current == null ||
                !Same(old.FileName, current.FileName) || current.Digest != old.Digest)
                throw new IOException("实例中的 Mod 已变化，请确认后重试。");

            status("正在安装 " + incoming.version);
            // Replace in one filesystem operation. A crash before renaming still leaves one valid jar.
            string installed = old == null ? dest : old.FileName;
            if (old != null) File.Replace(stage, installed, backup);
            else File.Move(stage, installed);
            try
            {
                if (!Same(installed, dest)) { File.Move(installed, dest); installed = dest; }
                status("正在重启 " + game.Version);
                game.Launch();
            }
            catch (Exception failure)
            {
                try
                {
                    game.EnsureStopped();
                    Verify(installed, incoming.Digest);
                    if (old == null) File.Move(installed, stage);
                    else
                    {
                        Verify(backup, old.Digest);
                        File.Replace(backup, installed, null);
                        if (!Same(installed, old.FileName)) File.Move(installed, old.FileName);
                    }
                }
                catch (Exception rollback)
                {
                    throw new IOException(failure.Message + " 未能安全回退，请检查实例和备份。" + rollback.Message);
                }
                throw new IOException(failure.Message + " 已恢复更新前的文件，修正后点「重试」。");
            }
            try { Consume(packages, incoming); }
            catch (IOException) { return "已启动 " + incoming.version + "，待更新文件有变化，已保留"; }
            catch (UnauthorizedAccessException) { return "已启动 " + incoming.version + "，请手动移走待更新文件"; }
            return "已启动 " + incoming.version + "，正在等待下一版";
        }
        finally { if (File.Exists(stage)) File.Delete(stage); }
    }

    internal static void Consume(Package[] packages, Package incoming)
    {
        bool removed = false;
        try
        {
            // Never remove a replacement deposited while the game was restarting.
            foreach (var p in packages.Where(p => p.Digest == incoming.Digest))
            {
                Verify(p.FileName, p.Digest);
                File.Delete(p.FileName);
                removed = true;
            }
        }
        finally
        {
            if (removed) Inbox.Refresh(Path.GetDirectoryName(incoming.FileName));
        }
    }

    static bool Same(string a, string b)
    {
        return string.Equals(a, b, StringComparison.OrdinalIgnoreCase);
    }
}
