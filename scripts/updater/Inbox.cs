using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;

// Only the UI timer scans files. Watcher callbacks just signal that a scan is due.
internal sealed class Inbox : IDisposable
{
    public readonly string Folder;
    readonly Stopwatch sinceScan = Stopwatch.StartNew();
    FileSystemWatcher watcher;
    int dirty = 1, reconnect;
    string previous, handled;
    int stable;
    bool waiting;

    public Inbox(string folder)
    {
        Folder = folder;
        Watch();
    }

    void Watch()
    {
        if (watcher != null) watcher.Dispose();
        Directory.CreateDirectory(Folder);
        watcher = new FileSystemWatcher(Folder, "*.jar") {
            NotifyFilter = NotifyFilters.FileName | NotifyFilters.Size | NotifyFilters.LastWrite
        };
        watcher.Created += Changed;
        watcher.Changed += Changed;
        watcher.Renamed += Changed;
        watcher.Deleted += Changed;
        watcher.Error += delegate {
            Interlocked.Exchange(ref reconnect, 1);
            Interlocked.Exchange(ref dirty, 1);
        };
        try { watcher.EnableRaisingEvents = true; }
        catch (IOException) { Interlocked.Exchange(ref reconnect, 1); }
    }

    void Changed(object sender, FileSystemEventArgs args)
    {
        Interlocked.Exchange(ref dirty, 1);
    }

    public void Reset()
    {
        previous = handled = null;
        waiting = false;
        Interlocked.Exchange(ref dirty, 1);
    }

    public string[] Ready(Action copying)
    {
        // Recover missed notifications (including deletion of the watched folder).
        bool fallback = sinceScan.Elapsed.TotalMinutes >= 1;
        if (Interlocked.Exchange(ref dirty, 0) == 0 && !waiting && !fallback) return null;
        sinceScan.Restart();
        if (Interlocked.Exchange(ref reconnect, 0) != 0 || !Directory.Exists(Folder)) Watch();
        waiting = true;
        var files = Update.Pending(Folder);
        string key = string.Join("|", files.Select(f => {
            var info = new FileInfo(f);
            return info.Name + ":" + info.Length + ":" + info.LastWriteTimeUtc.Ticks;
        }));
        if (files.Length == 0)
        {
            previous = handled = null;
            waiting = false;
            return null;
        }
        if (key == handled) { waiting = false; return null; }
        if (key != previous) { previous = key; stable = 0; copying(); return null; }
        if (++stable < 3) return null;
        foreach (var file in files)
            using (File.Open(file, FileMode.Open, FileAccess.Read, FileShare.Read)) { }
        handled = key;
        waiting = false;
        return files;
    }

    [DllImport("shell32.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    static extern void SHChangeNotify(int eventId, uint flags, string path, IntPtr unused);

    public static void Refresh(string folder)
    {
        const int updateDir = 0x1000;
        const uint pathW = 0x5;
        const uint flushNoWait = 0x2000;
        SHChangeNotify(updateDir, pathW | flushNoWait, folder, IntPtr.Zero);
    }

    public void Dispose() { watcher.Dispose(); }
}
