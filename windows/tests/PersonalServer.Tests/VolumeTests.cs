using PersonalServer.Core.Data;
using PersonalServer.Core.Hub;
using PersonalServer.Core.Platform;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using PersonalServer.Core.Drives;
using PersonalServer.Core.Host;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

public class NameMapTests
{
    [Theory]
    [InlineData("plain.txt", "plain.txt")]
    [InlineData("what?.txt", "what\uF025.txt")]
    [InlineData("a:b", "a\uF022b")]
    [InlineData("q\"x*y<z>|", "q\uF020x\uF021y\uF023z\uF024\uF027")]
    [InlineData("back\\slash", "back\uF026slash")]
    [InlineData("trailing.", "trailing\uF029")]
    [InlineData("trailing ", "trailing\uF028")]
    [InlineData("tab\tname", "tab\uF009name")]
    [InlineData("aux", "aux\uF02F")]
    [InlineData("COM1.txt", "COM1\uF02F.txt")]
    [InlineData("auxiliary.txt", "auxiliary.txt")]
    [InlineData("ä ü.txt", "ä ü.txt")]
    [InlineData("...", "..\uF029")]
    public void NamesWindowsCannotHoldLookAlikeAndComeBackExactly(string device, string windows)
    {
        Assert.Equal(windows, NameMap.ToWindows(device));
        Assert.Equal(device, NameMap.FromWindows(windows));
        Assert.DoesNotContain(NameMap.ToWindows(device), c => "<>:\"|?*\\/".Contains(c) || c < 32);
    }

    [Fact]
    public void AWholeDrivesLabelDropsItsColonInsteadOfShowingALookAlike()
    {
        Assert.Equal("Local Disk (C)", NameMap.ToStorageFolder("Local Disk (C:)"));
        Assert.Equal("SD card", NameMap.ToStorageFolder("SD card"));
        Assert.Equal("USB (E)", NameMap.ToStorageFolder("USB: (E:)"));
    }

    [Fact]
    public void NamesThatDifferOnlyByCaseAreBothShown()
    {
        var r = NameMap.Unique(new[] { "b.txt", "A.txt", "a.txt", "a.TXT" }, n => n);
        Assert.Equal(4, r.Select(x => x.Name).Distinct(StringComparer.OrdinalIgnoreCase).Count());
        Assert.Equal("A.txt", r.First(x => x.Item == "A.txt").Name);          // ordinal order: uppercase sorts first and keeps its name
        Assert.Equal("a (2).TXT", r.First(x => x.Item == "a.TXT").Name);          // ordinal order: "a.TXT" sorts before "a.txt"
        Assert.Equal("a (3).txt", r.First(x => x.Item == "a.txt").Name);
        Assert.Equal("b.txt", r.First(x => x.Item == "b.txt").Name);
        // the answer never depends on the order the device listed them in
        var again = NameMap.Unique(new[] { "a.txt", "a.TXT", "A.txt", "b.txt" }, n => n);
        Assert.Equal(r.OrderBy(x => x.Item).Select(x => x.Name), again.OrderBy(x => x.Item).Select(x => x.Name));
    }

    [Fact]
    public void EveryNameSurvivesTheRoundTripForArbitraryText()
    {
        var rnd = new Random(11);
        for (int i = 0; i < 5000; i++)
        {
            var chars = Enumerable.Range(0, rnd.Next(1, 12)).Select(_ => "ab.: ?*\"<>|\\\t\u00e4 ".ToCharArray()[rnd.Next(14)]).ToArray();
            var n = new string(chars);
            if (n is "." or "..") continue;                    // not file names
            var w = NameMap.ToWindows(n);
            Assert.Equal(n, NameMap.FromWindows(w));
            Assert.DoesNotContain(w, c => "<>:\"|?*\\/".Contains(c) || c < 32);
            Assert.True(w[^1] != ' ' && w[^1] != '.');
        }
    }
}

/// <summary>A device with two storages, driven directly (no network) so every rule of the drive can be checked quickly and every failure can be injected.</summary>
public sealed class VolRig : IDisposable
{
    public TempDir Dir { get; } = new();
    public string Internal => Dir["dev/internal"]; public string Card => Dir["dev/card"];
    public FolderRecycler Bin { get; }
    public HostRemoteFiles Remote { get; }
    public RemoteVolume Volume { get; private set; }
    public long ClockOffset;
    public readonly Dictionary<string, int> Calls = new();
    public Func<string, StorageException?>? Fault;
    public bool MayChange = true;
    public string Staging => Dir["staging"];
    public long Now() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + Interlocked.Read(ref ClockOffset);
    private readonly VolumesHostFiles _host;

    public VolRig(long maxHydrate = 256L * 1024 * 1024, bool writable = true)
    {
        Directory.CreateDirectory(Internal); Directory.CreateDirectory(Card);
        Bin = new FolderRecycler(Dir["bin"]);
        _host = new VolumesHostFiles(() => new[]
        {
            new HostMount("internal", "Internal storage", new LocalFolderHostFiles(Internal, writable, Bin)),
            new HostMount("card", "SD card", new LocalFolderHostFiles(Card, writable, Bin)),
        });
        Remote = new HostRemoteFiles(_host, "Test phone", () => MayChange)
        {
            Fault = op => { lock (Calls) Calls[op] = Calls.GetValueOrDefault(op) + 1; return Fault?.Invoke(op); },
        };
        Volume = Make(maxHydrate);
    }

    public RemoteVolume Make(long maxHydrate = 256L * 1024 * 1024) =>
        Volume = new RemoteVolume(Remote, new RemoteVolumeOptions { StagingDir = Staging, Clock = Now, MaxHydrateBytes = maxHydrate, UploadBackoffUnitMs = 20 });

    public int Count(string op) { lock (Calls) return Calls.GetValueOrDefault(op); }
    public string P(string rel) => Path.Combine(Internal, rel.Replace('/', Path.DirectorySeparatorChar));
    public void Put(string rel, byte[] data) { Directory.CreateDirectory(Path.GetDirectoryName(P(rel))!); File.WriteAllBytes(P(rel), data); }
    public void Put(string rel, string text) => Put(rel, Encoding.UTF8.GetBytes(text));

    public static void Eventually(Func<bool> cond, string what = "condition", int ms = 8000)
    {
        var until = Environment.TickCount64 + ms;
        while (Environment.TickCount64 < until) { if (cond()) return; Thread.Sleep(15); }
        Assert.True(cond(), "timed out waiting for " + what);
    }

    public byte[] ReadAll(string winPath)
    {
        using var h = Volume.OpenFile(winPath); var ms = new MemoryStream(); var buf = new byte[70_000]; long off = 0;
        while (true) { int n = h.Read(off, buf); if (n == 0) break; ms.Write(buf, 0, n); off += n; }
        return ms.ToArray();
    }

    public void Write(string winPath, byte[] data, bool overwrite = false)
    {
        using var h = Volume.CreateFile(winPath, overwrite);
        for (int off = 0; off < data.Length; off += 50_000) h.Write(off, data.AsSpan(off, Math.Min(50_000, data.Length - off)));
    }

    public void Dispose() { Volume.Dispose(); Dir.Dispose(); }
}

public class RemoteVolumeTests
{
    private static VfsError Err(Action a) => Assert.Throws<VfsException>(a).Error;
    private static byte[] Det(int n, int seed) { var b = new byte[n]; new Random(seed).NextBytes(b); return b; }

