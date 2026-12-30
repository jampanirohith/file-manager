using PersonalServer.Core.Data;
using PersonalServer.Core.Drives;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using Xunit;

namespace PersonalServer.Tests;

public class DatabaseTests
{
    private static TrustedDevice NewDevice(string name, long paired = 1, bool cs = false, bool mc = false, bool mb = true)
    {
        using var s = SoftwareSigner.Generate();
        return new TrustedDevice(Crypto.DeviceId(s.PublicKey), name, s.PublicKey, paired, cs, mc, mb);
    }

    [Fact]
    public void PairedDevicesSurviveReopeningAndKeepTheirPermissions()
    {
        using var t = new TempDir(); var file = t["app.db"];
        var a = NewDevice("Phone", 5, cs: true, mc: true, mb: false); var b = NewDevice("Tablet", 3);
        using (var db = AppDatabase.Open(file))
        {
            var store = new SqliteTrustStore(db); store.Put(a); store.Put(b);
        }
        using var again = AppDatabase.Open(file);
        var s2 = new SqliteTrustStore(again);
        Assert.Equal(new[] { "Tablet", "Phone" }, s2.All().Select(d => d.Name).ToArray());   // by pairing time
        var got = s2.Get(a.DeviceId)!;
        Assert.True(got.CommonStorage); Assert.True(got.MayChange); Assert.False(got.MayBrowse);
        Assert.Equal(a.PublicKey, got.PublicKey);
        Assert.False(s2.Get(b.DeviceId)!.CommonStorage);          // new peers are not in Common Storage until the owner says so
        Assert.Null(s2.Get("0000"));
    }

    [Fact]
    public void ADeviceWhoseIdIsNotTheHashOfItsKeyIsRefusedAndAForgedRowIsIgnored()
    {
        using var db = AppDatabase.Open(":memory:");
        var store = new SqliteTrustStore(db);
        var d = NewDevice("X");
        Assert.Throws<ArgumentException>(() => store.Put(d with { DeviceId = new string('a', 32) }));
        // a row written behind the store's back with a mismatching id is not trusted
        db.Use(c => AppDatabase.Cmd(c, "INSERT INTO devices(device_id,name,public_key,paired_at) VALUES($i,'Forged',$k,1)", null, ("$i", new string('b', 32)), ("$k", d.PublicKey)).ExecuteNonQuery());
        Assert.Empty(store.All());
        Assert.Null(store.Get(new string('b', 32)));
    }

    [Fact]
    public void RemovingADeviceForgetsItsAddressesAndLetterButNotOthers()
    {
        using var db = AppDatabase.Open(":memory:");
        var store = new SqliteTrustStore(db); var book = new EndpointBook(db); var letters = new SqliteDriveLetterStore(db);
        var a = NewDevice("A"); var b = NewDevice("B");
        store.Put(a); store.Put(b);
        book.Remember(a.DeviceId, new Endpoint("192.168.1.5", 4000), 1); book.Remember(b.DeviceId, new Endpoint("192.168.1.6", 4000), 1);
        letters.Set(DriveKeys.Device(a.DeviceId), 'R'); letters.Set(DriveKeys.Device(b.DeviceId), 'S');
        bool changed = false; store.Changed += () => changed = true;
        store.Remove(a.DeviceId);
        Assert.True(changed);
        Assert.Null(store.Get(a.DeviceId)); Assert.NotNull(store.Get(b.DeviceId));
        Assert.Empty(book.For(a.DeviceId)); Assert.Single(book.For(b.DeviceId));
        Assert.Equal(new[] { DriveKeys.Device(b.DeviceId) }, letters.All().Keys.ToArray());
    }

