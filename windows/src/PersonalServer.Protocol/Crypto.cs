using System.Security.Cryptography;
using System.Text;

namespace PersonalServer.Protocol;

/// <summary>The primitives the channel needs, matching the Android <c>Crypto</c> object byte for byte.</summary>
public static class Crypto
{
    public static byte[] Sha256(params byte[][] parts)
    {
        using var h = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (var p in parts) h.AppendData(p);
        return h.GetHashAndReset();
    }

    public static byte[] Hmac(byte[] key, params byte[][] parts)
    {
        using var h = IncrementalHash.CreateHMAC(HashAlgorithmName.SHA256, key);
        foreach (var p in parts) h.AppendData(p);
        return h.GetHashAndReset();
    }

    /// <summary>RFC 5869 HKDF with SHA-256, written the way the Android code writes it (empty salt = 32 zero bytes).</summary>
    public static byte[] Hkdf(byte[] salt, byte[] ikm, byte[] info, int length)
    {
        if (length is < 1 or > 255 * 32) throw new ArgumentOutOfRangeException(nameof(length));
        var prk = Hmac(salt.Length == 0 ? new byte[32] : salt, ikm);
        using var ms = new MemoryStream();
        var t = Array.Empty<byte>();
        int counter = 1;
        while (ms.Length < length)
        {
            t = Hmac(prk, t, info, new[] { (byte)counter });
            ms.Write(t);
            counter++;
        }
        return ms.ToArray().AsSpan(0, length).ToArray();
    }

    public static byte[] RandomBytes(int n) => RandomNumberGenerator.GetBytes(n);

    public static bool ConstantTimeEquals(byte[] a, byte[] b) => CryptographicOperations.FixedTimeEquals(a, b);

    public static string Hex(ReadOnlySpan<byte> bytes) => Convert.ToHexString(bytes).ToLowerInvariant();

    public static byte[] UnHex(string hex) => Convert.FromHexString(hex);

    /// <summary>URL-safe Base64 without padding (Java <c>Base64.getUrlEncoder().withoutPadding()</c>).</summary>
    public static string B64(byte[] bytes) => Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    /// <summary>Strict URL-safe decode like Java's: only the URL alphabet, '=' padding optional. Throws <see cref="FormatException"/> otherwise.</summary>
    public static byte[] UnB64(string text)
    {
        int end = text.Length;
        while (end > 0 && text[end - 1] == '=') end--;
        if (text.Length - end > 2) throw new FormatException("Bad base64");
        var sb = new StringBuilder(end + 3);
        for (int i = 0; i < end; i++)
        {
            char c = text[i];
            if (c is >= 'A' and <= 'Z' or >= 'a' and <= 'z' or >= '0' and <= '9') sb.Append(c);
            else if (c == '-') sb.Append('+');
            else if (c == '_') sb.Append('/');
            else throw new FormatException("Bad base64");
        }
        if (sb.Length % 4 == 1) throw new FormatException("Bad base64");
        while (sb.Length % 4 != 0) sb.Append('=');
        return Convert.FromBase64String(sb.ToString());
    }

    /// <summary>The id of a device: the first 16 bytes of the SHA-256 of its public key (X.509 SPKI), as 32 lower-case hex characters.</summary>
    public static string DeviceId(byte[] publicKey) => Hex(Sha256(publicKey)).Substring(0, 32);

    private const string Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    public static string Base32(byte[] bytes)
    {
        var sb = new StringBuilder();
        int buffer = 0, bits = 0;
        foreach (var b in bytes)
        {
            buffer = (buffer << 8) | b; bits += 8;
            while (bits >= 5) { sb.Append(Alphabet[(buffer >> (bits - 5)) & 31]); bits -= 5; }
            buffer &= (1 << bits) - 1;
        }
        if (bits > 0) sb.Append(Alphabet[(buffer << (5 - bits)) & 31]);
        return sb.ToString();
    }

    /// <summary>Throws <see cref="ArgumentException"/> ("Not a valid code") for a character outside the alphabet; '-' and ' ' are skipped.</summary>
    public static byte[] UnBase32(string text)
    {
        var ms = new MemoryStream();
        int buffer = 0, bits = 0;
        foreach (var ch0 in text.ToUpperInvariant())
        {
            if (ch0 == '-' || ch0 == ' ') continue;
            int v = Alphabet.IndexOf(ch0);
            if (v < 0) throw new ArgumentException("Not a valid code");
            buffer = (buffer << 5) | v; bits += 5;
            if (bits >= 8) { ms.WriteByte((byte)((buffer >> (bits - 8)) & 0xFF)); bits -= 8; }
            buffer &= (1 << bits) - 1;
        }
        return ms.ToArray();
    }
}
