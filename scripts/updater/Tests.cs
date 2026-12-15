using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Text;
using System.Threading;
using System.Windows.Forms;

internal static class Tests
{
    const string Client = "net.fabricmc.loader.impl.launch.knot.KnotClient";

    sealed class MockWindow : Form
    {
        protected override CreateParams CreateParams
        {
            get
            {
                var window = base.CreateParams;
                window.ExStyle = (window.ExStyle & ~0x40000) | 0x80;
                return window;
            }
        }
        protected override bool ShowWithoutActivation { get { return true; } }
    }

    static void Check(bool condition, string name)
    {
        if (!condition) throw new Exception("FAIL " + name);
        Console.WriteLine("OK " + name);
    }

    static void Reject(Action attempt, string name)
    {
        try { attempt(); }
        catch (Exception e)
        {
            if (!(e is IOException || e is InvalidDataException)) throw;
            Console.WriteLine("OK " + name);
            return;
        }
        throw new Exception("FAIL " + name);
    }

    static void Write(ZipArchive jar, string name, string text)
    {
        using (var writer = new StreamWriter(jar.CreateEntry(name, CompressionLevel.NoCompression).Open()))
            writer.Write(text);
    }

    static void OldJar(string path, string id)
    {
        using (var jar = ZipFile.Open(path, ZipArchiveMode.Create))
        {
            Write(jar, "fabric.mod.json", "{\"id\":\"" + id + "\",\"version\":\"0.1.0-alpha.9\"}");
            Write(jar, "dev/stowling/Stowling.class", "fake");
            Write(jar, "dev/stowling/client/StowlingClient.class", "fake");
        }
    }

    [STAThread]
    static int Main(string[] args)
    {
        if (args.Length != 0 && args[0] == Client)
        {
            var window = new MockWindow { Opacity = 0, Text = "Mock game" };
            var timeout = new System.Windows.Forms.Timer { Interval = 60000 };
            timeout.Tick += delegate { window.Close(); };
            timeout.Start();
            Application.Run(window);
            return 0;
        }
        var parent = Path.GetDirectoryName(Application.ExecutablePath);
        var root = Path.Combine(parent, "Stowling-Test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            CheckInbox(root);
            if (args[0] != "--inbox") Run(root, args[0]);
            return 0;
        }
        catch (Exception ex) { Console.Error.WriteLine(ex); return 1; }
        finally
        {
            if (Path.GetFileName(root).StartsWith("Stowling-Test-") && Path.GetDirectoryName(root) == parent)
                Directory.Delete(root, true);
        }
    }

    static void CheckInbox(string root)
    {
        string folder = Path.Combine(root, "待更新 Mod");
        string jar = Path.Combine(folder, "incoming.jar");
        using (var inbox = new Inbox(folder))
        {
            int copies = 0;
            Func<string[]> poll = () => inbox.Ready(() => copies++);
            Check(poll() == null && copies == 0, "empty inbox");
            string temp = jar + ".part";
            File.WriteAllText(temp, "first");
            File.Move(temp, jar);
            Check(SpinWait.SpinUntil(() => poll() == null && copies == 1, 3000), "rename wakes idle inbox");
            using (var writer = File.Open(jar, FileMode.Append, FileAccess.Write, FileShare.Read))
            {
                writer.WriteByte(1);
                writer.Flush();
                Check(poll() == null && copies == 2 && poll() == null && poll() == null, "growth resets wait");
                Reject(() => poll(), "writer still copying");
            }
            Check(poll().Single() == jar && poll() == null, "ready once after close");
            var installed = new Package { FileName = jar };
            using (var file = File.OpenRead(jar)) installed.Digest = Game.Hash(file);
            Update.Consume(new[] { installed }, installed);
            Check(Directory.GetFiles(folder).Length == 0, "consumed last jar and notified Explorer");
            File.WriteAllText(jar, "second update");
            Check(SpinWait.SpinUntil(() => poll() == null && copies == 3, 3000), "next drop after cleanup");
            Check(poll() == null && poll() == null && poll().Single() == jar, "next drop ready");
            Reject(() => Update.Consume(new[] { installed }, installed), "preserve replacement");
            inbox.Reset();
            Check(poll() == null && copies == 4, "retry existing package");
        }
        Directory.Delete(folder, true);
        Check(!Directory.Exists(folder), "folder released");
    }