    [Fact]
    public void ADamagedDatabaseIsMovedAsideNotDeletedAndAFreshOneStarts()
    {
        using var t = new TempDir(); var file = t["app.db"];
        File.WriteAllBytes(file, Enumerable.Range(0, 5000).Select(i => (byte)(i * 7)).ToArray());
        using var db = AppDatabase.Open(file);
        Assert.True(db.RecoveredFromDamage);
        Assert.NotNull(db.DamagedCopy); Assert.True(File.Exists(db.DamagedCopy!));
        Assert.Empty(new SqliteTrustStore(db).All());
        new SettingsStore(db).Set("a", "b");
        Assert.Equal("b", new SettingsStore(db).Get("a"));
    }

    [Fact]
    public void ADatabaseFromANewerVersionIsNeverTouched()
    {
        using var t = new TempDir(); var file = t["app.db"];
        using (var db = AppDatabase.Open(file)) db.Use(c => AppDatabase.Cmd(c, $"PRAGMA user_version = {AppDatabase.SchemaVersion + 1}", null).ExecuteNonQuery());
        var before = File.ReadAllBytes(file);
        Assert.Throws<DatabaseTooNewException>(() => AppDatabase.Open(file));
        Assert.True(File.Exists(file));
        Assert.Empty(Directory.GetFiles(t.Path, "*.damaged*"));
    }

    [Fact]
    public void SettingsRoundTripAndBadValuesFallBack()
    {
        using var db = AppDatabase.Open(":memory:"); var s = new SettingsStore(db);
        var seen = new List<string>(); s.Changed += seen.Add;
        Assert.Null(s.Get(Keys.DeviceName)); Assert.True(s.GetBool(Keys.SharingEnabled, true));
        s.Set(Keys.DeviceName, "Komal's PC"); s.SetBool(Keys.SharingEnabled, false); s.SetLong("n", 123_456_789_012);
        Assert.Equal("Komal's PC", s.Get(Keys.DeviceName)); Assert.False(s.GetBool(Keys.SharingEnabled, true)); Assert.Equal(123_456_789_012, s.GetLong("n", 0));
        s.Set("n", "not a number"); Assert.Equal(7, s.GetLong("n", 7));
        s.Set(Keys.DeviceName, null); Assert.Null(s.Get(Keys.DeviceName));
        Assert.Contains(Keys.DeviceName, seen);
    }

    [Fact]
    public void TheMetaStoreWritesOnlyWhatChangedAndReloadsExactly()
    {
        using var t = new TempDir(); var file = t["app.db"];
        var e1 = new CsEntry("Docs/a.txt", false, false, 10, 1000, "ab".PadRight(64, '0'), VersionVector.Empty.Bump("dev1"), "PC", 0, new HashSet<string> { "p1", "p2" });
        var e2 = new CsEntry("Docs", true, false, 0, 1000, "", VersionVector.Empty.Bump("dev1"), "PC");
        var e3 = new CsEntry("gone.txt", false, true, 0, 5, "", VersionVector.Empty.Bump("dev1").Bump("dev2"), "Phone", 777);
        using (var db = AppDatabase.Open(file))
        {
            var m = new SqliteMetaStore(db);
            Assert.Empty(m.Load());
            m.Save(new[] { e1, e2, e3 });
            Assert.Equal(3, Count(db));
            db.Use(c => AppDatabase.Cmd(c, "UPDATE cs_entries SET author = 'MARK' WHERE path = 'Docs'", null).ExecuteNonQuery());   // if Save rewrote unchanged rows, this mark would vanish
            m.Save(new[] { e1, e2, e3 });
            Assert.Equal("MARK", Author(db, "Docs"));
            var e1b = e1 with { Size = 11, Hash = "cd".PadRight(64, '0') };
            m.Save(new[] { e1b, e3 });                                    // e2 removed, e1 changed
            Assert.Equal(2, Count(db));
        }
        using var again = AppDatabase.Open(file);
        var loaded = new SqliteMetaStore(again).Load().ToDictionary(e => e.Path);
        Assert.Equal(2, loaded.Count);
        Assert.Equal(11, loaded["Docs/a.txt"].Size);
        Assert.Equal(new[] { "p1", "p2" }, loaded["Docs/a.txt"].SyncedWith.OrderBy(x => x).ToArray());
        Assert.Equal(e3, loaded["gone.txt"]);
        Assert.Equal(777, loaded["gone.txt"].DeletedAt);
    }