    [Fact]
    public void TheRootShowsTheStoragesAndTheFilesBelowAreReadable()
    {
        using var r = new VolRig(); r.Put("DCIM/a.jpg", Det(300_000, 1)); r.Put("notes.txt", "hello");
        var root = r.Volume.ReadDirectory("\\");
        Assert.Equal(new[] { "Internal storage", "SD card" }, root.Select(n => n.Name).ToArray());
        Assert.All(root, n => Assert.True(n.IsDirectory));
        Assert.Equal(new[] { "DCIM", "notes.txt" }, r.Volume.ReadDirectory("\\Internal storage").Select(n => n.Name).ToArray());
        Assert.Equal(300_000, r.Volume.GetNode("\\Internal storage\\DCIM\\a.jpg").Size);
        Assert.Equal(Det(300_000, 1), r.ReadAll("\\Internal storage\\DCIM\\a.jpg"));
        Assert.Equal("hello", Encoding.UTF8.GetString(r.ReadAll("/Internal storage/notes.txt")));        // either slash
        Assert.Equal(VfsError.NotFound, Err(() => r.Volume.GetNode("\\Internal storage\\nothing")));
        Assert.Equal(VfsError.NotFound, Err(() => r.Volume.GetNode("\\Nowhere")));
        Assert.Equal(VfsError.NotDirectory, Err(() => r.Volume.ReadDirectory("\\Internal storage\\notes.txt")));
        Assert.Equal(VfsError.IsDirectory, Err(() => r.Volume.OpenFile("\\Internal storage\\DCIM")));
        Assert.True(r.Volume.GetNode("\\").IsDirectory);
    }

    [Fact]
    public void NamesAreCaseInsensitiveLikeWindowsAndUnsafeNamesAreMapped()
    {
        // an Android-like device: names Windows cannot hold, and two names that differ only by case
        var mem = new MemoryHostFiles();
        mem.AddFile("Photo.JPG", Encoding.UTF8.GetBytes("1")); mem.AddFile("photo.jpg", Encoding.UTF8.GetBytes("2"));
        mem.AddFile("What?.txt", Encoding.UTF8.GetBytes("3")); mem.AddFile("aux", Encoding.UTF8.GetBytes("4")); mem.AddFile("dots.", Encoding.UTF8.GetBytes("5"));
        mem.AddFile("a:b/inner.txt", Encoding.UTF8.GetBytes("6"));
        using var dir = new TempDir();
        using var vol = new RemoteVolume(new HostRemoteFiles(mem, "Android"), new RemoteVolumeOptions { StagingDir = dir["s"], StartUploads = false });
        var names = vol.ReadDirectory("\\").Select(n => n.Name).ToList();
        Assert.Contains("Photo.JPG", names); Assert.Contains("photo (2).jpg", names); Assert.Contains("What\uF025.txt", names);
        Assert.Contains("aux\uF02F", names); Assert.Contains("dots\uF029", names); Assert.Contains("a\uF022b", names);
        string Text(string p) { using var h = vol.OpenFile(p); var b = new byte[10]; return Encoding.UTF8.GetString(b, 0, h.Read(0, b)); }
        Assert.Equal("1", Text("\\PHOTO.jpg"));
        Assert.Equal("2", Text("\\photo (2).jpg"));
        Assert.Equal("3", Text("\\What\uF025.txt"));
        Assert.Equal("4", Text("\\aux\uF02F"));
        Assert.Equal("5", Text("\\dots\uF029"));
        Assert.Equal("6", Text("\\a\uF022b\\inner.txt"));
    }

    [Fact]
    public void ReadsAnySizeAtAnyOffsetCorrectlyAndAskTheDeviceOncePerPiece()
    {
        using var r = new VolRig(); var data = Det(1_300_000, 5); r.Put("big.bin", data);
        using var h = r.Volume.OpenFile("\\Internal storage\\big.bin");
        var rnd = new Random(4);
        for (int i = 0; i < 300; i++)
        {
            long off = rnd.Next(0, 1_400_000); int len = rnd.Next(1, 90_000); var buf = new byte[len];
            int n = h.Read(off, buf);
            int expect = (int)Math.Max(0, Math.Min(len, data.Length - off));
            Assert.Equal(expect, n);
            Assert.Equal(data.AsSpan((int)Math.Min(off, data.Length), expect).ToArray(), buf.AsSpan(0, n).ToArray());
        }
        Assert.True(r.Count("read") <= 6, $"1.3 MB is six 256 KiB pieces, but the device was asked {r.Count("read")} times");
        Assert.Equal(0, h.Read(1_300_000, new byte[10]));
    }

    [Fact]
    public void SequentialReadingFindsTheNextPiecesAlreadyFetched()
    {
        using var r = new VolRig(); r.Put("movie.bin", Det(2_000_000, 8));
        using var h = r.Volume.OpenFile("\\Internal storage\\movie.bin");
        var buf = new byte[65_536]; h.Read(0, buf); h.Read(65_536, buf);
        VolRig.Eventually(() => r.Volume.CacheCount >= 3, "read-ahead");
    }

    [Fact]
    public void AShortAnswerFromTheDeviceIsAnErrorNeverSilentlyShortData()
    {
        using var r = new VolRig(); r.Put("f.bin", Det(500_000, 2));
        var node = r.Volume.GetNode("\\Internal storage\\f.bin");
        r.Fault = op => null;
        using var h = r.Volume.OpenFile("\\Internal storage\\f.bin");
        // the file shrinks on the device after it was listed
        File.WriteAllBytes(r.P("f.bin"), Det(100_000, 2));
        var e = Assert.Throws<VfsException>(() => h.Read(0, new byte[400_000]));
        Assert.Equal(VfsError.Io, e.Error);
        // after a refresh the new size is what is shown and what is read
        r.Volume.Refresh();
        Assert.Equal(100_000, r.Volume.GetNode("\\Internal storage\\f.bin").Size);
        Assert.Equal(Det(100_000, 2), r.ReadAll("\\Internal storage\\f.bin"));
        Assert.Equal(500_000, node.Size);
    }

    [Fact]
    public void ACachedPieceNeverServesOldDataAfterTheFileChanged()
    {
        using var r = new VolRig(); r.Put("f.txt", "version one");
        Assert.Equal("version one", Encoding.UTF8.GetString(r.ReadAll("\\Internal storage\\f.txt")));
        Thread.Sleep(20);
        r.Put("f.txt", "version two!!"); File.SetLastWriteTimeUtc(r.P("f.txt"), DateTime.UtcNow.AddMinutes(1));
        r.Volume.Refresh();
        Assert.Equal("version two!!", Encoding.UTF8.GetString(r.ReadAll("\\Internal storage\\f.txt")));
    }

    [Fact]
    public void ListingsAreCachedForFifteenSecondsAndShownStaleWhenTheDeviceIsAway()
    {
        using var r = new VolRig(); r.Put("a.txt", "x");
        r.Volume.ReadDirectory("\\Internal storage"); int first = r.Count("list");
        r.Volume.ReadDirectory("\\Internal storage"); r.Volume.GetNode("\\Internal storage\\a.txt");
        Assert.Equal(first, r.Count("list"));                                            // served from memory
        r.Put("b.txt", "y");
        Interlocked.Add(ref r.ClockOffset, 16_000);
        Assert.Equal(2, r.Volume.ReadDirectory("\\Internal storage").Count);             // asked again after 15 s

        r.Fault = op => new StorageException(StorageKind.Offline, "away");
        Interlocked.Add(ref r.ClockOffset, 20_000);
        var stale = r.Volume.ReadDirectory("\\Internal storage");
        Assert.Equal(2, stale.Count); Assert.True(r.Volume.IsListingStale("\\Internal storage")); Assert.False(r.Volume.IsOnline);
        Assert.Equal(VfsError.Offline, Err(() => r.ReadAll("\\Internal storage\\a.txt")));         // nothing can be opened

        Interlocked.Add(ref r.ClockOffset, 11 * 60_000);
        Assert.Equal(VfsError.Offline, Err(() => r.Volume.ReadDirectory("\\Internal storage")));  // too old to show

        r.Fault = null; Assert.Equal(2, r.Volume.ReadDirectory("\\Internal storage").Count); Assert.True(r.Volume.IsOnline);
    }

