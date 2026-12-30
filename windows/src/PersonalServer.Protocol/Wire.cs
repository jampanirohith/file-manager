using System.Buffers.Binary;
using System.Globalization;
using System.Text;

namespace PersonalServer.Protocol;

/// <summary>A malformed, truncated or oversized message. The connection that produced it is closed.</summary>
public sealed class WireException : Exception
{
    public WireException(string message) : base(message) { }
}

/// <summary>
/// One message between two devices: a type byte, a request id, a few text fields and an optional binary body.
/// Identical in layout to the Android <c>Frame</c> (see docs/ANDROID_PROTOCOL_COMPATIBILITY.md §2).
/// </summary>
public sealed class Frame
{
    public int Type { get; }
    public int Id { get; }
    public IReadOnlyDictionary<string, string> Fields { get; }
    public byte[] Body { get; }

    public Frame(int type, int id = 0, IReadOnlyDictionary<string, string>? fields = null, byte[]? body = null)
    {
        Type = type; Id = id;
        Fields = fields ?? Wire.NoFields;
        Body = body ?? Wire.Empty;
    }

    public string? this[string key] => Fields.TryGetValue(key, out var v) ? v : null;

    /// <summary>Kotlin <c>toLongOrNull</c> semantics: optional sign, digits only.</summary>
    public long Long(string key, long fallback = -1L) =>
        Fields.TryGetValue(key, out var v) && long.TryParse(v, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : fallback;

    public Frame WithId(int id) => new(Type, id, Fields, Body);

    public override string ToString() => $"Frame(type={Type}, id={Id}, fields=[{string.Join(",", Fields.Keys)}], body={Body.Length}B)";
}

public static class Wire
{
    public static readonly byte[] Empty = Array.Empty<byte>();
    public static readonly IReadOnlyDictionary<string, string> NoFields = new Dictionary<string, string>();
    public const int MaxFields = 48;
    public const int MaxKey = 48;
    public const int MaxValue = 16 * 1024;
    public const int MaxBody = 1 << 20;

    private static readonly UTF8Encoding Utf8 = new(false, false);

    public static Dictionary<string, string> Fields(params (string Key, string Value)[] pairs)
    {
        var d = new Dictionary<string, string>(pairs.Length);
        foreach (var (k, v) in pairs) d[k] = v;
        return d;
    }

    public static byte[] Encode(Frame f)
    {
        if (f.Type is < 0 or > 255) throw new ArgumentOutOfRangeException(nameof(f), "type");
        if (f.Fields.Count > MaxFields) throw new WireException("Too many fields");
        if (f.Body.Length > MaxBody) throw new WireException("Body too large");
        using var ms = new MemoryStream(64 + f.Body.Length);
        Span<byte> b4 = stackalloc byte[4];
        ms.WriteByte((byte)f.Type);
        BinaryPrimitives.WriteInt32BigEndian(b4, f.Id); ms.Write(b4);
        BinaryPrimitives.WriteUInt16BigEndian(b4, (ushort)f.Fields.Count); ms.Write(b4[..2]);
        foreach (var (k, v) in f.Fields)
        {
            var kb = Utf8.GetBytes(k);
            var vb = Utf8.GetBytes(v);
            if (kb.Length == 0 || kb.Length > MaxKey) throw new WireException("Bad field name");
            if (vb.Length > MaxValue) throw new WireException("Field too large");
            ms.WriteByte((byte)kb.Length); ms.Write(kb);
            BinaryPrimitives.WriteUInt16BigEndian(b4, (ushort)vb.Length); ms.Write(b4[..2]); ms.Write(vb);
        }
        BinaryPrimitives.WriteInt32BigEndian(b4, f.Body.Length); ms.Write(b4);
        ms.Write(f.Body);
        return ms.ToArray();
    }

    public static Frame Decode(ReadOnlySpan<byte> bytes) => Decode(bytes.ToArray());

    public static Frame Decode(byte[] bytes)
    {
        int pos = 0;
        ReadOnlySpan<byte> Take(int n)
        {
            if (n < 0 || bytes.Length - pos < n) throw new WireException("Truncated message");
            var s = bytes.AsSpan(pos, n); pos += n; return s;
        }
        int type = Take(1)[0];
        int id = BinaryPrimitives.ReadInt32BigEndian(Take(4));
        int n = BinaryPrimitives.ReadUInt16BigEndian(Take(2));
        if (n > MaxFields) throw new WireException("Too many fields");
        var fields = new Dictionary<string, string>(n);
        for (int i = 0; i < n; i++)
        {
            int kl = Take(1)[0];
            if (kl == 0 || kl > MaxKey) throw new WireException("Bad field name");
            var k = Utf8.GetString(Take(kl));
            int vl = BinaryPrimitives.ReadUInt16BigEndian(Take(2));
            if (vl > MaxValue) throw new WireException("Field too large");
            var v = Utf8.GetString(Take(vl));
            if (!fields.TryAdd(k, v)) throw new WireException("Duplicate field");
        }
        int bl = BinaryPrimitives.ReadInt32BigEndian(Take(4));
        if (bl < 0 || bl > MaxBody) throw new WireException("Bad body length");
        if (bytes.Length - pos != bl) throw new WireException("Length mismatch");
        var body = bl == 0 ? Empty : bytes.AsSpan(pos, bl).ToArray();
        return new Frame(type, id, fields, body);
    }
}