    static void Run(string root, string builtJar)
    {
        string mods = Directory.CreateDirectory(Path.Combine(root, "测试 实例", "mods")).FullName;
        string dir = Path.GetDirectoryName(mods);
        string inbox = Directory.CreateDirectory(Path.Combine(root, "in")).FullName;
        string old = Path.Combine(mods, "renamed.jar");
        string other = Path.Combine(mods, "other.jar");
        OldJar(old, "stowling");
        OldJar(other, "other");
        string fake = Path.Combine(root, "javaw.exe");
        File.Copy(Application.ExecutablePath, fake);
        string flags = Client + " --gameDir \"" + dir + "\" --version \"测试 实例\"";
        string bat = Path.Combine(root, "test.bat");
        string ps = Path.Combine(root, "test.ps1");
        string command = "\"" + fake + "\" " + flags;
        File.WriteAllText(bat, "@echo off\r\n" + command + "\r\n", Encoding.Default);
        File.WriteAllText(ps, "& '" + fake + "' '" + Client + "' '--gameDir' '" + dir + "' '--version' '测试 实例'", Encoding.UTF8);
        var game = new Game(bat);
        Check(new Game(ps).DirectoryPath == dir && game.Version == "测试 实例", "HMCL bat and ps1 paths");
        string candidate = Path.Combine(inbox, "incoming.jar");
        File.Copy(builtJar, candidate);
        File.WriteAllText(Path.Combine(inbox, "skip-sources.jar"), "ignore");
        var package = Package.Read(candidate, true);
        Check(Update.Pending(inbox).Length == 1 && package.Number > Package.Read(old, false).Number, "real jar, numeric version, ignore sources");
        var update = new Update(new Game(ps), Console.WriteLine);
        Reject(() => update.Apply(new[] { other }), "foreign mod");
        string partial = Path.Combine(root, "partial.jar");
        File.WriteAllBytes(partial, File.ReadAllBytes(candidate).Take(5000).ToArray());
        Reject(() => update.Apply(new[] { partial }), "partial transfer");
        // Corrupt the first central-directory CRC without changing the file length.
        byte[] damaged = File.ReadAllBytes(old);
        damaged[BitConverter.ToInt32(damaged, damaged.Length - 6) + 16] ^= 1;
        File.WriteAllBytes(partial, damaged);
        Reject(() => Package.Read(partial, true), "CRC mismatch");
        File.AppendAllText(bat, "\r\n");
        Reject(() => game.CheckScript(), "modified launch script");
        File.WriteAllText(bat, "@echo off\r\n" + command + "\r\n", Encoding.Default);
        File.WriteAllText(Path.Combine(root, "fail.bat"), "@echo off\r\nexit /b 1\r\n" + command, Encoding.Default);
        var broken = new Update(new Game(Path.Combine(root, "fail.bat")), Console.WriteLine);
        Reject(() => broken.Apply(new[] { candidate }), "failed launch");
        Check(File.Exists(old) && File.Exists(candidate) && !File.Exists(Path.Combine(mods, package.Jar)), "rollback and keep input");
        var start = new ProcessStartInfo(fake, flags) { UseShellExecute = false, CreateNoWindow = true };
        using (var first = Process.Start(start))
        using (var second = Process.Start(new ProcessStartInfo(fake, flags.Replace(dir, root)) { UseShellExecute = false, CreateNoWindow = true }))
        {
            try
            {
                Thread.Sleep(1500);
                using (var match = game.Find()) Check(match != null && match.Id == first.Id, "only selected game");
                Console.WriteLine(update.Apply(Update.Pending(inbox)));
                using (var next = game.Find())
                {
                    Check(first.HasExited && !second.HasExited && next != null && next.Id != first.Id, "graceful close and restart, other instance untouched");
                    Check(File.Exists(Path.Combine(mods, package.Jar)) && !File.Exists(old) && File.Exists(other)
                        && File.Exists(Path.Combine(dir, ".stowling-update", "previous.jar")) && !File.Exists(candidate), "backup, replace and consume");
                    File.Copy(builtJar, candidate);
                    update.Apply(new[] { candidate });
                    Check(!next.HasExited, "same version does not restart");
                }
            }
            finally
            {
                try { game.Close(); }
                finally
                {
                    if (!second.HasExited) { second.CloseMainWindow(); second.WaitForExit(5000); }
                }
                Thread.Sleep(500);
            }
        }
    }
}