    [Fact]
    public void ANewFileShowsUpAtOnceIsSentWhenClosedAndTheStagingDataIsCleaned()
    {
        using var r = new VolRig(); var data = Det(600_000, 3);
        using (var h = r.Volume.CreateFile("\\Internal storage\\new.bin", false))
        {
            h.Write(0, data.AsSpan(0, 400_000)); h.Write(400_000, data.AsSpan(400_000));
            var shown = r.Volume.ReadDirectory("\\Internal storage").Single(n => n.Name == "new.bin");
            Assert.True(shown.Pending); Assert.Equal(600_000, shown.Size);                // visible while still being written
            Assert.False(File.Exists(r.P("new.bin")));                                    // but not on the device yet
        }
        VolRig.Eventually(() => File.Exists(r.P("new.bin")) && r.Volume.Uploads.Count == 0, "upload");
        Assert.Equal(data, File.ReadAllBytes(r.P("new.bin")));
        VolRig.Eventually(() => !r.Volume.ReadDirectory("\\Internal storage").Any(n => n.Pending), "pending gone");
        Assert.Empty(Directory.GetFiles(r.Staging));
        Assert.Equal(data, r.ReadAll("\\Internal storage\\new.bin"));
    }

    [Fact]
    public void AnEmptyNewFileIsStillCreatedAndANewNameThatExistsIsRefused()
    {
        using var r = new VolRig(); r.Put("there.txt", "x"); r.Put("d/x", "1");
        r.Volume.CreateFile("\\Internal storage\\empty.txt", false).Dispose();
        VolRig.Eventually(() => File.Exists(r.P("empty.txt")), "empty file");
        Assert.Equal(0, new FileInfo(r.P("empty.txt")).Length);
        Assert.Equal(VfsError.Exists, Err(() => r.Volume.CreateFile("\\Internal storage\\there.txt", false)));
        Assert.Equal(VfsError.IsDirectory, Err(() => r.Volume.CreateFile("\\Internal storage\\d", true)));
        Assert.Equal(VfsError.AccessDenied, Err(() => r.Volume.CreateFile("\\file-at-root", false)));        // a storage must be chosen first
    }

    [Fact]
    public void WhenTheDeviceDoesNotAllowChangesNothingIsStagedAndTheDeviceIsAskedOnce()
    {
        using var r = new VolRig(); r.MayChange = false;
        var e = Assert.Throws<VfsException>(() => r.Volume.CreateFile("\\Internal storage\\x.txt", false));
        Assert.Equal(VfsError.AccessDenied, e.Error); Assert.Contains("doesn't allow", e.Message);
        Assert.Equal(1, r.Count("mkdir"));                  // the harmless check that makes the device ask its owner
        Assert.DoesNotContain(Directory.GetDirectories(r.Internal), d => Path.GetFileName(d).StartsWith(".personal-server"));
        Assert.Empty(Directory.GetFiles(r.Staging));
        r.MayChange = true; r.Volume.Refresh();
        r.Write("\\Internal storage\\x.txt", Encoding.UTF8.GetBytes("now allowed"));
        VolRig.Eventually(() => File.Exists(r.P("x.txt")), "upload after allowing");
        Assert.Empty(Directory.GetDirectories(r.Internal));        // the check folder was removed again
    }

    [Fact]
    public void ADeviceThatCannotBeChangedAtAllRefusesAtOnce()
    {
        using var r = new VolRig(writable: false);
        Assert.Equal(VfsError.AccessDenied, Err(() => r.Volume.CreateFile("\\Internal storage\\x.txt", false)));
        Assert.Equal(VfsError.AccessDenied, Err(() => r.Volume.CreateDirectory("\\Internal storage\\d")));
        Assert.Equal(WriteAccess.No, r.Volume.WriteAccessAt("\\Internal storage"));
    }

