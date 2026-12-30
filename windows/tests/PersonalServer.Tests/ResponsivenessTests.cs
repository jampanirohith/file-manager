using System.Diagnostics;
using PersonalServer.Core.Data;
using PersonalServer.Core.Drives;
using PersonalServer.Core.Hub;
using PersonalServer.Protocol;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

/// <summary>What the person sees as "Explorer got stuck": a device that is away or slow must never make anything wait for long.</summary>
public class PeerLinksResponsivenessTests
{
    private static (PeerLinks Links, string Id, int[] Calls, Func<long> Now, long[] Clock) Rig(Func<RpcClient> connect, long coolDownMs = 5_000)
    {
        var key = SoftwareSigner.Generate();
        var dev = new TrustedDevice(Crypto.DeviceId(key.PublicKey), "Phone", key.PublicKey, 0);
        var trust = new MemoryTrustStore(); trust.Put(dev);
        var calls = new int[1]; var clock = new long[] { 1_000_000 };
        var links = new PeerLinks(SoftwareSigner.Generate(), trust, _ => new[] { new Endpoint("127.0.0.1", 9) }, () => Interlocked.Read(ref clock[0]), null,
            (eps, s, d) => { Interlocked.Increment(ref calls[0]); return connect(); }, coolDownMs);
        return (links, dev.DeviceId, calls, () => clock[0], clock);
    }

    [Fact]
    public void ADeviceThatIsAwayIsAnsweredAtOnceAndOnlyOneBackgroundAttemptIsMade()
    {
        var (links, id, calls, _, _) = Rig(() => { Thread.Sleep(500); throw new ChannelException("Couldn't reach Phone"); });
        using var _l = links;
        var sw = Stopwatch.StartNew();
        var errors = new List<StorageException>();
        var threads = Enumerable.Range(0, 10).Select(_ => new Thread(() =>
        {
            try { links.Live(id, waitMs: 100); } catch (StorageException e) { lock (errors) errors.Add(e); }
        })).ToList();
        threads.ForEach(t => t.Start()); threads.ForEach(t => t.Join());
        Assert.True(sw.ElapsedMilliseconds < 450, $"callers waited {sw.ElapsedMilliseconds} ms for a device that is away");
        Assert.Equal(10, errors.Count); Assert.All(errors, e => Assert.Equal(StorageKind.Offline, e.Kind));
        VolRig.Eventually(() => Volatile.Read(ref calls[0]) == 1 && !links.IsConnected(id), "the one attempt to finish");
        Thread.Sleep(700);
        Assert.Equal(1, Volatile.Read(ref calls[0]));                                  // ten callers, one attempt
        // now the device is known to be away: every question is answered in no time and no new attempt is made
        sw.Restart();
        for (int i = 0; i < 200; i++) Assert.Throws<StorageException>(() => links.Live(id));
        Assert.True(sw.ElapsedMilliseconds < 400, $"200 questions took {sw.ElapsedMilliseconds} ms");
        Assert.Equal(1, Volatile.Read(ref calls[0]));
    }

    [Fact]
    public void AfterTheDeviceIsSeenAgainTheNextQuestionTriesOnceMore()
    {
        var (links, id, calls, _, clock) = Rig(() => throw new ChannelException("Couldn't reach Phone"));
        using var _l = links;
        Assert.Throws<StorageException>(() => links.Live(id, 2000));
        Assert.Equal(1, Volatile.Read(ref calls[0]));
        Assert.Throws<StorageException>(() => links.Live(id, 2000));                      // still resting
        Assert.Equal(1, Volatile.Read(ref calls[0]));
        links.Retry(id);                                                                   // the phone was just found on the network
        Assert.Throws<StorageException>(() => links.Live(id, 2000));
        Assert.Equal(2, Volatile.Read(ref calls[0]));
    }

