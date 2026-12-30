using System.Buffers.Binary;
using System.Net.Sockets;
using System.Security.Cryptography;

namespace PersonalServer.Protocol;

/// <summary>The connection failed, was refused by the other side, or a message did not authenticate. Always means "close this connection".</summary>
public class ChannelException : IOException
{
    public ChannelException(string message, Exception? inner = null) : base(message, inner) { }
}

/// <summary>Any two-way byte pipe: a TCP socket or two in-memory pipes in tests.</summary>
public interface IDuplex : IDisposable
{
    Stream Input { get; }
    Stream Output { get; }
}

public sealed class SocketDuplex : IDuplex
{
    private readonly Socket _socket;
    private readonly NetworkStream _stream;
    public SocketDuplex(Socket socket) { _socket = socket; _stream = new NetworkStream(socket, ownsSocket: false); }
    public Socket Socket => _socket;
    public Stream Input => _stream;
    public Stream Output => _stream;
    public void Dispose()
    {
        try { _stream.Dispose(); } catch (Exception) { }
        try { _socket.Close(); } catch (Exception) { }
    }
}

public enum Purpose { Session = 1, Pair = 2 }

/// <summary>An authenticated, encrypted, ordered message stream between two devices (the Android "UF1" channel).</summary>
public sealed class SecureSession : IDisposable
{
    public const int MaxSealed = Wire.MaxBody + 80 * 1024;

    private readonly IDuplex _duplex;
    private readonly AesGcm _sendKey, _recvKey;
    private readonly byte[] _sendPrefix, _recvPrefix;
    private ulong _sendCounter, _recvCounter;
    private volatile bool _closed;
    private readonly object _sendLock = new();

    public Purpose Purpose { get; }
    public byte[] Transcript { get; }
    public bool IsInitiator { get; }
    public PeerIdentity Peer { get; private set; } = new(Array.Empty<byte>());
    public bool IsOpen => !_closed;

    internal SecureSession(Purpose purpose, byte[] transcript, bool isInitiator, IDuplex duplex,
        byte[] sendKey, byte[] sendPrefix, byte[] recvKey, byte[] recvPrefix)
    {
        Purpose = purpose; Transcript = transcript; IsInitiator = isInitiator; _duplex = duplex;
        _sendKey = new AesGcm(sendKey, 16); _recvKey = new AesGcm(recvKey, 16);
        _sendPrefix = sendPrefix; _recvPrefix = recvPrefix;
    }

    internal void BindPeer(PeerIdentity p) => Peer = p;

    public void Send(Frame frame)
    {
        var plain = Wire.Encode(frame);
        lock (_sendLock)
        {
            if (_closed) throw new ChannelException("Connection closed");
            try
            {
                var record = new byte[4 + plain.Length + 16];
                BinaryPrimitives.WriteUInt32BigEndian(record, (uint)(plain.Length + 16));
                Seal(_sendKey, Nonce(_sendPrefix, _sendCounter++), plain, record.AsSpan(4, plain.Length), record.AsSpan(4 + plain.Length, 16));
                _duplex.Output.Write(record);
                _duplex.Output.Flush();
            }
            catch (IOException e) { Close(); throw new ChannelException("Connection lost", e); }
            catch (ObjectDisposedException e) { Close(); throw new ChannelException("Connection lost", e); }
        }
    }

    /// <summary>Blocks for the next message. Throws <see cref="ChannelException"/> on end of stream, timeout, tampering or replay.</summary>
    public Frame Receive()
    {
        try
        {
            var head = new byte[4];
            _duplex.Input.ReadExactly(head);
            int len = BinaryPrimitives.ReadInt32BigEndian(head);
            if (len < 16 || len > MaxSealed) throw new ChannelException("Bad message size");
            var sealedBytes = new byte[len];
            _duplex.Input.ReadExactly(sealedBytes);
            var plain = new byte[len - 16];
            try { Open(_recvKey, Nonce(_recvPrefix, _recvCounter), sealedBytes, plain); }
            catch (CryptographicException e) { throw new ChannelException("Message did not authenticate", e); }
            _recvCounter++;
            try { return Wire.Decode(plain); }
            catch (WireException e) { throw new ChannelException(e.Message, e); }
        }
        catch (ChannelException) { Close(); throw; }
        catch (IOException e) { Close(); throw new ChannelException("Connection lost", e); }
        catch (ObjectDisposedException e) { Close(); throw new ChannelException("Connection lost", e); }
    }

