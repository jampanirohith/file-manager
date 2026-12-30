using System.Net;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;

namespace PersonalServer.Tests;

/// <summary>
/// The Windows Common Storage engine against the REAL Android engine (com.personalserver.app.commonstorage.CommonEngine / CsHandler / CommonSync),
/// in both directions over real loopback TCP. Skipped when the Android classes are not available (see tests/AndroidInterop/README.md).
/// </summary>
public class AndroidCommonStorageTests : IDisposable
{
    private const long T0 = 1_700_000_000_000;
    private readonly List<IDisposable> _cleanup = new();
    public void Dispose() { foreach (var c in _cleanup) { try { c.Dispose(); } catch (Exception) { } } }

    private sealed class Rig : IDisposable
    {
        public AndroidPeerProcess Android { get; } = new();
        public Replica Win { get; }
        public LanHost Host { get; }
        public int Port { get; }

        public Rig(Func<EngineOptions, EngineOptions>? tweak = null, bool androidMayUseCs = true)
        {
            Win = new Replica("PC", tweak);
            Android.StartHost();
            Android.CsStart("Phone");
            Android.TrustCs(Win.Signer.PublicKey, "PC");
            Win.Trust.Put(new TrustedDevice(Android.DeviceId, "Phone", Android.PublicKey, 1, CommonStorage: androidMayUseCs, MayChange: true));
            var handler = new CsHandler(Win.Engine, Win.Trust);
            Host = new LanHost(Win.Signer, Win.Trust, () => "PC", () => new IRequestHandler[] { handler }, () => null, _ => { });
            Port = Host.Start(0, IPAddress.Loopback);
        }

        /// <summary>The PC contacts the phone (what the Windows app does).</summary>
        public SyncReport SyncFromPc()
        {
            using var rpc = LanClient.Connect(new[] { new Endpoint("127.0.0.1", Android.HostPort) }, Win.Signer, new TrustedDevice(Android.DeviceId, "Phone", Android.PublicKey, 1));
            return new CommonSync(Win.Engine, rpc, Android.DeviceId).Run();
        }

        /// <summary>The phone contacts the PC (what Android does on its own schedule).</summary>
        public AndroidPeerProcess.AndroidSyncResult SyncFromPhone()
        {
            Assert.Equal("CONNECTED", Android.Command($"connect {Port} {Crypto.B64(Win.Signer.PublicKey)}")[0]);
            return Android.CsSync(Win.Id);
        }

        public void SettleBoth(int rounds = 5)
        {
            for (int i = 0; i < rounds; i++)
            {
                var a = SyncFromPc(); var b = SyncFromPhone();
                Assert.Null(b.ErrorKind);
                if (!a.DidAnything && !b.DidAnything && a.Failed.Count == 0 && b.Failed.Count == 0) return;
            }
        }

        public void AssertSameFiles() => Assert.Equal(Android.CsListing(), Win.Listing());
        public void Dispose() { Host.Stop(); Android.Dispose(); Win.Dispose(); }
    }

    private Rig NewRig(Func<EngineOptions, EngineOptions>? tweak = null) { var r = new Rig(tweak); _cleanup.Add(r); return r; }

    [AndroidFact]
    public void FirstSyncMakesBothSidesIdenticalIncludingBigUnicodeEmptyAndDeepFiles()
    {
        var r = NewRig();
        r.Android.CsWrite("music/big.bin", 700_000, 7, T0); r.Android.CsText("docs/ä ü 日本.txt", "unicode name ✓", T0); r.Android.CsMkdir("empty"); r.Android.CsText("deep/a/b/c.txt", "deep", T0);
        r.Win.Write("win/only.txt", "from pc", T0); r.Win.Write("win/big2.bin", Replica.Det(600_000, 5), T0);

        var rep = r.SyncFromPc();
        Assert.Empty(rep.Failed);
        Assert.True(rep.Pulled >= 4 && rep.Pushed >= 2, rep.ToString());
        r.AssertSameFiles();
        Assert.Contains("empty/", r.Win.Listing());

        var quiet = r.SyncFromPhone();
        Assert.Null(quiet.ErrorKind); Assert.False(quiet.DidAnything); Assert.Empty(quiet.Failed);
        Assert.False(r.SyncFromPc().DidAnything);
        r.AssertSameFiles();
    }

    [AndroidFact]
    public void EditsTravelBothWaysAndOnlyEditedFilesMove()
    {
        var r = NewRig();
        r.Android.CsText("n.txt", "v1", T0); r.Win.Write("w.txt", "w1", T0); r.Android.CsText("same.txt", "same", T0);
        r.SettleBoth();
        r.Android.CsText("n.txt", "phone edit", T0 + 100_000);
        r.Win.Write("w.txt", "pc edit!", T0 + 200_000);
        var a = r.SyncFromPc();
        Assert.Equal(1, a.Pulled); Assert.Equal(1, a.Pushed); Assert.Empty(a.Failed);
        r.AssertSameFiles();
        Assert.Equal("phone edit", r.Win.Read("n.txt"));
        Assert.False(r.SyncFromPhone().DidAnything);
    }

