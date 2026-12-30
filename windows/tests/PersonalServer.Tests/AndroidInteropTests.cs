using System.Collections.Concurrent;
using System.Net;
using System.Security.Cryptography;
using PersonalServer.Protocol;
using PersonalServer.Tests.Support;

namespace PersonalServer.Tests;

/// <summary>
/// The Windows protocol code against the REAL Android classes (com.personalserver.app.device.*), in both directions, over real loopback TCP.
/// Skipped automatically when the Android classes are not available (see tests/AndroidInterop/README.md).
/// </summary>
public class AndroidHostInteropTests
{
    private static byte[] Det(int size, int seed) { var b = new byte[size]; for (int i = 0; i < size; i++) b[i] = (byte)(i * seed); return b; }

    private static RpcClient Connect(AndroidPeerProcess a, ISigner me) =>
        LanClient.Connect(new[] { new Endpoint("127.0.0.1", a.HostPort) }, me, new TrustedDevice(a.DeviceId, "Android", a.PublicKey, 1));

    private static void Trust(AndroidPeerProcess a, ISigner me, bool mayChange = false) =>
        Assert.Equal("OK", a.Command($"trust Windows+test+PC {Crypto.B64(me.PublicKey)} {(mayChange ? 1 : 0)}")[0]);

    private static StorageException Fails(Action a) => Assert.Throws<StorageException>(a);

    [AndroidFact]
    public void WindowsTellsAndroidThatCommonStorageChangedAndAndroidTakesTheNotice()
    {
        using var a = new AndroidPeerProcess(); a.StartHost(); a.CsStart("Android");
        using var me = SoftwareSigner.Generate(); a.TrustCs(me.PublicKey, "Windows test PC");
        using var c = Connect(a, me);
        var r = c.Call(PersonalServer.Core.Hub.Notice.Changed, Wire.Fields(("kind", "cs")));
        Assert.Equal(PersonalServer.Core.Hub.Notice.ChangedR, r.Type);
        string ev = ""; for (int i = 0; i < 300 && !a.Events.Any(e => e.StartsWith("NOTICE_EVENT")); i++) Thread.Sleep(10);
        ev = a.Events.First(e => e.StartsWith("NOTICE_EVENT"));
        Assert.Equal($"NOTICE_EVENT {Crypto.DeviceId(me.PublicKey)} cs", ev);
        Assert.Equal(StorageKind.Invalid, Fails(() => c.Call(PersonalServer.Core.Hub.Notice.Changed, Wire.Fields(("kind", "bogus")))).Kind);
    }

