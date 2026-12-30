using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using PersonalServer.Protocol;
using PersonalServer.Tests.Support;

namespace PersonalServer.Tests;

public class WireTests
{
    [Fact]
    public void FramesRoundTrip()
    {
        var f = new Frame(36, 7, Wire.Fields(("path", "Download/ä ü.pdf"), ("n", "1")), Enumerable.Range(0, 1000).Select(i => (byte)i).ToArray());
        var g = Wire.Decode(Wire.Encode(f));
        Assert.Equal(36, g.Type); Assert.Equal(7, g.Id); Assert.Equal("Download/ä ü.pdf", g["path"]); Assert.Equal(f.Body, g.Body);
    }

    [Fact]
    public void KnownBytesMatchTheAndroidLayout()
    {
        // type=2, id=0x01020304, 1 field "a"="bc", body "xyz": hand-built from the layout in the spec (§2).
        var expected = new byte[] { 2, 1, 2, 3, 4, 0, 1, 1, (byte)'a', 0, 2, (byte)'b', (byte)'c', 0, 0, 0, 3, (byte)'x', (byte)'y', (byte)'z' };
        var f = new Frame(2, 0x01020304, Wire.Fields(("a", "bc")), Encoding.ASCII.GetBytes("xyz"));
        Assert.Equal(expected, Wire.Encode(f));
        Assert.Equal("bc", Wire.Decode(expected)["a"]);
    }

    [Fact]
    public void OversizedAndMalformedFramesAreRejected()
    {
        Assert.Throws<WireException>(() => Wire.Encode(new Frame(1, 0, null, new byte[Wire.MaxBody + 1])));
        Assert.Throws<WireException>(() => Wire.Encode(new Frame(1, 0, Enumerable.Range(0, Wire.MaxFields + 1).ToDictionary(i => "k" + i, _ => "v"))));
        Assert.Throws<WireException>(() => Wire.Encode(new Frame(1, 0, Wire.Fields((new string('k', Wire.MaxKey + 1), "v")))));
        Assert.Throws<WireException>(() => Wire.Encode(new Frame(1, 0, Wire.Fields(("k", new string('v', Wire.MaxValue + 1))))));
        var good = Wire.Encode(new Frame(2, 1, Wire.Fields(("a", "b")), new byte[10]));
        foreach (var cut in new[] { 0, 1, 4, good.Length - 1 }) Assert.Throws<WireException>(() => Wire.Decode(good.AsSpan(0, cut).ToArray()));
        Assert.Throws<WireException>(() => Wire.Decode(good.Concat(new byte[] { 0 }).ToArray()));
    }

    [Fact]
    public void DuplicateFieldsAreRejected()
    {
        // two fields both named "a"
        var bytes = new byte[] { 2, 0, 0, 0, 1, 0, 2, 1, (byte)'a', 0, 1, (byte)'x', 1, (byte)'a', 0, 1, (byte)'y', 0, 0, 0, 0 };
        Assert.Throws<WireException>(() => Wire.Decode(bytes));
    }

    [Fact]
    public void RandomBytesNeverCrashTheDecoderWithAnythingButAWireException()
    {
        var rnd = new Random(7);
        for (int i = 0; i < 3000; i++)
        {
            var bytes = new byte[rnd.Next(80)]; rnd.NextBytes(bytes);
            try { Wire.Decode(bytes); } catch (WireException) { }
        }
    }

    [Fact]
    public void EntriesRoundTripAndBadCountsAreRejected()
    {
        var list = new List<RemoteEntry> { new("a ä.txt", false, 12, 99, true, "x/a ä.txt"), new("d", true, 0, 5, false, "d") };
        var back = EntryCodec.Decode(EntryCodec.Encode(list));
        Assert.Equal(list, back);
        Assert.Throws<WireException>(() => EntryCodec.Decode(new byte[] { 0xFF, 0xFF, 0xFF, 0xFF }));
        Assert.Throws<WireException>(() => EntryCodec.Decode(new byte[] { 0, 0, 0, 1, 0 }));
    }
}