    private static long Count(AppDatabase db) => db.Use(c => (long)AppDatabase.Cmd(c, "SELECT COUNT(*) FROM cs_entries", null).ExecuteScalar()!);
    private static string Author(AppDatabase db, string path) => db.Use(c => (string)AppDatabase.Cmd(c, "SELECT author FROM cs_entries WHERE path=$p", null, ("$p", path)).ExecuteScalar()!);

    [Fact]
    public void AFailedTransactionKeepsNothing()
    {
        using var db = AppDatabase.Open(":memory:"); var m = new SqliteMetaStore(db);
        var good = new CsEntry("a", false, false, 1, 1, "h", VersionVector.Empty, "x");
        Assert.ThrowsAny<Exception>(() => db.Transaction((c, tx) =>
        {
            AppDatabase.Cmd(c, "INSERT INTO settings(key,value) VALUES('k','v')", tx).ExecuteNonQuery();
            throw new InvalidOperationException("boom");
        }));
        Assert.Null(new SettingsStore(db).Get("k"));
        m.Save(new[] { good }); Assert.Single(m.Load());
    }

    [Fact]
    public void TheMetaStoreWorksUnderTheRealSyncEngine()
    {
        using var t = new TempDir(); var file = t["app.db"]; var root = t["cs"];
        using (var db = AppDatabase.Open(file))
        {
            var engine = new CommonEngine(root, new FolderRecycler(t["bin"]), "pcid", "PC", new SqliteMetaStore(db), new EngineOptions { SettleMs = 0 });
            File.WriteAllText(Path.Combine(root, "hello.txt"), "hello");
            Directory.CreateDirectory(Path.Combine(root, "sub")); File.WriteAllText(Path.Combine(root, "sub", "x.txt"), "x");
            engine.Scan();
        }
        using var db2 = AppDatabase.Open(file);
        var engine2 = new CommonEngine(root, new FolderRecycler(t["bin"]), "pcid", "PC", new SqliteMetaStore(db2), new EngineOptions { SettleMs = 0 });
        var paths = engine2.Snapshot().Select(e => e.Path).OrderBy(x => x, StringComparer.Ordinal).ToArray();
        Assert.Equal(new[] { "hello.txt", "sub", "sub/x.txt" }, paths);
        Assert.All(engine2.Snapshot(), e => Assert.Equal(1, e.Vv.Count("pcid")));
        engine2.Scan();
        Assert.All(engine2.Snapshot(), e => Assert.Equal(1, e.Vv.Count("pcid")));   // nothing counted again after a restart
    }
}

public class DriveLetterTests
{
    private static DriveLetterAllocator Make(out MemoryDriveLetterStore store, HashSet<char>? used = null)
    {
        store = new MemoryDriveLetterStore(); used ??= new HashSet<char> { 'C', 'D' };
        return new DriveLetterAllocator(store, () => used);
    }

    [Fact]
    public void CommonStorageGetsPAndDevicesGetRThroughZ()
    {
        var a = Make(out _);
        Assert.Equal('P', a.Allocate(DriveKeys.CommonStorage)!.Letter);
        Assert.Equal('R', a.Allocate(DriveKeys.Device("d1"))!.Letter);
        Assert.Equal('S', a.Allocate(DriveKeys.Device("d2"))!.Letter);
        Assert.Equal('R', a.Allocate(DriveKeys.Device("d1"))!.Letter);                     // remembered, not moved
        Assert.False(a.Allocate(DriveKeys.Device("d1"))!.Changed);
    }

