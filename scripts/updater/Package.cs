using System;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

internal sealed class Package
{
    public string version;
    public string FileName;
    public Version Number;
    public string Digest;
    public string Jar { get { return "stowling-" + version + ".jar"; } }

    public static Package Read(string path, bool incoming)
    {
        using (var file = File.Open(path, FileMode.Open, FileAccess.Read, FileShare.Read))
        using (var jar = new ZipArchive(file, ZipArchiveMode.Read, true))
        {
            var manifest = jar.GetEntry("fabric.mod.json");
            Package mod = null;
            if (manifest != null && manifest.Length < 1048576)
            {
                using (var reader = new StreamReader(manifest.Open()))
                {
                    // Avoid binding arbitrary metadata to updater state.
                    var json = new JavaScriptSerializer().Deserialize<Metadata>(reader.ReadToEnd());
                    if (json != null && json.id == "stowling")
                        mod = new Package { version = json.version };
                }
            }
            if (mod == null)
            {
                if (!incoming) return null;
                throw new InvalidDataException("不是 Stowling 游戏包，请移走 " + Path.GetFileName(path));
            }
            var match = Regex.Match(mod.version ?? "", @"^(\d+\.\d+\.\d+)-alpha\.(\d+)$");
            if (!match.Success || !Version.TryParse(match.Groups[1].Value + "." + match.Groups[2].Value, out mod.Number))
                throw new InvalidDataException("无法比较版本，请检查 " + Path.GetFileName(path));
            if (incoming)
            {
                if (jar.GetEntry("dev/stowling/Stowling.class") == null ||
                    jar.GetEntry("dev/stowling/client/StowlingClient.class") == null)
                    throw new InvalidDataException("缺少游戏入口，请重新复制完整的 Stowling。");
                CheckContents(file, jar);
            }
            mod.FileName = path;
            mod.Digest = Game.Hash(file);
            return mod;
        }
    }

    public sealed class Metadata
    {
        public string id { get; set; }
        public string version { get; set; }
    }

    // Framework ZipArchive does not verify CRCs. Gradle emits ordinary non-ZIP64 jars.
    static readonly uint[] Table = Enumerable.Range(0, 256).Select(i => {
        uint x = (uint)i;
        for (int j = 0; j < 8; j++) x = (x >> 1) ^ ((x & 1) != 0 ? 0xedb88320u : 0);
        return x;
    }).ToArray();

    static void CheckContents(Stream file, ZipArchive jar)
    {
        var bad = new InvalidDataException("文件不完整或已损坏，请重新复制 Mod。");
        var reader = new BinaryReader(file);
        file.Position = file.Length - 22;
        if (reader.ReadUInt32() != 0x06054b50) throw bad;
        file.Position = file.Length - 6;
        long next = reader.ReadUInt32();
        var buffer = new byte[65536];
        long total = 0;
        foreach (var entry in jar.Entries)
        {
            file.Position = next;
            if (reader.ReadUInt32() != 0x02014b50) throw bad;
            file.Position = next + 16;
            uint expected = reader.ReadUInt32();
            file.Position = next + 28;
            next += 46 + reader.ReadUInt16() + reader.ReadUInt16() + reader.ReadUInt16();
            uint crc = 0xffffffff;
            long length = 0;
            using (var data = entry.Open())
            {
                int count;
                while ((count = data.Read(buffer, 0, buffer.Length)) > 0)
                {
                    total += count;
                    if (total > 512L * 1024 * 1024) throw bad;
                    length += count;
                    for (int i = 0; i < count; i++) crc = Table[(crc ^ buffer[i]) & 255] ^ (crc >> 8);
                }
            }
            if (~crc != expected || length != entry.Length) throw bad;
        }
    }
}
