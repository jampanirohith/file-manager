using System.Buffers.Binary;
using System.Net;
using System.Text;

namespace PersonalServer.Core.Discovery;

/// <summary>Raised for a damaged or hostile DNS packet. The receive loops catch it: one bad packet never stops discovery.</summary>
public sealed class DnsException : Exception { public DnsException(string message) : base(message) { } }

public static class DnsType { public const ushort A = 1, Ptr = 12, Txt = 16, Srv = 33, Any = 255; }

public abstract record DnsRecord(string Name, ushort Type, uint Ttl, bool CacheFlush = false);
public sealed record ARecord(string Name, IPAddress Address, uint Ttl, bool CacheFlush = true) : DnsRecord(Name, DnsType.A, Ttl, CacheFlush);
public sealed record PtrRecord(string Name, string Target, uint Ttl) : DnsRecord(Name, DnsType.Ptr, Ttl);
public sealed record SrvRecord(string Name, ushort Priority, ushort Weight, ushort Port, string Target, uint Ttl, bool CacheFlush = true) : DnsRecord(Name, DnsType.Srv, Ttl, CacheFlush);
public sealed record TxtRecord(string Name, IReadOnlyList<string> Entries, uint Ttl, bool CacheFlush = true) : DnsRecord(Name, DnsType.Txt, Ttl, CacheFlush);
public sealed record OtherRecord(string Name, ushort RecordType, byte[] Data, uint Ttl) : DnsRecord(Name, RecordType, Ttl);

public sealed record DnsQuestion(string Name, ushort Type, bool UnicastResponse = false);

public sealed record DnsMessage(ushort Id, bool IsResponse, IReadOnlyList<DnsQuestion> Questions, IReadOnlyList<DnsRecord> Answers, IReadOnlyList<DnsRecord> Additional)
{
    public IEnumerable<DnsRecord> AllRecords => Answers.Concat(Additional);
}

/// <summary>
/// The part of DNS that multicast DNS / DNS-SD needs (RFC 1035, 6762, 6763): questions, A, PTR, TXT, SRV. Names are dotted strings; a dot or backslash
/// inside a label is written with a backslash. Decoding is strict about everything an attacker on the Wi-Fi could use: sizes, compression
/// pointers (backwards only, bounded), label lengths and record counts are all limited, and any problem is a <see cref="DnsException"/>.
/// </summary>
public static class DnsCodec
{
    public const int MaxMessage = 9000;
    private const int MaxRecords = 200;
    private const int MaxJumps = 16;

    // ---- Names ---------------------------------------------------------------------------------------------

    public static string Normalize(string name) => name.TrimEnd('.').ToLowerInvariant();

    public static string Join(params string[] labels) => string.Join(".", labels.Select(l => l.Replace("\\", "\\\\").Replace(".", "\\.")));

    private static List<string> SplitName(string name)
    {
        var labels = new List<string>(); var cur = new StringBuilder();
        for (int i = 0; i < name.Length; i++)
        {
            char c = name[i];
            if (c == '\\' && i + 1 < name.Length) { cur.Append(name[++i]); }
            else if (c == '.') { if (cur.Length > 0) labels.Add(cur.ToString()); cur.Clear(); }
            else cur.Append(c);
        }
        if (cur.Length > 0) labels.Add(cur.ToString());
        return labels;
    }

    private static void WriteName(Stream s, string name)
    {
        int total = 1;
        foreach (var label in SplitName(name))
        {
            var b = Encoding.UTF8.GetBytes(label);
            if (b.Length is 0 or > 63) throw new DnsException("Bad label length");
            total += b.Length + 1; if (total > 255) throw new DnsException("Name too long");
            s.WriteByte((byte)b.Length); s.Write(b);
        }
        s.WriteByte(0);
    }

    // ---- Encoding ------------------------------------------------------------------------------------------