    [AndroidFact]
    public void DeletionsTravelBothWaysAndThePcKeepsTheFileInItsBin()
    {
        var r = NewRig();
        r.Android.CsText("from-phone.txt", "p", T0); r.Win.Write("from-pc.txt", "w", T0); r.Android.CsText("d/inner.txt", "i", T0);
        r.SettleBoth();
        r.Android.CsScan();
        r.Android.CsRemove("from-phone.txt"); r.Android.CsRemove("d"); Thread.Sleep(10);
        r.Win.Remove("from-pc.txt"); r.Win.Now += 5000;
        var rep = r.SyncFromPc();
        Assert.Empty(rep.Failed);
        r.AssertSameFiles();
        Assert.Empty(r.Win.Listing());
        Assert.True(r.Win.Bin.Count >= 2, "files deleted on the phone must be moved to the Recycle Bin, found " + r.Win.Bin.Count);
        var phone = r.Android.CsEntries();
        Assert.True(phone.Single(e => e.Path == "from-pc.txt").Deleted);
        Assert.True(phone.Single(e => e.Path == "from-phone.txt").Deleted);
        r.SettleBoth(); r.AssertSameFiles();
    }

    [AndroidTheory]
    [InlineData(true)] [InlineData(false)]
    public void ASimultaneousEditKeepsBothVersionsOnBothDevices(bool pcSyncsFirst)
    {
        var r = NewRig();
        r.Android.CsText("doc.txt", "start", T0); r.SettleBoth();
        r.Android.CsText("doc.txt", "phone edit", T0 + 100_000);          // older
        r.Win.Write("doc.txt", "pc edit", T0 + 200_000);                  // newer: keeps the name
        r.Win.Now += 1000;
        if (pcSyncsFirst) r.SyncFromPc(); else Assert.Null(r.SyncFromPhone().ErrorKind);
        r.SettleBoth();
        r.AssertSameFiles();
        var listing = r.Win.Tree();
        Assert.Equal(new[] { "doc (conflict from Phone).txt", "doc.txt" }, listing);
        Assert.Equal("pc edit", r.Win.Read("doc.txt"));
        Assert.Equal("phone edit", r.Win.Read("doc (conflict from Phone).txt"));
        Assert.False(r.SyncFromPc().DidAnything); Assert.False(r.SyncFromPhone().DidAnything);
    }

    [AndroidTheory]
    [InlineData(true)] [InlineData(false)]
    public void AnEditBeatsADeleteAcrossThePlatforms(bool phoneEdits)
    {
        var r = NewRig();
        r.Android.CsText("f.txt", "start", T0); r.SettleBoth();
        if (phoneEdits) { r.Android.CsText("f.txt", "edited on phone", T0 + 100_000); r.Win.Remove("f.txt"); }
        else { r.Win.Write("f.txt", "edited on pc", T0 + 100_000); r.Android.CsRemove("f.txt"); r.Android.CsScan(); }
        r.Win.Now += 1000;
        r.SettleBoth();
        r.AssertSameFiles();
        Assert.True(r.Win.Has("f.txt"));
        Assert.Contains(phoneEdits ? "phone" : "pc", r.Win.Read("f.txt"));
    }

    [AndroidFact]
    public void ARenameOnThePcCostsNoTransferAndTheOldNameIsRemovedOnThePhone()
    {
        var r = NewRig();
        r.Win.Write("big.bin", Replica.Det(800_000, 3), T0); r.SettleBoth();
        File.Move(r.Win.Full("big.bin"), r.Win.Full("renamed.bin")); r.Win.Now += 1000;
        var rep = r.SyncFromPc();
        Assert.Empty(rep.Failed);
        Assert.Equal(0, rep.Bytes);
        r.AssertSameFiles();
        Assert.Equal(new[] { "renamed.bin|800000|" + Replica.Sha(Replica.Det(800_000, 3)) }, r.Android.CsListing());
    }

    [AndroidFact]
    public void ManifestsOverTwoThousandFiveHundredEntriesArePagedInBothDirections()
    {
        var r = NewRig();
        r.Android.CsMany("many", 2600, T0);
        var down = r.SyncFromPc();
        Assert.Empty(down.Failed);
        Assert.Equal(2600, r.Win.Tree().Count(t => t.StartsWith("many/f")));
        r.AssertSameFiles();

        r.Win.Write("p/seed.txt", "x", T0);
        for (int i = 0; i < 2600; i++) r.Win.Write($"pc/g{i}.txt", ((char)('a' + i % 26)).ToString(), T0);
        r.Win.Now += 1000;
        var up = r.SyncFromPhone();                               // the phone pulls the PC's 2,600+ entries through the PC's byte-paged manifests
        Assert.Null(up.ErrorKind); Assert.Empty(up.Failed);
        r.SettleBoth(); r.AssertSameFiles();
        Assert.Equal(2600, r.Android.CsListing().Count(t => t.StartsWith("pc/g")));
    }

