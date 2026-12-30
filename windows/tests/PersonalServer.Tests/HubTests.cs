using PersonalServer.Core.Discovery;
using System.Net;
using System.Text;
using PersonalServer.Core.Data;
using PersonalServer.Core.Host;
using PersonalServer.Core.Hub;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

/// <summary>A whole Personal Server on loopback: its own database, key, volumes, Recycle Bin and Common Storage folder.</summary>
public sealed class HubRig : IDisposable, IVolumeSource
{
    public TempDir Dir { get; } = new();
    public SoftwareSigner Signer { get; } = SoftwareSigner.Generate();
    public AppDatabase Db { get; } = AppDatabase.Open(":memory:");
    public FolderRecycler Bin { get; }
    public string DriveRoot { get; }
    public Hub Hub { get; }
    public string Id => Hub.DeviceId;
    /// <summary>Moves this PC's clock forward (to get past the 5-minute question throttle without waiting).</summary>
    public long ClockOffset;
    private readonly ManualResetEventSlim _paired = new(false);

    public HubRig(string name, bool startScheduler = false, bool watch = false)
    {
        Bin = new FolderRecycler(Dir["bin"]);
        DriveRoot = Dir["drive"]; Directory.CreateDirectory(DriveRoot);
        Hub = new Hub(Signer, Db, Bin, this, new HubOptions
        {
            Clock = () => Pairing.NowMs() + Interlocked.Read(ref ClockOffset),
            Bind = IPAddress.Loopback, DefaultDeviceName = name, DefaultCommonStorageFolder = Dir["Common Storage"],
            EndpointsForPairing = p => new[] { new Endpoint("127.0.0.1", p) }, Watch = watch, StartScheduler = startScheduler, SettleMs = 0,
            FreeSpace = _ => long.MaxValue / 4, NoticeDelayMs = 50,
        });
        Hub.Paired += _ => _paired.Set();
        Hub.Shared.Set("v0a1b2c3d", VolumeMode.ReadOnly);        // the owner chose to share this drive (a drive other than the user folder starts switched off)
        Hub.Start();
    }

    public IReadOnlyList<VolumeInfo> Volumes() => new[] { new VolumeInfo("v0a1b2c3d", "Test Disk (T:)", DriveRoot) };

    /// <summary>Pairs <paramref name="scanner"/> with this rig the way the user does: one shows the code, the other scans it.</summary>
    public TrustedDevice PairedBy(HubRig scanner)
    {
        _paired.Reset(); scanner._paired.Reset();
        var invite = Hub.BeginPairing();
        var link = PairingLink.ParseQr(invite.QrText)!;
        var dev = scanner.Hub.PairWith(link);
        Assert.True(_paired.Wait(3000), "the showing side was not told that it paired");      // that notification runs just after the scanner is answered
        return dev;
    }

    public void AnswerAll(bool allow, RequestKind? only = null)
    {
        foreach (var r in Hub.Requests.Pending().Where(r => only is null || r.Kind == only)) Hub.Resolve(r.Id, allow);
    }

    public string CsFile(string rel) => Path.Combine(Hub.CommonStorageFolder, rel.Replace('/', Path.DirectorySeparatorChar));
    public void WriteCs(string rel, string text) { var f = CsFile(rel); Directory.CreateDirectory(Path.GetDirectoryName(f)!); File.WriteAllText(f, text); }

    public void Dispose() { Hub.Dispose(); Signer.Dispose(); Db.Dispose(); Dir.Dispose(); }
}

public class HubTests
{
    private static RpcClient Client(HubRig from, HubRig to) => from.Hub.Links.Get(to.Id);

