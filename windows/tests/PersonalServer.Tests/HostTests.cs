using System.Net;
using System.Security.Cryptography;
using System.Text;
using PersonalServer.Core.Host;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

public sealed class TempDir : IDisposable
{
    public string Path { get; } = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "ps-test-" + Guid.NewGuid().ToString("N"));
    public TempDir() { Directory.CreateDirectory(Path); }
    public string this[string rel] => System.IO.Path.Combine(Path, rel.Replace('/', System.IO.Path.DirectorySeparatorChar));
    public void Write(string rel, string text) { Directory.CreateDirectory(System.IO.Path.GetDirectoryName(this[rel])!); File.WriteAllText(this[rel], text); }
    public void Dispose() { try { Directory.Delete(Path, true); } catch (Exception) { } }
}

public class LocalFolderHostFilesTests
{
    private static StorageKind KindOf(Action a) => Assert.Throws<StorageException>(a).Kind;

    [Fact]
    public void ListsFoldersFirstAndHidesWindowsPrivateFoldersAndExcludedItems()
    {
        using var t = new TempDir();
        t.Write("b.txt", "1"); t.Write("A/inner.txt", "2"); t.Write("$RECYCLE.BIN/x", "3"); t.Write("System Volume Information/y", "4"); t.Write("PersonalServerData/z", "5");
        var f = new LocalFolderHostFiles(t.Path, excluded: p => p.EndsWith("PersonalServerData"));
        var names = f.List("").Select(e => e.Name).ToArray();
        Assert.Equal(new[] { "A", "b.txt" }, names);
        Assert.Equal(StorageKind.NotFound, KindOf(() => f.List("$RECYCLE.BIN")));
        Assert.Equal(StorageKind.NotFound, KindOf(() => f.Stat("PersonalServerData/z")));
        Assert.Equal("A/inner.txt", f.List("A").Single().Path);
    }

