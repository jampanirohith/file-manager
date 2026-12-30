using PersonalServer.Core.Drives;
using PersonalServer.Core.Hub;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

/// <summary>A registry in memory: keys that hold named values, with parents that exist as soon as a child does.</summary>
public sealed class MemoryShellStore : IShellStore
{
    private readonly Dictionary<string, Dictionary<string, string>> _keys = new(StringComparer.OrdinalIgnoreCase);
    public string? GetValue(string key, string name) => _keys.TryGetValue(key, out var k) && k.TryGetValue(name, out var v) ? v : null;
    public void SetValue(string key, string name, string value)
    {
        var parts = key.Split('\\'); var path = "";
        foreach (var p in parts) { path = path.Length == 0 ? p : path + "\\" + p; if (!_keys.ContainsKey(path)) _keys[path] = new(StringComparer.OrdinalIgnoreCase); }
        _keys[key][name] = value;
    }
    public void DeleteValue(string key, string name) { if (_keys.TryGetValue(key, out var k)) k.Remove(name); }
    public void DeleteTree(string key) { foreach (var k in _keys.Keys.Where(k => k.Equals(key, StringComparison.OrdinalIgnoreCase) || k.StartsWith(key + "\\", StringComparison.OrdinalIgnoreCase)).ToList()) _keys.Remove(k); }
    public bool KeyExists(string key) => _keys.ContainsKey(key);
    public IReadOnlyList<string> ValueNames(string key) => _keys.TryGetValue(key, out var k) ? k.Keys.ToList() : new List<string>();
    /// <summary>Every value in the store as "key|name=value" (to compare whole states).</summary>
    public List<string> Dump() => _keys.SelectMany(k => k.Value.Select(v => $"{k.Key}|{v.Key}={v.Value}")).OrderBy(x => x, StringComparer.Ordinal).ToList();
}

public sealed class FakeIcons : IDriveIcons
{
    public string? PathFor(string kind) => kind is "phone" or "tablet" or "laptop" or "desktop" or "common" ? $"C:\\Icons\\drive-{kind}.ico" : null;
}

public class DriveNamesTests
{
    [Fact]
    public void ANormalNameIsKeptAndPutBehindTheShortServerName()
    {
        Assert.Equal("realme narzo 20", DriveNames.Share("realme narzo 20"));
        Assert.Equal("\\psrv\\realme narzo 20", DriveNames.Prefix("realme narzo 20"));
        Assert.Equal("\\psrv\\moto pad 60 pro", DriveNames.Prefix("moto pad 60 pro"));
    }

    [Fact]
    public void ALongNameIsCutAtAWordSoTheTileKeepsItsFreeSpaceLine()
    {
        Assert.Equal("Komal's very long", DriveNames.Share("Komal's very long tablet name here"));
        Assert.Equal(new string('A', 20), DriveNames.Share(new string('A', 25)));              // no space to cut at: cut hard
        Assert.Equal("Komal's very long", DriveNames.Share("Komal's   very   long   tablet"));   // runs of spaces collapse
    }

    [Theory]
    [InlineData("a/b\\c:d*e?f\"g<h>i|j", "a-b-c-d-e-f-g-h-i-j")]
    [InlineData("", "Device")]
    [InlineData("   ", "Device")]
    [InlineData("..", "Device")]
    [InlineData("  Pixel 9.  ", "Pixel 9")]
    public void CharactersWindowsRefusesInAShareNameAreReplacedAndNothingIsEverEmpty(string raw, string expected) => Assert.Equal(expected, DriveNames.Share(raw));

    [Fact]
    public void NoNameEverGetsLongerThanTheLimit()
    {
        var rng = new Random(7);
        for (int i = 0; i < 500; i++)
        {
            var len = rng.Next(0, 80);
            var raw = new string(Enumerable.Range(0, len).Select(_ => "ab cd.:/\\é 😀"[rng.Next(12)]).ToArray());
            var share = DriveNames.Share(raw);
            Assert.InRange(share.Length, 1, DriveNames.MaxShare + 1);                         // +1: a name cut inside an emoji may keep its second half
            Assert.DoesNotContain(share, c => "\\/:*?\"<>|".Contains(c));
            Assert.Equal(share, share.Trim());
        }
    }
}