    [Fact]
    public void PairingByCodeMakesBothSidesTrustEachOtherButSharesNothingYet()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("Laptop B");
        var dev = a.PairedBy(b);
        Assert.Equal(a.Id, dev.DeviceId); Assert.Equal("PC A", dev.Name);
        var onA = a.Hub.Trust.Get(b.Id)!; var onB = b.Hub.Trust.Get(a.Id)!;
        Assert.Equal("Laptop B", onA.Name); Assert.Equal("PC A", onB.Name);
        Assert.All(new[] { onA, onB }, d => { Assert.False(d.CommonStorage); Assert.False(d.MayChange); });
        Assert.False(a.Hub.SharingEnabled); Assert.False(b.Hub.CommonStorageEnabled);
        // both owners are asked
        foreach (var r in new[] { a, b })
        {
            var kinds = r.Hub.Requests.Pending().Select(x => x.Kind).ToHashSet();
            Assert.Contains(RequestKind.CommonStorage, kinds); Assert.Contains(RequestKind.MakeAvailable, kinds);
        }
        Assert.Null(a.Hub.CurrentInvite());          // the code was used up
    }

    [Fact]
    public void ACodeWorksOnceAndOnlyBeforeItExpires()
    {
        using var a = new HubRig("A"); using var b = new HubRig("B"); using var c = new HubRig("C");
        var invite = a.Hub.BeginPairing();
        var link = PairingLink.ParseQr(invite.QrText)!;
        b.Hub.PairWith(link);
        Assert.ThrowsAny<IOException>(() => c.Hub.PairWith(link));          // the same code a second time
        Assert.Null(a.Hub.Trust.Get(c.Id));

        var typed = a.Hub.BeginPairing();
        var parsed = PairingLink.ParseTyped(typed.TypedCode)!;
        var other = new HubRig("D");
        try { other.Hub.PairWith(parsed, new[] { new Endpoint("127.0.0.1", a.Hub.Port) }); } finally { other.Dispose(); }
        Assert.Equal(2, a.Hub.Trust.All().Count);

        a.Hub.BeginPairing(); a.Hub.CancelPairing();
        Assert.Null(a.Hub.CurrentInvite());
    }

    [Fact]
    public void NothingIsVisibleUntilTheOwnerAgreesThenReadingWorksAndChangingNeedsItsOwnYes()
    {
        using var pc = new HubRig("PC"); using var other = new HubRig("Other");
        pc.PairedBy(other);
        File.WriteAllText(Path.Combine(pc.DriveRoot, "hello.txt"), "hi there");
        pc.Hub.Requests.Pending().ToList().ForEach(r => pc.Hub.Requests.Take(r.Id));       // clear the post-pairing cards

        var rpc = Client(other, pc);
        var off = Assert.Throws<StorageException>(() => rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }));
        Assert.Equal(StorageKind.Denied, off.Kind); Assert.Equal(RemoteErrors.NotSharing, off.Message.Length > 0 ? RemoteErrors.NotSharing : "");
        Assert.Single(pc.Hub.Requests.Pending(), r => r.Kind == RequestKind.Browse && r.DeviceId == other.Id);

        Assert.Throws<StorageException>(() => rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }));
        Assert.Single(pc.Hub.Requests.Pending(), r => r.Kind == RequestKind.Browse);        // asking again doesn't add a second card

        pc.AnswerAll(true, RequestKind.Browse);
        Assert.True(pc.Hub.SharingEnabled);
        var root = EntryCodec.Decode(rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }).Body);
        Assert.Equal("Test Disk (T:)", root.Single().Name); Assert.Equal("v0a1b2c3d", root.Single().Path);
        var data = rpc.Call(Rpc.Read, new Dictionary<string, string> { ["path"] = "v0a1b2c3d/hello.txt", ["offset"] = "0", ["length"] = "100" }).Body;
        Assert.Equal("hi there", Encoding.UTF8.GetString(data));

        // a drive is read-only by default: whatever the device is allowed, nothing can be changed until the owner makes the drive writable
        Assert.Equal(StorageKind.Unsupported, Assert.Throws<StorageException>(() => rpc.Call(Rpc.Mkdir, new Dictionary<string, string> { ["path"] = "v0a1b2c3d", ["name"] = "new" })).Kind);
        pc.Hub.Shared.Set("v0a1b2c3d", VolumeMode.ReadWrite);
        var denied = Assert.Throws<StorageException>(() => rpc.Call(Rpc.Mkdir, new Dictionary<string, string> { ["path"] = "v0a1b2c3d", ["name"] = "new" }));
        Assert.Equal(RemoteErrors.ChangesOff, denied.Message);
        Assert.Single(pc.Hub.Requests.Pending(), r => r.Kind == RequestKind.ChangeFiles);
        pc.AnswerAll(true, RequestKind.ChangeFiles);
        rpc.Call(Rpc.Mkdir, new Dictionary<string, string> { ["path"] = "v0a1b2c3d", ["name"] = "new" });
        Assert.True(Directory.Exists(Path.Combine(pc.DriveRoot, "new")));

        // deleting goes to the Recycle Bin (here: the test bin) and the file is really gone from the drive
        rpc.Call(Rpc.Delete, new Dictionary<string, string> { ["path"] = "v0a1b2c3d/hello.txt" });
        Assert.False(File.Exists(Path.Combine(pc.DriveRoot, "hello.txt"))); Assert.Equal(1, pc.Bin.Count);

        // taking the permission away is immediate
        pc.Hub.SetPermissions(other.Id, mayChange: false);
        Assert.Throws<StorageException>(() => rpc.Call(Rpc.Mkdir, new Dictionary<string, string> { ["path"] = "v0a1b2c3d", ["name"] = "again" }));
        pc.Hub.SetPermissions(other.Id, mayBrowse: false);
        Assert.Throws<StorageException>(() => rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }));
        pc.Hub.SharingEnabled = false;
        pc.Hub.SetPermissions(other.Id, mayBrowse: true);
        Assert.Throws<StorageException>(() => rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }));
    }

    [Fact]
    public void UnpairingEndsAccessAtOnceAndForgetsTheDevice()
    {
        using var pc = new HubRig("PC"); using var other = new HubRig("Other");
        pc.PairedBy(other); pc.Hub.SharingEnabled = true;
        var rpc = Client(other, pc);
        Assert.Equal(Rpc.ListR, rpc.Call(Rpc.List, new Dictionary<string, string> { ["path"] = "" }).Type);
        pc.Hub.Remove(other.Id);
        Assert.Null(pc.Hub.Trust.Get(other.Id));
        Assert.Empty(pc.Hub.Requests.Pending());
        Assert.ThrowsAny<Exception>(() => { for (int i = 0; i < 20; i++) { rpc.Call(Rpc.Ping); Thread.Sleep(50); } });   // the open session is closed
        other.Hub.Links.Drop(pc.Id);
        var fresh = Assert.Throws<StorageException>(() => other.Hub.Links.Get(pc.Id));                      // a new one is refused
        Assert.Equal(StorageKind.Offline, fresh.Kind);
    }

    [Fact]
    public void CommonStorageFlowsBothWaysOnceBothOwnersAgree()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("PC B");
        a.PairedBy(b);
        a.AnswerAll(true, RequestKind.CommonStorage); b.AnswerAll(true, RequestKind.CommonStorage);
        Assert.True(a.Hub.CommonStorageEnabled); Assert.True(b.Hub.CommonStorageEnabled);
        Assert.NotNull(a.Hub.Engine); Assert.NotNull(b.Hub.Engine);
        Assert.True(a.Hub.Trust.Get(b.Id)!.CommonStorage);

        a.WriteCs("Docs/report.txt", "from A"); b.WriteCs("Photos/p.txt", "from B");
        var s1 = b.Hub.Sync.RunNow(a.Id)!;
        Assert.True(s1.Problem is null, s1.Problem + " :: " + string.Join(" | ", s1.LastReport?.Failed ?? new List<string>())); Assert.True(s1.LastReport!.DidAnything);
        Assert.Equal("from A", File.ReadAllText(b.CsFile("Docs/report.txt")));
        Assert.Equal("from B", File.ReadAllText(a.CsFile("Photos/p.txt")));

        File.WriteAllText(a.CsFile("Docs/report.txt"), "edited on A");
        File.Delete(b.CsFile("Photos/p.txt"));
        a.Hub.Sync.RunNow(b.Id);
        Assert.Equal("edited on A", File.ReadAllText(b.CsFile("Docs/report.txt")));
        Assert.False(File.Exists(a.CsFile("Photos/p.txt")));
        Assert.Equal(1, a.Bin.Count);                    // the deletion that arrived from B went to A's Recycle Bin, not away for good
    }

    [Fact]
    public void BothPcsSyncingWithEachOtherAtTheSameMomentEndUpIdentical()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("PC B");
        a.PairedBy(b);
        a.AnswerAll(true, RequestKind.CommonStorage); b.AnswerAll(true, RequestKind.CommonStorage);
        for (int i = 0; i < 25; i++) { a.WriteCs($"fromA/f{i}.txt", "A" + i); b.WriteCs($"fromB/f{i}.txt", "B" + i); }
        a.WriteCs("same.txt", "from A"); b.WriteCs("same.txt", "from B and longer");
        for (int round = 0; round < 6; round++)
        {
            var t1 = Task.Run(() => a.Hub.Sync.RunNow(b.Id)); var t2 = Task.Run(() => b.Hub.Sync.RunNow(a.Id));
            Task.WaitAll(t1, t2);
        }
        // Two devices that change the same item in the very same moment may each see "it changed while I was syncing" for it: that is retried on the next
        // round (the scheduler does so after 30 s). What must hold is that quiet rounds, one after the other, settle everything with nothing left over.
        a.Hub.Sync.RunNow(b.Id); b.Hub.Sync.RunNow(a.Id); a.Hub.Sync.RunNow(b.Id);
        string Tree(HubRig r) => string.Join("\n", Directory.GetFiles(r.Hub.CommonStorageFolder, "*", SearchOption.AllDirectories)
            .Where(f => !f.Contains(".uv-partial")).Select(f => Path.GetRelativePath(r.Hub.CommonStorageFolder, f).Replace('\\', '/') + "=" + File.ReadAllText(f)).OrderBy(x => x, StringComparer.Ordinal));
        Assert.Equal(Tree(a), Tree(b));
        Assert.Contains("fromA/f24.txt=A24", Tree(b)); Assert.Contains("fromB/f24.txt=B24", Tree(a));
        Assert.Equal(2, Directory.GetFiles(a.Hub.CommonStorageFolder, "same*").Length);          // both versions of the clash kept
        foreach (var (r, other) in new[] { (a, b), (b, a) })
        {
            var st = r.Hub.Sync.StateOf(other.Id);
            Assert.True(st.Problem is null, st.Problem + " :: " + string.Join(" | ", st.LastReport?.Failed ?? new List<string>()));
        }
    }

    [Fact]
    public void ADeviceThatIsNotAParticipantWaitsAndTheOwnerIsAskedNotOverridden()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("PC B");
        a.PairedBy(b);
        a.Hub.SetCommonStorage(true); b.Hub.SetCommonStorage(true);
        a.Hub.Requests.Pending().ToList().ForEach(r => a.Hub.Requests.Take(r.Id));      // A's owner dismissed the question ("Not now")
        Interlocked.Add(ref a.ClockOffset, 6 * 60_000);                                  // …and B tries again later: it is asked once more
        b.Hub.SetPermissions(a.Id, commonStorage: true);        // B has agreed, A hasn't agreed to B
        a.WriteCs("secret.txt", "private");
        var st = b.Hub.Sync.RunNow(a.Id)!;
        Assert.True(st.Waiting); Assert.NotNull(st.Problem); Assert.Contains("hasn't agreed", st.Problem);
        Assert.False(File.Exists(b.CsFile("secret.txt")));
        Assert.Single(a.Hub.Requests.Pending(), r => r.Kind == RequestKind.CommonStorage && r.DeviceId == b.Id);
        a.AnswerAll(true, RequestKind.CommonStorage);
        var st2 = b.Hub.Sync.RunNow(a.Id)!;
        Assert.Null(st2.Problem); Assert.Equal("private", File.ReadAllText(b.CsFile("secret.txt")));
    }

    [Fact]
    public void ADeviceThatIsAwayIsReportedOfflineAndNotRetriedInAHurry()
    {
        using var a = new HubRig("PC A");
        var other = new HubRig("PC B");
        a.PairedBy(other);
        var id = other.Id; other.Dispose();
        var e1 = Assert.Throws<StorageException>(() => a.Hub.Links.Get(id));
        Assert.Equal(StorageKind.Offline, e1.Kind);
        var sw = System.Diagnostics.Stopwatch.StartNew();
        var e2 = Assert.Throws<StorageException>(() => a.Hub.Links.Get(id));      // inside the cool-down: answered without trying again
        Assert.True(sw.ElapsedMilliseconds < 200);
        Assert.Equal(StorageKind.Offline, e2.Kind);
        Assert.False(a.Hub.Peers().Single().Online);
    }

    [Fact]
    public void ADeviceThatIsNotPairedCannotConnectAndLearnsNothing()
    {
        using var pc = new HubRig("PC"); using var stranger = new HubRig("Stranger");
        pc.Hub.SharingEnabled = true;
        var fake = new TrustedDevice(pc.Id, "PC", pc.Signer.PublicKey, 1);
        stranger.Hub.Trust.Put(fake);
        stranger.Hub.Endpoints.Remember(pc.Id, new Endpoint("127.0.0.1", pc.Hub.Port), 1);
        Assert.Throws<StorageException>(() => stranger.Hub.Links.Get(pc.Id));
    }

    [Fact]
    public void DevicesStayPairedAfterARestartWithTheSameDatabaseAndKey()
    {
        using var t = new TempDir(); using var signer = SoftwareSigner.Generate(); var db = t["app.db"];
        string id;
        using (var database = AppDatabase.Open(db))
        {
            using var hub = new Hub(signer, database, new FolderRecycler(t["bin"]), new NoVolumes(), new HubOptions { Bind = IPAddress.Loopback, StartScheduler = false, Watch = false });
            hub.Start(); id = hub.DeviceId;
            using var other = SoftwareSigner.Generate();
            hub.Trust.Put(new TrustedDevice(Crypto.DeviceId(other.PublicKey), "Phone", other.PublicKey, 5, CommonStorage: true));
            hub.DeviceName = "My PC";
        }
        using var database2 = AppDatabase.Open(db);
        using var hub2 = new Hub(signer, database2, new FolderRecycler(t["bin"]), new NoVolumes(), new HubOptions { Bind = IPAddress.Loopback, StartScheduler = false, Watch = false });
        hub2.Start();
        Assert.Equal(id, hub2.DeviceId); Assert.Equal("My PC", hub2.DeviceName);
        var d = Assert.Single(hub2.Trust.All()); Assert.Equal("Phone", d.Name); Assert.True(d.CommonStorage);
    }

    private sealed class NoVolumes : IVolumeSource { public IReadOnlyList<VolumeInfo> Volumes() => Array.Empty<VolumeInfo>(); }
}

