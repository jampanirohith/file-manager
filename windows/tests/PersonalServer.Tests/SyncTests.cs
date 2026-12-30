using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;

namespace PersonalServer.Tests;

public class VersionVectorTests
{
    [Fact]
    public void BumpMergeAndCompare()
    {
        var a = VersionVector.Empty.Bump("a");
        var b = a.Bump("b");
        Assert.Equal(Order.Equal, a.Compare(a));
        Assert.Equal(Order.After, b.Compare(a));
        Assert.Equal(Order.Before, a.Compare(b));
        var c = a.Bump("c");
        Assert.Equal(Order.Concurrent, b.Compare(c));
        var m = b.Merge(c);
        Assert.Equal(Order.After, m.Compare(b)); Assert.Equal(Order.After, m.Compare(c));
        Assert.Equal(Order.Before, VersionVector.Empty.Compare(a));
        Assert.Equal(Order.Equal, VersionVector.Empty.Compare(VersionVector.Empty));
    }

    [Fact]
    public void TextFormatMatchesAndroidAndRoundTrips()
    {
        var v = VersionVector.Empty.Bump("b").Bump("a").Bump("a");
        Assert.Equal("a:2,b:1", v.Encode());
        Assert.Equal(v, VersionVector.Decode("a:2,b:1"));
        Assert.Equal(VersionVector.Empty, VersionVector.Decode(""));
        Assert.Throws<WireException>(() => VersionVector.Decode("nonsense"));
        Assert.Throws<WireException>(() => VersionVector.Decode("a:-1"));
        Assert.Throws<WireException>(() => VersionVector.Decode(string.Join(",", Enumerable.Range(0, 65).Select(i => $"d{i}:1"))));
    }
}

public class ManifestCodecTests
{
    private static CsEntry E(string path, bool dir = false, bool del = false, long size = 5, string hash = "ab") =>
        new(path, dir, del, size, 1_700_000_000_123, hash, VersionVector.Empty.Bump("dev1"), "Phone 📱", del ? 99 : 0);

    [Fact]
    public void RoundTripKeepsEveryField()
    {
        var list = new List<CsEntry> { E("a/b.txt"), E("a", dir: true, size: 0, hash: ""), E("gone ü.txt", del: true, size: 0, hash: "") };
        var back = CsCodec.Decode(CsCodec.Encode(list));
        Assert.Equal(3, back.Count);
        for (int i = 0; i < 3; i++)
        {
            Assert.Equal(list[i].Path, back[i].Path); Assert.Equal(list[i].IsDir, back[i].IsDir); Assert.Equal(list[i].Deleted, back[i].Deleted);
            Assert.Equal(list[i].Size, back[i].Size); Assert.Equal(list[i].Mtime, back[i].Mtime); Assert.Equal(list[i].Hash, back[i].Hash);
            Assert.Equal(list[i].Vv, back[i].Vv); Assert.Equal(list[i].Author, back[i].Author); Assert.Equal(list[i].DeletedAt, back[i].DeletedAt);
        }
    }

    [Fact]
    public void RefusesDamagedOrOversizedInput()
    {
        var good = CsCodec.Encode(new[] { E("x") });
        Assert.Throws<WireException>(() => CsCodec.Decode(good[..^3]));
        var many = new byte[4]; many[0] = 0; many[1] = 0; many[2] = 0x0F; many[3] = 0xA1;   // 4001 entries
        Assert.Throws<WireException>(() => CsCodec.Decode(many));
        var neg = new byte[] { 0xFF, 0xFF, 0xFF, 0xFF };
        Assert.Throws<WireException>(() => CsCodec.Decode(neg));
    }

    [Fact]
    public void EncodedSizeNeverUnderestimates()
    {
        foreach (var e in new[] { E("x"), E(new string('é', 100) + "/" + new string('日', 80)), E("a", dir: true, size: 0, hash: "") })
            Assert.True(CsCodec.EncodedSize(e) >= CsCodec.Encode(new[] { e }).Length - 4);
    }
}

public class PlannerTests
{
    private static CsEntry F(string path, VersionVector vv, string hash = "h", bool del = false, bool dir = false, long mtime = 1000) =>
        new(path, dir, del, del ? 0 : 3, mtime, del ? "" : hash, vv, "dev");

    private static VersionVector V(params (string, int)[] counts)
    {
        var v = VersionVector.Empty;
        foreach (var (id, n) in counts) for (int i = 0; i < n; i++) v = v.Bump(id);
        return v;
    }

    private static List<SyncAction> Plan(IEnumerable<CsEntry> local, IEnumerable<CsEntry> remote) =>
        SyncPlanner.Plan(local.ToDictionary(e => e.Path), remote.ToDictionary(e => e.Path));

    [Fact]
    public void OneSidedPathsAreCopiedAcrossButOnlyIfAlive()
    {
        var plan = Plan(new[] { F("onlyLocal", V(("a", 1))), F("goneLocal", V(("a", 1)), del: true) },
                        new[] { F("onlyRemote", V(("b", 1))), F("goneRemote", V(("b", 1)), del: true) });
        Assert.Equal(new[] { "onlyLocal", "onlyRemote" }, plan.Select(p => p.Path).OrderBy(x => x, StringComparer.Ordinal));
        Assert.IsType<SyncAction.Push>(plan.Single(p => p.Path == "onlyLocal"));
        Assert.IsType<SyncAction.Pull>(plan.Single(p => p.Path == "onlyRemote"));
    }

    [Fact]
    public void HistoryDecidesTheDirection()
    {
        var plan = Plan(new[] { F("same", V(("a", 1))), F("ahead", V(("a", 2))), F("behind", V(("a", 1))), F("fork", V(("a", 2), ("b", 1))) },
                        new[] { F("same", V(("a", 1))), F("ahead", V(("a", 1))), F("behind", V(("a", 2))), F("fork", V(("a", 1), ("b", 2))) });
        Assert.IsType<SyncAction.Same>(plan.Single(p => p.Path == "same"));
        Assert.IsType<SyncAction.Push>(plan.Single(p => p.Path == "ahead"));
        Assert.IsType<SyncAction.Pull>(plan.Single(p => p.Path == "behind"));
        Assert.IsType<SyncAction.Conflict>(plan.Single(p => p.Path == "fork"));
    }