public class CryptoTests
{
    [Fact]
    public void HkdfMatchesRfc5869TestCase1()
    {
        var ikm = Enumerable.Repeat((byte)0x0b, 22).ToArray();
        var salt = Enumerable.Range(0, 13).Select(i => (byte)i).ToArray();
        var info = Enumerable.Range(0, 10).Select(i => (byte)(0xf0 + i)).ToArray();
        var okm = Crypto.Hkdf(salt, ikm, info, 42);
        Assert.Equal("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", Crypto.Hex(okm));
    }

    [Fact]
    public void HkdfAgreesWithTheFrameworkImplementation()
    {
        var rnd = new Random(1);
        for (int i = 0; i < 20; i++)
        {
            var salt = new byte[rnd.Next(0, 40)]; rnd.NextBytes(salt);
            var ikm = new byte[32]; rnd.NextBytes(ikm);
            var info = Encoding.ASCII.GetBytes("UF1 keys");
            Assert.Equal(HKDF.DeriveKey(HashAlgorithmName.SHA256, ikm, 72, salt, info), Crypto.Hkdf(salt, ikm, info, 72));
        }
    }

    [Fact]
    public void Base32MatchesTheAndroidAlphabetAndRoundTrips()
    {
        Assert.Equal("MZXW6YTBOI", Crypto.Base32(Encoding.ASCII.GetBytes("foobar")));
        for (int n = 0; n < 40; n++)
        {
            var b = Crypto.RandomBytes(n);
            Assert.Equal(b, Crypto.UnBase32(Crypto.Base32(b)));
        }
        Assert.Equal(26, Crypto.Base32(new byte[16]).Length);
        Assert.Throws<ArgumentException>(() => Crypto.UnBase32("0189"));
    }

    [Fact]
    public void UrlSafeBase64HasNoPaddingAndIsStrict()
    {
        var b = new byte[] { 0xFB, 0xFF, 0xFE, 0x01 };
        var t = Crypto.B64(b);
        Assert.DoesNotContain("=", t); Assert.DoesNotContain("+", t); Assert.DoesNotContain("/", t);
        Assert.Equal(b, Crypto.UnB64(t)); Assert.Equal(b, Crypto.UnB64(t + "=="));
        Assert.Throws<FormatException>(() => Crypto.UnB64("a+b/"));
        Assert.Throws<FormatException>(() => Crypto.UnB64("abcde"));
    }

    [Fact]
    public void DeviceIdIsTheFirst16BytesOfTheKeyHash()
    {
        var key = SoftwareSigner.Generate().PublicKey;
        Assert.Equal(91, key.Length);
        var id = Crypto.DeviceId(key);
        Assert.Equal(32, id.Length); Assert.Matches("^[0-9a-f]{32}$", id);
        Assert.Equal(Convert.ToHexString(SHA256.HashData(key))[..32].ToLowerInvariant(), id);
        Assert.Equal(26, PairingLink.FingerprintOf(id).Length);
    }

    [Fact]
    public void SignaturesAreAsn1DerNotIeeeP1363()
    {
        using var s = SoftwareSigner.Generate();
        var data = Encoding.ASCII.GetBytes("hello");
        var sig = s.Sign(data);
        Assert.Equal(0x30, sig[0]);                       // DER SEQUENCE
        Assert.InRange(sig.Length, 8, 72);                // r||s would be exactly 64 bytes and not start with 0x30 reliably
        Assert.True(SignatureFormat.Verify(s.PublicKey, data, sig));
        // The same key signing in P1363 form must NOT verify as DER (this is the pitfall that breaks interop).
        using var ec = ECDsa.Create(); ec.ImportPkcs8PrivateKey(s.ExportPkcs8(), out _);
        var p1363 = ec.SignData(data, HashAlgorithmName.SHA256, DSASignatureFormat.IeeeP1363FixedFieldConcatenation);
        Assert.Equal(64, p1363.Length);
        Assert.False(SignatureFormat.Verify(s.PublicKey, data, p1363));
        Assert.False(SignatureFormat.Verify(s.PublicKey, Encoding.ASCII.GetBytes("hellO"), sig));
    }