    public void Close()
    {
        if (_closed) { try { _duplex.Dispose(); } catch (Exception) { } return; }
        _closed = true;
        try { _duplex.Dispose(); } catch (Exception) { }
    }

    public void Dispose() => Close();

    internal static byte[] Nonce(byte[] prefix, ulong counter)
    {
        var n = new byte[12];
        Array.Copy(prefix, 0, n, 0, 4);
        BinaryPrimitives.WriteUInt64BigEndian(n.AsSpan(4), counter);
        return n;
    }

    // Java's AES/GCM/NoPadding output is ciphertext || 16-byte tag, which is exactly how the record is laid out here.
    private static void Seal(AesGcm key, byte[] nonce, byte[] plain, Span<byte> cipher, Span<byte> tag) => key.Encrypt(nonce, plain, cipher, tag);
    private static void Open(AesGcm key, byte[] nonce, byte[] sealedBytes, byte[] plain) =>
        key.Decrypt(nonce, sealedBytes.AsSpan(0, plain.Length), sealedBytes.AsSpan(plain.Length, 16), plain);
}

public static class SecureChannel
{
    private static readonly byte[] Magic = { (byte)'U', (byte)'F', (byte)'1' };
    public const int TAuth = 1, TReady = 2, TPair = 3, TPairOk = 4, TError = 127;

    private sealed record Hello(byte[] Raw, Purpose Purpose, byte[] Ephemeral);
    private enum Role { Initiator, Responder }
    private static byte[] Label(Role r) => System.Text.Encoding.ASCII.GetBytes(r == Role.Initiator ? "UF1 auth initiator" : "UF1 auth responder");

    /// <summary>The side that connects. <paramref name="verifyPeer"/> decides, before this side reveals itself, whether the host is the one it expected.</summary>
    public static SecureSession Initiate(IDuplex duplex, ISigner signer, Purpose purpose, Func<PeerIdentity, bool> verifyPeer)
    {
        try
        {
            using var eph = NewEphemeral();
            var mine = BuildHello(purpose, eph.ExportSubjectPublicKeyInfo());
            WriteRaw(duplex.Output, mine.Raw);
            var theirs = ParseHello(ReadRaw(duplex.Input));
            if (theirs.Purpose != purpose) throw new ChannelException("Host answered with another purpose");
            var k = Derive(eph, theirs.Ephemeral, mine.Raw, theirs.Raw);
            var session = new SecureSession(purpose, k.Transcript, true, duplex, k.I2R, k.PI, k.R2I, k.PR);
            // The responder introduces itself first, so this side reveals nothing to a host it does not expect.
            var auth = ReadAuth(session, Role.Responder);
            if (!verifyPeer(auth)) { duplex.Dispose(); throw new ChannelException("This is not the device that was expected"); }
            session.BindPeer(auth);
            SendAuth(session, signer, Role.Initiator);
            var ready = session.Receive();
            if (ready.Type == TError) throw new ChannelException(ready["msg"] ?? "The other device refused the connection");
            if (ready.Type != TReady) throw new ChannelException("Unexpected message");
            return session;
        }
        catch (ChannelException) { duplex.Dispose(); throw; }
        catch (IOException e) { duplex.Dispose(); throw new ChannelException("Couldn't connect", e); }
        catch (Exception e) { duplex.Dispose(); throw new ChannelException("Handshake failed", e); }
    }

    /// <summary>The side that listens. <paramref name="accept"/> sees who is calling and why; returning false refuses (the caller is told, then disconnected).</summary>
    public static SecureSession Respond(IDuplex duplex, ISigner signer, Func<Purpose, PeerIdentity, bool> accept)
    {
        try
        {
            var theirs = ParseHello(ReadRaw(duplex.Input));
            using var eph = NewEphemeral();
            var mine = BuildHello(theirs.Purpose, eph.ExportSubjectPublicKeyInfo());
            WriteRaw(duplex.Output, mine.Raw);
            var k = Derive(eph, theirs.Ephemeral, theirs.Raw, mine.Raw);
            var session = new SecureSession(theirs.Purpose, k.Transcript, false, duplex, k.R2I, k.PR, k.I2R, k.PI);
            SendAuth(session, signer, Role.Responder);
            var auth = ReadAuth(session, Role.Initiator);
            session.BindPeer(auth);
            if (!accept(theirs.Purpose, auth))
            {
                try { session.Send(new Frame(TError, fields: Wire.Fields(("msg", "This device is not allowed to connect")))); } catch (Exception) { }
                duplex.Dispose();
                throw new ChannelException("Refused " + auth.DeviceId);
            }
            session.Send(new Frame(TReady));
            return session;
        }
        catch (ChannelException) { duplex.Dispose(); throw; }
        catch (IOException e) { duplex.Dispose(); throw new ChannelException("Couldn't connect", e); }
        catch (Exception e) { duplex.Dispose(); throw new ChannelException("Handshake failed", e); }
    }