    [Fact]
    public void ParentsComeFirstAndDeletionsLastDeepestFirst()
    {
        var local = new[] { F("d/old/x", V(("a", 1))), F("d/old", V(("a", 1)), dir: true), F("d", V(("a", 1)), dir: true) };
        var remote = new[]
        {
            F("d/old/x", V(("a", 1), ("b", 1)), del: true), F("d/old", V(("a", 1), ("b", 1)), del: true, dir: true), F("d", V(("a", 1)), dir: true),
            F("n", V(("b", 1)), dir: true), F("n/file", V(("b", 1))),
        };
        var order = Plan(local, remote).Select(p => p.Path).ToList();
        Assert.True(order.IndexOf("n") < order.IndexOf("n/file"));
        Assert.True(order.IndexOf("n/file") < order.IndexOf("d/old/x"));
        Assert.True(order.IndexOf("d/old/x") < order.IndexOf("d/old"));
    }

    [Fact]
    public void TheNewerFileKeepsTheNameAndTiesAreBrokenIdenticallyOnBothSides()
    {
        var older = F("f", V(("a", 1)), "aaa", mtime: 1000); var newer = F("f", V(("b", 1)), "bbb", mtime: 2000);
        Assert.True(SyncPlanner.RemoteWins(older, newer)); Assert.False(SyncPlanner.RemoteWins(newer, older));
        var x = F("f", V(("a", 1)), "aaa", mtime: 5); var y = F("f", V(("b", 1)), "bbb", mtime: 5);
        Assert.NotEqual(SyncPlanner.RemoteWins(x, y), SyncPlanner.RemoteWins(y, x));   // exactly one of the two devices thinks the other wins
    }
}

public class NamePolicyTests
{
    [Theory]
    [InlineData("a.txt")] [InlineData("dir/sub/file name.tar.gz")] [InlineData(".hidden")] [InlineData("ünï/日本語.txt")] [InlineData("console.txt")] [InlineData("auxiliary")]
    public void OrdinaryNamesPass(string path) => Assert.Null(NamePolicy.WindowsBlocker(path, 20, false));

    [Theory]
    [InlineData("aux")] [InlineData("AUX.txt")] [InlineData("dir/nul.tar.gz")] [InlineData("COM1")] [InlineData("lpt9.log")] [InlineData("CON .txt")]
    [InlineData("a:b")] [InlineData("a?b")] [InlineData("a*b")] [InlineData("a\"b")] [InlineData("a<b")] [InlineData("a|b")]
    [InlineData("trailing.")] [InlineData("trailing ")] [InlineData("d/ok/bad.")] [InlineData("tab\tname")]
    public void NamesWindowsCannotStoreAreReportedNotChanged(string path) => Assert.NotNull(NamePolicy.WindowsBlocker(path, 20, false));

    [Fact]
    public void LongNamesAndPathsDependOnLongPathSupport()
    {
        Assert.NotNull(NamePolicy.WindowsBlocker(new string('x', 256), 10, true));
        Assert.Null(NamePolicy.WindowsBlocker(new string('x', 255), 10, true));
        var deep = string.Join("/", Enumerable.Repeat(new string('d', 50), 6));   // 6*50+5 = 305 chars
        Assert.NotNull(NamePolicy.WindowsBlocker(deep, 30, false));
        Assert.Null(NamePolicy.WindowsBlocker(deep, 30, true));
    }

    [Theory]
    [InlineData("Thumbs.db", true)] [InlineData("THUMBS.DB", true)] [InlineData("desktop.ini", true)] [InlineData("$RECYCLE.BIN", true)] [InlineData("System Volume Information", true)]
    [InlineData("~$Report.docx", true)] [InlineData(".uv-partial", true)] [InlineData("notes.txt", false)] [InlineData("~tilde.txt", false)] [InlineData("Thumbs.db.bak", false)]
    public void WindowsHousekeepingFilesAreIgnored(string name, bool ignored) => Assert.Equal(ignored, NamePolicy.IsIgnored(name));
}

public class EngineTests : IDisposable
{
    private readonly List<Replica> _made = new();
    private Replica R(string name = "PC", Func<EngineOptions, EngineOptions>? tweak = null, IRecycler? rec = null) { var r = new Replica(name, tweak, rec); _made.Add(r); return r; }
    public void Dispose() { foreach (var r in _made) r.Dispose(); }

    [Fact]
    public void ScanRecordsFilesAndFoldersWithHashesAndBumpsHistory()
    {
        var r = R();
        r.Write("a.txt", "hello"); r.Write("d/b.txt", "world"); r.Mkdir("empty");
        var res = r.Engine.Scan();
        Assert.Equal(4, res.Changed);
        var a = r.Engine.Entry("a.txt")!;
        Assert.Equal(Replica.Sha(System.Text.Encoding.UTF8.GetBytes("hello")), a.Hash);
        Assert.Equal(5, a.Size); Assert.Equal(1, a.Vv.Count(r.Id)); Assert.Equal("PC", a.Author);
        Assert.True(r.Engine.Entry("d")!.IsDir); Assert.True(r.Engine.Entry("empty")!.IsDir);
        Assert.Equal(0, r.Engine.Scan().Changed);   // nothing changed → nothing recorded
        Assert.Equal(1, r.Engine.Entry("a.txt")!.Vv.Count(r.Id));
    }

    [Fact]
    public void EditsBumpHistoryButOnlyTouchingDoesNot()
    {
        var r = R(); r.Write("a.txt", "one"); r.Engine.Scan();
        r.Write("a.txt", "one", 1_700_000_999_000);               // same content, new time
        Assert.Equal(0, r.Engine.Scan().Changed);
        Assert.Equal(1, r.Engine.Entry("a.txt")!.Vv.Count(r.Id));
        Assert.Equal(1_700_000_999_000, r.Engine.Entry("a.txt")!.Mtime);
        r.Write("a.txt", "two!", 1_700_001_000_000);
        Assert.Equal(1, r.Engine.Scan().Changed);
        Assert.Equal(2, r.Engine.Entry("a.txt")!.Vv.Count(r.Id)); Assert.Equal(4, r.Engine.Entry("a.txt")!.Size);
    }

    [Fact]
    public void DeletingLeavesATombstoneAndRestoringBringsItBack()
    {
        var r = R(); r.Write("a.txt", "one"); r.Engine.Scan();
        r.Remove("a.txt"); r.Now += 5000;
        var res = r.Engine.Scan();
        Assert.Equal(1, res.Deleted);
        var t = r.Engine.Entry("a.txt")!;
        Assert.True(t.Deleted); Assert.Equal(0, t.Size); Assert.Equal("", t.Hash); Assert.Equal(2, t.Vv.Count(r.Id)); Assert.Equal(r.Now, t.DeletedAt);
        r.Write("a.txt", "back");
        r.Engine.Scan();
        var back = r.Engine.Entry("a.txt")!;
        Assert.False(back.Deleted); Assert.Equal(3, back.Vv.Count(r.Id));
    }