    [AndroidFact]
    public void AWindowsDeviceThatIsNotInCommonStorageIsNotBelievedAboutIt()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate(); Trust(a, me);                  // paired, but without the Common Storage flag
        using var c = Connect(a, me);
        Assert.Equal(StorageKind.Denied, Fails(() => c.Call(PersonalServer.Core.Hub.Notice.Changed, Wire.Fields(("kind", "cs")))).Kind);
        Assert.Equal(PersonalServer.Core.Hub.Notice.ChangedR, c.Call(PersonalServer.Core.Hub.Notice.Changed, Wire.Fields(("kind", "files"))).Type);
    }

    [AndroidFact]
    public void AnUntrustedWindowsDeviceIsRefusedByAndroid()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate();
        var e = Assert.ThrowsAny<IOException>(() => Connect(a, me));
        Assert.Contains("not allowed", e.Message);
    }

    [AndroidFact]
    public void ATrustedWindowsDeviceBrowsesAndReadsAndroidFiles()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate(); Trust(a, me);
        using var c = Connect(a, me);
        Assert.Equal(a.DeviceId, c.Peer.DeviceId);

        var root = c.Call(Rpc.List, Wire.Fields(("path", ""), ("from", "0")));
        var rootEntries = EntryCodec.Decode(root.Body);
        Assert.Equal(new[] { "Download" }, rootEntries.Select(e => e.Name).ToArray());   // the app's hidden top folder is not visible
        Assert.Equal("1", root["total"]); Assert.Equal("", root["next"]); Assert.Equal("ask", root["write"]);

        var dl = EntryCodec.Decode(c.Call(Rpc.List, Wire.Fields(("path", "Download"))).Body).OrderBy(e => e.Name, StringComparer.Ordinal).ToList();
        Assert.Equal(new[] { "a.txt", "big.bin", "sub", "ä ü.txt" }, dl.Select(e => e.Name).ToArray());
        Assert.Equal(1_300_000, dl.First(e => e.Name == "big.bin").Size);
        Assert.True(dl.First(e => e.Name == "sub").IsDirectory);
        Assert.Equal("Download/ä ü.txt", dl.First(e => e.Name == "ä ü.txt").Path);

        Assert.Equal("hello", System.Text.Encoding.UTF8.GetString(c.Call(Rpc.Read, Wire.Fields(("path", "Download/a.txt"), ("offset", "0"), ("length", "100"))).Body));
        Assert.Equal("unicode name", System.Text.Encoding.UTF8.GetString(c.Call(Rpc.Read, Wire.Fields(("path", "Download/ä ü.txt"), ("offset", "0"), ("length", "100"))).Body));

        var big = Det(1_300_000, 7);
        var ranged = c.Call(Rpc.Read, Wire.Fields(("path", "Download/big.bin"), ("offset", "300000"), ("length", "50"))).Body;
        Assert.Equal(big[300_000..300_050], ranged);
        var crossing = c.Call(Rpc.Read, Wire.Fields(("path", "Download/big.bin"), ("offset", "262000"), ("length", "400000"))).Body;
        Assert.Equal(Rpc.MaxChunk, crossing.Length);                       // the host caps a read at 256 KiB
        Assert.Equal(big[262_000..(262_000 + Rpc.MaxChunk)], crossing);
        Assert.Empty(c.Call(Rpc.Read, Wire.Fields(("path", "Download/big.bin"), ("offset", "1300000"), ("length", "10"))).Body);

        // a whole file, read the way the Windows drive will read it (piece by piece), matches byte for byte
        var all = new MemoryStream(); long off = 0;
        while (true) { var part = c.Call(Rpc.Read, Wire.Fields(("path", "Download/big.bin"), ("offset", off.ToString()), ("length", Rpc.MaxChunk.ToString()))).Body; if (part.Length == 0) break; all.Write(part); off += part.Length; }
        Assert.Equal(big, all.ToArray());

        var st = EntryCodec.Decode(c.Call(Rpc.Stat, Wire.Fields(("path", "Download/a.txt"))).Body)[0];
        Assert.Equal(5, st.Size); Assert.False(st.IsDirectory);
        foreach (var hidden in new[] { ".PersonalServer", ".FileManager", ".UniversalFiles" })          // the app's own hidden folders (the old names too) are never shown
            Assert.Equal(StorageKind.NotFound, Fails(() => c.Call(Rpc.Stat, Wire.Fields(("path", hidden + "/secret.txt")))).Kind);
        Assert.Equal(StorageKind.Invalid, Fails(() => c.Call(Rpc.List, Wire.Fields(("path", "Download/../..")))).Kind);

        var sp = c.Call(Rpc.Space, Wire.Fields(("path", "")));
        Assert.True(long.Parse(sp["total"]!) > 0);
        var found = EntryCodec.Decode(c.Call(Rpc.Search, Wire.Fields(("path", ""), ("q", "big"), ("limit", "10"))).Body);
        Assert.Contains(found, e => e.Name == "big.bin");
        Assert.Equal(Rpc.Pong, c.Call(Rpc.Ping).Type);
    }

    [AndroidFact]
    public void ChangesAreRefusedUntilTheAndroidOwnerAllowsThemThenWork()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate(); Trust(a, me);
        using var c = Connect(a, me);

        var denied = Fails(() => c.Call(Rpc.Mkdir, Wire.Fields(("path", "Download"), ("name", "New folder"))));
        Assert.Equal(StorageKind.Denied, denied.Kind); Assert.Equal(RemoteErrors.ChangesOff, denied.Message);
        SpinWait.SpinUntil(() => a.Events.Any(e => e.StartsWith("CHANGE_ASKED " + Crypto.DeviceId(me.PublicKey))), 5000);
        Assert.Contains(a.Events, e => e.StartsWith("CHANGE_ASKED"));
        Assert.Equal(StorageKind.Denied, Fails(() => c.Call(Rpc.Put, Wire.Fields(("id", "u1"), ("path", "Download"), ("name", "x.bin"), ("offset", "0"), ("last", "1")))).Kind);

        a.Command($"allow-change {Crypto.DeviceId(me.PublicKey)} 1");
        Assert.Equal("1", c.Call(Rpc.List, Wire.Fields(("path", "Download")))["write"]);
        var made = EntryCodec.Decode(c.Call(Rpc.Mkdir, Wire.Fields(("path", "Download"), ("name", "New folder"))).Body)[0];
        Assert.True(made.IsDirectory); Assert.Equal("Download/New folder", made.Path);

        // upload 600,000 bytes in 3 in-order pieces
        var data = Det(600_000, 13); var id = "up-" + Guid.NewGuid().ToString("N")[..8];
        long sent = 0; Frame? last = null;
        while (sent < data.Length)
        {
            int n = (int)Math.Min(Rpc.MaxChunk, data.Length - sent);
            bool isLast = sent + n == data.Length;
            var f = Wire.Fields(("id", id), ("offset", sent.ToString()), ("path", "Download/New folder"), ("name", "upload.bin"), ("mtime", "1700000000000"), ("size", data.Length.ToString()));
            if (isLast) f["last"] = "1";
            last = c.Call(Rpc.Put, f, data[(int)sent..(int)(sent + n)]);
            sent += n;
            Assert.Equal(sent.ToString(), last["written"]);
        }
        var done = EntryCodec.Decode(last!.Body)[0];
        Assert.Equal("upload.bin", done.Name); Assert.Equal(600_000, done.Size);
        var sha = a.Command("file-sha " + AndroidPeerProcess.Enc("Download/New folder/upload.bin"))[0].Split(' ');
        Assert.Equal("SHA", sha[0]); Assert.Equal("600000", sha[2]); Assert.Equal(Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant(), sha[3]);

        // the same name again is refused; an out-of-order piece is refused and leaves nothing behind
        Assert.Equal(StorageKind.Exists, Fails(() => c.Call(Rpc.Put, Wire.Fields(("id", "dup"), ("path", "Download/New folder"), ("name", "upload.bin"), ("offset", "0"), ("size", "1")), new byte[1])).Kind);
        c.Call(Rpc.Put, Wire.Fields(("id", "ooo"), ("path", "Download"), ("name", "ooo.bin"), ("offset", "0"), ("size", "10")), new byte[5]);
        Assert.Equal(StorageKind.Invalid, Fails(() => c.Call(Rpc.Put, Wire.Fields(("id", "ooo"), ("offset", "9"), ("last", "1")), new byte[1])).Kind);
        Assert.Equal("MISSING", a.Command("file-sha Download/ooo.bin")[0].Split(' ')[0]);
        c.Call(Rpc.Put, Wire.Fields(("id", "ab"), ("path", "Download"), ("name", "ab.bin"), ("offset", "0")), new byte[3]);
        c.Call(Rpc.Put, Wire.Fields(("id", "ab"), ("abort", "1")));
        Assert.Equal("MISSING", a.Command("file-sha Download/ab.bin")[0].Split(' ')[0]);

        var renamed = EntryCodec.Decode(c.Call(Rpc.Rename, Wire.Fields(("path", "Download/New folder/upload.bin"), ("name", "renamed.bin"))).Body)[0];
        Assert.Equal("renamed.bin", renamed.Name);
        var moved = EntryCodec.Decode(c.Call(Rpc.Move, Wire.Fields(("path", "Download/New folder/renamed.bin"), ("to", "Download/sub"))).Body)[0];
        Assert.Equal("Download/sub/renamed.bin", moved.Path);
        Assert.Equal("0", c.Call(Rpc.Delete, Wire.Fields(("path", "Download/sub/renamed.bin")))["trashed"]);
        Assert.Equal("MISSING", a.Command("file-sha Download/sub/renamed.bin")[0].Split(' ')[0]);
        Assert.Equal(StorageKind.Invalid, Fails(() => c.Call(Rpc.Rename, Wire.Fields(("path", "Download/a.txt"), ("name", "bad/name")))).Kind);
    }

    [AndroidFact]
    public void ASessionToAnAndroidDeviceThatIsNotSharingGetsTheReason()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate(); Trust(a, me);
        using var c = Connect(a, me);
        a.Command("sharing 0");
        var e = Fails(() => c.Call(Rpc.List, Wire.Fields(("path", ""))));
        Assert.Equal(StorageKind.Denied, e.Kind); Assert.Equal(RemoteErrors.NotSharing, e.Message);
        Assert.Contains("isn't sharing", RemoteErrors.Explain(e, "Realme").Message);
        Assert.Equal(StorageKind.Denied, Fails(() => c.Call(Rpc.Space, Wire.Fields(("path", "")))).Kind);
        Assert.Equal(Rpc.Pong, c.Call(Rpc.Ping).Type);
        a.Command("sharing 1");
        Assert.Equal(Rpc.ListR, c.Call(Rpc.List, Wire.Fields(("path", ""))).Type);
    }

    [AndroidFact]
    public void WindowsScansTheQrCodeAndroidShowsAndBothSidesTrustEachOther()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate();
        var offer = a.Command("offer")[0].Split(' ');
        var qr = AndroidPeerProcess.Dec(offer[1]);
        var link = PairingLink.ParseQr(qr)!;
        Assert.NotNull(link);
        Assert.Equal("Android test phone", link.Name);
        Assert.Equal(new[] { new Endpoint("127.0.0.1", a.HostPort) }, link.Endpoints);
        Assert.Equal(qr, link.ToQrText());                                    // our writer reproduces Android's text exactly
        Assert.Equal(offer[2], link.ToTypedCode());                           // and the typed code
        var host = LanClient.Pair(link, Array.Empty<Endpoint>(), me, "Windows test PC", null, 51234);
        Assert.Equal(a.DeviceId, host.DeviceId); Assert.Equal("Android test phone", host.Name);

        SpinWait.SpinUntil(() => a.Events.Any(e => e.StartsWith("PAIRED_EVENT")) && a.Events.Any(e => e.StartsWith("ENDPOINT_EVENT")), 5000);
        Assert.Contains(a.Events, e => e == $"PAIRED_EVENT {Crypto.DeviceId(me.PublicKey)} Windows+test+PC");
        Assert.Contains(a.Events, e => e == $"ENDPOINT_EVENT {Crypto.DeviceId(me.PublicKey)} 127.0.0.1 51234");
        var trusted = a.Command("trusted");
        Assert.Contains(trusted, l => l.StartsWith("TRUSTED " + Crypto.DeviceId(me.PublicKey)));
        using var c = LanClient.Connect(new[] { new Endpoint("127.0.0.1", a.HostPort) }, me, host);   // the stored identity is accepted
        Assert.Equal(Rpc.ListR, c.Call(Rpc.List, Wire.Fields(("path", ""))).Type);
    }

    [AndroidFact]
    public void WindowsPairsWithAnAndroidTypedCodeAndWrongCodesAreRefused()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate();
        var offer = a.Command("offer")[0].Split(' ');
        var typed = PairingLink.ParseTyped(offer[2])!;
        var wrong = new PairingLink("x", typed.Fingerprint, Crypto.RandomBytes(16), long.MaxValue, Array.Empty<Endpoint>());
        var ep = new[] { new Endpoint("127.0.0.1", a.HostPort) };
        Assert.Contains("not right", Assert.ThrowsAny<IOException>(() => LanClient.Pair(wrong, ep, me, "Windows test PC")).Message);
        var ok = LanClient.Pair(typed, ep, me, "Windows test PC");
        Assert.Equal(a.DeviceId, ok.DeviceId);
        Assert.ThrowsAny<IOException>(() => LanClient.Pair(typed, ep, me, "Windows test PC"));      // single use
    }

    [AndroidFact]
    public void AfterThreeWrongProofsAndroidClosesTheOffer()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate();
        var offer = a.Command("offer")[0].Split(' ');
        var good = PairingLink.ParseQr(AndroidPeerProcess.Dec(offer[1]))!;
        var bad = new PairingLink("x", good.Fingerprint, Crypto.RandomBytes(16), good.ExpiresAt, good.Endpoints);
        for (int i = 0; i < 3; i++) Assert.ThrowsAny<IOException>(() => LanClient.Pair(bad, Array.Empty<Endpoint>(), me, "W"));
        Assert.ThrowsAny<IOException>(() => LanClient.Pair(good, Array.Empty<Endpoint>(), me, "W"));
    }
}