    [Fact]
    public void ReplacingAFileUploadsFirstThenSwapsAndTheOldVersionGoesToTheDevicesBin()
    {
        using var r = new VolRig(); r.Put("doc.txt", "old content");
        r.Write("\\Internal storage\\doc.txt", Encoding.UTF8.GetBytes("new content, longer"), overwrite: true);
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.ReadAllText(r.P("doc.txt")) == "new content, longer", "replace");
        Assert.Equal(1, r.Bin.Count);                                           // the old one is recoverable on the device
        Assert.Equal(new[] { "doc.txt" }, Directory.GetFileSystemEntries(r.Internal).Select(Path.GetFileName).ToArray());      // no temporary name left
    }

    [Fact]
    public void ChangingAnExistingFileInPlaceCopiesItHereEditsAndReplacesIt()
    {
        using var r = new VolRig(); var data = Det(700_000, 9); r.Put("edit.bin", data);
        using (var h = r.Volume.OpenFile("\\Internal storage\\edit.bin", forWrite: true))
        {
            var buf = new byte[10]; h.Read(100, buf); Assert.Equal(data[100..110], buf);       // reading before changing still comes from the device
            Assert.Equal(0, r.Count("upload"));
            h.Write(350_000, new byte[] { 1, 2, 3, 4 });
            Assert.Equal(700_000, h.Length);
        }
        var expect = (byte[])data.Clone(); expect[350_000] = 1; expect[350_001] = 2; expect[350_002] = 3; expect[350_003] = 4;
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.Exists(r.P("edit.bin")) && File.ReadAllBytes(r.P("edit.bin")).AsSpan().SequenceEqual(expect), "edit saved");
        Assert.Equal(1, r.Bin.Count);

        // opening for writing and changing nothing changes nothing
        using (r.Volume.OpenFile("\\Internal storage\\edit.bin", forWrite: true)) { }
        Thread.Sleep(100); Assert.Equal(1, r.Bin.Count); Assert.Equal(0, r.Volume.Uploads.Count);
    }

    [Fact]
    public void TruncatingAnExistingFileNeedsNoDownloadAndAHugeFileIsRefusedForInPlaceEditing()
    {
        using var r = new VolRig(maxHydrate: 1000); r.Put("small.txt", new string('s', 900)); r.Put("huge.bin", Det(5000, 1));
        using (var h = r.Volume.OpenFile("\\Internal storage\\small.txt", forWrite: true, truncate: true)) { h.Write(0, Encoding.UTF8.GetBytes("short")); }
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.ReadAllText(r.P("small.txt")) == "short", "truncate");
        Assert.Equal(0, r.Count("read"));
        using (var big = r.Volume.OpenFile("\\Internal storage\\huge.bin", forWrite: true))
        {
            Assert.Equal(5000, big.Length); Assert.Equal(5000, r.Volume.GetNode("\\Internal storage\\huge.bin").Size);      // shows its real size while open
            var buf = new byte[4]; Assert.Equal(4, big.Read(10, buf));                                                       // reading it is fine
            var e = Assert.Throws<VfsException>(() => big.Write(0, new byte[] { 1 }));
            Assert.Equal(VfsError.TooLarge, e.Error);
            Assert.Contains("too large", e.Message);
        }
        Thread.Sleep(100); Assert.Equal(0, r.Volume.Uploads.Count); Assert.Equal(Det(5000, 1), File.ReadAllBytes(r.P("huge.bin")));     // nothing changed, nothing sent
        // replacing it as a whole (what "copy over the old file" does) needs no download
        using (var h = r.Volume.OpenFile("\\Internal storage\\huge.bin", forWrite: true)) { h.SetLength(0); h.Write(0, new byte[] { 9, 9 }); }
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.ReadAllBytes(r.P("huge.bin")).Length == 2, "huge replaced");
        r.Volume.OpenFile("\\Internal storage\\huge.bin").Dispose();           // reading it is fine
    }

    [Fact]
    public void TheModifiedTimeSetAfterACopyIsWhatTheDeviceGets()
    {
        using var r = new VolRig(); var when = new DateTimeOffset(2021, 5, 17, 9, 30, 0, TimeSpan.Zero).ToUnixTimeMilliseconds();
        using (var h = r.Volume.CreateFile("\\Internal storage\\photo.jpg", false)) { h.Write(0, new byte[] { 1, 2, 3 }); h.SetModified(when); h.Write(3, new byte[] { 4 }); }
        VolRig.Eventually(() => File.Exists(r.P("photo.jpg")) && r.Volume.Uploads.Count == 0, "upload");
        Assert.Equal(when, new DateTimeOffset(File.GetLastWriteTimeUtc(r.P("photo.jpg"))).ToUnixTimeMilliseconds());
        r.Volume.Refresh(); Assert.Equal(when, r.Volume.GetNode("\\Internal storage\\photo.jpg").ModifiedMs);
    }

    [Fact]
    public void EveryErrorHasAnExplorerFriendlyWindowsStatus()
    {
        foreach (var e in Enum.GetValues<VfsError>()) Assert.NotEqual(0, VfsStatus.Of(e));
        Assert.Equal(unchecked((int)0xC0000034), VfsStatus.Of(VfsError.NotFound));
        Assert.Equal(unchecked((int)0xC0000101), VfsStatus.Of(VfsError.NotEmpty));
        Assert.Equal(unchecked((int)0xC00000D4), VfsStatus.Of(VfsError.NotSameDevice));
        Assert.Equal(unchecked((int)0xC000009D), VfsStatus.Of(VfsError.Offline));
    }

    [Fact]
    public void AFileSavedWhileTheDeviceIsAwayWaitsAndArrivesLaterAndSurvivesARestart()
    {
        using var r = new VolRig(); var data = Det(300_000, 6);
        r.Fault = op => op.StartsWith("upload") ? new StorageException(StorageKind.Offline, "away") : null;
        r.Write("\\Internal storage\\later.bin", data);
        VolRig.Eventually(() => r.Volume.Uploads.Jobs().Any(j => j.Attempts > 0), "first failed attempt");
        Assert.False(File.Exists(r.P("later.bin")));
        Assert.Single(r.Volume.Uploads.Jobs()); Assert.NotEqual(JobState.NeedsAttention, r.Volume.Uploads.Jobs()[0].State);
        Assert.Contains(r.Volume.ReadDirectory("\\Internal storage"), n => n.Name == "later.bin" && n.Pending);

        r.Volume.Dispose();                                                          // the app is closed…
        Assert.True(Directory.GetFiles(r.Staging, "*.job").Length == 1);
        r.Fault = null;
        r.Make();                                                                    // …and started again
        Assert.Contains(r.Volume.ReadDirectory("\\Internal storage"), n => n.Name == "later.bin" && n.Pending);
        VolRig.Eventually(() => File.Exists(r.P("later.bin")) && r.Volume.Uploads.Count == 0, "upload after restart");
        Assert.Equal(data, File.ReadAllBytes(r.P("later.bin")));
        Assert.Empty(Directory.GetFiles(r.Staging));
    }

    [Fact]
    public void AReplacementThatFailsMidwayLeavesTheOldFileAndTheNewDataSafe()
    {
        using var r = new VolRig(); r.Put("doc.txt", "old content");
        r.Fault = op => op == "upload" ? new StorageException(StorageKind.Io, "disk error on the phone") : null;
        r.Write("\\Internal storage\\doc.txt", Encoding.UTF8.GetBytes("new content"), overwrite: true);
        VolRig.Eventually(() => r.Volume.Uploads.Jobs().Any(j => j.State == JobState.NeedsAttention), "needs attention");
        Assert.Equal("old content", File.ReadAllText(r.P("doc.txt")));                 // the old file is untouched
        Assert.Equal(0, r.Bin.Count);
        var job = r.Volume.Uploads.Jobs().Single();
        Assert.Equal("new content", File.ReadAllText(job.StagingFile));               // the new data is kept here
        r.Fault = null; r.Volume.Uploads.RetryAll();
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.ReadAllText(r.P("doc.txt")) == "new content", "retry succeeds");
        Assert.Equal(1, r.Bin.Count);
    }

    [Fact]
    public void ADeviceThatGoesAwayBetweenTheUploadAndTheSwapDoesNotGetTheFileSentTwice()
    {
        using var r = new VolRig(); r.Put("doc.txt", "old");
        int failures = 0;
        r.Fault = op => op == "delete" && failures++ == 0 ? new StorageException(StorageKind.Offline, "away") : null;
        r.Write("\\Internal storage\\doc.txt", Encoding.UTF8.GetBytes("brand new"), overwrite: true);
        VolRig.Eventually(() => r.Volume.Uploads.Count == 0 && File.ReadAllText(r.P("doc.txt")) == "brand new", "swap after reconnect");
        Assert.Equal(1, r.Count("upload"));                                           // the data went over once; only the swap was retried
        Assert.Equal(new[] { "doc.txt" }, Directory.GetFileSystemEntries(r.Internal).Select(Path.GetFileName).ToArray());
    }

    [Fact]
    public void ANameThatAppearedOnTheDeviceMeanwhileKeepsTheDataAndAsksForADecision()
    {
        using var r = new VolRig(); var data = Det(1000, 12);
        r.Fault = op => op == "upload" && !File.Exists(r.P("clash.txt")) ? Hook() : null;
        StorageException? Hook() { File.WriteAllText(r.P("clash.txt"), "someone else"); return null; }
        r.Write("\\Internal storage\\clash.txt", data);
        VolRig.Eventually(() => r.Volume.Uploads.Jobs().Any(j => j.State == JobState.NeedsAttention), "needs attention");
        var job = r.Volume.Uploads.Jobs().Single();
        Assert.Contains("appeared on the device", job.LastError);
        Assert.Equal("someone else", File.ReadAllText(r.P("clash.txt")));            // never overwritten
        Assert.True(File.Exists(job.StagingFile)); Assert.Equal(data, File.ReadAllBytes(job.StagingFile));   // never lost
        r.Volume.Uploads.Discard(job.Id);
        Assert.Empty(r.Volume.Uploads.Jobs()); Assert.Empty(Directory.GetFiles(r.Staging));
    }

    [Fact]
    public void FoldersAreCreatedAndOnlyEmptyOnesCanBeDeleted()
    {
        using var r = new VolRig(); r.Put("full/x.txt", "1");
        r.Volume.CreateDirectory("\\Internal storage\\New folder");
        Assert.True(Directory.Exists(r.P("New folder"))); Assert.True(r.Volume.GetNode("\\Internal storage\\New folder").IsDirectory);
        Assert.Equal(VfsError.Exists, Err(() => r.Volume.CreateDirectory("\\Internal storage\\New folder")));
        Assert.Equal(VfsError.NotEmpty, Err(() => r.Volume.Delete("\\Internal storage\\full")));
        Assert.True(Directory.Exists(r.P("full")));
        r.Volume.Delete("\\Internal storage\\New folder"); Assert.False(Directory.Exists(r.P("New folder")));
        r.Volume.Delete("\\Internal storage\\full\\x.txt"); r.Volume.Delete("\\Internal storage\\full");
        Assert.False(Directory.Exists(r.P("full")));
        Assert.Equal(VfsError.NotFound, Err(() => r.Volume.Delete("\\Internal storage\\full")));
        Assert.Equal(VfsError.AccessDenied, Err(() => r.Volume.Delete("\\")));
    }

    [Fact]
    public void DeletingAFileThatHasNotBeenSentYetCancelsItAndNothingReachesTheDevice()
    {
        using var r = new VolRig();
        r.Fault = op => op == "upload" ? new StorageException(StorageKind.Offline, "away") : null;
        r.Write("\\Internal storage\\oops.txt", new byte[100]);
        VolRig.Eventually(() => r.Volume.Uploads.Jobs().Any(j => j.Attempts > 0), "queued");
        r.Volume.Delete("\\Internal storage\\oops.txt");
        r.Fault = null;
        Assert.Empty(r.Volume.Uploads.Jobs()); Assert.DoesNotContain(r.Volume.ReadDirectory("\\Internal storage"), n => n.Name == "oops.txt");
        Thread.Sleep(150); Assert.False(File.Exists(r.P("oops.txt"))); Assert.Empty(Directory.GetFiles(r.Staging));
    }

    [Fact]
    public void RenamingAndMovingWorkWithinAStorageButNotBetweenStorages()
    {
        using var r = new VolRig(); r.Put("a.txt", "A"); r.Put("sub/b.txt", "B"); r.Put("exists.txt", "E");
        r.Volume.Rename("\\Internal storage\\a.txt", "\\Internal storage\\renamed.txt", false);
        Assert.Equal("A", File.ReadAllText(r.P("renamed.txt"))); Assert.False(File.Exists(r.P("a.txt")));
        Assert.Contains(r.Volume.ReadDirectory("\\Internal storage"), n => n.Name == "renamed.txt");           // the listing is up to date at once

        r.Volume.Rename("\\Internal storage\\renamed.txt", "\\Internal storage\\sub\\moved.txt", false);
        Assert.Equal("A", File.ReadAllText(r.P("sub/moved.txt")));
        r.Volume.Rename("\\Internal storage\\sub\\moved.txt", "\\Internal storage\\moved-back.txt", false);        // folder and name both change
        Assert.Equal("A", File.ReadAllText(r.P("moved-back.txt")));
        Assert.Equal(new[] { "b.txt" }, Directory.GetFiles(r.P("sub")).Select(Path.GetFileName).ToArray());       // no temporary name left behind

        Assert.Equal(VfsError.Exists, Err(() => r.Volume.Rename("\\Internal storage\\moved-back.txt", "\\Internal storage\\exists.txt", false)));
        r.Volume.Rename("\\Internal storage\\moved-back.txt", "\\Internal storage\\exists.txt", true);             // Windows "replace"
        Assert.Equal("A", File.ReadAllText(r.P("exists.txt"))); Assert.Equal(1, r.Bin.Count);

        Assert.Equal(VfsError.NotSameDevice, Err(() => r.Volume.Rename("\\Internal storage\\exists.txt", "\\SD card\\exists.txt", false)));
        Assert.True(File.Exists(r.P("exists.txt")));
        r.Volume.Rename("\\Internal storage\\sub", "\\Internal storage\\renamed folder", false);
        Assert.True(File.Exists(r.P("renamed folder/b.txt")));
        Assert.Equal(VfsError.NotFound, Err(() => r.Volume.Rename("\\Internal storage\\missing", "\\Internal storage\\x", false)));
    }

    [Fact]
    public void ARenameThatFailsHalfWayIsPutBack()
    {
        using var r = new VolRig(); r.Put("a.txt", "A"); r.Put("sub/x", "x");
        int moves = 0;
        r.Fault = op => op == "rename" && ++moves == 2 ? new StorageException(StorageKind.Io, "boom") : null;      // the final rename of a rename+move fails
        Assert.Throws<VfsException>(() => r.Volume.Rename("\\Internal storage\\a.txt", "\\Internal storage\\sub\\z.txt", false));
        r.Fault = null;
        // the file is somewhere recognisable: either back under its name or under the temporary name inside the target folder, with its content
        var all = Directory.GetFiles(r.Internal, "*", SearchOption.AllDirectories).Where(f => File.ReadAllText(f) == "A").ToList();
        Assert.Single(all);
        Assert.Equal("a.txt", Path.GetFileName(all[0]));
    }

    [Fact]
    public void FreeSpaceComesFromTheDevice()
    {
        using var r = new VolRig();
        var s = r.Volume.GetSpace();
        Assert.True(s.Total > 0 && s.Free > 0 && s.Free <= s.Total);
    }
}

