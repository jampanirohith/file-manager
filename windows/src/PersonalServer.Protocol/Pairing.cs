using System.Globalization;
using System.Text;

namespace PersonalServer.Protocol;

/// <summary>Where a device can be reached on the local network.</summary>
public sealed record Endpoint(string Host, int Port)
{
    public override string ToString() => $"{Host}:{Port}";

    public static Endpoint? Parse(string text)
    {
        int i = text.LastIndexOf(':');
        if (i <= 0) return null;
        if (!int.TryParse(text.AsSpan(i + 1), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var port)) return null;
        return port is >= 1 and <= 65535 ? new Endpoint(text[..i], port) : null;
    }
}

/// <summary>
/// What the device that shows the QR code puts in it: the fingerprint of its key, a one-time secret, when the code stops working and where to
/// connect. Text format: <c>UF1;n=&lt;urlenc name&gt;;f=&lt;fp&gt;;c=&lt;base32 code&gt;;t=&lt;expiry unix seconds&gt;;e=&lt;host:port|host:port&gt;</c>.
/// </summary>
public sealed class PairingLink
{
    public const int FingerprintQr = 26;
    public const int FingerprintTyped = 16;

    public string Name { get; }
    /// <summary>Base32 of the start of the host's device id: 26 characters from a QR code, 16 when typed.</summary>
    public string Fingerprint { get; }
    public byte[] Code { get; }
    public long ExpiresAt { get; }
    public IReadOnlyList<Endpoint> Endpoints { get; }

    public PairingLink(string name, string fingerprint, byte[] code, long expiresAt, IReadOnlyList<Endpoint> endpoints)
    { Name = name; Fingerprint = fingerprint; Code = code; ExpiresAt = expiresAt; Endpoints = endpoints; }

    public bool Matches(PeerIdentity peer) =>
        FingerprintOf(peer.DeviceId).StartsWith(Fingerprint.ToUpperInvariant().Replace("-", ""), StringComparison.Ordinal);

    public string ToQrText() => string.Join(";", new[]
    {
        "UF1",
        "n=" + JavaUrl.Encode(Name),
        "f=" + Fingerprint,
        "c=" + Crypto.Base32(Code),
        "t=" + (ExpiresAt / 1000).ToString(CultureInfo.InvariantCulture),
        "e=" + string.Join("|", Endpoints.Select(e => e.ToString())),
    });

    /// <summary>What to type when the camera is not an option: 16 characters of fingerprint and 26 of code, in groups of six.</summary>
    public string ToTypedCode()
    {
        var s = Fingerprint[..Math.Min(16, Fingerprint.Length)] + Crypto.Base32(Code);
        var groups = new List<string>();
        for (int i = 0; i < s.Length; i += 6) groups.Add(s.Substring(i, Math.Min(6, s.Length - i)));
        return string.Join("-", groups);
    }

    public static string FingerprintOf(string deviceId)
    {
        var raw = new byte[deviceId.Length / 2];
        for (int i = 0; i < raw.Length; i++) raw[i] = Convert.ToByte(deviceId.Substring(i * 2, 2), 16);
        return Crypto.Base32(raw);
    }

    public static PairingLink? ParseQr(string text)
    {
        try
        {
            var parts = text.Trim().Split(';');
            if (parts.Length == 0 || parts[0] != "UF1") return null;
            var m = new Dictionary<string, string>();
            foreach (var p in parts.Skip(1))
            {
                int eq = p.IndexOf('=');
                if (eq > 0) m[p[..eq]] = p[(eq + 1)..];
            }
            if (!m.TryGetValue("c", out var c)) return null;
            var code = Crypto.UnBase32(c);
            if (code.Length < 16) return null;
            if (!m.TryGetValue("f", out var f)) return null;
            if (!m.TryGetValue("t", out var t) || !long.TryParse(t, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var seconds)) return null;
            var endpoints = (m.GetValueOrDefault("e") ?? "").Split('|').Select(Endpoint.Parse).Where(e => e is not null).Select(e => e!).ToList();
            return new PairingLink(JavaUrl.Decode(m.GetValueOrDefault("n") ?? ""), f.ToUpperInvariant(), code[..16], seconds * 1000, endpoints);
        }
        catch (Exception) { return null; }
    }