    // ---- Steps ------------------------------------------------------------------------------------------

    private static void SendAuth(SecureSession s, ISigner signer, Role role)
    {
        var sig = signer.Sign(Label(role).Concat(s.Transcript).ToArray());
        s.Send(new Frame(TAuth, fields: Wire.Fields(("pk", Crypto.B64(signer.PublicKey)), ("sig", Crypto.B64(sig)))));
    }

    private static PeerIdentity ReadAuth(SecureSession s, Role role)
    {
        var f = s.Receive();
        if (f.Type != TAuth) throw new ChannelException("Expected identity");
        byte[] pk, sig;
        try { pk = Crypto.UnB64(f["pk"] ?? throw new ChannelException("No key")); } catch (FormatException) { throw new ChannelException("Bad key"); }
        try { sig = Crypto.UnB64(f["sig"] ?? throw new ChannelException("No signature")); } catch (FormatException) { throw new ChannelException("Bad signature"); }
        RequireP256Spki(pk);
        if (!SignatureFormat.Verify(pk, Label(role).Concat(s.Transcript).ToArray(), sig))
            throw new ChannelException("The other device could not prove who it is");
        return new PeerIdentity(pk);
    }

    private static ECDiffieHellman NewEphemeral() => ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);

    private static ECDiffieHellman PublicKeyOf(byte[] encoded)
    {
        var key = ECDiffieHellman.Create();
        try { key.ImportSubjectPublicKeyInfo(encoded, out _); }
        catch (Exception e) when (e is CryptographicException or ArgumentException) { key.Dispose(); throw new ChannelException("Bad public key", e); }
        if (!KeyCheck.IsP256(key)) { key.Dispose(); throw new ChannelException("Unsupported key type"); }
        return key;
    }

    private static void RequireP256Spki(byte[] spki)
    {
        using var k = PublicKeyOf(spki);
    }

    private sealed record Keys(byte[] Transcript, byte[] I2R, byte[] R2I, byte[] PI, byte[] PR);

    private static Keys Derive(ECDiffieHellman mine, byte[] theirPublic, byte[] helloInitiator, byte[] helloResponder)
    {
        using var theirs = PublicKeyOf(theirPublic);
        // Java's KeyAgreement("ECDH") returns the raw X coordinate, which is what DeriveRawSecretAgreement returns.
        var secret = mine.DeriveRawSecretAgreement(theirs.PublicKey);
        var transcript = Crypto.Sha256(helloInitiator, helloResponder);
        var okm = Crypto.Hkdf(transcript, secret, System.Text.Encoding.ASCII.GetBytes("UF1 keys"), 72);
        return new Keys(transcript, okm[0..32], okm[32..64], okm[64..68], okm[68..72]);
    }

    private static Hello BuildHello(Purpose purpose, byte[] ephemeral)
    {
        var raw = Magic.Concat(new[] { (byte)purpose }).Concat(ephemeral).Concat(Crypto.RandomBytes(32)).ToArray();
        return new Hello(raw, purpose, ephemeral);
    }

    private static Hello ParseHello(byte[] raw)
    {
        if (raw.Length < 4 + 32 + 60 || !raw.AsSpan(0, 3).SequenceEqual(Magic)) throw new ChannelException("This is not a File Manager device");
        var p = raw[3];
        if (p is not (1 or 2)) throw new ChannelException("Unknown purpose");
        return new Hello(raw, (Purpose)p, raw[4..(raw.Length - 32)]);
    }

    private static void WriteRaw(Stream output, byte[] bytes)
    {
        var buf = new byte[2 + bytes.Length];
        BinaryPrimitives.WriteUInt16BigEndian(buf, (ushort)bytes.Length);
        bytes.CopyTo(buf, 2);
        output.Write(buf);
        output.Flush();
    }

    private static byte[] ReadRaw(Stream input)
    {
        var head = new byte[2];
        input.ReadExactly(head);
        int n = BinaryPrimitives.ReadUInt16BigEndian(head);
        if (n > 512) throw new ChannelException("Bad hello");
        var raw = new byte[n];
        input.ReadExactly(raw);
        return raw;
    }
}