    [Theory]
    [InlineData("../x")] [InlineData("a/../../x")] [InlineData("a\\b")] [InlineData("file.txt:stream")] [InlineData("C:/Windows")]
    [InlineData("aux")] [InlineData("con.txt")] [InlineData("a/NUL")] [InlineData("trailing.")] [InlineData("sp ace /x")] [InlineData("q?")] [InlineData(".")]
    public void PathsThatWindowsWouldReinterpretAreRefused(string path)
    {
        using var t = new TempDir(); t.Write("a/b.txt", "x");
        var f = new LocalFolderHostFiles(t.Path);
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Stat(path)));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Read(path, 0, 10)));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.List(path)));
    }

    [Fact]
    public void ReadsRangesAndNeverReturnsMoreThanTheFileHas()
    {
        using var t = new TempDir(); t.Write("r.txt", "0123456789");
        var f = new LocalFolderHostFiles(t.Path);
        Assert.Equal("234", Encoding.ASCII.GetString(f.Read("r.txt", 2, 3)));
        Assert.Equal("89", Encoding.ASCII.GetString(f.Read("r.txt", 8, 100)));
        Assert.Empty(f.Read("r.txt", 10, 5)); Assert.Empty(f.Read("r.txt", 99, 5));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Read("r.txt", -1, 5)));
        t.Write("dir/x", "1");
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Read("dir", 0, 5)));
        Assert.Equal(StorageKind.NotFound, KindOf(() => f.Read("missing", 0, 5)));
    }

    [Fact]
    public void ALinkIsNeverFollowedOrListed()
    {
        using var t = new TempDir(); using var outside = new TempDir();
        outside.Write("secret.txt", "TOP SECRET"); t.Write("ok.txt", "fine");
        try { Directory.CreateSymbolicLink(t["linkdir"], outside.Path); File.CreateSymbolicLink(t["linkfile.txt"], outside["secret.txt"]); }
        catch (Exception) { return; }   // this machine does not allow links: nothing to test
        var f = new LocalFolderHostFiles(t.Path);
        Assert.Equal(new[] { "ok.txt" }, f.List("").Select(e => e.Name).ToArray());
        Assert.Equal(StorageKind.Denied, KindOf(() => f.Read("linkfile.txt", 0, 100)));
        Assert.Equal(StorageKind.Denied, KindOf(() => f.List("linkdir")));
        Assert.Equal(StorageKind.Denied, KindOf(() => f.Read("linkdir/secret.txt", 0, 100)));
        Assert.Empty(f.Search("", "secret", 10));
    }

    [Fact]
    public void SearchFindsByNameInsideFoldersAndRespectsTheLimit()
    {
        using var t = new TempDir();
        for (int i = 0; i < 5; i++) t.Write($"d/report {i}.txt", "x");
        t.Write("other.txt", "x"); t.Write("$RECYCLE.BIN/report hidden.txt", "x");
        var f = new LocalFolderHostFiles(t.Path);
        Assert.Equal(5, f.Search("", "REPORT", 50).Count);
        Assert.Equal(2, f.Search("", "report", 2).Count);
        Assert.Empty(f.Search("", "", 10));
        Assert.Single(f.Search("d", "report 3", 10));
    }

    [Fact]
    public void ChangesNeedTheOwnersPermissionAndFolderOperationsWork()
    {
        using var t = new TempDir(); t.Write("a/x.txt", "x");
        var ro = new LocalFolderHostFiles(t.Path, writable: false);
        Assert.False(ro.CanChange);
        Assert.Equal(StorageKind.Unsupported, KindOf(() => ro.Mkdir("", "n")));
        Assert.Equal(StorageKind.Unsupported, KindOf(() => ro.Delete("a/x.txt")));
        Assert.Equal(StorageKind.Unsupported, KindOf(() => ro.BeginUpload("", "n", 0, 1)));

        var f = new LocalFolderHostFiles(t.Path);
        var made = f.Mkdir("a", "sub"); Assert.True(made.IsDirectory); Assert.Equal("a/sub", made.Path);
        Assert.Equal(StorageKind.Exists, KindOf(() => f.Mkdir("a", "sub")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Mkdir("a", "bad:name")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Mkdir("a", "x/y")));
        var moved = f.Move("a/x.txt", "a/sub"); Assert.Equal("a/sub/x.txt", moved.Path); Assert.False(File.Exists(t["a/x.txt"]));
        var renamed = f.Rename("a/sub/x.txt", "y.txt"); Assert.Equal("y.txt", renamed.Name); Assert.True(File.Exists(t["a/sub/y.txt"]));
        t.Write("a/sub/z.txt", "z");
        Assert.Equal(StorageKind.Exists, KindOf(() => f.Rename("a/sub/y.txt", "z.txt")));
        Assert.Equal("Y.TXT", f.Rename("a/sub/y.txt", "Y.TXT").Name);     // only the case changes: still the same item
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Move("a", "a/sub")));   // a folder can't go into itself
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.Rename("", "x")));
    }

    [Fact]
    public void DeleteSendsToTheBinAndNeverDeletesWithoutOne()
    {
        using var t = new TempDir(); using var bin = new TempDir();
        t.Write("gone.txt", "bye"); t.Write("f/in.txt", "x");
        var rec = new FolderRecycler(bin.Path);
        var f = new LocalFolderHostFiles(t.Path, recycler: rec);
        Assert.True(f.Delete("gone.txt"));
        Assert.False(File.Exists(t["gone.txt"])); Assert.Equal(1, rec.Count);
        Assert.True(f.Delete("f")); Assert.False(Directory.Exists(t["f"]));

        t.Write("keep.txt", "k");
        var noBin = new LocalFolderHostFiles(t.Path, recycler: null);
        Assert.Equal(StorageKind.Unsupported, KindOf(() => noBin.Delete("keep.txt")));
        var denied = new LocalFolderHostFiles(t.Path, recycler: new DenyingRecycler());
        Assert.Equal(StorageKind.Io, KindOf(() => denied.Delete("keep.txt")));
        Assert.True(File.Exists(t["keep.txt"]), "a file the bin refused must stay where it is");
    }

    [Fact]
    public void AnUploadAppearsOnlyWhenComplete()
    {
        using var t = new TempDir();
        var f = new LocalFolderHostFiles(t.Path);
        var up = f.BeginUpload("", "new.bin", 1_700_000_000_000, 6);
        up.Write(new byte[] { 1, 2, 3 });
        Assert.Empty(f.List(""));                         // the half-written file is not visible
        Assert.False(File.Exists(t["new.bin"]));
        up.Write(new byte[] { 4, 5, 6 });
        var e = up.Commit();
        Assert.Equal("new.bin", e.Name); Assert.Equal(6, e.Size); Assert.Equal(1_700_000_000_000, e.ModifiedAt);
        Assert.Equal(new byte[] { 1, 2, 3, 4, 5, 6 }, File.ReadAllBytes(t["new.bin"]));
        Assert.Single(Directory.GetFileSystemEntries(t.Path));   // no temp file left behind
    }

    [Fact]
    public void AnIncompleteOrAbortedUploadLeavesNothingAndNeverOverwrites()
    {
        using var t = new TempDir(); t.Write("exists.txt", "keep me");
        var f = new LocalFolderHostFiles(t.Path);
        Assert.Equal(StorageKind.Exists, KindOf(() => f.BeginUpload("", "exists.txt", 0, 1)));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.BeginUpload("", ".ps-upload-1.tmp", 0, 1)));
        Assert.Equal(StorageKind.Invalid, KindOf(() => f.BeginUpload("", "aux.txt", 0, 1)));

        var short1 = f.BeginUpload("", "short.bin", 0, 10); short1.Write(new byte[3]);
        Assert.Equal(StorageKind.Invalid, KindOf(() => short1.Commit()));
        var ab = f.BeginUpload("", "aborted.bin", 0, 10); ab.Write(new byte[3]); ab.Abort();
        Assert.Equal(new[] { "exists.txt" }, Directory.GetFileSystemEntries(t.Path).Select(Path.GetFileName).ToArray());

        // somebody creates the name while the upload is running: it is not replaced
        var race = f.BeginUpload("", "race.txt", 0, 2); race.Write(new byte[2]);
        t.Write("race.txt", "other");
        Assert.Equal(StorageKind.Exists, KindOf(() => race.Commit()));
        Assert.Equal("other", File.ReadAllText(t["race.txt"]));
        Assert.DoesNotContain(Directory.GetFileSystemEntries(t.Path), p => p.EndsWith(".tmp"));
    }
}