    [Fact]
    public void ADeviceWhoseAddressIsNotKnownYetIsNotPutOnHoldForTheNextSeconds()
    {
        // Pairing saves the device, then its address. A drive prepared in between must not lock the device out for the usual rest after a failure.
        var key = SoftwareSigner.Generate();
        var dev = new TrustedDevice(Crypto.DeviceId(key.PublicKey), "Phone", key.PublicKey, 0);
        var trust = new MemoryTrustStore(); trust.Put(dev);
        var known = new List<Endpoint>(); var calls = new int[1];
        using var links = new PeerLinks(SoftwareSigner.Generate(), trust, _ => { lock (known) return known.ToList(); }, () => 1_000_000, null,
            (eps, s, d) => { Interlocked.Increment(ref calls[0]); throw new ChannelException("Couldn't reach Phone"); }, 5_000);
        var first = Assert.Throws<StorageException>(() => links.Live(dev.DeviceId, 2000));
        Assert.Contains("isn't on this network", first.Message);
        Assert.Equal(0, Volatile.Read(ref calls[0]));                                      // nothing to connect to, so nothing was tried
        lock (known) known.Add(new Endpoint("127.0.0.1", 9));                              // the address is saved a moment later
        Assert.Throws<StorageException>(() => links.Live(dev.DeviceId, 2000));
        Assert.Equal(1, Volatile.Read(ref calls[0]));                                      // and the very next question really tries
    }

    [Fact]
    public void TheRestBetweenAttemptsGrowsWhileADeviceStaysAway()
    {
        var (links, id, calls, _, clock) = Rig(() => throw new ChannelException("no"), coolDownMs: 5_000);
        using var _l = links;
        void Try() { try { links.Live(id, 2000); } catch (StorageException) { } }
        Try(); Assert.Equal(1, calls[0]);
        Interlocked.Add(ref clock[0], 5_001); Try(); Assert.Equal(2, calls[0]);          // after the first failure: 5 s
        Interlocked.Add(ref clock[0], 5_001); Try(); Assert.Equal(2, calls[0]);          // after the second: 10 s, so 5 s is not enough
        Interlocked.Add(ref clock[0], 5_000); Try(); Assert.Equal(3, calls[0]);
    }

    [Fact]
    public void ScreensCanAskWhetherADeviceIsConnectedWhileAConnectionIsBeingMade()
    {
        var (links, id, calls, _, _) = Rig(() => { Thread.Sleep(1500); throw new ChannelException("Couldn't reach Phone"); });
        using var _l = links;
        links.Warm(id);
        var sw = Stopwatch.StartNew();
        Assert.False(links.IsConnected(id)); Assert.Empty(links.Connected());
        Assert.True(sw.ElapsedMilliseconds < 200, "the screens waited for a connection attempt");
    }

    [Fact]
    public void ASessionThatStopsAnsweringIsClosedAtOnceSoNobodyWaitsOnItAgain()
    {
        using var pair = TestSupport.NewSocketPair();
        var alice = SoftwareSigner.Generate(); var bob = SoftwareSigner.Generate();
        var (c, s) = TestSupport.Both(
            () => SecureChannel.Initiate(new SocketDuplex(pair.Client), alice, Purpose.Session, _ => true),
            () => SecureChannel.Respond(new SocketDuplex(pair.Server), bob, (_, _) => true));
        using var server = s.GetOrThrow();
        Task.Run(() => { try { while (true) server.Receive(); } catch (Exception) { } });      // reads everything, answers nothing: a phone that went to sleep
        using var client = new RpcClient(c.GetOrThrow(), keepAliveMs: 600_000);
        var sw = Stopwatch.StartNew();
        var first = Assert.Throws<StorageException>(() => client.Call(Rpc.Stat, new Dictionary<string, string> { ["path"] = "/" }, timeoutMs: 300));
        Assert.Equal(StorageKind.Offline, first.Kind); Assert.Equal(RpcClient.NoAnswer, first.Message);
        Assert.False(client.IsOpen);
        sw.Restart();
        for (int i = 0; i < 50; i++) Assert.Throws<StorageException>(() => client.Call(Rpc.Stat, new Dictionary<string, string> { ["path"] = "/" }, timeoutMs: 30_000));
        Assert.True(sw.ElapsedMilliseconds < 500, $"later calls waited {sw.ElapsedMilliseconds} ms");
    }

    [Fact]
    public void ADeviceThatIsReachableGivesItsSessionToAQuickQuestion()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        pc.PairedBy(me);
        var sw = Stopwatch.StartNew();
        var rpc = me.Hub.Links.Live(pc.Id, waitMs: 3000);
        Assert.True(rpc.IsOpen); Assert.True(me.Hub.Links.IsConnected(pc.Id));
        Assert.Same(rpc, me.Hub.Links.Live(pc.Id));                                       // shared, not a second connection
        Assert.True(sw.ElapsedMilliseconds < 3000);
    }
}

