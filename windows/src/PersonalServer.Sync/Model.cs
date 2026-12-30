using System.Buffers.Binary;
using System.Globalization;
using System.Text;
using PersonalServer.Protocol;

namespace PersonalServer.Sync;

/// <summary>How two histories of one file relate.</summary>
public enum Order { Equal, Before, After, Concurrent }

/// <summary>
/// A version vector: for every device that ever changed the file, how many changes it made. One vector is "after" another when it has seen
/// every change the other has; when each has changes the other has not seen they are concurrent, which is a conflict. Unlike timestamps this
/// does not depend on the devices' clocks being right. Text form: <c>id:count,id:count</c> sorted by id.
/// </summary>
public sealed class VersionVector : IEquatable<VersionVector>
{
    private readonly Dictionary<string, long> _c;
    public static readonly VersionVector Empty = new(new Dictionary<string, long>());
    private VersionVector(Dictionary<string, long> c) { _c = c; }

    public VersionVector Bump(string deviceId)
    {
        var d = new Dictionary<string, long>(_c) { [deviceId] = Count(deviceId) + 1 };
        return new VersionVector(d);
    }

    public VersionVector Merge(VersionVector o)
    {
        var d = new Dictionary<string, long>(_c);
        foreach (var (k, v) in o._c) d[k] = Math.Max(d.GetValueOrDefault(k), v);
        return new VersionVector(d);
    }

    public Order Compare(VersionVector o)
    {
        bool greater = false, less = false;
        foreach (var k in _c.Keys.Concat(o._c.Keys).Distinct())
        {
            long a = Count(k), b = o.Count(k);
            if (a > b) greater = true; else if (a < b) less = true;
        }
        return greater && less ? Order.Concurrent : greater ? Order.After : less ? Order.Before : Order.Equal;
    }

    public long Count(string deviceId) => _c.GetValueOrDefault(deviceId);
    public int Size => _c.Count;

    public string Encode() => string.Join(",", _c.OrderBy(kv => kv.Key, StringComparer.Ordinal).Select(kv => $"{kv.Key}:{kv.Value.ToString(CultureInfo.InvariantCulture)}"));

    public static VersionVector Decode(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return Empty;
        var m = new Dictionary<string, long>();
        foreach (var part in text.Split(','))
        {
            int i = part.LastIndexOf(':');
            if (i <= 0) throw new WireException("Bad version vector");
            if (!long.TryParse(part.AsSpan(i + 1), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) || n < 0) throw new WireException("Bad version vector");
            m[part[..i]] = n;
        }
        if (m.Count > 64) throw new WireException("Too many devices in a version vector");
        return new VersionVector(m);
    }

    public bool Equals(VersionVector? other) => other is not null && Compare(other) == Order.Equal;
    public override bool Equals(object? obj) => Equals(obj as VersionVector);
    public override int GetHashCode() => Encode().GetHashCode();
    public override string ToString() => $"VV({Encode()})";
}

/// <summary>
/// What is known about one path of Common Storage: content (size, mtime ms, SHA-256 hex), history (<see cref="Vv"/>), who last changed it
/// (<see cref="Author"/>, a display name used in conflict copies) and, for a deleted path, when. <see cref="SyncedWith"/> is local
/// bookkeeping (devices known to hold exactly this version) and is never sent.
/// </summary>
public sealed record CsEntry(string Path, bool IsDir, bool Deleted, long Size, long Mtime, string Hash, VersionVector Vv, string Author,
    long DeletedAt = 0L, IReadOnlySet<string>? SyncedWithSet = null)
{
    public IReadOnlySet<string> SyncedWith => SyncedWithSet ?? NoPeers;
    private static readonly IReadOnlySet<string> NoPeers = new HashSet<string>();

    public bool IsFile => !IsDir && !Deleted;
    public string Name => Path[(Path.LastIndexOf('/') + 1)..];
    public bool SameContentAs(CsEntry o) => IsDir == o.IsDir && Deleted == o.Deleted && (IsDir || Deleted || (Size == o.Size && Hash == o.Hash));
    public CsEntry WithSynced(IEnumerable<string> peers) => this with { SyncedWithSet = peers.ToHashSet() };

    // Records compare their SyncedWithSet by reference; equality of content is by the explicit helpers above.
    public bool Equals(CsEntry? o) => o is not null && Path == o.Path && IsDir == o.IsDir && Deleted == o.Deleted && Size == o.Size && Mtime == o.Mtime &&
        Hash == o.Hash && Vv.Equals(o.Vv) && Author == o.Author && DeletedAt == o.DeletedAt && SyncedWith.SetEquals(o.SyncedWith);
    public override int GetHashCode() => Path.GetHashCode();
}

/// <summary>Android's manifest codec: <c>int32 count(≤4000)</c> then per entry flags(1 dir, 2 deleted), int64 size/mtime/deletedAt, str16 path/hash/vv/author.</summary>
public static class CsCodec
{
    public const int MaxEntries = 4000;
    private static readonly UTF8Encoding Utf8 = new(false, false);

    public static int EncodedSize(CsEntry e) =>
        1 + 24 + 8 + Utf8.GetByteCount(e.Path) + Utf8.GetByteCount(e.Hash) + Utf8.GetByteCount(e.Vv.Encode()) + Utf8.GetByteCount(e.Author);