public class RemoteVolumeAndroidTests
{
    private static RpcClient Connect(AndroidPeerProcess a, ISigner me)
    {
        a.Command($"trust Windows+test {Crypto.B64(me.PublicKey)} 0");
        return LanClient.Connect(new[] { new Endpoint("127.0.0.1", a.HostPort) }, me, new TrustedDevice(a.DeviceId, "Android test phone", a.PublicKey, 1));
    }

    [AndroidFact]
    public void ADriveOverTheRealAndroidFileProviderListsReadsWritesRenamesAndDeletes()
    {
        using var a = new AndroidPeerProcess(); a.StartHost();
        using var me = SoftwareSigner.Generate();
        using var dir = new TempDir();
        var client = Connect(a, me);
        var remote = new RpcRemoteFiles(() => client, () => "Android test phone");
        using var vol = new RemoteVolume(remote, new RemoteVolumeOptions { StagingDir = dir["staging"], UploadBackoffUnitMs = 20 });

        // what Explorer would show
        var top = vol.ReadDirectory("\\").Select(n => n.Name).ToList();
        Assert.Contains("Download", top);
        var dl = vol.ReadDirectory("\\Download");
        Assert.Contains(dl, n => n.Name == "a.txt" && n.Size == 5);
        Assert.Contains(dl, n => n.Name == "ä ü.txt");
        Assert.Contains(dl, n => n.Name == "sub" && n.IsDirectory);

        var big = AndroidPeerProcessSeed.Det(1_300_000, 7);          // the file Android's harness seeds
        using (var h = vol.OpenFile("\\Download\\big.bin"))
        {
            var ms = new MemoryStream(); var buf = new byte[100_000]; long off = 0;
            while (true) { int n = h.Read(off, buf); if (n == 0) break; ms.Write(buf, 0, n); off += n; }
            Assert.Equal(big, ms.ToArray());
        }

        // without permission: the phone is asked and the PC is told what to do
        var denied = Assert.Throws<VfsException>(() => vol.CreateDirectory("\\Download\\from windows"));
        Assert.Equal(VfsError.AccessDenied, denied.Error); Assert.Contains("Allow changes", denied.Message);

        a.Command($"allow-change {me.PublicKeyId()} 1");
        vol.Refresh();
        Assert.Equal(WriteAccess.Yes, vol.WriteAccessAt("\\Download"));
        vol.CreateDirectory("\\Download\\from windows");
        var data = AndroidPeerProcessSeed.Det(700_000, 3);
        using (var h = vol.CreateFile("\\Download\\from windows\\file.bin", false)) h.Write(0, data);
        VolRig.Eventually(() => vol.Uploads.Count == 0 && vol.ReadDirectory("\\Download\\from windows").Any(n => n.Name == "file.bin" && !n.Pending), "upload to Android");
        Assert.Equal(700_000, vol.GetNode("\\Download\\from windows\\file.bin").Size);
        using (var h = vol.OpenFile("\\Download\\from windows\\file.bin")) { var buf = new byte[700_000]; Assert.Equal(700_000, h.Read(0, buf)); Assert.Equal(data, buf); }

        // replace + rename + move + delete against the real provider
        using (var h = vol.CreateFile("\\Download\\from windows\\file.bin", true)) h.Write(0, Encoding.UTF8.GetBytes("replaced"));
        VolRig.Eventually(() => vol.Uploads.Count == 0 && vol.GetNode("\\Download\\from windows\\file.bin").Size == 8, "replace on Android");
        vol.Rename("\\Download\\from windows\\file.bin", "\\Download\\from windows\\renamed.bin", false);
        vol.Rename("\\Download\\from windows\\renamed.bin", "\\Download\\sub\\moved.bin", false);
        Assert.Equal(8, vol.GetNode("\\Download\\sub\\moved.bin").Size);
        vol.Delete("\\Download\\sub\\moved.bin");
        Assert.Equal(VfsError.NotFound, Assert.Throws<VfsException>(() => vol.GetNode("\\Download\\sub\\moved.bin")).Error);
        Assert.DoesNotContain(vol.ReadDirectory("\\Download\\from windows"), n => n.Name.EndsWith(".tmp") || n.Name.Contains("ps-new"));
        Assert.True(vol.GetSpace().Total > 0);
    }
}