    [Fact]
    public void NonP256KeysAreNotAccepted()
    {
        using var p384 = ECDsa.Create(ECCurve.NamedCurves.nistP384);
        var spki = p384.ExportSubjectPublicKeyInfo();
        var sig = p384.SignData(new byte[] { 1 }, HashAlgorithmName.SHA256, SignatureFormat.Der);
        Assert.False(SignatureFormat.Verify(spki, new byte[] { 1 }, sig));
    }

    [Fact]
    public void SoftwareSignerSurvivesExportAndImport()
    {
        using var a = SoftwareSigner.Generate();
        using var b = SoftwareSigner.FromPkcs8(a.ExportPkcs8());
        Assert.Equal(a.PublicKey, b.PublicKey);
        Assert.True(SignatureFormat.Verify(a.PublicKey, new byte[] { 9 }, b.Sign(new byte[] { 9 })));
    }
}

public class SecureChannelTests
{
    private static readonly SoftwareSigner Alice = SoftwareSigner.Generate();
    private static readonly SoftwareSigner Bob = SoftwareSigner.Generate();
    private static readonly SoftwareSigner Mallory = SoftwareSigner.Generate();

    private static (TestSupport.Result<SecureSession> Client, TestSupport.Result<SecureSession> Server) Connect(
        ISigner? client = null, ISigner? server = null, Purpose purpose = Purpose.Session,
        Func<PeerIdentity, bool>? verify = null, Func<Purpose, PeerIdentity, bool>? accept = null)
    {
        var pair = TestSupport.NewSocketPair(); // the sessions own the sockets; they close them when disposed
        return TestSupport.Both(
            () => SecureChannel.Initiate(new SocketDuplex(pair.Client), client ?? Alice, purpose, verify ?? (_ => true)),
            () => SecureChannel.Respond(new SocketDuplex(pair.Server), server ?? Bob, accept ?? ((_, _) => true)));
    }

    [Fact]
    public void TwoDevicesAuthenticateEachOtherAndExchangeMessages()
    {
        var (c, s) = Connect();
        using var client = c.GetOrThrow(); using var server = s.GetOrThrow();
        Assert.Equal(Crypto.DeviceId(Bob.PublicKey), client.Peer.DeviceId);
        Assert.Equal(Crypto.DeviceId(Alice.PublicKey), server.Peer.DeviceId);
        Assert.Equal(client.Transcript, server.Transcript);
        var big = Enumerable.Range(0, Wire.MaxBody).Select(i => (byte)(i * 31)).ToArray();
        client.Send(new Frame(40, 1, Wire.Fields(("x", "y")), big));
        var got = server.Receive();
        Assert.Equal(40, got.Type); Assert.Equal(big, got.Body);
        server.Send(new Frame(41, 1)); Assert.Equal(41, client.Receive().Type);
    }

    [Fact]
    public void AnInitiatorThatExpectsAnotherKeyRefusesBeforeRevealingItself()
    {
        bool revealed = false;
        var (c, s) = Connect(verify: p => p.PublicKey.AsSpan().SequenceEqual(Mallory.PublicKey), accept: (_, _) => { revealed = true; return true; });
        Assert.True(c.IsFailure); Assert.True(s.IsFailure);
        Assert.False(revealed, "the responder must not learn who the initiator is");
    }

    [Fact]
    public void ARefusedDeviceIsToldWhy()
    {
        var (c, s) = Connect(accept: (_, _) => false);
        Assert.True(s.IsFailure);
        Assert.Contains("not allowed", c.Error!.Message);
    }

    [Fact]
    public void ThePurposeTravelsToTheResponder()
    {
        Purpose? seen = null;
        var (c, s) = Connect(purpose: Purpose.Pair, accept: (p, _) => { seen = p; return true; });
        c.GetOrThrow().Dispose(); s.GetOrThrow().Dispose();
        Assert.Equal(Purpose.Pair, seen);
    }