public class VolumesHostFilesTests
{
    private static (MemoryHostFiles, MemoryHostFiles, VolumesHostFiles, List<HostMount>) Make()
    {
        var c = new MemoryHostFiles(); c.AddFile("Users/me/a.txt", Encoding.UTF8.GetBytes("hello"), 1_700_000_000_000);
        var d = new MemoryHostFiles(); d.AddFile("Games/g.bin", new byte[100]);
        var mounts = new List<HostMount> { new("v1234abcd", "Windows (C:)", c), new("v9999ffff", "Data (D:)", d) };
        return (c, d, new VolumesHostFiles(() => mounts.ToArray()), mounts);
    }

    private static StorageKind KindOf(Action a) => Assert.Throws<StorageException>(a).Kind;

    [Fact]
    public void TheRootListsEachDriveAsAFolder()
    {
        var (_, _, v, _) = Make();
        var root = v.List("");
        Assert.Equal(new[] { "Windows (C:)", "Data (D:)" }, root.Select(e => e.Name).ToArray());
        Assert.All(root, e => { Assert.True(e.IsDirectory); Assert.Equal(-1, e.Size); });
        Assert.Equal(new[] { "v1234abcd", "v9999ffff" }, root.Select(e => e.Path).ToArray());
        Assert.True(v.ListsStorages("")); Assert.True(v.ListsStorages("/")); Assert.False(v.ListsStorages("v1234abcd"));
        var stat = v.Stat(""); Assert.True(stat.IsDirectory); Assert.Equal(-1, stat.Size);
        Assert.Equal("Windows (C:)", v.Stat("v1234abcd").Name);
    }