public class AndroidClientInteropTests
{
    private sealed class WindowsHost : IDisposable
    {
        public SoftwareSigner Signer { get; } = SoftwareSigner.Generate();
        public MemoryTrustStore Trust { get; } = new();
        public MemoryHostFiles Files { get; } = new();
        public LanHost Host { get; }
        public int Port { get; }
        public volatile PairingOffer? Offer;
        public List<TrustedDevice> Paired { get; } = new();
        public List<(TrustedDevice, Endpoint)> Endpoints { get; } = new();
        public bool MayChange; public bool Sharing = true;
        public List<string> Asked { get; } = new();
        public ConcurrentQueue<(string Id, string Kind)> Notices { get; } = new();

        public WindowsHost()
        {
            var notices = new PersonalServer.Core.Hub.NoticeHandler(Trust, (id, kind) => Notices.Enqueue((id, kind)));
            var fileHandler = new FileRequestHandler(Files, _ => MayChange, p => Asked.Add(p.DeviceId));
            var off = new SharingOffHandler(p => Asked.Add("sharing:" + p.DeviceId));
            Host = new LanHost(Signer, Trust, () => "Windows test PC", () => Sharing ? new IRequestHandler[] { notices, fileHandler } : new IRequestHandler[] { notices, off },
                () => Offer, d => Paired.Add(d), () => true, null, (d, e) => Endpoints.Add((d, e)));
            Port = Host.Start(0, IPAddress.Loopback);
        }
        public void Dispose() { Host.Stop(); Signer.Dispose(); }
    }