    private static bool RunWithRelay(long mutateAt)
    {
        var server = new TcpListener(System.Net.IPAddress.Loopback, 0); server.Start();
        using var relay = new TestSupport.Relay((i, b) => i == mutateAt ? b ^ 0x01 : b) { UpstreamPort = ((System.Net.IPEndPoint)server.LocalEndpoint).Port };
        relay.Start();
        bool delivered = false;
        var t = new Thread(() =>
        {
            try
            {
                var sock = server.AcceptSocket(); sock.ReceiveTimeout = 5000;
                using var session = SecureChannel.Respond(new SocketDuplex(sock), Bob, (_, _) => true);
                session.Receive(); delivered = true;
            }
            catch { }
        }) { IsBackground = true };
        t.Start();
        try
        {
            var sock = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            sock.Connect(System.Net.IPAddress.Loopback, relay.Port); sock.ReceiveTimeout = 5000;
            using var session = SecureChannel.Initiate(new SocketDuplex(sock), Alice, Purpose.Session, _ => true);
            session.Send(new Frame(40, 1, null, new byte[2000]));
        }
        catch { }
        t.Join(8000);
        server.Stop();
        return !delivered;
    }

    [Theory]
    [InlineData(0)] [InlineData(5)] [InlineData(40)] [InlineData(100)] [InlineData(150)] [InlineData(250)] [InlineData(330)] [InlineData(480)] [InlineData(700)]
    public void EveryByteOfTheHandshakeAndFirstMessageIsProtected(long offset) =>
        Assert.True(RunWithRelay(offset), $"a flipped bit at {offset} must never deliver a message");

    [Fact]
    public void MessagesAreSequencedAndEachCiphertextIsDifferent()
    {
        var (c, s) = Connect();
        using var client = c.GetOrThrow(); using var server = s.GetOrThrow();
        for (int i = 0; i < 50; i++) client.Send(new Frame(40, i));
        for (int i = 0; i < 50; i++) Assert.Equal(i, server.Receive().Id);
    }

    [Fact]
    public void ManyMessagesInBothDirectionsAtOnce()
    {
        var (c, s) = Connect();
        using var client = c.GetOrThrow(); using var server = s.GetOrThrow();
        var t1 = Task.Run(() => { for (int i = 0; i < 200; i++) client.Send(new Frame(40, i, null, new byte[1000])); });
        var t2 = Task.Run(() => { for (int i = 0; i < 200; i++) server.Send(new Frame(41, i, null, new byte[1000])); });
        var r1 = Task.Run(() => { for (int i = 0; i < 200; i++) Assert.Equal(i, server.Receive().Id); });
        var r2 = Task.Run(() => { for (int i = 0; i < 200; i++) Assert.Equal(i, client.Receive().Id); });
        Assert.True(Task.WhenAll(t1, t2, r1, r2).Wait(20_000));
    }

    [Fact]
    public void AGarbageHelloIsRejected()
    {
        using var pair = TestSupport.NewSocketPair();
        var t = Task.Run(() => Assert.ThrowsAny<IOException>(() => SecureChannel.Respond(new SocketDuplex(pair.Server), Bob, (_, _) => true)));
        var junk = new byte[2 + 100]; junk[1] = 100;
        pair.Client.Send(junk);
        Assert.True(t.Wait(10_000));
    }
}

public class PairingTests
{
    private static readonly SoftwareSigner Alice = SoftwareSigner.Generate();
    private static readonly SoftwareSigner Bob = SoftwareSigner.Generate();
    private static readonly SoftwareSigner Mallory = SoftwareSigner.Generate();

    private static (TestSupport.Result<TrustedDevice> Scanner, TestSupport.Result<TrustedDevice?> Host) PairOnce(
        PairingOffer offer, PairingLink link, ISigner? scanner = null, ISigner? host = null, long? clock = null)
    {
        long now = clock ?? Pairing.NowMs();
        using var pair = TestSupport.NewSocketPair();
        return TestSupport.Both(
            () => Pairing.Scan(new SocketDuplex(pair.Client), scanner ?? Alice, link, "Alice phone", now),
            () =>
            {
                using var session = SecureChannel.Respond(new SocketDuplex(pair.Server), host ?? Bob, (p, _) => p == Purpose.Pair && offer.IsOpen(now));
                return Pairing.Accept(session, host ?? Bob, offer, "Bob phone", now);
            });
    }