public class ResponsiveDriveTests
{
    /// <summary>A device with a stopwatch, a question counter and a thumb on the scale: what a slow phone looks like to the drive.</summary>
    private sealed class Spy : IRemoteFiles
    {
        private readonly IRemoteFiles _inner;
        public int Lists, Spaces, Reads, InFlight, MaxInFlight; public int ListDelayMs, ReadDelayMs;
        public Spy(IRemoteFiles inner) { _inner = inner; }
        public string DeviceName => _inner.DeviceName;
        public RemoteListing List(string path) { Interlocked.Increment(ref Lists); if (ListDelayMs > 0) Thread.Sleep(ListDelayMs); return _inner.List(path); }
        public RemoteEntry Stat(string path) => _inner.Stat(path);
        public byte[] Read(string path, long offset, int length)
        {
            Interlocked.Increment(ref Reads);
            int now = Interlocked.Increment(ref InFlight);
            int seen; while ((seen = Volatile.Read(ref MaxInFlight)) < now && Interlocked.CompareExchange(ref MaxInFlight, now, seen) != seen) { }
            try { if (ReadDelayMs > 0) Thread.Sleep(ReadDelayMs); return _inner.Read(path, offset, length); }
            finally { Interlocked.Decrement(ref InFlight); }
        }
        public (long Total, long Free) Space(string path) { Interlocked.Increment(ref Spaces); return _inner.Space(path); }
        public RemoteEntry Mkdir(string parent, string name) => _inner.Mkdir(parent, name);
        public RemoteEntry Rename(string path, string newName) => _inner.Rename(path, newName);
        public RemoteEntry Move(string path, string newParent) => _inner.Move(path, newParent);
        public bool Delete(string path) => _inner.Delete(path);
        public RemoteEntry Upload(string parent, string name, long modifiedAt, Stream content, long size, Action<long>? progress = null, CancellationToken cancel = default)
            => _inner.Upload(parent, name, modifiedAt, content, size, progress, cancel);
    }

    private static (RemoteVolume Vol, Spy Spy, long[] Clock) Make(VolRig rig, int parallelReads = 4, int readAhead = 2)
    {
        var spy = new Spy(rig.Remote); var clock = new long[] { 5_000_000 };
        var vol = new RemoteVolume(spy, new RemoteVolumeOptions
        {
            StagingDir = rig.Dir["staging2"], StartUploads = false, Clock = () => Interlocked.Read(ref clock[0]), MaxParallelReads = parallelReads, ReadAheadBlocks = readAhead,
        });
        return (vol, spy, clock);
    }

    [Fact]
    public void ManyQuestionsAboutTheSameFolderCauseOneRequestToTheDevice()
    {
        using var rig = new VolRig(); rig.Put("a.txt", "x");
        var (vol, spy, _) = Make(rig); using var _v = vol;
        spy.ListDelayMs = 300;
        var threads = Enumerable.Range(0, 24).Select(_ => new Thread(() => Assert.Equal(1, vol.GetNode("\\Internal storage\\a.txt").Size))).ToList();
        var sw = Stopwatch.StartNew();
        threads.ForEach(t => t.Start()); threads.ForEach(t => t.Join());
        Assert.Equal(2, spy.Lists);                                                       // the storages, and the folder: once each, not once per question
        Assert.True(sw.ElapsedMilliseconds < 1500, $"took {sw.ElapsedMilliseconds} ms");
    }

    [Fact]
    public void AnOlderListingIsStillAnsweredAtOnceAndRefreshedInTheBackground()
    {
        using var rig = new VolRig(); rig.Put("a.txt", "x");
        var (vol, spy, clock) = Make(rig); using var _v = vol;
        vol.GetNode("\\Internal storage\\a.txt");
        int before = spy.Lists;
        Interlocked.Add(ref clock[0], 60_000);                                            // the listing is now older than its 15 seconds
        rig.Put("b.txt", "new");
        spy.ListDelayMs = 1500;                                                           // and the phone is slow
        var sw = Stopwatch.StartNew();
        vol.GetNode("\\Internal storage\\a.txt");
        Assert.True(sw.ElapsedMilliseconds < 400, $"a known file took {sw.ElapsedMilliseconds} ms to look up on a slow device");
        spy.ListDelayMs = 0;
        VolRig.Eventually(() => { try { vol.GetNode("\\Internal storage\\b.txt"); return true; } catch (VfsException) { return false; } }, "the refreshed listing to show the new file");
        Assert.True(spy.Lists > before);
    }