    [AndroidFact]
    public void AndroidConnectsToTheWindowsHostAndBrowsesReadsAndUploads()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Files.AddFile("Docs/readme.txt", System.Text.Encoding.UTF8.GetBytes("hello from windows"), 1_700_000_123_000);
        w.Files.AddFile("Docs/ä ü.bin", Enumerable.Range(0, 700_000).Select(i => (byte)(i * 3)).ToArray());
        w.Trust.Put(new TrustedDevice(a.DeviceId, "Android", a.PublicKey, 1));

        var r = a.Command($"connect {w.Port} {Crypto.B64(w.Signer.PublicKey)}")[0];
        Assert.Equal("CONNECTED", r);

        var list = a.Rpc(Rpc.List, new() { ["path"] = "Docs" });
        Assert.False(list.IsError, list.ErrorMessage);
        Assert.Equal(new[] { "readme.txt", "ä ü.bin" }, list.Entries.Select(e => e.Name).OrderBy(x => x, StringComparer.Ordinal).ToArray());
        Assert.Equal("ask", list.Fields["write"]);
        Assert.Equal(1_700_000_123_000, list.Entries.First(e => e.Name == "readme.txt").ModifiedAt);

        var rd = a.Rpc(Rpc.Read, new() { ["path"] = "Docs/readme.txt", ["offset"] = "6", ["length"] = "4" });
        Assert.Equal(4, rd.BodyLength);
        Assert.Equal(Convert.ToHexString(SHA256.HashData(System.Text.Encoding.UTF8.GetBytes("from"))).ToLowerInvariant(), rd.BodySha);