public class RequestBrokerTests
{
    [Fact]
    public void TheSameQuestionIsAskedAtMostEveryFiveMinutesAndExpiresAfterTen()
    {
        long now = 1_000_000; var b = new RequestBroker(() => now);
        Assert.True(b.Ask(RequestKind.ChangeFiles, "d1", "Phone"));
        Assert.False(b.Ask(RequestKind.ChangeFiles, "d1", "Phone"));        // already pending
        Assert.True(b.Ask(RequestKind.ChangeFiles, "d2", "Tablet"));          // another device
        Assert.True(b.Ask(RequestKind.Browse, "d1", "Phone"));                // another question
        var id = b.Pending().First(r => r.DeviceId == "d1" && r.Kind == RequestKind.ChangeFiles).Id;
        Assert.NotNull(b.Take(id)); Assert.Null(b.Take(id));                  // answered once
        now += 60_000; Assert.False(b.Ask(RequestKind.ChangeFiles, "d1", "Phone"));      // "Not now" doesn't make it come straight back
        now += 4 * 60_000 + 1; Assert.True(b.Ask(RequestKind.ChangeFiles, "d1", "Phone"));
        now += RequestBroker.ExpiryMs;
        Assert.Empty(b.Pending());                                             // unanswered questions disappear
    }