internal static class AndroidPeerProcessSeed
{
    public static byte[] Det(int n, int seed)
    {
        // the same generator the Android test harness seeds its files with (see tests/AndroidInterop/src/AndroidPeer.java)
        var b = new byte[n]; for (int i = 0; i < n; i++) b[i] = (byte)(i * seed);
        return b;
    }
}

internal static class SignerExtensions
{
    public static string PublicKeyId(this ISigner s) => Crypto.DeviceId(s.PublicKey);
}

public class PlatformRulesTests
{
    private static RecycleFacts Ok(long item = 1000) => new(true, true, false, false, 10L << 30, 500L << 30, item, "D:");

    [Fact]
    public void ARecyclableItemOnAFixedNtfsDriveIsAllowed() => Assert.Null(RecycleRules.Problem(Ok()));

    [Fact]
    public void AnythingThatWouldBeDeletedPermanentlyIsRefusedWithAReason()
    {
        Assert.Contains("removable and network", RecycleRules.Problem(Ok() with { IsFixedVolume = false })!);
        Assert.Contains("NTFS or ReFS", RecycleRules.Problem(Ok() with { IsNtfsOrRefs = false })!);
        Assert.Contains("policy", RecycleRules.Problem(Ok() with { PolicyNoRecycle = true })!);
        Assert.Contains("Remove files immediately", RecycleRules.Problem(Ok() with { BinBypassedForVolume = true })!);
        Assert.Contains("larger than the Recycle Bin allows", RecycleRules.Problem(Ok(11L << 30))!);
        Assert.Null(RecycleRules.Problem(Ok(10L << 30)));                                  // exactly the limit still fits
        // no limit stored: 5 % of the drive is assumed
        Assert.Null(RecycleRules.Problem(Ok(24L << 30) with { BinCapacityBytes = null }));
        Assert.NotNull(RecycleRules.Problem(Ok(26L << 30) with { BinCapacityBytes = null }));
    }

    private static DriveFacts Drive(string root, string type = "Fixed", string? guid = "\\\\?\\Volume{a1b2c3d4-0000-4000-8000-000000000001}\\", string? label = "Data", bool ready = true, bool subst = false, bool ours = false) =>
        new(root, type, ready, label, guid, subst, ours);

    [Fact]
    public void OnlyRealFixedAndRemovableDrivesAreOffered()
    {
        var v = VolumeRules.Offerable(new[]
        {
            Drive("C:\\", guid: "\\\\?\\Volume{11111111-aaaa-4000-8000-000000000001}\\", label: ""),
            Drive("D:\\", guid: "\\\\?\\Volume{22222222-aaaa-4000-8000-000000000002}\\"),
            Drive("E:\\", "Removable", "\\\\?\\Volume{33333333-aaaa-4000-8000-000000000003}\\", "USB"),
            Drive("F:\\", "Network"), Drive("G:\\", "CDRom"), Drive("H:\\", ready: false), Drive("I:\\", subst: true), Drive("P:\\", ours: true),
            Drive("J:\\", guid: "\\\\?\\Volume{22222222-aaaa-4000-8000-000000000002}\\"),          // the same volume mounted again
        });
        Assert.Equal(new[] { "v11111111", "v22222222", "v33333333" }, v.Select(x => x.Key).ToArray());
        Assert.Equal(new[] { "Local Disk (C:)", "Data (D:)", "USB (E:)" }, v.Select(x => x.Label).ToArray());
        Assert.Equal(new[] { "C:\\", "D:\\", "E:\\" }, v.Select(x => x.Root).ToArray());
    }

    [Fact]
    public void AVolumeKeepsItsKeyWhenWindowsChangesItsLetter()
    {
        var a = VolumeRules.Offerable(new[] { Drive("E:\\", "Removable", "\\\\?\\Volume{abcdef12-0000-4000-8000-000000000009}\\") }).Single();
        var b = VolumeRules.Offerable(new[] { Drive("G:\\", "Removable", "\\\\?\\Volume{abcdef12-0000-4000-8000-000000000009}\\") }).Single();
        Assert.Equal(a.Key, b.Key); Assert.Equal("vabcdef12", a.Key);
        Assert.Equal("lc", VolumeRules.KeyFor(Drive("C:\\", guid: null)));          // no GUID known: the letter
    }

    [Fact]
    public void TheAppsOwnFoldersAreNeverOffered()
    {
        var roots = new[] { "C:\\Users\\k\\AppData\\Local\\PersonalServer", "D:/Secret" };
        Assert.True(Exclusions.IsInside("C:\\Users\\k\\AppData\\Local\\PersonalServer", roots));
        Assert.True(Exclusions.IsInside("c:\\users\\K\\appdata\\local\\personalserver\\staging\\x.part", roots));
        Assert.True(Exclusions.IsInside("D:\\Secret\\a", roots));
        Assert.False(Exclusions.IsInside("C:\\Users\\k\\AppData\\Local\\PersonalServer2\\x", roots));
        Assert.False(Exclusions.IsInside("C:\\Users\\k\\Documents", roots));
    }