        var denied = a.Rpc(Rpc.Mkdir, new() { ["path"] = "Docs", ["name"] = "nope" });
        Assert.Equal("DENIED", denied.ErrorKind); Assert.Equal(RemoteErrors.ChangesOff, denied.ErrorMessage);
        Assert.NotEmpty(w.Asked);

        w.MayChange = true;
        var mk = a.Rpc(Rpc.Mkdir, new() { ["path"] = "Docs", ["name"] = "from android" });
        Assert.False(mk.IsError, mk.ErrorMessage); Assert.Equal("from android", mk.Entries[0].Name);

        var payload = new byte[5000]; new Random(5).NextBytes(payload);
        var put = a.Rpc(Rpc.Put, new() { ["id"] = "a1", ["offset"] = "0", ["path"] = "Docs/from android", ["name"] = "p.bin", ["mtime"] = "1700000000000", ["size"] = "5000", ["last"] = "1" }, payload);
        Assert.False(put.IsError, put.ErrorMessage);
        Assert.Equal(payload, w.Files.Get("Docs/from android/p.bin"));

        Assert.Equal("EXISTS", a.Rpc(Rpc.Put, new() { ["id"] = "a2", ["offset"] = "0", ["path"] = "Docs/from android", ["name"] = "p.bin", ["last"] = "1" }, new byte[1]).ErrorKind);
        Assert.Equal("NOT_FOUND", a.Rpc(Rpc.Stat, new() { ["path"] = "Docs/nothing" }).ErrorKind);
        Assert.Equal(Rpc.Pong, a.Rpc(Rpc.Ping).Type);