    /// <summary>Parses what a person typed (dashes and spaces ignored). The endpoint is not in it: the host is found by its name on the network.</summary>
    public static PairingLink? ParseTyped(string text, long expiresAt = long.MaxValue)
    {
        var clean = new string(text.ToUpperInvariant().Where(char.IsLetterOrDigit).ToArray());
        if (clean.Length != FingerprintTyped + 26) return null;
        try
        {
            var code = Crypto.UnBase32(clean[FingerprintTyped..]);
            return new PairingLink("", clean[..FingerprintTyped], code[..16], expiresAt, Array.Empty<Endpoint>());
        }
        catch (Exception) { return null; }
    }
}

/// <summary>The one pairing code a device currently offers. It works once, for at most the TTL, and dies after <see cref="MaxAttempts"/> wrong proofs.</summary>
public sealed class PairingOffer
{
    public const int MaxAttempts = 3;
    private readonly object _lock = new();
    private int _attempts; private bool _used;

    public byte[] Code { get; }
    public long ExpiresAt { get; }
    public PairingOffer(byte[] code, long expiresAt) { Code = code; ExpiresAt = expiresAt; }
    public int Attempts { get { lock (_lock) return _attempts; } }
    public bool Used { get { lock (_lock) return _used; } }
    public bool IsOpen(long now) { lock (_lock) return !_used && _attempts < MaxAttempts && now < ExpiresAt; }
    public void Fail() { lock (_lock) _attempts++; }
    public void Consume() { lock (_lock) _used = true; }
}

public static class Pairing
{
    public const long TtlMs = 2 * 60 * 1000L;

    public static long NowMs() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    /// <summary>A name from the other device, safe to show: no control characters, at most 40 characters, never empty.</summary>
    public static string CleanName(string? raw)
    {
        var s = new string((raw ?? "").Where(c => !char.IsControl(c)).ToArray()).Trim();
        if (s.Length > 40) s = s[..40];
        return s.Length == 0 ? "Paired device" : s;
    }

    public static PairingOffer NewOffer(long? now = null, long ttlMs = TtlMs) => new(Crypto.RandomBytes(16), (now ?? NowMs()) + ttlMs);

    /// <summary>The proof that the scanning device knows the code: an HMAC over this very handshake and both keys.</summary>
    public static byte[] Proof(byte[] code, byte[] transcript, byte[] initiatorKey, byte[] responderKey) =>
        Crypto.Hmac(code, Encoding.ASCII.GetBytes("UF1 pair"), transcript, initiatorKey, responderKey);

    /// <summary>The scanning side. Nothing is stored here; the caller stores the returned host.</summary>
    public static TrustedDevice Scan(IDuplex duplex, ISigner signer, PairingLink link, string myName, long? nowMs = null, int myPort = 0)
    {
        long now = nowMs ?? NowMs();
        if (now >= link.ExpiresAt) throw new ChannelException("This code has expired. Ask the other device for a new one.");
        using var session = SecureChannel.Initiate(duplex, signer, Purpose.Pair, link.Matches);
        var proof = Proof(link.Code, session.Transcript, signer.PublicKey, session.Peer.PublicKey);
        var fields = new Dictionary<string, string> { ["name"] = myName, ["proof"] = Crypto.B64(proof) };
        if (myPort is >= 1 and <= 65535) fields["port"] = myPort.ToString(CultureInfo.InvariantCulture);
        session.Send(new Frame(SecureChannel.TPair, fields: fields));
        var answer = session.Receive();
        if (answer.Type == SecureChannel.TError) throw new ChannelException(answer["msg"] ?? "The other device refused the code");
        if (answer.Type != SecureChannel.TPairOk) throw new ChannelException("Unexpected answer");
        var name = CleanName(answer["name"]);
        if (name == "Paired device") name = CleanName(link.Name);
        return new TrustedDevice(session.Peer.DeviceId, name, session.Peer.PublicKey, now);
    }