    [Fact]
    public void OpeningAFolderWaitsForTheNewListing()
    {
        using var rig = new VolRig(); rig.Put("a.txt", "x");
        var (vol, spy, clock) = Make(rig); using var _v = vol;
        Assert.Single(vol.ReadDirectory("\\Internal storage"));
        Interlocked.Add(ref clock[0], 60_000); rig.Put("b.txt", "y");
        Assert.Equal(2, vol.ReadDirectory("\\Internal storage").Count);                    // a person opening a folder sees what is there now
    }

    [Fact]
    public void FreeSpaceIsAskedOnceAndReusedForTwentySeconds()
    {
        using var rig = new VolRig();
        var (vol, spy, clock) = Make(rig); using var _v = vol;
        for (int i = 0; i < 50; i++) vol.GetSpace();
        Assert.Equal(1, spy.Spaces);
        Interlocked.Add(ref clock[0], 30_000);
        var sw = Stopwatch.StartNew(); vol.GetSpace();
        Assert.True(sw.ElapsedMilliseconds < 200);
        VolRig.Eventually(() => spy.Spaces == 2, "the background refresh");
    }

    [Fact]
    public void OnlyAFewReadsAreOnTheWireAtOnceSoEveryOtherQuestionCanGetThrough()
    {
        using var rig = new VolRig(); var data = new byte[12 * BlockCache.BlockSize]; new Random(7).NextBytes(data); rig.Put("big.bin", data);
        var (vol, spy, _) = Make(rig, parallelReads: 3, readAhead: 2); using var _v = vol;
        spy.ReadDelayMs = 60;
        var bad = 0;
        var threads = Enumerable.Range(0, 12).Select(i => new Thread(() =>
        {
            using var h = vol.OpenFile("\\Internal storage\\big.bin");
            var buf = new byte[1000];
            int n = h.Read((long)i * BlockCache.BlockSize + 5, buf);
            if (n != 1000 || !buf.AsSpan().SequenceEqual(data.AsSpan(i * BlockCache.BlockSize + 5, 1000))) Interlocked.Increment(ref bad);
        })).ToList();
        threads.ForEach(t => t.Start()); threads.ForEach(t => t.Join());
        Assert.Equal(0, bad);
        Assert.True(spy.MaxInFlight <= 3, $"{spy.MaxInFlight} reads were on their way at once");
        Assert.True(spy.MaxInFlight >= 2, "reads should still overlap");
    }

    [Fact]
    public void ReadAheadNeverMakesARealReadFailWhenAllSlotsAreBusy()
    {
        using var rig = new VolRig(); var data = new byte[8 * BlockCache.BlockSize]; new Random(9).NextBytes(data); rig.Put("v.bin", data);
        var (vol, spy, _) = Make(rig, parallelReads: 1, readAhead: 4); using var _v = vol;
        spy.ReadDelayMs = 20;
        using var h = vol.OpenFile("\\Internal storage\\v.bin");
        var buf = new byte[BlockCache.BlockSize]; var all = new MemoryStream(); long off = 0;
        while (true) { int n = h.Read(off, buf); if (n == 0) break; all.Write(buf, 0, n); off += n; }
        Assert.Equal(data, all.ToArray());
    }

    [Fact]
    public void ADeviceThatIsAwayShowsWhatWasKnownAndNeverBlocks()
    {
        using var rig = new VolRig(); rig.Put("a.txt", "x");
        var (vol, spy, clock) = Make(rig); using var _v = vol;
        Assert.Single(vol.ReadDirectory("\\Internal storage"));
        rig.Fault = _ => new StorageException(StorageKind.Offline, "Test phone isn't reachable");
        Interlocked.Add(ref clock[0], 60_000);
        var sw = Stopwatch.StartNew();
        Assert.Single(vol.ReadDirectory("\\Internal storage"));                           // the old listing, flagged as old
        Assert.Equal(1, vol.GetNode("\\Internal storage\\a.txt").Size);
        Assert.True(sw.ElapsedMilliseconds < 500);
        Assert.False(vol.IsOnline);
    }
}

public class DriveManagerResponsivenessTests
{
    private sealed class SlowMounter : IDriveMounter
    {
        public string? Unavailable => null; public int Mounts; public int Dismounts;
        public IDisposable Mount(RemoteVolume volume, string label, char letter, Action<string> problem)
        {
            Thread.Sleep(900); Interlocked.Increment(ref Mounts);
            return new Done(() => { Thread.Sleep(900); Interlocked.Increment(ref Dismounts); });
        }
        private sealed class Done : IDisposable { private readonly Action _a; public Done(Action a) { _a = a; } public void Dispose() => _a(); }
    }