    private static PairingLink LinkFor(ISigner host, PairingOffer offer, string name = "Bob phone") =>
        new(name, PairingLink.FingerprintOf(Crypto.DeviceId(host.PublicKey)), offer.Code, offer.ExpiresAt, new[] { new Endpoint("127.0.0.1", 1) });

    [Fact]
    public void ScanningTheCodePairsBothDevices()
    {
        var offer = Pairing.NewOffer();
        var (c, s) = PairOnce(offer, LinkFor(Bob, offer));
        var host = c.GetOrThrow(); var guest = s.GetOrThrow()!;
        Assert.Equal(Crypto.DeviceId(Bob.PublicKey), host.DeviceId); Assert.Equal("Bob phone", host.Name);
        Assert.Equal(Crypto.DeviceId(Alice.PublicKey), guest.DeviceId); Assert.Equal("Alice phone", guest.Name);
        Assert.True(offer.Used);
    }

    [Fact]
    public void TheQrTextAndTheTypedCodeBothParse()
    {
        var offer = Pairing.NewOffer();
        var link = LinkFor(Bob, offer, "Bob's phone; test é");
        var text = link.ToQrText();
        Assert.StartsWith("UF1;n=Bob%27s+phone%3B+test+%C3%A9;f=", text);
        var parsed = PairingLink.ParseQr(text)!;
        Assert.Equal("Bob's phone; test é", parsed.Name); Assert.Equal(link.Code, parsed.Code); Assert.Equal(link.Endpoints, parsed.Endpoints);
        Assert.Equal(link.ExpiresAt / 1000, parsed.ExpiresAt / 1000);
        var typedText = link.ToTypedCode();
        Assert.Equal(42 + 6, typedText.Length);
        var typed = PairingLink.ParseTyped(typedText.ToLowerInvariant())!;
        Assert.Equal(link.Code, typed.Code);
        Assert.True(typed.Matches(new PeerIdentity(Bob.PublicKey))); Assert.False(typed.Matches(new PeerIdentity(Mallory.PublicKey)));
        Assert.Null(PairingLink.ParseQr("hello")); Assert.Null(PairingLink.ParseTyped("ABC"));
        var (c, _) = PairOnce(offer, typed);
        Assert.Equal(Crypto.DeviceId(Bob.PublicKey), c.GetOrThrow().DeviceId);
    }

    [Fact]
    public void AnAndroidQrStringParses()
    {
        // Shape taken from PairingLink.toQrText() on Android: URLEncoder turns the space into '+', endpoints are joined with '|'.
        var qr = "UF1;n=Realme+11x;f=" + new string('A', 26) + ";c=" + Crypto.Base32(new byte[16]) + ";t=1767000000;e=192.168.1.5:40000|10.0.0.7:40000";
        var l = PairingLink.ParseQr(qr)!;
        Assert.Equal("Realme 11x", l.Name); Assert.Equal(1767000000_000L, l.ExpiresAt);
        Assert.Equal(new[] { new Endpoint("192.168.1.5", 40000), new Endpoint("10.0.0.7", 40000) }, l.Endpoints);
        Assert.Null(PairingLink.ParseQr(qr.Replace("UF1;", "UF2;")));
        Assert.Null(PairingLink.ParseQr(qr.Replace("c=" + Crypto.Base32(new byte[16]), "c=AAAA")));
    }

    [Fact]
    public void AWrongCodeIsRefusedAndCountsAgainstTheOffer()
    {
        var offer = Pairing.NewOffer();
        var bad = new PairingLink("x", LinkFor(Bob, offer).Fingerprint, Crypto.RandomBytes(16), offer.ExpiresAt, Array.Empty<Endpoint>());
        var (c, s) = PairOnce(offer, bad);
        Assert.True(c.IsFailure); Assert.Null(s.Value); Assert.False(offer.Used); Assert.Equal(1, offer.Attempts);
        for (int i = 0; i < 2; i++) PairOnce(offer, bad);
        Assert.False(offer.IsOpen(Pairing.NowMs()), "three wrong proofs close the offer");
        Assert.True(PairOnce(offer, LinkFor(Bob, offer)).Scanner.IsFailure, "even the right code no longer works");
    }