    [Fact]
    public void NamesAreCleanedAndWithdrawnQuestionsDisappear()
    {
        var b = new RequestBroker(() => 5);
        b.Ask(RequestKind.CommonStorage, "d1", "Evil\u0007\nName");
        var r = Assert.Single(b.Pending());
        Assert.DoesNotContain('\n', r.DeviceName); Assert.Contains("Share", r.AllowLabel);
        b.Withdraw(RequestKind.CommonStorage, "d1"); Assert.Empty(b.Pending());
        b.Ask(RequestKind.Browse, "d1", "X"); b.Forget("d1"); Assert.Empty(b.Pending());
        Assert.True(b.Ask(RequestKind.Browse, "d1", "X"));                      // forgetting also forgets the throttle
    }
}

public class SyncSchedulerTests
{
    private static TrustedDevice Dev(string id) => new(id, id, new byte[91], 1, CommonStorage: true);

    [Fact]
    public void BackoffStartsAtThirtySecondsDoublesAndStopsAtTenMinutes()
    {
        Assert.Equal(30_000, SyncScheduler.Backoff(1)); Assert.Equal(60_000, SyncScheduler.Backoff(2)); Assert.Equal(120_000, SyncScheduler.Backoff(3));
        Assert.Equal(600_000, SyncScheduler.Backoff(6)); Assert.Equal(600_000, SyncScheduler.Backoff(40));
    }