public class DriveStyleTests
{
    private const string Letters = DriveStyle.OwnLetters, Labels = DriveStyle.OwnLabels;
    private static string IconKey(char l) => DriveStyle.DrivesKey + "\\" + l + "\\DefaultIcon";
    private static string LabelKey(char l) => DriveStyle.DrivesKey + "\\" + l + "\\DefaultLabel";
    private static string MountKey(string share) => DriveStyle.MountPointsKey + "\\##psrv#" + share;

    private static (DriveStyle Style, MemoryShellStore Store, Func<int> Refreshes) Make()
    {
        var store = new MemoryShellStore(); int refreshes = 0;
        return (new DriveStyle(store, new FakeIcons(), () => refreshes++), store, () => refreshes);
    }

    [Fact]
    public void ADeviceDriveGetsItsPictureItsNameAndABookkeepingEntryOfOurs()
    {
        var (style, store, refreshes) = Make();
        style.Decorate('r', "realme narzo 20", "phone", "realme narzo 20");
        Assert.Equal("\"C:\\Icons\\drive-phone.ico\"", store.GetValue(IconKey('R'), ""));      // quoted, as the guides for the Drives key show
        Assert.Equal("realme narzo 20", store.GetValue(LabelKey('R'), ""));
        Assert.Equal("realme narzo 20", store.GetValue(MountKey("realme narzo 20"), DriveStyle.LabelValue));
        Assert.Equal("phone", store.GetValue(Letters, "R"));
        Assert.Equal(0, refreshes());                                                           // nothing was on screen yet: no redraw needed
    }

    [Fact]
    public void TheCommonStorageDriveIsNamedByItsLetterBecauseItIsNotANetworkDrive()
    {
        var (style, store, _) = Make();
        style.Decorate('P', "Common Storage", "common", null);
        Assert.Equal("\"C:\\Icons\\drive-common.ico\"", store.GetValue(IconKey('P'), ""));
        Assert.Equal("Common Storage", store.GetValue(DriveStyle.MountPointsKey + "\\P", DriveStyle.LabelValue));
        style.Undecorate('P', null);
        Assert.Empty(store.Dump());
    }

    [Fact]
    public void TakingADriveAwayRemovesEverythingItAddedAndNothingElse()
    {
        var (style, store, _) = Make();
        store.SetValue(@"Software\Classes\Applications\Explorer.exe\Drives\Z\DefaultIcon", "", "\"D:\\mine.ico\"");   // somebody else's picture on another letter
        store.SetValue(MountKey("Other"), DriveStyle.LabelValue, "Theirs");
        var before = store.Dump();
        style.Decorate('R', "Pixel", "phone", "Pixel");
        style.Decorate('S', "Tab", "tablet", "Tab");
        style.Undecorate('R', "Pixel"); style.Undecorate('S', "Tab");
        Assert.Equal(before, store.Dump());
    }

    [Fact]
    public void APictureTheUserChoseForThatLetterIsNeverReplacedOrRemoved()
    {
        var (style, store, refreshes) = Make();
        store.SetValue(IconKey('R'), "", "\"D:\\my-own.ico\"");
        style.Decorate('R', "Pixel", "phone", "Pixel");
        Assert.Equal("\"D:\\my-own.ico\"", store.GetValue(IconKey('R'), ""));
        Assert.Null(store.GetValue(Letters, "R"));
        style.Undecorate('R', "Pixel");
        Assert.Equal("\"D:\\my-own.ico\"", store.GetValue(IconKey('R'), ""));
        Assert.Equal(0, refreshes());
    }

    [Fact]
    public void ANameTheUserGaveTheDriveInExplorerIsNeverReplacedOrRemoved()
    {
        var (style, store, _) = Make();
        style.Decorate('R', "Pixel", "phone", "Pixel");
        store.SetValue(MountKey("Pixel"), DriveStyle.LabelValue, "My phone");                  // Rename in Explorer
        style.Decorate('R', "Pixel", "tablet", "Pixel");                                       // e.g. the kind changed
        Assert.Equal("My phone", store.GetValue(MountKey("Pixel"), DriveStyle.LabelValue));
        style.Undecorate('R', "Pixel");
        Assert.Equal("My phone", store.GetValue(MountKey("Pixel"), DriveStyle.LabelValue));
        Assert.Null(store.GetValue(Labels, "##psrv#Pixel"));

        // and a name that was there before we ever came
        var (style2, store2, _) = Make();
        store2.SetValue(MountKey("Pixel"), DriveStyle.LabelValue, "Earlier");
        style2.Decorate('R', "Pixel", "phone", "Pixel");
        Assert.Equal("Earlier", store2.GetValue(MountKey("Pixel"), DriveStyle.LabelValue));
        style2.Undecorate('R', "Pixel");
        Assert.Equal("Earlier", store2.GetValue(MountKey("Pixel"), DriveStyle.LabelValue));
    }