    public static byte[] Encode(IReadOnlyList<CsEntry> entries)
    {
        using var ms = new MemoryStream();
        Span<byte> b8 = stackalloc byte[8];
        BinaryPrimitives.WriteInt32BigEndian(b8, entries.Count); ms.Write(b8[..4]);
        foreach (var e in entries)
        {
            ms.WriteByte((byte)((e.IsDir ? 1 : 0) | (e.Deleted ? 2 : 0)));
            BinaryPrimitives.WriteInt64BigEndian(b8, e.Size); ms.Write(b8);
            BinaryPrimitives.WriteInt64BigEndian(b8, e.Mtime); ms.Write(b8);
            BinaryPrimitives.WriteInt64BigEndian(b8, e.DeletedAt); ms.Write(b8);
            WriteStr(ms, e.Path); WriteStr(ms, e.Hash); WriteStr(ms, e.Vv.Encode()); WriteStr(ms, e.Author);
        }
        return ms.ToArray();
    }

    public static List<CsEntry> Decode(byte[] bytes)
    {
        int pos = 0;
        ReadOnlySpan<byte> Take(int n)
        {
            if (n < 0 || bytes.Length - pos < n) throw new WireException("Truncated manifest");
            var s = bytes.AsSpan(pos, n); pos += n; return s;
        }
        string Str() => Utf8.GetString(Take(BinaryPrimitives.ReadUInt16BigEndian(Take(2))));
        int n = BinaryPrimitives.ReadInt32BigEndian(Take(4));
        if (n < 0 || n > MaxEntries) throw new WireException("Bad entry count");
        var list = new List<CsEntry>(n);
        for (int i = 0; i < n; i++)
        {
            int flags = Take(1)[0];
            long size = BinaryPrimitives.ReadInt64BigEndian(Take(8)), mtime = BinaryPrimitives.ReadInt64BigEndian(Take(8)), deletedAt = BinaryPrimitives.ReadInt64BigEndian(Take(8));
            var path = Str(); var hash = Str(); var vv = VersionVector.Decode(Str()); var author = Str();
            list.Add(new CsEntry(path, (flags & 1) != 0, (flags & 2) != 0, size, mtime, hash, vv, author, deletedAt));
        }
        return list;
    }

    private static void WriteStr(Stream s, string v)
    {
        var b = Utf8.GetBytes(v);
        if (b.Length > 65535) throw new WireException("String too long");
        Span<byte> h = stackalloc byte[2];
        BinaryPrimitives.WriteUInt16BigEndian(h, (ushort)b.Length);
        s.Write(h); s.Write(b);
    }
}

/// <summary>Where the entries live between runs. A crash leaves the previous complete state, never half of a new one.</summary>
public interface ICsMetaStore
{
    IReadOnlyList<CsEntry> Load();
    void Save(IReadOnlyCollection<CsEntry> entries);
}

public sealed class MemoryMetaStore : ICsMetaStore
{
    private List<CsEntry> _saved = new();
    public int Saves { get; private set; }
    public IReadOnlyList<CsEntry> Load() => _saved;
    public void Save(IReadOnlyCollection<CsEntry> entries) { _saved = entries.ToList(); Saves++; }
}

/// <summary>The Android text format (one tab-separated line per entry) written to a temporary name and renamed over the old file.</summary>
public sealed class FileMetaStore : ICsMetaStore
{
    private readonly string _file;
    public FileMetaStore(string file) { _file = file; }

    public IReadOnlyList<CsEntry> Load()
    {
        if (!File.Exists(_file)) return Array.Empty<CsEntry>();
        var list = new List<CsEntry>();
        foreach (var line in File.ReadAllLines(_file))
        {
            try
            {
                var p = line.Split('\t');
                if (p.Length < 11) continue;
                list.Add(new CsEntry(Encoding.UTF8.GetString(Crypto.UnB64(p[0])), p[1] == "1", p[2] == "1", long.Parse(p[3], CultureInfo.InvariantCulture),
                    long.Parse(p[4], CultureInfo.InvariantCulture), p[5], VersionVector.Decode(p[6]), Encoding.UTF8.GetString(Crypto.UnB64(p[7])),
                    long.Parse(p[8], CultureInfo.InvariantCulture), p[9].Split(',').Where(s => !string.IsNullOrWhiteSpace(s)).ToHashSet()));
            }
            catch (Exception) { /* a damaged line is skipped */ }
        }
        return list;
    }

    public void Save(IReadOnlyCollection<CsEntry> entries)
    {
        var dir = Path.GetDirectoryName(Path.GetFullPath(_file))!;
        Directory.CreateDirectory(dir);
        var tmp = _file + ".tmp";
        using (var w = new StreamWriter(tmp, false, new UTF8Encoding(false)))
        {
            foreach (var e in entries)
                w.WriteLine(string.Join("\t", Crypto.B64(Encoding.UTF8.GetBytes(e.Path)), e.IsDir ? "1" : "0", e.Deleted ? "1" : "0",
                    e.Size.ToString(CultureInfo.InvariantCulture), e.Mtime.ToString(CultureInfo.InvariantCulture), e.Hash, e.Vv.Encode(),
                    Crypto.B64(Encoding.UTF8.GetBytes(e.Author)), e.DeletedAt.ToString(CultureInfo.InvariantCulture), string.Join(",", e.SyncedWith), "."));
        }
        File.Move(tmp, _file, overwrite: true);
    }
}