        w.Sharing = false;
        var off = a.Rpc(Rpc.List, new() { ["path"] = "" });
        Assert.Equal("DENIED", off.ErrorKind); Assert.Equal(RemoteErrors.NotSharing, off.ErrorMessage);
    }

    [AndroidFact]
    public void AndroidTellsWindowsThatCommonStorageChangedAndWindowsTakesTheNotice()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Trust.Put(new TrustedDevice(a.DeviceId, "Android", a.PublicKey, 1, CommonStorage: true));
        Assert.Equal("CONNECTED", a.Command($"connect {w.Port} {Crypto.B64(w.Signer.PublicKey)}")[0]);
        var r = a.Rpc(PersonalServer.Core.Hub.Notice.Changed, new() { ["kind"] = "cs" });
        Assert.False(r.IsError, r.ErrorMessage); Assert.Equal(PersonalServer.Core.Hub.Notice.ChangedR, r.Type);
        Assert.Equal((a.DeviceId, "cs"), Assert.Single(w.Notices));

        Assert.Equal("INVALID", a.Rpc(PersonalServer.Core.Hub.Notice.Changed, new() { ["kind"] = "bogus" }).ErrorKind);
        Assert.Equal("INVALID", a.Rpc(PersonalServer.Core.Hub.Notice.Changed).ErrorKind);
    }

    [AndroidFact]
    public void AnAndroidDeviceThatIsNotInCommonStorageCannotSayItChangedButCanSayFilesChanged()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Trust.Put(new TrustedDevice(a.DeviceId, "Android", a.PublicKey, 1));
        Assert.Equal("CONNECTED", a.Command($"connect {w.Port} {Crypto.B64(w.Signer.PublicKey)}")[0]);
        Assert.Equal("DENIED", a.Rpc(PersonalServer.Core.Hub.Notice.Changed, new() { ["kind"] = "cs" }).ErrorKind);
        Assert.Empty(w.Notices);
        Assert.False(a.Rpc(PersonalServer.Core.Hub.Notice.Changed, new() { ["kind"] = "files" }).IsError);
        Assert.Equal((a.DeviceId, "files"), Assert.Single(w.Notices));
    }

    [AndroidFact]
    public void AnAndroidDeviceThatIsNotPairedIsRefusedByTheWindowsHost()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        var r = a.Command($"connect {w.Port} {Crypto.B64(w.Signer.PublicKey)}")[0];
        Assert.StartsWith("CONNECT_FAILED", r);
        Assert.Contains("not+allowed", r);
    }

    [AndroidFact]
    public void AndroidScansTheQrCodeThatWindowsShowsAndWindowsRemembersTheAddress()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Offer = Pairing.NewOffer();
        var link = new PairingLink("Windows test PC", PairingLink.FingerprintOf(Crypto.DeviceId(w.Signer.PublicKey)), w.Offer.Code, w.Offer.ExpiresAt, new[] { new Endpoint("127.0.0.1", w.Port) });
        var r = a.Command($"pair-scan {AndroidPeerProcess.Enc(link.ToQrText())} - 40123")[0].Split(' ');
        Assert.Equal("PAIRED", r[0]); Assert.Equal(Crypto.DeviceId(w.Signer.PublicKey), r[1]); Assert.Equal("Windows+test+PC", r[2]);

        for (int i = 0; i < 200 && w.Paired.Count == 0; i++) Thread.Sleep(10);   // the "paired" notification runs just after the reply is sent
        Assert.Single(w.Paired);
        Assert.Equal(a.DeviceId, w.Paired[0].DeviceId); Assert.Equal("Android test phone", w.Paired[0].Name);
        Assert.False(w.Paired[0].CommonStorage, "a new peer must not take part in Common Storage until the owner agrees");
        Assert.NotNull(w.Trust.Get(a.DeviceId));
        Assert.Equal(new Endpoint("127.0.0.1", 40123), w.Endpoints.Single().Item2);
        Assert.True(w.Offer.Used);

        Assert.Equal("CONNECTED", a.Command($"connect {w.Port} {Crypto.B64(w.Signer.PublicKey)}")[0]);
        Assert.False(a.Rpc(Rpc.List, new() { ["path"] = "" }).IsError);
    }

    [AndroidFact]
    public void AndroidPairsWithATypedCodeShownByWindows()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Offer = Pairing.NewOffer();
        var link = new PairingLink("Windows test PC", PairingLink.FingerprintOf(Crypto.DeviceId(w.Signer.PublicKey)), w.Offer.Code, w.Offer.ExpiresAt, Array.Empty<Endpoint>());
        var r = a.Command($"pair-scan {link.ToTypedCode()} 127.0.0.1:{w.Port} 0")[0].Split(' ');
        Assert.Equal("PAIRED", r[0]);
        Assert.NotNull(w.Trust.Get(a.DeviceId));                    // stored before the phone was told it worked (no race with its first connection)
        for (int i = 0; i < 200 && w.Paired.Count == 0; i++) Thread.Sleep(10);   // the "paired" notification runs just after the reply is sent
        Assert.Single(w.Paired);
        Assert.Empty(w.Endpoints);          // port 0 = the phone does not listen yet
    }

    [AndroidFact]
    public void AndroidRefusesAWindowsHostThatIsNotTheOneInTheCode()
    {
        using var a = new AndroidPeerProcess();
        using var w = new WindowsHost();
        w.Offer = Pairing.NewOffer();
        var other = SoftwareSigner.Generate();
        var link = new PairingLink("Someone else", PairingLink.FingerprintOf(Crypto.DeviceId(other.PublicKey)), w.Offer.Code, w.Offer.ExpiresAt, new[] { new Endpoint("127.0.0.1", w.Port) });
        var r = a.Command($"pair-scan {AndroidPeerProcess.Enc(link.ToQrText())} - 0")[0];
        Assert.StartsWith("PAIR_FAILED", r);
        Assert.Empty(w.Paired); Assert.False(w.Offer.Used);
    }
}