    /// <summary>The showing side, for one PAIR session that <see cref="SecureChannel.Respond"/> has already authenticated. Returns the new device or null when refused.</summary>
    public static TrustedDevice? Accept(SecureSession session, ISigner signer, PairingOffer offer, string myName, long? nowMs = null,
        Action<TrustedDevice>? store = null, string? peerHost = null, Action<TrustedDevice, Endpoint>? onEndpoint = null)
    {
        long now = nowMs ?? NowMs();
        try
        {
            var f = session.Receive();
            if (f.Type != SecureChannel.TPair) return null;
            if (!offer.IsOpen(now))
            {
                session.Send(new Frame(SecureChannel.TError, fields: Wire.Fields(("msg", "This code has expired or was already used"))));
                return null;
            }
            byte[] given;
            try { given = Crypto.UnB64(f["proof"] ?? ""); } catch (FormatException) { given = Array.Empty<byte>(); }
            var expected = Proof(offer.Code, session.Transcript, session.Peer.PublicKey, signer.PublicKey);
            if (!Crypto.ConstantTimeEquals(given, expected))
            {
                offer.Fail();
                session.Send(new Frame(SecureChannel.TError, fields: Wire.Fields(("msg", "The code is not right"))));
                return null;
            }
            offer.Consume();
            var device = new TrustedDevice(session.Peer.DeviceId, CleanName(f["name"]), session.Peer.PublicKey, now);
            // Stored BEFORE the scanner is told it worked, so its first real connection is never refused for a race.
            store?.Invoke(device);
            if (peerHost is not null && int.TryParse(f["port"], NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var port) && port is >= 1 and <= 65535)
                onEndpoint?.Invoke(device, new Endpoint(peerHost, port));
            session.Send(new Frame(SecureChannel.TPairOk, fields: Wire.Fields(("name", myName))));
            return device;
        }
        finally { session.Close(); }
    }
}

/// <summary>Java's <c>URLEncoder</c>/<c>URLDecoder</c> (application/x-www-form-urlencoded, UTF-8), which Android uses for the name in the QR text.</summary>
internal static class JavaUrl
{
    public static string Encode(string s)
    {
        var sb = new StringBuilder();
        foreach (var b in Encoding.UTF8.GetBytes(s))
        {
            char c = (char)b;
            if (c is >= 'a' and <= 'z' or >= 'A' and <= 'Z' or >= '0' and <= '9' || c is '.' or '-' or '*' or '_') sb.Append(c);
            else if (c == ' ') sb.Append('+');
            else sb.Append('%').Append(b.ToString("X2", CultureInfo.InvariantCulture));
        }
        return sb.ToString();
    }

    public static string Decode(string s)
    {
        var sb = new StringBuilder(s.Length);
        var pending = new List<byte>();
        void Flush()
        {
            if (pending.Count == 0) return;
            sb.Append(new UTF8Encoding(false, false).GetString(pending.ToArray()));
            pending.Clear();
        }
        for (int i = 0; i < s.Length; i++)
        {
            char c = s[i];
            if (c == '%')
            {
                if (i + 2 >= s.Length) throw new FormatException("Incomplete % sequence");
                if (!byte.TryParse(s.AsSpan(i + 1, 2), NumberStyles.AllowHexSpecifier, CultureInfo.InvariantCulture, out var v)) throw new FormatException("Bad % sequence");
                pending.Add(v); i += 2;
            }
            else
            {
                Flush();
                sb.Append(c == '+' ? ' ' : c);
            }
        }
        Flush();
        return sb.ToString();
    }
}