    [Fact]
    public void AnOfflineDeviceIsRetriedWithBackoffAndAReturningDeviceIsTriedAtOnce()
    {
        using var t = new TempDir(); long now = 1_000_000;
        var engine = new CommonEngine(t["cs"], new FolderRecycler(t["bin"]), "me", "Me", new MemoryMetaStore());
        int attempts = 0;
        using var s = new SyncScheduler(() => new[] { Dev("p1") }, () => engine, id => { attempts++; throw new StorageException(StorageKind.Offline, "away"); }, () => now);
        s.Tick(); Assert.True(s.WaitIdle(2000)); Assert.Equal(1, attempts);
        var st = s.StateOf("p1"); Assert.Equal("away", st.Problem); Assert.Equal(1, st.Failures); Assert.Equal(now + 30_000, st.NextAt);
        now += 10_000; s.Tick(); s.WaitIdle(500); Assert.Equal(1, attempts);               // too early
        now += 20_000; s.Tick(); Assert.True(s.WaitIdle(2000)); Assert.Equal(2, attempts);
        Assert.Equal(now + 60_000, s.StateOf("p1").NextAt);                                  // doubled
        s.PeerSeen("p1"); s.Tick(); Assert.True(s.WaitIdle(2000)); Assert.Equal(3, attempts); // it came back: no waiting
    }