    [Fact]
    public void AFileStillBeingWrittenIsLeftAloneButNotMistakenForDeleted()
    {
        var r = R(tweak: o => new EngineOptions { Clock = o.Clock, SettleMs = 2000, FreeSpace = o.FreeSpace, CaseInsensitive = false });
        r.Write("a.txt", "one", r.Now - 60_000); r.Engine.Scan();
        r.Write("a.txt", "two", r.Now - 500);                       // modified half a second ago: still being written
        var res = r.Engine.Scan();
        Assert.Equal(0, res.Changed); Assert.Equal(0, res.Deleted); Assert.False(r.Engine.Entry("a.txt")!.Deleted);
        r.Now += 5000;
        Assert.Equal(1, r.Engine.Scan().Changed);
        Assert.Equal(3, r.Engine.Entry("a.txt")!.Size);
    }

    [Fact]
    public void WindowsHousekeepingFilesAndThePartialFolderAreNeverRecorded()
    {
        var r = R(tweak: o => new EngineOptions { Clock = o.Clock, SettleMs = 0, FreeSpace = o.FreeSpace, CaseInsensitive = false, IgnoreName = NamePolicy.IsIgnored });
        r.Write("Thumbs.db", "x"); r.Write("sub/desktop.ini", "x"); r.Write("~$doc.docx", "x"); r.Write(".uv-partial/stuff", "x"); r.Write("real.txt", "x");
        r.Engine.Scan();
        Assert.Equal(new[] { "real.txt" }, r.Engine.Snapshot().Select(e => e.Path).Where(p => !p.Equals("sub")).ToArray());
    }

    [Fact]
    public void UnsafeNamesAreSkippedAndCounted()
    {
        if (OperatingSystem.IsWindows()) return;   // Windows can't create such a file
        var r = R(); r.Write("good.txt", "x"); r.Write("back\\slash.txt", "x");
        var res = r.Engine.Scan();
        Assert.Equal(1, res.Skipped); Assert.NotNull(r.Engine.Entry("good.txt")); Assert.Null(r.Engine.Entry("back\\slash.txt"));
    }

    [Fact]
    public void LinksAreNotFollowedOrRecorded()
    {
        var r = R(); r.Write("real.txt", "x");
        try { File.CreateSymbolicLink(r.Full("link.txt"), r.Full("real.txt")); Directory.CreateSymbolicLink(r.Full("dirlink"), r.Dir); }
        catch (Exception) { return; }   // no permission to make links here
        var res = r.Engine.Scan();
        Assert.Null(r.Engine.Entry("link.txt")); Assert.Null(r.Engine.Entry("dirlink")); Assert.True(res.Skipped >= 2);
        Assert.Throws<StorageException>(() => r.Engine.FileFor("dirlink/anything"));
    }

    [Theory]
    [InlineData("")] [InlineData("/abs")] [InlineData("a//b")] [InlineData("a/./b")] [InlineData("a/../b")] [InlineData("..")] [InlineData("a\\b")] [InlineData("a\0b")]
    [InlineData(".uv-partial/x")] [InlineData("x.uvpartial")] [InlineData("a/\u0007")]
    public void BadPathsAreRefused(string path) => Assert.False(R().Engine.ValidPath(path));

    [Fact]
    public void LongPathsAndNamesAreMeasuredInUtf8Bytes()
    {
        var e = R().Engine;
        Assert.True(e.ValidPath(new string('a', 255)));
        Assert.False(e.ValidPath(new string('a', 256)));
        Assert.False(e.ValidPath(new string('é', 128)));   // 256 bytes
        Assert.True(e.ValidPath(new string('é', 127)));
        Assert.False(e.ValidPath(string.Join("/", Enumerable.Repeat("abcdefghi", 300))));   // over 2048 chars
    }

    [Fact]
    public void HistoryAndEntriesSurviveARestart()
    {
        var r = R(); r.Write("a.txt", "one"); r.Engine.Scan();
        r.Restart();
        Assert.Equal(1, r.Engine.Entry("a.txt")!.Vv.Count(r.Id));
        Assert.Equal(0, r.Engine.Scan().Changed);
    }

    [Fact]
    public void TheFileStoreRoundTripsOddNamesAndSurvivesDamage()
    {
        var dir = Path.Combine(Path.GetTempPath(), "ps-store-" + Guid.NewGuid().ToString("N"));
        try
        {
            var file = Path.Combine(dir, "entries.tsv");
            var store = new FileMetaStore(file);
            var e = new CsEntry("ünï cödé/日本 語\ttab.txt", false, false, 7, 12345, "ab", VersionVector.Empty.Bump("d1").Bump("d2"), "Tom's Phone", 0, new HashSet<string> { "p1", "p2" });
            store.Save(new[] { e });
            File.AppendAllText(file, "garbage line\n");
            var back = new FileMetaStore(file).Load().Single();
            Assert.Equal(e.Path, back.Path); Assert.Equal(e.Author, back.Author); Assert.Equal(e.Vv, back.Vv); Assert.True(back.SyncedWith.SetEquals(e.SyncedWith));
            Assert.False(File.Exists(file + ".tmp"));
        }
        finally { try { Directory.Delete(dir, true); } catch (Exception) { } }
    }

    [Fact]
    public void ConflictNamesAreStableNumberedAndSafe()
    {
        var r = R(); r.Write("docs/report.final.txt", "x"); r.Write(".bashrc", "x"); r.Write("noext", "x"); r.Write("trail.", "x"); r.Engine.Scan();
        Assert.Equal("docs/report.final (conflict from Tom).txt", r.Engine.ConflictPath("docs/report.final.txt", "Tom", "h1"));
        Assert.Equal(r.Engine.ConflictPath("docs/report.final.txt", "Tom", "h1"), r.Engine.ConflictPath("docs/report.final.txt", "Tom", "h1"));
        Assert.Equal(".bashrc (conflict from Tom)", r.Engine.ConflictPath(".bashrc", "Tom", "h"));
        Assert.Equal("noext (conflict from Tom)", r.Engine.ConflictPath("noext", "Tom", "h"));
        Assert.Equal("trail. (conflict from Tom)", r.Engine.ConflictPath("trail.", "Tom", "h"));
        Assert.Equal("x (conflict from another device).txt", r.Engine.ConflictPath("x.txt", "  \n/\\ ", "h"));
        Assert.Equal("x (conflict from " + new string('Z', 30) + ").txt", r.Engine.ConflictPath("x.txt", new string('Z', 80), "h"));
        // a taken name is skipped, unless what is there is the very same content
        r.Write("a.txt", "x"); r.Write("a (conflict from Tom).txt", "other"); r.Engine.Scan();
        Assert.Equal("a (conflict from Tom 2).txt", r.Engine.ConflictPath("a.txt", "Tom", "different-hash"));
        var sameHash = r.Engine.Entry("a (conflict from Tom).txt")!.Hash;
        Assert.Equal("a (conflict from Tom).txt", r.Engine.ConflictPath("a.txt", "Tom", sameHash));
    }