    [Fact]
    public void PathsAreForwardedToTheDriveWithTheKeyAdded()
    {
        var (_, _, v, _) = Make();
        var list = v.List("v1234abcd/Users/me");
        Assert.Equal("v1234abcd/Users/me/a.txt", list.Single().Path);
        Assert.Equal("hello", Encoding.UTF8.GetString(v.Read("v1234abcd/Users/me/a.txt", 0, 100)));
        Assert.Equal("v1234abcd/Users/me/a.txt", v.Stat("v1234abcd/Users/me/a.txt").Path);
        Assert.Equal(StorageKind.NotFound, KindOf(() => v.List("vnope")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Read("", 0, 1)));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Read("v1234abcd", 0, 1)));
    }

    [Fact]
    public void FreeSpaceAddsUpAndIsUnknownIfAnyDriveCannotSay()
    {
        var c = new SpaceFiles(100, 40); var d = new SpaceFiles(300, 60);
        var v = new VolumesHostFiles(() => new[] { new HostMount("c", "C", c), new HostMount("d", "D", d) });
        Assert.Equal((400L, 100L), v.Space(""));
        Assert.Equal((100L, 40L), v.Space("c"));
        var bad = new VolumesHostFiles(() => new[] { new HostMount("c", "C", c), new HostMount("d", "D", new SpaceFiles(-1, -1)) });
        Assert.Equal((-1L, -1L), bad.Space(""));
    }

    private sealed class SpaceFiles : IHostFiles
    {
        private readonly long _t, _f; public SpaceFiles(long t, long f) { _t = t; _f = f; }
        public IReadOnlyList<RemoteEntry> List(string path) => Array.Empty<RemoteEntry>();
        public RemoteEntry Stat(string path) => new("", true, 0, 0, false, "");
        public byte[] Read(string path, long offset, int length) => Array.Empty<byte>();
        public (long Total, long Free) Space(string path) => (_t, _f);
        public IReadOnlyList<RemoteEntry> Search(string path, string query, int limit) => Array.Empty<RemoteEntry>();
    }

    [Fact]
    public void ChangesNeedAPlaceInsideADrive()
    {
        var (c, d, v, _) = Make();
        Assert.True(v.CanChange);
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Mkdir("", "x")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Rename("v1234abcd", "x")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Delete("v1234abcd")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.Delete("")));
        Assert.Equal(StorageKind.Invalid, KindOf(() => v.BeginUpload("", "x", 0, 1)));
        Assert.Equal("v1234abcd/New", v.Mkdir("v1234abcd", "New").Path);
        Assert.Equal("v1234abcd/Users/me/b.txt", v.Rename("v1234abcd/Users/me/a.txt", "b.txt").Path);
        Assert.Equal(StorageKind.Unsupported, KindOf(() => v.Move("v1234abcd/Users/me/b.txt", "v9999ffff/Games")));
        Assert.Equal("v1234abcd/New/b.txt", v.Move("v1234abcd/Users/me/b.txt", "v1234abcd/New").Path);
        Assert.True(v.Delete("v1234abcd/New/b.txt"));
        Assert.Null(c.Get("New/b.txt"));
    }

    [Fact]
    public void AnUploadLandsInTheRightDriveAndReportsItsFullPath()
    {
        var (_, d, v, _) = Make();
        var up = v.BeginUpload("v9999ffff/Games", "save.dat", 1_700_000_000_000, 3);
        up.Write(new byte[] { 7, 8, 9 });
        var e = up.Commit();
        Assert.Equal("v9999ffff/Games/save.dat", e.Path);
        Assert.Equal(new byte[] { 7, 8, 9 }, d.Get("Games/save.dat"));
    }

    [Fact]
    public void ADriveThatAppearsOrLeavesIsSeenOnTheNextRequest()
    {
        var (_, _, v, mounts) = Make();
        Assert.Equal(2, v.List("").Count);
        var usb = new MemoryHostFiles(); usb.AddFile("photo.jpg", new byte[10]);
        mounts.Add(new HostMount("vusb00001", "USB (E:)", usb));
        Assert.Equal(3, v.List("").Count);
        Assert.Single(v.List("vusb00001"));
        mounts.RemoveAt(2);
        Assert.Equal(StorageKind.NotFound, KindOf(() => v.List("vusb00001")));
    }

    [Fact]
    public void SearchAcrossDrivesSkipsADriveThatFails()
    {
        var (_, _, v, mounts) = Make();
        mounts.Insert(0, new HostMount("vbroken", "Broken", new ThrowingFiles()));
        var hits = v.Search("", "a", 50);
        Assert.Contains(hits, e => e.Path == "v1234abcd/Users/me/a.txt");
    }

    private sealed class ThrowingFiles : IHostFiles
    {
        public IReadOnlyList<RemoteEntry> List(string path) => throw new StorageException(StorageKind.Io, "boom");
        public RemoteEntry Stat(string path) => throw new StorageException(StorageKind.Io, "boom");
        public byte[] Read(string path, long offset, int length) => throw new StorageException(StorageKind.Io, "boom");
        public (long Total, long Free) Space(string path) => throw new StorageException(StorageKind.Io, "boom");
        public IReadOnlyList<RemoteEntry> Search(string path, string query, int limit) => throw new StorageException(StorageKind.Io, "boom");
    }

    [Theory]
    [InlineData("v1a2b3c4d", "v1a2b3c4d")] [InlineData("a b/c", "a-b-c")] [InlineData("", "storage")] [InlineData("x:y*z", "x-y-z")]
    public void KeysAreSafePathSegments(string id, string expected) => Assert.Equal(expected, HostMount.KeyFor(id));

    [Fact]
    public void ADeviceThatMayNotBrowseGetsTheNotSharingAnswerAndOnlyPingWorks()
    {
        var (_, _, v, _) = Make();
        bool allowed = false; var asked = new List<string>();
        var gate = new BrowseGate(new FileRequestHandler(v), _ => allowed, p => asked.Add(p.DeviceId));
        using var key = SoftwareSigner.Generate(); var peer = new PeerIdentity(key.PublicKey);
        var denied = Assert.Throws<StorageException>(() => gate.Handle(new Frame(Rpc.List, fields: new Dictionary<string, string> { ["path"] = "" }), peer));
        Assert.Equal(StorageKind.Denied, denied.Kind); Assert.Equal(RemoteErrors.NotSharing, denied.Message);
        Assert.Equal(new[] { peer.DeviceId }, asked);
        Assert.Equal(Rpc.Pong, gate.Handle(new Frame(Rpc.Ping), peer).Type);
        Assert.Throws<StorageException>(() => gate.Handle(new Frame(Rpc.Space, fields: new Dictionary<string, string> { ["path"] = "" }), peer));
        Assert.Single(asked);        // asking about free space does not nag the owner
        allowed = true;
        Assert.Equal(Rpc.ListR, gate.Handle(new Frame(Rpc.List, fields: new Dictionary<string, string> { ["path"] = "" }), peer).Type);
    }
}