    [Fact]
    public void TheFirewallRulesNameOneProgramPrivateAndDomainNetworksAndTheLocalSubnetOnly()
    {
        var script = FirewallRules.Script("C:\\Program Files\\Personal Server\\PersonalServer.exe");
        Assert.Contains("program=\"C:\\Program Files\\Personal Server\\PersonalServer.exe\"", script);
        Assert.Contains("profile=private,domain", script); Assert.Contains("remoteip=localsubnet", script);
        Assert.Contains("protocol=TCP", script); Assert.Contains("protocol=UDP", script);
        Assert.DoesNotContain("localport", script);                                        // never a fixed port, never "any program"
        Assert.DoesNotContain("profile=public", script); Assert.DoesNotContain("profile=any", script);
        Assert.Equal(4, script.Split('\n', StringSplitOptions.RemoveEmptyEntries).Length);  // delete + add for each of the two rules
        foreach (var bad in new[] { "", "C:\\a\"b.exe", "C:\\a&calc.exe", "C:\\a|b.exe", "C:\\a\r\nb.exe", "%PATH%\\x.exe" })
            Assert.Throws<ArgumentException>(() => FirewallRules.Script(bad));
    }
}

public sealed class FakeMounter : IDriveMounter
{
    public string? Unavailable { get; set; }
    public readonly List<(char Letter, string Label, RemoteVolume Volume)> Active = new();
    public int Mounts; public Func<char, Exception?>? Fail;
    /// <summary>Told "mount R" / "dismount R" in the order they happen (to check what is done before and after).</summary>
    public Action<string>? Log;
    public IDisposable Mount(RemoteVolume volume, string label, char letter, Action<string> problem)
    {
        if (Fail?.Invoke(letter) is { } e) throw e;
        Mounts++; var entry = (letter, label, volume); lock (Active) Active.Add(entry); Log?.Invoke("mount " + letter);
        return new Release(() => { lock (Active) Active.Remove(entry); Log?.Invoke("dismount " + letter); });
    }
    private sealed class Release : IDisposable { private readonly Action _a; public Release(Action a) { _a = a; } public void Dispose() => _a(); }
}

public class DriveManagerTests
{
    private static (DriveManager Mgr, FakeMounter Mounter, DriveLetterAllocator Letters) Manager(HubRig rig, TempDir dir, string folder = "staging", Func<long>? clock = null)
    {
        var letters = new DriveLetterAllocator(new SqliteDriveLetterStore(rig.Db), () => new HashSet<char> { 'C' });
        var mounter = new FakeMounter();
        return (new DriveManager(rig.Hub, letters, mounter, dir[folder], clock), mounter, letters);
    }

    [Fact]
    public void ADrivePerPairedDeviceThatReadsThroughTheRealConnectionAndKeepsItsLetter()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        File.WriteAllText(Path.Combine(pc.DriveRoot, "hello.txt"), "hi there");
        var (mgr, mounter, letters) = Manager(me, dir);
        using var _ = mgr;
        Assert.Empty(mgr.Rows());
        pc.PairedBy(me); pc.AnswerAll(true, RequestKind.MakeAvailable);
        mgr.Reconcile();

        var drive = Assert.Single(mounter.Active);
        Assert.Equal("PC", drive.Label); Assert.True(drive.Letter is >= 'R' and <= 'Z');
        var row = Assert.Single(mgr.Rows());
        Assert.True(row.Mounted); Assert.Equal(drive.Letter, row.Letter); Assert.Equal(pc.Id, row.DeviceId); Assert.Null(row.Problem);

        // what Explorer would see, over the real encrypted connection
        var top = drive.Volume.ReadDirectory("\\");
        Assert.Equal("Test Disk (T)", Assert.Single(top).Name);            // a Windows drive label without its colon
        Assert.Equal("hi there", Encoding.UTF8.GetString(new VolRigReader(drive.Volume).ReadAll("\\Test Disk (T)\\hello.txt")));

        // the same letter after the app restarts
        mgr.Dispose();
        var (mgr2, mounter2, _) = Manager(me, dir);
        using var __ = mgr2; mgr2.Reconcile();
        Assert.Equal(drive.Letter, Assert.Single(mounter2.Active).Letter);
    }

    [Fact]
    public void AnUnpairedDeviceLosesItsDriveAndNothingIsMountedWhenDrivesAreOffOrUnavailable()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, _) = Manager(me, dir); using var _ = mgr;
        pc.PairedBy(me); mgr.Reconcile(); Assert.Single(mounter.Active);

        me.Hub.Settings.SetBool(Keys.RemoteDrivesEnabled, false); mgr.Reconcile();
        Assert.Empty(mounter.Active);
        me.Hub.Settings.SetBool(Keys.RemoteDrivesEnabled, true); mgr.Reconcile();
        Assert.Single(mounter.Active);

        me.Hub.Remove(pc.Id);
        Assert.Empty(mounter.Active); Assert.Empty(mgr.Rows());

        mounter.Unavailable = "WinFsp isn't installed.";
        pc.PairedBy(me); mgr.Reconcile();
        Assert.Empty(mounter.Active);
        Assert.Equal("WinFsp isn't installed.", Assert.Single(mgr.Rows()).Problem);
        mounter.Unavailable = null; mgr.Retry();
        Assert.Single(mounter.Active);
    }

    [Fact]
    public void AFailedMountIsReportedAndRetriedLaterWithoutSpinning()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        long now = 1_000_000; var (mgr, mounter, _) = Manager(me, dir, clock: () => Interlocked.Read(ref now)); using var _ = mgr;
        int attempts = 0;
        mounter.Fail = l => { attempts++; return new InvalidOperationException("Windows couldn't create the drive"); };
        pc.PairedBy(me); mgr.Reconcile();
        Assert.Empty(mounter.Active); Assert.Equal("Windows couldn't create the drive", Assert.Single(mgr.Rows()).Problem);
        int first = attempts;
        mgr.Reconcile(); mgr.Reconcile(); Assert.Equal(first, attempts);                 // no tight retry loop
        Interlocked.Add(ref now, DriveManager.RetryMountMs + 1); mounter.Fail = null;
        mgr.Reconcile();
        Assert.Single(mounter.Active); Assert.Null(Assert.Single(mgr.Rows()).Problem);
    }

    [Fact]
    public void ChangingTheLetterRemountsOnTheNewOneAndRefusesLettersInUse()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, letters) = Manager(me, dir); using var _ = mgr;
        pc.PairedBy(me); mgr.Reconcile();
        var before = Assert.Single(mounter.Active).Letter; var want = before == 'X' ? 'Y' : 'X';
        Assert.Null(mgr.ChangeLetter(pc.Id, want));
        Assert.Equal(want, Assert.Single(mounter.Active).Letter);
        Assert.NotNull(mgr.ChangeLetter(pc.Id, 'C'));                               // used by Windows
        Assert.NotNull(mgr.ChangeLetter(pc.Id, 'A'));                               // never A–C
        Assert.Equal(want, Assert.Single(mounter.Active).Letter);
    }
}

/// <summary>Reads a whole file through a <see cref="RemoteVolume"/> the way a program would.</summary>
public sealed class VolRigReader
{
    private readonly RemoteVolume _v; public VolRigReader(RemoteVolume v) { _v = v; }
    public byte[] ReadAll(string path)
    {
        using var h = _v.OpenFile(path); var ms = new MemoryStream(); var buf = new byte[70_000]; long off = 0;
        while (true) { int n = h.Read(off, buf); if (n == 0) break; ms.Write(buf, 0, n); off += n; }
        return ms.ToArray();
    }
}

public class QrTests
{
    private sealed record Case(string Data, int Version, int Mask, bool Forced, string[] Rows);