    [Fact]
    public void ADriveThatIsAlreadyOnScreenIsRedrawnOnlyWhenItsPictureOrNameReallyChanges()
    {
        var (style, store, refreshes) = Make();
        style.Decorate('R', "Pixel", "phone", "Pixel");
        style.Decorate('R', "Pixel", "phone", "Pixel"); style.Decorate('R', "Pixel", "phone", "Pixel");
        Assert.Equal(0, refreshes());                                                           // same again: nothing to redraw
        style.Decorate('R', "Pixel", "tablet", "Pixel");
        Assert.Equal(1, refreshes());
        Assert.Equal("\"C:\\Icons\\drive-tablet.ico\"", store.GetValue(IconKey('R'), ""));
        Assert.Equal("tablet", store.GetValue(Letters, "R"));
        style.Decorate('R', "Pixel", "tablet", "Pixel");
        Assert.Equal(1, refreshes());
    }

    [Fact]
    public void AKindWithoutAPictureStillGetsItsNameAndAFailingRedrawIsHarmless()
    {
        var store = new MemoryShellStore();
        var style = new DriveStyle(store, new FakeIcons(), () => throw new InvalidOperationException("Explorer isn't running"));
        style.Decorate('R', "Toaster", "toaster", "Toaster");
        Assert.Null(store.GetValue(IconKey('R'), ""));
        Assert.Equal("Toaster", store.GetValue(MountKey("Toaster"), DriveStyle.LabelValue));
        style.Decorate('R', "Toaster", "toaster", "Toaster");
        style.Decorate('S', "Pixel", "phone", "Pixel"); style.Decorate('S', "Pixel", "laptop", "Pixel");   // a redraw that throws must not escape
        Assert.Equal("\"C:\\Icons\\drive-laptop.ico\"", store.GetValue(IconKey('S'), ""));
    }

    [Fact]
    public void WhatACrashLeftBehindIsCleanedUpAtTheNextStartAndOnlyThat()
    {
        var store = new MemoryShellStore();
        store.SetValue(IconKey('Z'), "", "\"D:\\mine.ico\"");
        var before = store.Dump();
        var crashed = new DriveStyle(store, new FakeIcons());
        crashed.Decorate('R', "Pixel", "phone", "Pixel"); crashed.Decorate('P', "Common Storage", "common", null);
        Assert.NotEqual(before, store.Dump());
        new DriveStyle(store, new FakeIcons()).Reset();                                        // the next run starts with no knowledge but the records
        Assert.Equal(before, store.Dump());
    }

    [Fact]
    public void ARenamedDeviceGetsTheNewNameAndTheOldOneIsGone()
    {
        var (style, store, _) = Make();
        style.Decorate('R', "Pixel", "phone", "Pixel");
        style.Undecorate('R', "Pixel");
        style.Decorate('R', "Pixel 9 Pro", "phone", "Pixel 9 Pro");
        Assert.Null(store.GetValue(MountKey("Pixel"), DriveStyle.LabelValue));
        Assert.Equal("Pixel 9 Pro", store.GetValue(MountKey("Pixel 9 Pro"), DriveStyle.LabelValue));
        Assert.Equal("Pixel 9 Pro", store.GetValue(LabelKey('R'), ""));
    }
}

public sealed class FakeDecorator : IDriveDecorator
{
    public readonly List<string> Events = new(); public bool Throws;
    public void Decorate(char letter, string label, string kind, string? share) { Events.Add($"decorate {letter} {label} {kind} {share}"); if (Throws) throw new InvalidOperationException("registry is locked"); }
    public void Undecorate(char letter, string? share) { Events.Add($"undecorate {letter} {share}"); if (Throws) throw new InvalidOperationException("registry is locked"); }
}