    [AndroidFact]
    public void WithoutFreeSpaceTheWindowsSideAndTheAndroidSidePauseThenResume()
    {
        var r = NewRig();
        r.Win.Write("up.bin", Replica.Det(500_000, 9), T0);
        r.Android.CsFree(100_000);                               // the phone is nearly full
        var rep = r.SyncFromPc();
        Assert.True(rep.Paused >= 1, rep.ToString()); Assert.Empty(r.Android.CsListing());
        r.Android.CsFree(-1);

        r.Android.CsWrite("down.bin", 400_000, 11, T0);
        r.Win.Free = 50_000;
        var rep2 = r.SyncFromPc();
        Assert.True(rep2.Paused >= 1, rep2.ToString()); Assert.False(r.Win.Has("down.bin"));
        r.Win.Free = long.MaxValue / 4;
        r.SettleBoth(); r.AssertSameFiles();
        Assert.True(r.Win.Has("down.bin") && r.Android.CsListing().Any(l => l.StartsWith("up.bin|")));
    }

    [AndroidFact]
    public void ItemsWindowsCannotHoldStayOnThePhoneUntouchedAndAreNeverReportedDeleted()
    {
        var r = NewRig(o => new EngineOptions { Clock = o.Clock, SettleMs = 0, FreeSpace = o.FreeSpace, CaseInsensitive = true, IgnoreName = NamePolicy.IsIgnored, NameBlocker = p => NamePolicy.WindowsBlocker(p, 20, false) });
        r.Android.CsText("ok.txt", "ok", T0); r.Android.CsText("aux.txt", "reserved name", T0); r.Android.CsText("Thumbs.db", "junk", T0); r.Android.CsText("what?.txt", "bad char", T0);
        var rep = r.SyncFromPc();
        Assert.True(rep.Blocked >= 3, rep.ToString());
        Assert.Equal(new[] { "ok.txt" }, r.Win.Tree());
        Assert.Equal(3, r.Win.Engine.Blocked().Count);
        for (int i = 0; i < 2; i++)
        {
            var back = r.SyncFromPhone();                         // the phone tries to push its copies: refused, never turned into deletions
            Assert.Null(back.ErrorKind);
            r.SyncFromPc();
        }
        Assert.Equal(4, r.Android.CsListing().Count);
        Assert.All(r.Android.CsEntries(), e => Assert.False(e.Deleted));
        Assert.Equal(new[] { "ok.txt" }, r.Win.Tree());
    }

    [AndroidFact]
    public void ADevicePairedWithoutCommonStorageIsRefusedOnBothSides()
    {
        using var rig = new Rig(androidMayUseCs: false);
        rig.Android.CsText("x.txt", "x", T0);
        var phone = rig.SyncFromPhone();
        Assert.Equal("DENIED", phone.ErrorKind);
        Assert.Contains("Common Storage", phone.ErrorMessage);
        // and the Android side refuses a PC it has not allowed into Common Storage
        Assert.Equal("OK", rig.Android.Command($"trust PC {Crypto.B64(rig.Win.Signer.PublicKey)} 1 0")[0]);
        rig.Win.Trust.Put(new TrustedDevice(rig.Android.DeviceId, "Phone", rig.Android.PublicKey, 1, CommonStorage: true));
        var ex = Assert.Throws<StorageException>(() => rig.SyncFromPc());
        Assert.Equal(StorageKind.Denied, ex.Kind);
        Assert.False(rig.Win.Has("x.txt"));
    }

    [AndroidFact]
    public void HistoryIsStoredTheSameWayOnBothSides()
    {
        var r = NewRig();
        r.Win.Write("a.txt", "one", T0); r.SettleBoth();
        r.Win.Write("a.txt", "two!", T0 + 5000); r.SettleBoth();
        var phone = r.Android.CsEntries().Single(e => e.Path == "a.txt");
        var pc = r.Win.Engine.Entry("a.txt")!;
        Assert.Equal(pc.Vv.Encode(), phone.Vv); Assert.Equal(pc.Hash, phone.Hash); Assert.Equal(pc.Size, phone.Size); Assert.Equal(pc.Mtime, phone.Mtime);
        Assert.Equal(2, pc.Vv.Count(r.Win.Id));
        Assert.Equal("PC", phone.Author);
    }
}

/// <summary>Like <see cref="AndroidFactAttribute"/> for theories.</summary>
public sealed class AndroidTheoryAttribute : TheoryAttribute
{
    public AndroidTheoryAttribute()
    {
        if (!AndroidPeerProcess.Available(out var why)) Skip = "Android interop not available: " + why;
    }
}