    [Fact]
    public void AChangeReportedByTheWindowNeverWaitsForADriveToBeMounted()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        pc.PairedBy(me);
        var letters = new DriveLetterAllocator(new SqliteDriveLetterStore(me.Db), () => new HashSet<char> { 'C' });
        var slow = new SlowMounter();
        using var mgr = new DriveManager(me.Hub, letters, slow, dir["staging"], background: true);
        var sw = Stopwatch.StartNew();
        mgr.Kick();
        Assert.True(sw.ElapsedMilliseconds < 150, "Kick waited for the mount");
        Thread.Sleep(150);                                                                 // the mount is in progress now
        sw.Restart();
        me.Hub.CancelPairing();                                                            // any change in the app reaches the manager
        var rows = mgr.Rows();
        mgr.MountedLetters();
        Assert.True(sw.ElapsedMilliseconds < 300, $"the app waited {sw.ElapsedMilliseconds} ms for a mount that was in progress");
        Assert.Single(rows);
        VolRig.Eventually(() => Volatile.Read(ref slow.Mounts) == 1, "the drive to be mounted");
        Assert.True(mgr.Rows().Single().Mounted);
        sw.Restart(); me.Hub.Remove(pc.Id); Assert.True(sw.ElapsedMilliseconds < 300, "removing a device waited for the drive to go away");
        VolRig.Eventually(() => Volatile.Read(ref slow.Dismounts) == 1, "the drive to be removed");
    }
}

public class DeviceKindTests
{
    [Theory]
    [InlineData("moto pad 60 pro", "tablet")] [InlineData("Galaxy Tab S9", "tablet")] [InlineData("SM-X710", "tablet")] [InlineData("Lenovo TB-X606F", "tablet")]
    [InlineData("Komal's iPad", "tablet")] [InlineData("Redmi Pad SE", "tablet")] [InlineData("Pixel Tablet", "tablet")] [InlineData("MatePad 11", "tablet")]
    [InlineData("Realme 11x", "phone")] [InlineData("RMX3771", "phone")] [InlineData("Komal's phone", "phone")] [InlineData("Galaxy F70 Pro", "phone")] [InlineData("Pixel 8", "phone")]
    [InlineData("LAPTOP-7K2PQ", "laptop")] [InlineData("HP Victus", "laptop")] [InlineData("ThinkPad X1", "laptop")] [InlineData("IdeaPad Slim", "laptop")] [InlineData("MacBook Pro", "laptop")]
    [InlineData("Galaxy Book3", "laptop")] [InlineData("Chromebook", "laptop")]
    [InlineData("DESKTOP-AB12CD", "desktop")] [InlineData("Komal-PC", "desktop")] [InlineData("Office workstation", "desktop")] [InlineData("iMac", "desktop")]
    public void TheKindIsWorkedOutFromTheName(string name, string kind) => Assert.Equal(kind, DeviceKinds.Guess(name));

    [Fact]
    public void NothingKnownMeansPhoneAndOnlyTheFourKindsAreAccepted()
    {
        Assert.Equal("phone", DeviceKinds.Guess(null)); Assert.Equal("phone", DeviceKinds.Guess(""));
        Assert.Equal("tablet", DeviceKinds.Normalize(" Tablet ")); Assert.Equal("", DeviceKinds.Normalize("toaster")); Assert.Equal("", DeviceKinds.Normalize(null));
        Assert.Equal(new[] { "phone", "tablet", "laptop", "desktop" }, DeviceKinds.All);
    }

    [Fact]
    public void TheOwnerCanCorrectTheKindAndItGoesBackToTheGuessWhenCleared()
    {
        using var pc = new HubRig("Office PC"); using var me = new HubRig("Laptop");
        pc.PairedBy(me);
        Assert.Equal("desktop", me.Hub.Peers().Single().Kind);                              // "Office PC" looks like a PC
        me.Hub.SetKind(pc.Id, "laptop"); Assert.Equal("laptop", me.Hub.Peers().Single().Kind);
        me.Hub.SetKind(pc.Id, "nonsense"); Assert.Equal("desktop", me.Hub.Peers().Single().Kind);
        me.Hub.SetKind(pc.Id, "tablet"); me.Hub.Remove(pc.Id);
        pc.PairedBy(me); Assert.Equal("desktop", me.Hub.Peers().Single().Kind);            // removing a device forgets what was said about it
    }
}