public class AndroidBrowsesWindowsVolumesTests
{
    [AndroidFact]
    public void AndroidBrowsesTheDrivesOfThisPcReadsAFileAndUploadsIntoOne()
    {
        using var a = new AndroidPeerProcess();
        using var signer = SoftwareSigner.Generate();
        using var c = new TempDir(); using var d = new TempDir(); using var bin = new TempDir();
        c.Write("Users/me/Docs/hello.txt", "hello from drive C"); d.Write("Games/readme.md", "# games");
        var volumes = new VolumesHostFiles(() => new[]
        {
            new HostMount("v1111aaaa", "Windows (C:)", new LocalFolderHostFiles(c.Path, true, new FolderRecycler(bin.Path))),
            new HostMount("v2222bbbb", "Data (D:)", new LocalFolderHostFiles(d.Path, false)),
        });
        bool mayChange = false;
        var trust = new MemoryTrustStore(); trust.Put(new TrustedDevice(a.DeviceId, "Android", a.PublicKey, 1));
        var handler = new FileRequestHandler(volumes, _ => mayChange);
        var host = new LanHost(signer, trust, () => "Windows test PC", () => new IRequestHandler[] { handler }, () => null, _ => { }, () => true);
        int port = host.Start(0, IPAddress.Loopback);
        try
        {
            Assert.Equal("CONNECTED", a.Command($"connect {port} {Crypto.B64(signer.PublicKey)}")[0]);

            var root = a.Rpc(Rpc.List, new() { ["path"] = "" });
            Assert.False(root.IsError, root.ErrorMessage);
            Assert.Equal(new[] { "Windows (C:)", "Data (D:)" }, root.Entries.Select(e => e.Name).ToArray());
            Assert.Equal("1", root.Fields["top"]);
            Assert.Equal("ask", root.Fields["write"]);

            var docs = a.Rpc(Rpc.List, new() { ["path"] = "v1111aaaa/Users/me/Docs" });
            Assert.Equal("v1111aaaa/Users/me/Docs/hello.txt", docs.Entries.Single().Path);
            var rd = a.Rpc(Rpc.Read, new() { ["path"] = "v1111aaaa/Users/me/Docs/hello.txt", ["offset"] = "0", ["length"] = "100" });
            Assert.Equal(Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("hello from drive C"))).ToLowerInvariant(), rd.BodySha);