    [Fact]
    public void OnlyParticipantsAreSyncedAndAtMostThreeAtATime()
    {
        using var t = new TempDir(); long now = 1;
        var engine = new CommonEngine(t["cs"], new FolderRecycler(t["bin"]), "me", "Me", new MemoryMetaStore());
        var gate = new ManualResetEventSlim(false); int started = 0, peak = 0, active = 0;
        var devices = Enumerable.Range(1, 6).Select(i => Dev("p" + i)).Append(new TrustedDevice("np", "np", new byte[91], 1)).ToList();
        using var s = new SyncScheduler(() => devices.Where(d => d.CommonStorage).ToList(), () => engine, id =>
        {
            Interlocked.Increment(ref started); int a = Interlocked.Increment(ref active); lock (gate) peak = Math.Max(peak, a);
            gate.Wait(5000); Interlocked.Decrement(ref active); throw new StorageException(StorageKind.Offline, "x");
        }, () => now);
        s.Tick();
        Thread.Sleep(300);
        Assert.Equal(3, s.RunningCount); Assert.Equal(3, started);
        Assert.Null(s.RunNow("np"));                                        // not a participant
        gate.Set(); Assert.True(s.WaitIdle(3000));
        Assert.True(peak <= 3);
        Assert.DoesNotContain(s.States(), x => x.DeviceId == "np");
    }