    [Fact]
    public void ADeviceNeverTakesPEvenBeforeCommonStorageExistsAndNeverAThroughC()
    {
        var used = Enumerable.Range('R', 9).Select(i => (char)i).ToHashSet();   // R..Z all taken
        used.Add('C');
        var a = Make(out _, used);
        var got = a.Allocate(DriveKeys.Device("x"))!.Letter;
        Assert.Equal('D', got);
        for (int i = 0; i < 30; i++)
        {
            var l = a.Allocate(DriveKeys.Device("k" + i))?.Letter;
            if (l is null) break;
            Assert.NotEqual('P', l); Assert.True(l >= 'D');
            used.Add(l.Value);
        }
    }

    [Fact]
    public void ALetterThatWindowsTookMeanwhileIsReplacedAndTheChangeIsReported()
    {
        var used = new HashSet<char> { 'C' };
        var a = Make(out var store, used);
        Assert.Equal('R', a.Allocate(DriveKeys.Device("d1"))!.Letter);
        used.Add('R');                                   // a USB stick arrived as R:
        var again = a.Allocate(DriveKeys.Device("d1"))!;
        Assert.Equal('S', again.Letter); Assert.True(again.Changed); Assert.Equal('R', again.Previous);
        Assert.Equal('S', store.All()[DriveKeys.Device("d1")]);
    }

    [Fact]
    public void ARememberedLetterOfAnAbsentDeviceIsNotGivenToAnotherAndNeverTwoDevicesShareOne()
    {
        var a = Make(out _);
        Assert.Equal('R', a.Allocate(DriveKeys.Device("away"))!.Letter);
        Assert.Equal('S', a.Allocate(DriveKeys.Device("here"))!.Letter);           // R: stays reserved for the device that is away
        var letters = Enumerable.Range(0, 12).Select(i => a.Allocate(DriveKeys.Device("n" + i))?.Letter).Where(l => l is not null).ToList();
        Assert.Equal(letters.Count, letters.Distinct().Count());
        Assert.DoesNotContain('R', letters.Select(l => l!.Value));
    }

    [Fact]
    public void ChangingALetterChecksEverythingAndReturnsAReason()
    {
        var used = new HashSet<char> { 'C', 'E' };
        var a = Make(out var store, used);
        a.Allocate(DriveKeys.Device("d1")); a.Allocate(DriveKeys.Device("d2"));   // R, S
        Assert.False(a.TryChange(DriveKeys.Device("d1"), 'B', out var r1)); Assert.Contains("reserved", r1);
        Assert.False(a.TryChange(DriveKeys.Device("d1"), '1', out _));
        Assert.False(a.TryChange(DriveKeys.Device("d1"), 'E', out var r2)); Assert.Contains("another drive on this PC", r2);
        Assert.False(a.TryChange(DriveKeys.Device("d1"), 's', out var r3)); Assert.Contains("another Personal Server drive", r3);
        Assert.True(a.TryChange(DriveKeys.Device("d1"), 'x', out _));
        Assert.Equal('X', store.All()[DriveKeys.Device("d1")]);
    }

    [Fact]
    public void WhenEveryLetterIsTakenNothingIsAssignedAndNothingBreaks()
    {
        var used = Enumerable.Range('A', 26).Select(i => (char)i).ToHashSet();
        var a = Make(out var store, used);
        Assert.Null(a.Allocate(DriveKeys.Device("d1")));
        Assert.Empty(store.All());
    }

    [Fact]
    public void LettersAreRememberedInTheDatabaseAndALetterBelongsToOneKey()
    {
        using var db = AppDatabase.Open(":memory:");
        var s = new SqliteDriveLetterStore(db);
        s.Set("drive:a", 'R'); s.Set("drive:b", 'R');                    // the second claim takes the letter: the table's unique rule is respected
        Assert.Equal(new[] { "drive:b" }, s.All().Keys.ToArray());
        s.Set("drive:b", 'T'); Assert.Equal('T', s.All()["drive:b"]);
    }
}