    private static CsEntry Inc(string path, byte[] data, VersionVector vv, long mtime = 1_700_000_000_000, string author = "Phone") =>
        new(path, false, false, data.Length, mtime, Replica.Sha(data), vv, author);

    private static string Part(Replica r, byte[] data) { var p = r.Engine.NewPartial(); File.WriteAllBytes(p, data); return p; }

    [Fact]
    public void InstallVerifiesContentBeforeTouchingAnything()
    {
        var r = R(); var data = Replica.Bytes(1000, 1);
        var vv = VersionVector.Empty.Bump("phone");
        Assert.Equal(Installed.BadContent, r.Engine.InstallFile(Inc("a.bin", data, vv), Part(r, Replica.Bytes(1000, 2)), "phone"));   // same size, other bytes
        Assert.Equal(Installed.BadContent, r.Engine.InstallFile(Inc("a.bin", data, vv), Part(r, data[..999]), "phone"));              // short
        Assert.False(r.Has("a.bin")); Assert.Null(r.Engine.Entry("a.bin"));
        Assert.Equal(Installed.Done, r.Engine.InstallFile(Inc("sub/a.bin", data, vv, 1_650_000_000_000), Part(r, data), "phone"));
        Assert.Equal(data, File.ReadAllBytes(r.Full("sub/a.bin")));
        var e = r.Engine.Entry("sub/a.bin")!;
        Assert.Equal(1_650_000_000_000, e.Mtime); Assert.Equal(1_650_000_000_000, CommonEngine.MtimeOf(r.Full("sub/a.bin")));
        Assert.Contains("phone", e.SyncedWith);
        var before = r.Engine.Entry("sub/a.bin")!.Vv;
        r.Engine.Scan();                                       // (the folder "sub" the engine had to create is recorded; the file is not)
        Assert.Equal(before, r.Engine.Entry("sub/a.bin")!.Vv); // what was installed is not mistaken for a local edit
        Assert.Equal(1, r.Engine.Entry("sub/a.bin")!.Vv.Size);
    }

    [Fact]
    public void OlderOrEqualOrConcurrentVersionsAreNotInstalled()
    {
        var r = R(); r.Write("a.txt", "local"); r.Engine.Scan();
        var data = System.Text.Encoding.UTF8.GetBytes("remote!");
        var own = r.Engine.Entry("a.txt")!;
        Assert.Equal(Installed.Done, r.Engine.InstallFile(Inc("a.txt", data, own.Vv.Bump("phone")), Part(r, data), "phone"));   // a newer version IS accepted (sanity check)
        var r2 = R(); r2.Write("a.txt", "local"); r2.Engine.Scan();
        Assert.Equal(Installed.Stale, r2.Engine.InstallFile(Inc("a.txt", data, VersionVector.Empty.Bump("phone")), Part(r2, data), "phone"));   // concurrent
        Assert.Equal(Incoming.Skip, r2.Engine.Classify(Inc("a.txt", data, r2.Engine.Entry("a.txt")!.Vv)));
        Assert.Equal("local", r2.Read("a.txt"));
    }

    [Fact]
    public void AnUnscannedLocalEditIsRecycledNotOverwrittenSilently()
    {
        var r = R(); r.Write("a.txt", "v1"); r.Engine.Scan();
        r.Write("a.txt", "an edit nobody scanned yet", 1_700_000_500_000);
        var data = System.Text.Encoding.UTF8.GetBytes("remote");
        var vv = r.Engine.Entry("a.txt")!.Vv.Bump("phone");
        Assert.Equal(Installed.Done, r.Engine.InstallFile(Inc("a.txt", data, vv), Part(r, data), "phone"));
        Assert.Equal("remote", r.Read("a.txt"));
        Assert.Equal(1, r.Bin.Count);                                  // the unscanned edit is in the bin
        Assert.Equal("an edit nobody scanned yet", File.ReadAllText(Directory.GetFiles(r.BinDir)[0]));
    }

    [Fact]
    public void AFailedRecycleStopsTheInstallAndLeavesTheOriginalFile()
    {
        var r = R(rec: new DenyingRecycler()); r.Write("a.txt", "v1"); r.Engine.Scan();
        r.Write("a.txt", "unscanned edit", 1_700_000_500_000);
        var data = System.Text.Encoding.UTF8.GetBytes("remote");
        var vv = r.Engine.Entry("a.txt")!.Vv.Bump("phone");
        Assert.Equal(Installed.RecycleFailed, r.Engine.InstallFile(Inc("a.txt", data, vv), Part(r, data), "phone"));
        Assert.Equal("unscanned edit", r.Read("a.txt"));
    }

    [Fact]
    public void FilesAndFoldersNeverReplaceEachOtherByAccident()
    {
        var r = R(); r.Write("dir/keep.txt", "k"); r.Write("file", "f"); r.Engine.Scan();
        var data = new byte[] { 1, 2, 3 };
        var vvFile = r.Engine.Entry("dir")!.Vv.Bump("phone");
        Assert.Equal(Installed.Stale, r.Engine.InstallFile(Inc("dir", data, vvFile), Part(r, data), "phone"));         // a folder with something in it
        Assert.True(Directory.Exists(r.Full("dir")));
        var dirOverFile = new CsEntry("file", true, false, 0, 1, "", r.Engine.Entry("file")!.Vv.Bump("phone"), "Phone");
        Assert.Equal(Installed.Stale, r.Engine.InstallMeta(dirOverFile, "phone"));
        Assert.True(File.Exists(r.Full("file")));
    }