            Assert.Equal("INVALID", a.Rpc(Rpc.Read, new() { ["path"] = "", ["offset"] = "0", ["length"] = "1" }).ErrorKind);
            Assert.Equal("NOT_FOUND", a.Rpc(Rpc.List, new() { ["path"] = "vzzzzzzzz" }).ErrorKind);
            Assert.Equal("INVALID", a.Rpc(Rpc.List, new() { ["path"] = "v1111aaaa/../.." }).ErrorKind);
            Assert.Equal("DENIED", a.Rpc(Rpc.Mkdir, new() { ["path"] = "v1111aaaa", ["name"] = "x" }).ErrorKind);

            mayChange = true;
            Assert.False(a.Rpc(Rpc.Mkdir, new() { ["path"] = "v1111aaaa/Users/me", ["name"] = "from phone" }).IsError);
            var payload = new byte[300_000]; new Random(3).NextBytes(payload);

            // one piece that says it is the last but is shorter than the announced size: refused, nothing is left behind
            var bad = a.Rpc(Rpc.Put, new() { ["id"] = "u1", ["offset"] = "0", ["path"] = "v1111aaaa/Users/me/from phone", ["name"] = "short.bin", ["mtime"] = "1700000000000", ["size"] = "300000", ["last"] = "1" }, payload.Take(1000).ToArray());
            Assert.Equal("INVALID", bad.ErrorKind);
            Assert.False(File.Exists(c["Users/me/from phone/short.bin"]));

            var p1 = a.Rpc(Rpc.Put, new() { ["id"] = "u2", ["offset"] = "0", ["path"] = "v1111aaaa/Users/me/from phone", ["name"] = "p.bin", ["mtime"] = "1700000000000", ["size"] = "300000" }, payload.Take(200_000).ToArray());
            Assert.False(p1.IsError, p1.ErrorMessage);
            var p2 = a.Rpc(Rpc.Put, new() { ["id"] = "u2", ["offset"] = "200000", ["last"] = "1" }, payload.Skip(200_000).ToArray());
            Assert.False(p2.IsError, p2.ErrorMessage);
            Assert.Equal(payload, File.ReadAllBytes(c["Users/me/from phone/p.bin"]));

            // the second drive is shared read-only: even with changes allowed on the first, nothing is written to it
            Assert.Equal("UNSUPPORTED", a.Rpc(Rpc.Mkdir, new() { ["path"] = "v2222bbbb", ["name"] = "x" }).ErrorKind);
            Assert.False(Directory.Exists(d["x"]));

            // deleting goes to the bin
            Assert.False(a.Rpc(Rpc.Delete, new() { ["path"] = "v1111aaaa/Users/me/Docs/hello.txt" }).IsError);
            Assert.False(File.Exists(c["Users/me/Docs/hello.txt"]));
            Assert.Single(Directory.GetFileSystemEntries(bin.Path));
        }
        finally { host.Stop(); }
    }
}