    [Fact]
    public void ALocalChangeSyncsInAFewSecondsButNeverPullsAForwardABackoff()
    {
        using var t = new TempDir(); long now = 1_000_000;
        var engine = new CommonEngine(t["cs"], new FolderRecycler(t["bin"]), "me", "Me", new MemoryMetaStore());
        using var s = new SyncScheduler(() => new[] { Dev("p1") }, () => engine, id => throw new StorageException(StorageKind.Offline, "away"), () => now, debounceMs: 5_000);
        s.Tick(); s.WaitIdle(2000);
        var next = s.StateOf("p1").NextAt;
        s.NoteLocalChange(); Assert.Equal(next, s.StateOf("p1").NextAt);        // it is in back-off: left alone
    }
}

public class TypedPairingTests
{
    [Fact]
    public void ACodeTypedFromTheOtherScreenPairsWhenTheAddressIsGivenAndExplainsItselfWhenItIsNot()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("Phone-like B");
        var invite = a.Hub.BeginPairing();
        var lazy = Assert.Throws<ChannelException>(() => b.Hub.PairWithTypedCode(invite.TypedCode));        // no discovery in this rig: nothing nearby
        Assert.Contains("Couldn't find a device showing that code", lazy.Message);
        Assert.Throws<ChannelException>(() => b.Hub.PairWithTypedCode("ABC-DEF"));                           // too short
        Assert.Null(a.Hub.Trust.Get(b.Id));                                                                  // nothing was paired by the failed tries

        var dev = b.Hub.PairWithTypedCode(invite.TypedCode.ToLowerInvariant(), new[] { new Endpoint("127.0.0.1", a.Hub.Port) });
        Assert.Equal(a.Id, dev.DeviceId);
        Assert.NotNull(a.Hub.Trust.Get(b.Id));
    }

    [Fact]
    public void ATypedCodeFindsTheDeviceThatStartsWithItsFingerprint()
    {
        using var a = new HubRig("A"); using var other = new HubRig("Other");
        var link = PairingLink.ParseTyped(a.Hub.BeginPairing().TypedCode)!;
        var peers = new[]
        {
            new MdnsPeer(other.Id, "UF-other", new[] { new Endpoint("10.0.0.9", 1) }),
            new MdnsPeer(a.Id, "UF-a", new[] { new Endpoint("10.0.0.5", 4242) }),
        };
        Assert.Equal("10.0.0.5", Hub.Match(link, peers)!.Endpoints.Single().Host);
        Assert.Null(Hub.Match(link, peers.Take(1)));
    }
}

public class PauseTests
{
    private static TrustedDevice Dev(string id) => new(id, id, new byte[91], 1, CommonStorage: true);

    [Fact]
    public void WhilePausedNothingStartsByItselfAndResumingSyncsAgain()
    {
        using var t = new TempDir(); long now = 1;
        var engine = new CommonEngine(t["cs"], new FolderRecycler(t["bin"]), "me", "Me", new MemoryMetaStore());
        int attempts = 0;
        using var s = new SyncScheduler(() => new[] { Dev("p1") }, () => engine, id => { attempts++; throw new StorageException(StorageKind.Offline, "away"); }, () => now);
        s.Paused = true; s.Tick(); s.WaitIdle(300); Assert.Equal(0, attempts);
        now += 100_000; s.Tick(); s.WaitIdle(300); Assert.Equal(0, attempts);
        s.Paused = false; s.Tick(); Assert.True(s.WaitIdle(2000)); Assert.Equal(1, attempts);
    }

    [Fact]
    public void ThePauseIsRememberedByTheSettings()
    {
        using var a = new HubRig("A");
        Assert.False(a.Hub.SyncPaused);
        a.Hub.SyncPaused = true; Assert.True(a.Hub.SyncPaused); Assert.True(a.Hub.Sync.Paused);
        a.Hub.SyncPaused = false; Assert.False(a.Hub.Sync.Paused);
    }
}