    [Fact]
    public void DeletionsOnlyRemoveCleanFilesAndEmptyFoldersAndGoThroughTheBin()
    {
        var r = R(); r.Write("a.txt", "one"); r.Write("d/x.txt", "x"); r.Engine.Scan();
        CsEntry Tomb(string p, bool dir = false) { var e = r.Engine.Entry(p)!; return e with { Deleted = true, Size = 0, Hash = "", Vv = e.Vv.Bump("phone"), DeletedAt = 5, SyncedWithSet = null }; }
        Assert.Equal(Installed.Stale, r.Engine.InstallMeta(Tomb("d"), "phone"));                  // not empty yet
        r.Write("a.txt", "edited since the scan", 1_700_000_700_000);
        Assert.Equal(Installed.Stale, r.Engine.InstallMeta(Tomb("a.txt"), "phone"));              // changed since the scan: the edit wins later
        Assert.True(r.Has("a.txt"));
        r.Write("a.txt", "one", 1_700_000_000_000); r.Engine.Scan();
        // restore the clean state first: content "one" at the original time → scan sees touched-only
        Assert.Equal(Installed.Done, r.Engine.InstallMeta(Tomb("a.txt"), "phone"));
        Assert.False(r.Has("a.txt")); Assert.Equal(1, r.Bin.Count);
        Assert.True(r.Engine.Entry("a.txt")!.Deleted);
        Assert.Equal(Installed.Done, r.Engine.InstallMeta(Tomb("d/x.txt"), "phone"));
        Assert.Equal(Installed.Done, r.Engine.InstallMeta(Tomb("d", true), "phone"));
        Assert.False(r.Has("d"));
    }

    [Fact]
    public void NothingIsEverDeletedPermanentlyWhenTheBinFails()
    {
        var r = R(rec: new DenyingRecycler()); r.Write("a.txt", "one"); r.Engine.Scan();
        var e = r.Engine.Entry("a.txt")!;
        var tomb = e with { Deleted = true, Size = 0, Hash = "", Vv = e.Vv.Bump("phone"), DeletedAt = 5, SyncedWithSet = null };
        Assert.Equal(Installed.RecycleFailed, r.Engine.InstallMeta(tomb, "phone"));
        Assert.Equal("one", r.Read("a.txt"));
        Assert.False(r.Engine.Entry("a.txt")!.Deleted);           // no tombstone either: it will be retried
        Assert.Throws<StorageException>(() => r.Engine.DeleteToBin("a.txt"));
        Assert.Equal("one", r.Read("a.txt"));
    }

    [Fact]
    public void DeletingThroughTheAppUsesTheBinAndRecordsTheDeletion()
    {
        var r = R(); r.Write("a.txt", "one"); r.Engine.Scan(); r.Now += 10;
        r.Engine.DeleteToBin("a.txt");
        Assert.False(r.Has("a.txt")); Assert.Equal(1, r.Bin.Count); Assert.True(r.Engine.Entry("a.txt")!.Deleted);
    }

    [Fact]
    public void OldTombstonesArePurgedAfterThirtyDaysOnly()
    {
        var r = R(); r.Write("a.txt", "one"); r.Write("b.txt", "two"); r.Engine.Scan();
        r.Remove("a.txt"); r.Engine.Scan();
        r.Now += 29L * 86_400_000; r.Remove("b.txt"); r.Engine.Scan();
        Assert.Equal(0, r.Engine.PurgeTombstones());
        r.Now += 2L * 86_400_000;
        Assert.Equal(1, r.Engine.PurgeTombstones());
        Assert.Null(r.Engine.Entry("a.txt")); Assert.NotNull(r.Engine.Entry("b.txt"));
    }

    [Fact]
    public void ResumablePartialsAreKeptForAWeekAndOtherLeftoversAreRemovedAtStart()
    {
        var r = R();
        var dir = Path.Combine(r.Root, CommonEngine.PartialDir); Directory.CreateDirectory(dir);
        File.WriteAllText(Path.Combine(dir, "fresh.100.resume"), "x");
        File.WriteAllText(Path.Combine(dir, "old.100.resume"), "x"); File.SetLastWriteTimeUtc(Path.Combine(dir, "old.100.resume"), DateTime.UtcNow.AddDays(-8));
        File.WriteAllText(Path.Combine(dir, "random-guid"), "x");
        r.Restart();
        Assert.True(File.Exists(Path.Combine(dir, "fresh.100.resume")));
        Assert.False(File.Exists(Path.Combine(dir, "old.100.resume")));
        Assert.False(File.Exists(Path.Combine(dir, "random-guid")));
    }

    [Fact]
    public void ItemsWindowsCannotHoldAreHeldBackWithAReasonNeverRenamed()
    {
        var r = R(tweak: o => new EngineOptions { Clock = o.Clock, SettleMs = 0, FreeSpace = o.FreeSpace, CaseInsensitive = false, IgnoreName = NamePolicy.IsIgnored, NameBlocker = p => NamePolicy.WindowsBlocker(p, 20, false) });
        var data = new byte[] { 1 };
        var vv = VersionVector.Empty.Bump("phone");
        Assert.Equal(Installed.Blocked, r.Engine.InstallFile(Inc("aux.txt", data, vv), Part(r, data), "phone"));
        Assert.Equal(Installed.Blocked, r.Engine.InstallFile(Inc("sub/Thumbs.db", data, vv), Part(r, data), "phone"));
        Assert.Equal(Installed.Blocked, r.Engine.InstallMeta(new CsEntry("what?", true, false, 0, 1, "", vv, "Phone"), "phone"));
        Assert.Empty(r.Tree());
        Assert.Equal(3, r.Engine.Blocked().Count);
        Assert.Contains("reserved", r.Engine.Blocked().Single(b => b.Path == "aux.txt").Reason);
    }

    [Fact]
    public void NamesThatDifferOnlyByCaseCannotBothLiveOnACaseInsensitiveComputer()
    {
        var r = R(tweak: o => new EngineOptions { Clock = o.Clock, SettleMs = 0, FreeSpace = o.FreeSpace, CaseInsensitive = true });
        var data = new byte[] { 1, 2 };
        var vv = VersionVector.Empty.Bump("phone");
        Assert.Equal(Installed.Done, r.Engine.InstallMeta(new CsEntry("Photos", true, false, 0, 1, "", vv, "Phone"), "phone"));        // folders arrive before their files
        Assert.Equal(Installed.Done, r.Engine.InstallFile(Inc("Photos/IMG.jpg", data, vv), Part(r, data), "phone"));
        Assert.Equal(Installed.Blocked, r.Engine.InstallFile(Inc("Photos/img.JPG", data, vv), Part(r, data), "phone"));
        Assert.Equal(Installed.Blocked, r.Engine.InstallFile(Inc("photos/other.jpg", data, vv), Part(r, data), "phone"));   // folder differs by case
        Assert.Equal(Installed.Done, r.Engine.InstallFile(Inc("Photos/IMG.jpg", data, vv.Bump("phone")), Part(r, data), "phone"));   // the same item may be updated
        Assert.Contains("upper/lower case", r.Engine.Blocked().First().Reason);
    }
}