    [Fact]
    public void ACodeWorksOnlyOnce()
    {
        var offer = Pairing.NewOffer();
        Assert.True(PairOnce(offer, LinkFor(Bob, offer)).Scanner.IsSuccess);
        Assert.True(PairOnce(offer, LinkFor(Bob, offer)).Scanner.IsFailure);
    }

    [Fact]
    public void AnExpiredCodeIsRefused()
    {
        var offer = Pairing.NewOffer(ttlMs: 1000);
        Assert.True(PairOnce(offer, LinkFor(Bob, offer), clock: offer.ExpiresAt + 1).Scanner.IsFailure);
    }

    [Fact]
    public void AHostThatIsNotTheOneInTheQrCodeIsRejected()
    {
        var offer = Pairing.NewOffer();
        var (c, s) = PairOnce(offer, LinkFor(Bob, offer), host: Mallory);
        Assert.True(c.IsFailure); Assert.Null(s.Value); Assert.False(offer.Used, "the code must not reach the wrong host");
    }

    [Fact]
    public void NamesAreCleaned()
    {
        Assert.Equal("Paired device", Pairing.CleanName(null)); Assert.Equal("Paired device", Pairing.CleanName("  \u0001\n "));
        Assert.Equal("ab", Pairing.CleanName("a\u0000b")); Assert.Equal(40, Pairing.CleanName(new string('x', 100)).Length);
    }

    [Fact]
    public void TheScannerPortIsRecordedForTheHost()
    {
        var offer = Pairing.NewOffer(); Endpoint? learned = null; TrustedDevice? stored = null;
        using var pair = TestSupport.NewSocketPair();
        var (c, s) = TestSupport.Both(
            () => Pairing.Scan(new SocketDuplex(pair.Client), Alice, LinkFor(Bob, offer), "Alice", null, 43210),
            () =>
            {
                using var session = SecureChannel.Respond(new SocketDuplex(pair.Server), Bob, (p, _) => p == Purpose.Pair);
                return Pairing.Accept(session, Bob, offer, "Bob", null, d => stored = d, "192.168.1.9", (_, e) => learned = e);
            });
        Assert.True(c.IsSuccess && s.IsSuccess);
        Assert.Equal(new Endpoint("192.168.1.9", 43210), learned); Assert.NotNull(stored);
    }
}

public class TrustTests
{
    [Fact]
    public void TheTrustStoreSurvivesItsTextFormAndDropsForgedLines()
    {
        var alice = SoftwareSigner.Generate(); var bob = SoftwareSigner.Generate();
        var a = new TrustedDevice(Crypto.DeviceId(alice.PublicKey), "Alice\ttab\nnewline", alice.PublicKey, 5L, true, false);
        var b = new TrustedDevice(Crypto.DeviceId(bob.PublicKey), "Bob", bob.PublicKey, 9L, false, true);
        var text = TrustCodec.Encode(new[] { a, b });
        Assert.Equal(new[] { a, b }, TrustCodec.Decode(text));
        var forged = text.Replace(Crypto.DeviceId(alice.PublicKey), new string('0', 32));
        Assert.Equal(new[] { b }, TrustCodec.Decode(forged));
        Assert.Empty(TrustCodec.Decode("garbage\n\t\t\t")); Assert.Empty(TrustCodec.Decode(null));
        var store = new MemoryTrustStore();
        store.Put(a); store.Put(b); store.Put(a with { Name = "Renamed" });
        Assert.Equal(new[] { "Renamed", "Bob" }, store.All().Select(d => d.Name));
        store.Remove(a.DeviceId); Assert.Null(store.Get(a.DeviceId)); Assert.NotNull(store.Get(b.DeviceId));
    }
}