    public static byte[] Encode(DnsMessage m)
    {
        using var s = new MemoryStream();
        Span<byte> h = stackalloc byte[12]; h.Clear();
        BinaryPrimitives.WriteUInt16BigEndian(h, m.Id);
        BinaryPrimitives.WriteUInt16BigEndian(h[2..], (ushort)(m.IsResponse ? 0x8400 : 0));   // QR + AA for answers
        BinaryPrimitives.WriteUInt16BigEndian(h[4..], (ushort)m.Questions.Count);
        BinaryPrimitives.WriteUInt16BigEndian(h[6..], (ushort)m.Answers.Count);
        BinaryPrimitives.WriteUInt16BigEndian(h[10..], (ushort)m.Additional.Count);
        s.Write(h);
        foreach (var q in m.Questions)
        {
            WriteName(s, q.Name); WriteU16(s, q.Type); WriteU16(s, (ushort)(1 | (q.UnicastResponse ? 0x8000 : 0)));
        }
        foreach (var r in m.Answers.Concat(m.Additional)) WriteRecord(s, r);
        if (s.Length > MaxMessage) throw new DnsException("Message too large");
        return s.ToArray();
    }

    private static void WriteU16(Stream s, ushort v) { Span<byte> b = stackalloc byte[2]; BinaryPrimitives.WriteUInt16BigEndian(b, v); s.Write(b); }
    private static void WriteU32(Stream s, uint v) { Span<byte> b = stackalloc byte[4]; BinaryPrimitives.WriteUInt32BigEndian(b, v); s.Write(b); }

    private static void WriteRecord(Stream s, DnsRecord r)
    {
        WriteName(s, r.Name); WriteU16(s, r.Type); WriteU16(s, (ushort)(1 | (r.CacheFlush ? 0x8000 : 0))); WriteU32(s, r.Ttl);
        using var data = new MemoryStream();
        switch (r)
        {
            case ARecord a:
                if (a.Address.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork) throw new DnsException("Only IPv4 addresses");
                data.Write(a.Address.GetAddressBytes()); break;
            case PtrRecord p: WriteName(data, p.Target); break;
            case SrvRecord v: WriteU16(data, v.Priority); WriteU16(data, v.Weight); WriteU16(data, v.Port); WriteName(data, v.Target); break;
            case TxtRecord t:
                if (t.Entries.Count == 0) data.WriteByte(0);
                foreach (var e in t.Entries)
                {
                    var b = Encoding.UTF8.GetBytes(e);
                    if (b.Length > 255) throw new DnsException("TXT entry too long");
                    data.WriteByte((byte)b.Length); data.Write(b);
                }
                break;
            case OtherRecord o: data.Write(o.Data); break;
        }
        if (data.Length > 65535) throw new DnsException("Record too large");
        WriteU16(s, (ushort)data.Length); data.Position = 0; data.CopyTo(s);
    }

    // ---- Decoding ------------------------------------------------------------------------------------------

    public static DnsMessage Decode(byte[] packet)
    {
        if (packet.Length < 12 || packet.Length > MaxMessage) throw new DnsException("Bad packet size");
        ushort id = BinaryPrimitives.ReadUInt16BigEndian(packet), flags = BinaryPrimitives.ReadUInt16BigEndian(packet.AsSpan(2));
        int qd = BinaryPrimitives.ReadUInt16BigEndian(packet.AsSpan(4)), an = BinaryPrimitives.ReadUInt16BigEndian(packet.AsSpan(6));
        int ns = BinaryPrimitives.ReadUInt16BigEndian(packet.AsSpan(8)), ar = BinaryPrimitives.ReadUInt16BigEndian(packet.AsSpan(10));
        if (qd + an + ns + ar > MaxRecords) throw new DnsException("Too many records");
        if ((flags & 0x000F) != 0 || ((flags >> 11) & 0xF) != 0) throw new DnsException("Not a plain query/response");   // opcode and rcode must be 0
        int pos = 12;
        var questions = new List<DnsQuestion>();
        for (int i = 0; i < qd; i++)
        {
            var name = ReadName(packet, ref pos);
            ushort type = U16(packet, ref pos), cls = U16(packet, ref pos);
            questions.Add(new DnsQuestion(name, type, (cls & 0x8000) != 0));
        }
        var answers = new List<DnsRecord>(); var additional = new List<DnsRecord>();
        for (int i = 0; i < an + ns + ar; i++)
        {
            var r = ReadRecord(packet, ref pos);
            if (r is null) continue;
            (i < an ? answers : additional).Add(r);                       // authority records are treated like additional ones
        }
        return new DnsMessage(id, (flags & 0x8000) != 0, questions, answers, additional);
    }