public class SyncTests : IDisposable
{
    private readonly List<Replica> _made = new();
    private Replica R(string name, Func<EngineOptions, EngineOptions>? tweak = null, IRecycler? rec = null) { var r = new Replica(name, tweak, rec); _made.Add(r); return r; }
    public void Dispose() { foreach (var r in _made) r.Dispose(); }

    [Fact]
    public void NewFilesAndFoldersCrossInBothDirectionsIncludingBigOnes()
    {
        var a = R("Phone"); var b = R("PC");
        var big = Replica.Bytes(3 * 1024 * 1024 + 123, 7);
        a.Write("music/song.bin", big); a.Write("docs/a.txt", "from phone"); a.Mkdir("empty");
        b.Write("b/only.txt", "from pc"); b.Write("ünï/日本.txt", "unicode");
        var reports = Link.Settle(a, b);
        Assert.Equal(a.Tree(), b.Tree());
        Assert.Contains("empty", b.Tree()); Assert.Contains("ünï/日本.txt", a.Tree());
        Assert.Equal(big, File.ReadAllBytes(b.Full("music/song.bin")));
        Assert.Equal("from pc", a.Read("b/only.txt"));
        Assert.True(reports.Last().Failed.Count == 0 && !reports.Last().DidAnything);
        Assert.Equal(Replica.Sha(big), b.Engine.Entry("music/song.bin")!.Hash);
    }