public class DriveManagerStyleTests
{
    private static (DriveManager Mgr, FakeMounter Mounter, FakeDecorator Style) Manager(HubRig rig, TempDir dir)
    {
        var letters = new DriveLetterAllocator(new SqliteDriveLetterStore(rig.Db), () => new HashSet<char> { 'C' });
        var style = new FakeDecorator(); var mounter = new FakeMounter { Log = e => style.Events.Add(e) };           // one list: the order things happen in
        return (new DriveManager(rig.Hub, letters, mounter, dir["staging"]) { Decorator = style }, mounter, style);
    }

    [Fact]
    public void ThePictureIsSetBeforeTheDriveAppearsAndTakenAwayAfterItIsGone()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, style) = Manager(me, dir); using var _ = mgr;
        me.Hub.SetKind(pc.Id, "tablet");                               // chosen before pairing: the drive appears (pairing mounts it at once) with this picture
        pc.PairedBy(me); mgr.Reconcile();
        var letter = Assert.Single(mounter.Active).Letter;
        Assert.Equal(new[] { $"decorate {letter} PC tablet PC", $"mount {letter}" }, style.Events);

        style.Events.Clear(); me.Hub.Remove(pc.Id);
        Assert.Equal(new[] { $"dismount {letter}", $"undecorate {letter} PC" }, style.Events);
    }

    [Fact]
    public void EveryDriveIsUndecoratedWhenTheManagerStopsAndAFailedMountLeavesNothingBehind()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, style) = Manager(me, dir);
        mounter.Fail = _ => new InvalidOperationException("Windows couldn't create the drive");
        pc.PairedBy(me); mgr.Reconcile();
        Assert.Equal(2, style.Events.Count); Assert.StartsWith("decorate", style.Events[0]); Assert.StartsWith("undecorate", style.Events[1]);

        mounter.Fail = null; style.Events.Clear(); mgr.Retry();
        Assert.Single(mounter.Active);
        mgr.Dispose();
        Assert.StartsWith("undecorate", style.Events[^1]); Assert.Empty(mounter.Active);
    }

    [Fact]
    public void ABrokenPictureWriterNeverStopsADriveFromAppearing()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, style) = Manager(me, dir); using var _ = mgr;
        style.Throws = true;
        pc.PairedBy(me); mgr.Reconcile();
        Assert.Single(mounter.Active); Assert.Null(Assert.Single(mgr.Rows()).Problem);
        me.Hub.Remove(pc.Id); Assert.Empty(mounter.Active);
    }

    [Fact]
    public void ChangingTheKindChangesThePictureWithoutRemountingTheDrive()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, style) = Manager(me, dir); using var _ = mgr;
        me.Hub.SetKind(pc.Id, "phone"); pc.PairedBy(me); mgr.Reconcile();
        var letter = Assert.Single(mounter.Active).Letter; style.Events.Clear();
        me.Hub.SetKind(pc.Id, "laptop"); mgr.Reconcile();
        Assert.Equal(new[] { $"decorate {letter} PC laptop PC" }, style.Events);
        Assert.Equal(1, mounter.Mounts);
        style.Events.Clear(); mgr.Reconcile(); Assert.Empty(style.Events);                    // nothing changed: nothing is written again
    }

    [Fact]
    public void ARenamedDeviceGetsItsDriveBackUnderTheNewNameOnTheSameLetter()
    {
        using var pc = new HubRig("PC"); using var me = new HubRig("Laptop"); using var dir = new TempDir();
        var (mgr, mounter, style) = Manager(me, dir); using var _ = mgr;
        me.Hub.SetKind(pc.Id, "phone"); pc.PairedBy(me); mgr.Reconcile();
        var letter = Assert.Single(mounter.Active).Letter; style.Events.Clear();
        me.Hub.Trust.Put(me.Hub.Trust.Get(pc.Id)! with { Name = "Pixel 9 Pro" });
        mgr.Reconcile();
        var now = Assert.Single(mounter.Active);
        Assert.Equal(("Pixel 9 Pro", letter), (now.Label, now.Letter));
        Assert.Equal(new[] { $"dismount {letter}", $"undecorate {letter} PC", $"decorate {letter} Pixel 9 Pro phone Pixel 9 Pro", $"mount {letter}" }, style.Events);
    }
}