    private static IReadOnlyList<Case> Reference() =>
        System.Text.Json.JsonSerializer.Deserialize<List<Case>>(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "Fixtures", "qr-reference.json")),
            new System.Text.Json.JsonSerializerOptions { PropertyNameCaseInsensitive = true })!;

    private static string[] Rows(PersonalServer.Core.Qr.QrEncoder.Code c) =>
        Enumerable.Range(0, c.Size).Select(y => new string(Enumerable.Range(0, c.Size).Select(x => c[x, y] ? '1' : '0').ToArray())).ToArray();

    [Fact]
    public void EveryModuleMatchesAnIndependentReferenceEncoderForEveryMaskAndManyVersions()
    {
        var cases = Reference();
        Assert.True(cases.Count >= 60);
        int forced = 0; var failures = new List<string>();
        foreach (var c in cases)
        {
            var data = Convert.FromBase64String(c.Data);
            // the same mask as the reference: every module (data, error correction, format and version bits, patterns) must be identical
            var mine = PersonalServer.Core.Qr.QrEncoder.Encode(data, c.Mask);
            Assert.True(c.Version == mine.Version, $"version for {data.Length} bytes");
            var diffs = new List<string>(); var mr = Rows(mine);
            for (int y = 0; y < c.Rows.Length; y++) for (int x = 0; x < c.Rows[y].Length; x++) if (c.Rows[y][x] != mr[y][x]) diffs.Add($"({x},{y})");
            if (diffs.Count > 0) failures.Add($"modules for {data.Length} bytes, mask {c.Mask}, version {c.Version}: {diffs.Count} differ, first {string.Join(" ", diffs.Take(6))}");
            if (c.Forced) forced++;
            // the mask chosen automatically is a valid one (which of two equally valid masks scores lower depends on how the standard's rule 3 is read at the border)
            var auto = PersonalServer.Core.Qr.QrEncoder.Encode(data);
            Assert.InRange(auto.Mask, 0, 7); Assert.Equal(c.Version, auto.Version);
        }
        Assert.True(failures.Count == 0, string.Join("; ", failures));
        Assert.True(forced >= 48);                                      // all eight masks at six sizes
        Assert.Contains(cases, c => c.Version >= 10 && c.Version < 20);
        Assert.Contains(cases, c => c.Version >= 7);                    // version information blocks are drawn
    }

    [Fact]
    public void DumpForDecoderCheck()
    {
        var path = Environment.GetEnvironmentVariable("PS_QR_DUMP");
        if (string.IsNullOrEmpty(path)) return;                         // developer-only: writes codes for an external decoder to read back
        var items = new List<object>();
        foreach (var text in new[] { "hello", "psv1:" + new string('x', 90) + "|Kitchen PC|10.0.0.5:5555", new string('Z', 300), "ünïcode ✓ pairing 123" })
        {
            var c = PersonalServer.Core.Qr.QrEncoder.Encode(System.Text.Encoding.UTF8.GetBytes(text));
            items.Add(new { text, rows = Rows(c) });
        }
        File.WriteAllText(path, System.Text.Json.JsonSerializer.Serialize(items));
    }

    [Fact]
    public void AnOversizedPayloadIsRefusedAndTheLimitIsExact()
    {
        Assert.Equal(40, PersonalServer.Core.Qr.QrEncoder.Encode(new byte[PersonalServer.Core.Qr.QrEncoder.MaxBytes]).Version);
        Assert.Throws<ArgumentException>(() => PersonalServer.Core.Qr.QrEncoder.Encode(new byte[PersonalServer.Core.Qr.QrEncoder.MaxBytes + 1]));
    }

    [Fact]
    public void ARealPairingLinkFitsASmallCode()
    {
        using var a = new HubRig("PC with a rather long and friendly name");
        var invite = a.Hub.BeginPairing();
        var code = PersonalServer.Core.Qr.QrEncoder.Encode(System.Text.Encoding.UTF8.GetBytes(invite.QrText));
        Assert.True(code.Version <= 12, $"the pairing code needs version {code.Version}; keep it small enough to scan from a laptop screen");
    }
}

public class StatusSummaryTests
{
    private static StatusFacts Quiet() => new(2, 2, 0, true, null, 0, null, 0, 0, false, true, false, null);

    [Fact]
    public void TheMostUrgentThingIsSaidFirstAndTheIconAgrees()
    {
        Assert.Equal((StatusLevel.Ok, "Everything is up to date"), (StatusSummary.Of(Quiet()).Level, StatusSummary.Of(Quiet()).Headline));
        var order = new (StatusFacts F, StatusLevel L, string Starts)[]
        {
            (Quiet() with { Requests = 2, CommonStorageProblem = "x", Syncing = 1 }, StatusLevel.Attention, "2 requests"),
            (Quiet() with { CommonStorageProblem = "The folder is missing", Syncing = 1 }, StatusLevel.Attention, "Common Storage needs"),
            (Quiet() with { UploadsNeedAttention = 1, Syncing = 1 }, StatusLevel.Attention, "1 file couldn't"),
            (Quiet() with { FirewallClosed = true, Syncing = 1 }, StatusLevel.Attention, "Windows Firewall"),
            (Quiet() with { Paused = true, Syncing = 1 }, StatusLevel.Idle, "Syncing is paused"),
            (Quiet() with { Syncing = 2 }, StatusLevel.Busy, "Syncing with 2"),
            (Quiet() with { UploadsWaiting = 3 }, StatusLevel.Busy, "3 files are being sent"),
            (Quiet() with { SyncProblem = "1 item(s) couldn't be synced yet" }, StatusLevel.Attention, "Some items"),
            (Quiet() with { Devices = 0, DevicesOnline = 0 }, StatusLevel.Idle, "No devices yet"),
            (Quiet() with { DevicesOnline = 0 }, StatusLevel.Idle, "None of your devices"),
            (Quiet() with { Devices = 1, DevicesOnline = 0 }, StatusLevel.Idle, "Your device isn't"),
            (Quiet() with { CommonStorageOn = false, DevicesOnline = 1 }, StatusLevel.Ok, "Connected"),
        };
        foreach (var (f, l, starts) in order)
        {
            var s = StatusSummary.Of(f);
            Assert.True(s.Level == l && s.Headline.StartsWith(starts), $"expected {l} / {starts}…, got {s.Level} / {s.Headline}");
            Assert.NotEmpty(s.Detail);
        }
    }

    [Fact]
    public void AFirewallThatBlocksIsOnlyMentionedOnceThereIsADeviceToBlock()
        => Assert.Equal("No devices yet", StatusSummary.Of(Quiet() with { Devices = 0, DevicesOnline = 0, FirewallClosed = true }).Headline);
}

public class FirewallRemoveTests
{
    [Fact]
    public void TheRemovalScriptDeletesOnlyThisProgramsTwoRules()
    {
        var exe = "C:\\Program Files\\Personal Server\\PersonalServer.exe";
        var script = FirewallRules.RemoveScript(exe);
        Assert.Equal(2, script.Split('\n', StringSplitOptions.RemoveEmptyEntries).Length);
        Assert.All(script.Split('\n', StringSplitOptions.RemoveEmptyEntries), l =>
        {
            Assert.Contains("delete rule", l); Assert.Contains($"program=\"{exe}\"", l); Assert.DoesNotContain("add rule", l); Assert.DoesNotContain("name=all", l);
        });
        Assert.Contains("Personal Server (TCP)", script); Assert.Contains("Personal Server (UDP)", script);
        foreach (var bad in new[] { "C:\\a\"b.exe", "C:\\a&b.exe", "" }) Assert.Throws<ArgumentException>(() => FirewallRules.RemoveScript(bad));
    }
}