    [Fact]
    public void AnEditTravelsAndNothingElseMoves()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("n.txt", "v1"); a.Write("other.txt", "same"); Link.Settle(a, b);
        a.Write("n.txt", "version two", 1_700_000_300_000);
        var rep = Link.Sync(b, a);
        Assert.Equal(1, rep.Pulled); Assert.Equal("version two", b.Read("n.txt"));
        Assert.Equal(0, Link.Sync(b, a).Pulled + Link.Sync(a, b).Pushed);
    }

    [Fact]
    public void ADeletionTravelsAndTheFileGoesToTheReceiversBin()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("d/x.txt", "x"); a.Write("keep.txt", "k"); Link.Settle(a, b);
        a.Remove("d"); a.Now += 1000;
        Link.Settle(a, b);
        Assert.False(b.Has("d")); Assert.True(b.Has("keep.txt"));
        Assert.Equal(1, b.Bin.Count);           // the file (and not the folder, which was empty by then)
        Assert.True(b.Engine.Entry("d/x.txt")!.Deleted); Assert.True(b.Engine.Entry("d")!.Deleted);
    }

    [Fact]
    public void IfTheBinFailsTheDeletionIsRefusedNotMadePermanent()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("x.txt", "x"); Link.Settle(a, b);
        a.Remove("x.txt"); a.Now += 1000;
        b.Restart(new DenyingRecycler());
        var rep = Link.Sync(b, a);
        Assert.Contains("x.txt", rep.Failed);
        Assert.Equal("x", b.Read("x.txt")); Assert.False(b.Engine.Entry("x.txt")!.Deleted);
        b.Restart();                                              // the Recycle Bin works again
        Link.Settle(a, b);
        Assert.False(b.Has("x.txt")); Assert.Equal(1, b.Bin.Count);
    }

    private static (Replica A, Replica B) Diverged(Func<string, Replica> make, string name, string aText, string bText)
    {
        var a = make("Phone"); var b = make("PC");
        a.Write(name, "start", 1_700_000_000_000); Link.Settle(a, b);
        a.Write(name, aText, 1_700_000_100_000); b.Write(name, bText, 1_700_000_200_000);   // PC's edit is newer
        a.Now += 1000; b.Now += 1000;
        return (a, b);
    }

    [Theory]
    [InlineData(true)] [InlineData(false)]
    public void ASimultaneousEditKeepsBothVersionsAndBothComputersAgree(bool phoneSyncsFirst)
    {
        var (a, b) = Diverged(n => R(n), "doc.txt", "phone edit", "pc edit");
        var rep = phoneSyncsFirst ? Link.Sync(a, b) : Link.Sync(b, a);
        Assert.Equal(1, rep.Conflicts);
        Link.Settle(a, b);
        Assert.Equal(a.Tree(), b.Tree());
        Assert.Equal(new[] { "doc (conflict from Phone).txt", "doc.txt" }, a.Tree());
        Assert.Equal("pc edit", a.Read("doc.txt")); Assert.Equal("pc edit", b.Read("doc.txt"));                                     // the newer edit keeps the name
        Assert.Equal("phone edit", a.Read("doc (conflict from Phone).txt")); Assert.Equal("phone edit", b.Read("doc (conflict from Phone).txt"));
        // and it stays quiet afterwards
        var again = Link.Sync(a, b); var back = Link.Sync(b, a);
        Assert.False(again.DidAnything || back.DidAnything); Assert.Empty(again.Failed); Assert.Empty(back.Failed);
    }

    [Fact]
    public void AnEditBeatsADeleteWhicheverSideStarts()
    {
        foreach (var editorFirst in new[] { true, false })
        {
            var a = R("Phone"); var b = R("PC");
            a.Write("f.txt", "start"); Link.Settle(a, b);
            a.Write("f.txt", "edited", 1_700_000_100_000); b.Remove("f.txt"); b.Now += 1000;
            if (editorFirst) Link.Sync(a, b); else Link.Sync(b, a);
            Link.Settle(a, b);
            Assert.Equal("edited", a.Read("f.txt")); Assert.Equal("edited", b.Read("f.txt"));
            Assert.False(b.Engine.Entry("f.txt")!.Deleted);
        }
    }

    [Fact]
    public void DeletingOnBothSidesIsNotAConflict()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("f.txt", "start"); Link.Settle(a, b);
        a.Remove("f.txt"); b.Remove("f.txt"); a.Now += 1000; b.Now += 1000;
        var rep = Link.Sync(a, b);
        Assert.Equal(0, rep.Conflicts); Assert.Empty(rep.Failed);
        Link.Settle(a, b);
        Assert.True(a.Engine.Entry("f.txt")!.Deleted && b.Engine.Entry("f.txt")!.Deleted);
        Assert.Equal(0, a.Bin.Count + b.Bin.Count);
    }

    [Fact]
    public void AFileOnOneSideAndAFolderOnTheOtherIsReportedAndNothingIsDestroyed()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("x", "a file"); b.Write("x/inner.txt", "inside a folder");
        var rep = Link.Sync(a, b);
        Assert.Contains("x", rep.Failed);
        Assert.Equal("a file", a.Read("x")); Assert.Equal("inside a folder", b.Read("x/inner.txt"));
    }

    [Fact]
    public void ARenameCostsNoTransfer()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("big.bin", Replica.Bytes(700_000, 3)); Link.Settle(a, b);
        b.Engine.Scan();
        File.Move(b.Full("big.bin"), b.Full("renamed.bin")); b.Now += 1000;
        var rep = Link.Sync(a, b);
        Assert.Equal(0, rep.Bytes);
        Assert.Equal(a.Tree(), b.Tree()); Assert.Equal(new[] { "renamed.bin" }, a.Tree());
    }

    [Fact]
    public void AnInterruptedDownloadResumesWhereItStopped()
    {
        var a = R("Phone"); var b = R("PC");
        var data = Replica.Bytes(1024 * 1024, 11);
        a.Write("movie.bin", data);
        var ex = Assert.Throws<StorageException>(() => Link.Sync(b, a, new Link.Options { WrapHost = h => new Link.DropAfterReads(h, 2) }));
        Assert.Equal(StorageKind.Offline, ex.Kind);
        Assert.False(b.Has("movie.bin"));
        var partial = Directory.GetFiles(Path.Combine(b.Root, CommonEngine.PartialDir)).Single();
        Assert.Equal(512 * 1024, new FileInfo(partial).Length);
        var rep = Link.Sync(b, a);
        Assert.Equal(512 * 1024, rep.Bytes);                      // only the rest was fetched
        Assert.Equal(data, File.ReadAllBytes(b.Full("movie.bin")));
        Assert.Empty(Directory.GetFiles(Path.Combine(b.Root, CommonEngine.PartialDir)));
    }

    [Fact]
    public void ACorruptLeftoverPartialIsCaughtByTheFinalCheckAndDiscarded()
    {
        var a = R("Phone"); var b = R("PC");
        var data = Replica.Bytes(300_000, 5);
        a.Write("f.bin", data);
        var e = a.Engine; e.Scan();
        var entry = e.Entry("f.bin")!;
        File.WriteAllBytes(b.Engine.ResumablePartial(entry.Hash, entry.Size), Replica.Bytes(300_000, 99));   // right size, wrong bytes
        var rep = Link.Sync(b, a);
        Assert.Contains("f.bin", rep.Failed); Assert.False(b.Has("f.bin"));
        var rep2 = Link.Sync(b, a);
        Assert.Empty(rep2.Failed); Assert.Equal(data, File.ReadAllBytes(b.Full("f.bin")));
    }

    [Fact]
    public void WithoutFreeSpaceTransfersPauseInsteadOfFailingAndResumeLater()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("big.bin", Replica.Bytes(500_000, 1));
        b.Free = 100_000;
        var down = Link.Sync(b, a);
        Assert.Equal(1, down.Paused); Assert.False(b.Has("big.bin")); Assert.Equal(1, b.Engine.PausedCount());
        b.Write("up.bin", Replica.Bytes(400_000, 2));
        a.Free = 100_000;
        var up = Link.Sync(b, a);
        Assert.True(up.Paused >= 1); Assert.False(a.Has("up.bin"));
        b.Free = a.Free = long.MaxValue / 4;
        Link.Settle(a, b);
        Assert.Equal(a.Tree(), b.Tree()); Assert.Equal(0, b.Engine.PausedCount());
    }

    [Fact]
    public void ADeviceThatIsNotPartOfCommonStorageIsRefused()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("x.txt", "x");
        var ex = Assert.Throws<StorageException>(() => Link.Sync(b, a, new Link.Options { ServerAllowsCommonStorage = false }));
        Assert.Equal(StorageKind.Denied, ex.Kind);
        Assert.False(b.Has("x.txt"));
    }

    [Fact]
    public void CancellingStopsBeforeAnyTransfer()
    {
        var a = R("Phone"); var b = R("PC");
        a.Write("x.txt", "x");
        using var cts = new CancellationTokenSource(); cts.Cancel();
        var rep = Link.Sync(b, a, new Link.Options { Cancel = cts.Token });
        Assert.True(rep.Cancelled); Assert.False(b.Has("x.txt"));
    }

    [Fact]
    public void ThingsTheOtherComputerCannotHoldAreReportedNotRenamedAndDoNotLoop()
    {
        var a = R("Phone");
        var b = R("PC", o => new EngineOptions { Clock = o.Clock, SettleMs = 0, FreeSpace = o.FreeSpace, CaseInsensitive = true, IgnoreName = NamePolicy.IsIgnored, NameBlocker = p => NamePolicy.WindowsBlocker(p, 20, false) });
        a.Write("ok.txt", "ok"); a.Write("aux.txt", "reserved"); a.Write("Thumbs.db", "junk"); a.Write("Pic.jpg", "1"); a.Write("pic.JPG", "2");
        if (a.Tree().Count(t => t.Equals("pic.jpg", StringComparison.OrdinalIgnoreCase)) < 2) return;   // case-insensitive file system here
        var rep = Link.Sync(b, a);
        Assert.True(rep.Blocked >= 3);
        var tree = b.Tree();
        Assert.Contains("ok.txt", tree); Assert.DoesNotContain("aux.txt", tree); Assert.DoesNotContain("Thumbs.db", tree);
        Assert.Single(tree, t => t.Equals("pic.jpg", StringComparison.OrdinalIgnoreCase));
        var again = Link.Sync(b, a);                              // nothing is pushed back as a "deletion"
        Assert.Equal(0, again.Deletions);
        Assert.False(a.Engine.Entry("aux.txt")!.Deleted);
        Assert.NotEmpty(b.Engine.Blocked());
    }

    [Fact]
    public void ManifestPagesStayUnderTheFrameLimitAndCoverEverything()
    {
        var a = R("Phone"); var peer = R("PC");
        var vv = VersionVector.Empty.Bump("x");
        var seed = new List<CsEntry>();
        for (int i = 0; i < 1100; i++)                            // ~1 KB each → more than one page by bytes, fewer than 2500 by count
            seed.Add(new CsEntry(string.Join("/", Enumerable.Range(0, 4).Select(k => new string((char)('a' + k), 200))) + "/" + i, false, true, 0, 1, "", vv, "x", 1));
        for (int i = 0; i < 2600; i++) seed.Add(new CsEntry("s" + i, false, true, 0, 1, "", vv, "x", 1));   // and a count-limited run too
        a.Store.Save(seed); a.Restart();
        var trust = new MemoryTrustStore(); trust.Put(new TrustedDevice(peer.Id, "PC", peer.Signer.PublicKey, 1, CommonStorage: true));
        var handler = new CsHandler(a.Engine, trust);
        var who = new PeerIdentity(peer.Signer.PublicKey);
        var got = new HashSet<string>(); int from = 0, pages = 0;
        while (true)
        {
            var r = handler.Handle(new Frame(CsMsg.Manifest, 1, Wire.Fields(("from", from.ToString()))), who);
            Assert.True(r.Body.Length < Wire.MaxBody, $"page {pages} is {r.Body.Length} bytes");
            var list = CsCodec.Decode(r.Body);
            Assert.InRange(list.Count, 1, CsMsg.Page);
            foreach (var e in list) Assert.True(got.Add(e.Path));
            pages++;
            if (!int.TryParse(r["next"], out var next)) break;
            Assert.True(next > from); from = next;
        }
        Assert.Equal(seed.Count, got.Count);
        Assert.True(pages >= 3);
    }

    [Fact]
    public void OnlyAPairedCommonStorageDeviceMayAskForFiles()
    {
        var a = R("Phone"); var peer = R("PC");
        a.Write("x.txt", "x");
        var trust = new MemoryTrustStore();
        var handler = new CsHandler(a.Engine, trust);
        var who = new PeerIdentity(peer.Signer.PublicKey);
        Assert.Equal(StorageKind.Denied, Assert.Throws<StorageException>(() => handler.Handle(new Frame(CsMsg.Manifest, 1), who)).Kind);
        trust.Put(new TrustedDevice(peer.Id, "PC", peer.Signer.PublicKey, 1, CommonStorage: false));
        Assert.Equal(StorageKind.Denied, Assert.Throws<StorageException>(() => handler.Handle(new Frame(CsMsg.Read, 1, Wire.Fields(("path", "x.txt"))), who)).Kind);
        trust.Put(new TrustedDevice(peer.Id, "PC", peer.Signer.PublicKey, 1, CommonStorage: true));
        Assert.Single(CsCodec.Decode(handler.Handle(new Frame(CsMsg.Manifest, 1), who).Body));
        var off = new CsHandler(a.Engine, trust, () => false);
        Assert.Equal(StorageKind.Denied, Assert.Throws<StorageException>(() => off.Handle(new Frame(CsMsg.Manifest, 1), who)).Kind);
    }

    [Fact]
    public void UploadsAreBoundToTheDeviceThatStartedThemAndMustBeInOrder()
    {
        var host = R("PC"); var p1 = R("Phone"); var p2 = R("Tablet");
        var trust = new MemoryTrustStore();
        trust.Put(new TrustedDevice(p1.Id, "Phone", p1.Signer.PublicKey, 1, CommonStorage: true));
        trust.Put(new TrustedDevice(p2.Id, "Tablet", p2.Signer.PublicKey, 1, CommonStorage: true));
        var handler = new CsHandler(host.Engine, trust);
        var w1 = new PeerIdentity(p1.Signer.PublicKey); var w2 = new PeerIdentity(p2.Signer.PublicKey);
        var data = Replica.Bytes(1000, 4);
        var entry = new CsEntry("up.bin", false, false, 1000, 1_700_000_000_000, Replica.Sha(data), VersionVector.Empty.Bump(p1.Id), "Phone");
        var begin = handler.Handle(new Frame(CsMsg.PutBegin, 1, null, CsCodec.Encode(new[] { entry })), w1);
        Assert.Equal("need", begin["result"]);
        var token = begin["token"]!;
        Assert.Equal(StorageKind.Denied, Assert.Throws<StorageException>(() => handler.Handle(new Frame(CsMsg.PutData, 2, Wire.Fields(("token", token), ("offset", "0")), data), w2)).Kind);
        Assert.Equal(StorageKind.Invalid, Assert.Throws<StorageException>(() => handler.Handle(new Frame(CsMsg.PutData, 2, Wire.Fields(("token", token), ("offset", "10")), data), w1)).Kind);
        Assert.Equal(StorageKind.Invalid, Assert.Throws<StorageException>(() => handler.Handle(new Frame(CsMsg.PutData, 2, Wire.Fields(("token", token), ("offset", "0")), new byte[1001]), w1)).Kind);
        Assert.Equal("500", handler.Handle(new Frame(CsMsg.PutData, 3, Wire.Fields(("token", token), ("offset", "0")), data[..500]), w1)["written"]);
        Assert.Equal("bad", handler.Handle(new Frame(CsMsg.PutEnd, 4, Wire.Fields(("token", token))), w1)["result"]);   // too short: refused, nothing installed
        Assert.False(host.Has("up.bin"));
        var again = handler.Handle(new Frame(CsMsg.PutBegin, 5, null, CsCodec.Encode(new[] { entry })), w1);
        var token2 = again["token"]!;
        handler.Handle(new Frame(CsMsg.PutData, 6, Wire.Fields(("token", token2), ("offset", "0")), data), w1);
        Assert.Equal("ok", handler.Handle(new Frame(CsMsg.PutEnd, 7, Wire.Fields(("token", token2))), w1)["result"]);
        Assert.Equal(data, File.ReadAllBytes(host.Full("up.bin")));
        Assert.Equal("skip", handler.Handle(new Frame(CsMsg.PutBegin, 8, null, CsCodec.Encode(new[] { entry })), w1)["result"]);
    }

    [Fact]
    public void ThreeComputersConvergeEvenWithEditsOnTwoOfThem()
    {
        var a = R("Phone"); var b = R("PC"); var c = R("Tablet");
        a.Write("shared.txt", "start"); a.Write("only-a.txt", "a");
        Link.Settle(a, b); Link.Settle(b, c);
        b.Write("shared.txt", "pc edit", 1_700_000_200_000); c.Write("shared.txt", "tablet edit", 1_700_000_300_000); b.Now += 1000; c.Now += 1000;
        for (int i = 0; i < 4; i++) { Link.Settle(a, b); Link.Settle(b, c); Link.Settle(a, c); }
        Assert.Equal(a.Tree(), b.Tree()); Assert.Equal(b.Tree(), c.Tree());
        Assert.Equal("tablet edit", a.Read("shared.txt"));
        Assert.Equal(3, a.Tree().Count);                         // shared.txt, only-a.txt, one conflict copy
        var copy = a.Tree().Single(t => t.Contains("conflict"));
        Assert.Equal("pc edit", a.Read(copy));
    }
}