    private static ushort U16(byte[] p, ref int pos)
    {
        if (pos + 2 > p.Length) throw new DnsException("Truncated");
        var v = BinaryPrimitives.ReadUInt16BigEndian(p.AsSpan(pos)); pos += 2; return v;
    }

    private static uint U32(byte[] p, ref int pos)
    {
        if (pos + 4 > p.Length) throw new DnsException("Truncated");
        var v = BinaryPrimitives.ReadUInt32BigEndian(p.AsSpan(pos)); pos += 4; return v;
    }

    /// <summary>Reads a possibly compressed name starting at <paramref name="pos"/>; leaves <paramref name="pos"/> after the name as written there.</summary>
    internal static string ReadName(byte[] p, ref int pos)
    {
        var labels = new List<string>(); int cur = pos; int jumps = 0; bool jumped = false; int after = pos; int total = 1;
        while (true)
        {
            if (cur >= p.Length) throw new DnsException("Truncated name");
            int len = p[cur];
            if (len == 0) { cur++; if (!jumped) after = cur; break; }
            if ((len & 0xC0) == 0xC0)
            {
                if (cur + 2 > p.Length) throw new DnsException("Truncated pointer");
                int target = ((len & 0x3F) << 8) | p[cur + 1];
                if (!jumped) after = cur + 2;
                if (target >= cur) throw new DnsException("Forward compression pointer");   // only backwards: loops are impossible
                if (++jumps > MaxJumps) throw new DnsException("Too many compression jumps");
                jumped = true; cur = target; continue;
            }
            if ((len & 0xC0) != 0 || len > 63) throw new DnsException("Bad label");
            if (cur + 1 + len > p.Length) throw new DnsException("Truncated label");
            total += len + 1; if (total > 255) throw new DnsException("Name too long");
            var label = new UTF8Encoding(false, false).GetString(p, cur + 1, len);
            labels.Add(label.Replace("\\", "\\\\").Replace(".", "\\."));
            cur += 1 + len;
            if (!jumped) after = cur;
        }
        pos = after;
        return string.Join(".", labels);
    }

    private static DnsRecord? ReadRecord(byte[] p, ref int pos)
    {
        var name = ReadName(p, ref pos);
        ushort type = U16(p, ref pos), cls = U16(p, ref pos); uint ttl = U32(p, ref pos); ushort len = U16(p, ref pos);
        if (pos + len > p.Length) throw new DnsException("Truncated record");
        int end = pos + len; int start = pos;
        bool flush = (cls & 0x8000) != 0;
        if ((cls & 0x7FFF) != 1) { pos = end; return null; }            // not class IN
        DnsRecord? result;
        switch (type)
        {
            case DnsType.A:
                if (len != 4) throw new DnsException("Bad A record");
                result = new ARecord(name, new IPAddress(p.AsSpan(start, 4)), ttl, flush); break;
            case DnsType.Ptr: { int q = start; var t = ReadName(p, ref q); if (q > end) throw new DnsException("Bad PTR"); result = new PtrRecord(name, t, ttl); break; }
            case DnsType.Srv:
            {
                if (len < 7) throw new DnsException("Bad SRV");
                int q = start; var pr = U16(p, ref q); var w = U16(p, ref q); var port = U16(p, ref q); var t = ReadName(p, ref q);
                if (q > end) throw new DnsException("Bad SRV");
                result = new SrvRecord(name, pr, w, port, t, ttl, flush); break;
            }
            case DnsType.Txt:
            {
                var entries = new List<string>(); int q = start;
                while (q < end)
                {
                    int l = p[q++]; if (q + l > end) throw new DnsException("Bad TXT");
                    if (l > 0) entries.Add(new UTF8Encoding(false, false).GetString(p, q, l));
                    q += l;
                }
                result = new TxtRecord(name, entries, ttl, flush); break;
            }
            default: result = new OtherRecord(name, type, p.AsSpan(start, len).ToArray(), ttl); break;
        }
        pos = end;
        return result;
    }
}
