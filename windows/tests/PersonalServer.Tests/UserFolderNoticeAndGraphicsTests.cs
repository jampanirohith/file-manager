using System.Collections.Concurrent;
using PersonalServer.Core.Data;
using PersonalServer.Core.Host;
using PersonalServer.Core.Hub;
using PersonalServer.Core.Platform;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Tests.Support;
using Xunit;

namespace PersonalServer.Tests;

/// <summary>Only the user's own folder is offered, and a device that changed Common Storage tells the others instead of everyone checking on a timer.</summary>
public class UserFolderTests
{
    private static DriveFacts Drive(string root, string type = "Fixed", string guid = "") => new(root, type, true, null, guid.Length == 0 ? null : "\\\\?\\Volume{" + guid + "}\\", false, false);
    private const string Profile = @"C:\Users\komal";

    [Fact]
    public void TheUserFolderIsOfferedFirstAndTheSystemDriveIsNot()
    {
        var places = UserFolderRules.Places(new[] { Drive("C:\\"), Drive("D:\\", guid: "abcdef12-0000-4000-8000-000000000001") }, Profile, "komal", "C:\\", _ => true);
        Assert.Equal(2, places.Count);
        Assert.Equal("Komal", places[0].Label); Assert.Equal(Profile + "\\", places[0].Root); Assert.StartsWith("u", places[0].Key); Assert.Equal(9, places[0].Key.Length);
        Assert.Equal("D:\\", places[1].Root);
        Assert.DoesNotContain(places, p => p.Root.StartsWith("C:", StringComparison.OrdinalIgnoreCase) && p.Root.Length <= 3);
    }

    [Fact]
    public void ADriveThatHoldsTheUserFolderIsNotOfferedWholeEither()
    {
        // Windows on C:, the user folder moved to D:: D: would show the whole drive and the folder again.
        var places = UserFolderRules.Places(new[] { Drive("C:\\"), Drive("D:\\"), Drive("E:\\") }, @"D:\Users\komal", "komal", "C:\\", _ => true);
        Assert.Equal(new[] { @"D:\Users\komal\", "E:\\" }, places.Select(p => p.Root).ToArray());
    }

    [Fact]
    public void WithoutAUserFolderOnlyTheOtherDrivesRemainAndNothingFails()
    {
        var places = UserFolderRules.Places(new[] { Drive("C:\\"), Drive("D:\\") }, Profile, "komal", "C:\\", _ => false);
        Assert.Equal(new[] { "D:\\" }, places.Select(p => p.Root).ToArray());
        Assert.Empty(UserFolderRules.Places(Array.Empty<DriveFacts>(), "", "", "C:\\"));
    }

    [Fact]
    public void TheKeyIsStableAndSafeAsAPathAndTheLabelIsReadable()
    {
        Assert.Equal(UserFolderRules.KeyFor(@"C:\Users\komal"), UserFolderRules.KeyFor(@"c:\users\KOMAL\"));
        Assert.NotEqual(UserFolderRules.KeyFor(@"C:\Users\komal"), UserFolderRules.KeyFor(@"C:\Users\other"));
        Assert.All(UserFolderRules.KeyFor(Profile), c => Assert.True(char.IsLetterOrDigit(c)));
        Assert.Equal("Komal", UserFolderRules.LabelFor("komal")); Assert.Equal("Komal", UserFolderRules.LabelFor(@"HP-VICTUS\komal")); Assert.Equal("User folder", UserFolderRules.LabelFor("  "));
    }

    [Theory]
    [InlineData(@"C:\Users\komal\AppData\Local\Google\Chrome\User Data\Default\Cookies", true)]
    [InlineData(@"C:\Users\komal\appdata", true)]
    [InlineData(@"C:\Users\komal\.ssh\id_ed25519", true)]
    [InlineData(@"C:\Users\komal\.aws\credentials", true)]
    [InlineData(@"C:\Users\komal\NTUSER.DAT", true)]
    [InlineData(@"C:\Users\komal\ntuser.dat.LOG1", true)]
    [InlineData(@"C:\Users\komal\Documents\report.docx", false)]
    [InlineData(@"C:\Users\komal\Documents\AppData\notes.txt", false)]       // only the top of the profile holds program data
    [InlineData(@"C:\Users\komal\Pictures", false)]
    [InlineData(@"C:\Users\other\AppData", false)]                          // not inside this profile at all (the share's root keeps it out anyway)
    [InlineData(@"C:\Users\komalx\AppData", false)]
    public void ProgramSignInsAndSettingsAreNeverShared(string path, bool isPrivate) => Assert.Equal(isPrivate, UserFolderRules.IsPrivate(Profile, path));

    [Fact]
    public void ADeviceSeesDocumentsAndPicturesButNotAppDataOrKeys()
    {
        using var t = new TempDir();
        t.Write("Documents/a.txt", "doc"); t.Write("Pictures/p.jpg", "pic"); t.Write("AppData/Local/Chrome/Cookies", "secret"); t.Write(".ssh/id_rsa", "key"); t.Write("NTUSER.DAT", "hive");
        var files = new LocalFolderHostFiles(t.Path, writable: false, excluded: p => UserFolderRules.IsPrivate(t.Path, p));
        Assert.Equal(new[] { "Documents", "Pictures" }, files.List("").Select(e => e.Name).ToArray());
        Assert.Equal(StorageKind.NotFound, Kind(() => files.List("AppData")));
        Assert.Equal(StorageKind.NotFound, Kind(() => files.Read("AppData/Local/Chrome/Cookies", 0, 10)));
        Assert.Equal(StorageKind.NotFound, Kind(() => files.Stat(".ssh/id_rsa")));
        Assert.Equal(StorageKind.NotFound, Kind(() => files.Read("NTUSER.DAT", 0, 10)));
        Assert.Equal("doc", System.Text.Encoding.UTF8.GetString(files.Read("Documents/a.txt", 0, 10)));
        Assert.DoesNotContain(files.Search("", "Cookies", 50), e => e.Name == "Cookies");
    }

    private static StorageKind Kind<T>(Func<T> f) { try { f(); } catch (StorageException e) { return e.Kind; } return (StorageKind)(-1); }

    [Fact]
    public void OnlyTheUserFolderIsSharedUntilTheOwnerChoosesMore()
    {
        using var db = AppDatabase.Open(":memory:");
        var shared = new SharedVolumes(new SettingsStore(db));
        var user = UserFolderRules.KeyFor(Profile);
        Assert.Equal(VolumeMode.ReadOnly, shared.ModeOf(user));
        Assert.Equal(VolumeMode.Off, shared.ModeOf("v0a1b2c3d")); Assert.Equal(VolumeMode.Off, shared.ModeOf("ld"));
        shared.Set("v0a1b2c3d", VolumeMode.ReadWrite);
        Assert.Equal(VolumeMode.ReadWrite, shared.ModeOf("v0a1b2c3d"));
        shared.Set(user, VolumeMode.Off);
        Assert.Equal(VolumeMode.Off, shared.ModeOf(user));
    }
}

public class NoticeTests
{
    private static void Eventually(string what, Func<bool> check) { var end = DateTime.UtcNow.AddSeconds(5); while (!check() && DateTime.UtcNow < end) Thread.Sleep(20); Assert.True(check(), what); }

    private static (HubRig A, HubRig B) PairedWithCommonStorage(bool watchB = false)
    {
        var a = new HubRig("PC A"); var b = new HubRig("PC B", watch: watchB);
        a.PairedBy(b);
        a.AnswerAll(true, RequestKind.CommonStorage); b.AnswerAll(true, RequestKind.CommonStorage);
        return (a, b);
    }

    [Fact]
    public void ANoticeReachesTheOtherPcAndNamesTheSenderAndTheKind()
    {
        var (a, b) = PairedWithCommonStorage(); using var _a = a; using var _b = b;
        var heard = new ConcurrentQueue<(string From, string Kind)>(); a.Hub.NoticeReceived += (id, kind) => heard.Enqueue((id, kind));
        var told = b.Hub.AnnounceCommonChange();
        Assert.Equal(new[] { a.Id }, told.Told.ToArray()); Assert.Empty(told.NotUnderstood); Assert.Empty(told.Unreachable);
        Eventually("A heard it", () => !heard.IsEmpty);
        Assert.True(heard.TryDequeue(out var one)); Assert.Equal((b.Id, Notice.KindCommon), one);
    }

    [Fact]
    public void AnAnnouncedChangeIsPulledByTheReceiverNotPushedByTheSender()
    {
        var (a, b) = PairedWithCommonStorage(); using var _a = a; using var _b = b;
        b.WriteCs("Docs/n.txt", "from B");
        b.Hub.AnnounceCommonChange();
        // A's scheduler is not running in this test; the notice made A want to sync with B only.
        Assert.False(File.Exists(a.CsFile("Docs/n.txt")));
        var state = a.Hub.Sync.RunNow(b.Id)!;
        Assert.Null(state.Problem);
        Assert.Equal("from B", File.ReadAllText(a.CsFile("Docs/n.txt")));
    }

    [Fact]
    public void AChangeInTheCommonStorageFolderTellsTheOtherDeviceByItselfAfterAShortPause()
    {
        var (a, b) = PairedWithCommonStorage(watchB: true); using var _a = a; using var _b = b;
        var heard = new ConcurrentQueue<string>(); a.Hub.NoticeReceived += (id, kind) => heard.Enqueue(id + "|" + kind);
        b.WriteCs("fresh.txt", "new");
        Eventually("a notice came with no one asking", () => heard.Contains(b.Id + "|" + Notice.KindCommon));
        Assert.Single(heard.Distinct());
    }

    [Fact]
    public void ADeviceThatIsNotPartOfCommonStorageCannotSendOrBeToldCommonStorageNotices()
    {
        using var a = new HubRig("PC A"); using var b = new HubRig("PC B");
        a.PairedBy(b);                                                               // paired, but nobody agreed to Common Storage
        var heard = 0; a.Hub.NoticeReceived += (_, _) => Interlocked.Increment(ref heard);
        var rpc = b.Hub.Links.Get(a.Id);
        var e = Assert.Throws<StorageException>(() => rpc.Call(Notice.Changed, new Dictionary<string, string> { [Notice.FieldKind] = Notice.KindCommon }));
        Assert.Equal(StorageKind.Denied, e.Kind);
        Assert.Equal(StorageKind.Invalid, Assert.Throws<StorageException>(() => rpc.Call(Notice.Changed, new Dictionary<string, string> { [Notice.FieldKind] = "nonsense" })).Kind);
        Assert.Equal(StorageKind.Invalid, Assert.Throws<StorageException>(() => rpc.Call(Notice.Changed)).Kind);
        Assert.Equal(0, heard);
        Assert.Equal(Notice.ChangedR, rpc.Call(Notice.Changed, new Dictionary<string, string> { [Notice.FieldKind] = Notice.KindFiles }).Type);   // "files changed" tells nothing a paired device could not see
    }

    [Fact]
    public void ABurstOfNoticesFromOneDeviceIsOneNotice()
    {
        var (a, b) = PairedWithCommonStorage(); using var _a = a; using var _b = b;
        int n = 0; a.Hub.NoticeReceived += (_, _) => Interlocked.Increment(ref n);
        for (int i = 0; i < 5; i++) b.Hub.AnnounceCommonChange();
        Eventually("heard", () => Volatile.Read(ref n) >= 1);
        Assert.Equal(1, Volatile.Read(ref n));
    }

    [Fact]
    public void ADeviceThatIsAwayIsNotTold()
    {
        var (a, b) = PairedWithCommonStorage(); using var _b = b;
        a.Dispose();
        var told = b.Hub.AnnounceCommonChange(5_000);
        Assert.Empty(told.Told); Assert.Equal(new[] { a.Id }, told.Unreachable.ToArray());
    }

    [Fact]
    public void NothingChecksOnAShortTimerAnyMore()
    {
        Assert.True(SyncScheduler.IntervalMs >= 600_000, "the periodic check is only a safety net: 10 minutes or more");
        Assert.Equal(80, Notice.Changed); Assert.Equal(81, Notice.ChangedR); Assert.Equal("cs", Notice.KindCommon); Assert.Equal("files", Notice.KindFiles); Assert.Equal("kind", Notice.FieldKind);
    }
}

/// <summary>The app must not wake the discrete graphics chip (NVIDIA "applications preventing display mode change") and must never overwrite the owner's own graphics choice.</summary>
public class GraphicsRulesTests
{
    [Fact]
    public void WithNothingStoredPowerSavingIsAsked()
    {
        Assert.Equal("GpuPreference=1;", GraphicsRules.ValueToStore(null));
        Assert.Equal("GpuPreference=1;", GraphicsRules.ValueToStore(""));
        Assert.Equal("GpuPreference=1;", GraphicsRules.ValueToStore("   "));
    }

    [Theory]
    [InlineData("GpuPreference=2;")]                       // the owner picked High performance in Windows' Graphics settings
    [InlineData("GpuPreference=0;")]
    [InlineData("GpuPreference=1;")]                       // already ours
    [InlineData("SwapEffectUpgradeEnable=1;GpuPreference=2;")]
    [InlineData("gpupreference=2;")]
    public void AChoiceTheOwnerAlreadyMadeIsNeverChanged(string existing) => Assert.Null(GraphicsRules.ValueToStore(existing));

    [Fact]
    public void OtherWindowsGraphicsOptionsAreKeptAndPowerSavingIsAddedAfterThem()
    {
        Assert.Equal("SwapEffectUpgradeEnable=1;GpuPreference=1;", GraphicsRules.ValueToStore("SwapEffectUpgradeEnable=1;"));
        Assert.Equal("SwapEffectUpgradeEnable=1;GpuPreference=1;", GraphicsRules.ValueToStore("SwapEffectUpgradeEnable=1"));
    }

    [Fact]
    public void UninstallingTakesBackOnlyWhatWasAdded()
    {
        Assert.Equal("", GraphicsRules.AfterRemoving("GpuPreference=1;"));
        Assert.Equal("SwapEffectUpgradeEnable=1;", GraphicsRules.AfterRemoving("SwapEffectUpgradeEnable=1;GpuPreference=1;"));
        Assert.Equal("GpuPreference=2;", GraphicsRules.AfterRemoving("GpuPreference=2;"));                         // the owner's own choice stays
        Assert.Equal("SwapEffectUpgradeEnable=1;GpuPreference=2;", GraphicsRules.AfterRemoving("SwapEffectUpgradeEnable=1;GpuPreference=2;"));
        Assert.Equal("", GraphicsRules.AfterRemoving(null));
        Assert.True(GraphicsRules.IsOurs("GpuPreference=1;")); Assert.True(GraphicsRules.IsOurs("SwapEffectUpgradeEnable=1;GpuPreference=1;"));
        Assert.False(GraphicsRules.IsOurs("GpuPreference=2;")); Assert.False(GraphicsRules.IsOurs(null)); Assert.False(GraphicsRules.IsOurs("SwapEffectUpgradeEnable=1;"));
    }

    [Fact]
    public void ThereIsAWayToAskForHardwareDrawingButItIsNeverTheDefault()
    {
        Assert.False(GraphicsRules.HardwareRequested(Array.Empty<string>(), null));
        Assert.False(GraphicsRules.HardwareRequested(new[] { "--minimized" }, "0"));
        Assert.True(GraphicsRules.HardwareRequested(new[] { "--hardware-graphics" }, null));
        Assert.True(GraphicsRules.HardwareRequested(new[] { "--HARDWARE-GRAPHICS" }, null));
        Assert.True(GraphicsRules.HardwareRequested(Array.Empty<string>(), "1"));
    }

    [Fact]
    public void TheRegistryKeyIsThePerUserOneWindowsGraphicsSettingsUses() => Assert.Equal(@"Software\Microsoft\DirectX\UserGpuPreferences", GraphicsRules.RegistryKey);
}

/// <summary>Source checks for the things a unit test can't see on screen. They keep a later edit from quietly bringing the old behaviour back.</summary>
public class SourceGuardTests
{
    private static string Root { get { var d = AppContext.BaseDirectory; while (d is not null && !File.Exists(Path.Combine(d, "PersonalServer.sln"))) d = Path.GetDirectoryName(d); return d ?? throw new InvalidOperationException("project root not found"); } }
    private static string Read(string rel) => File.ReadAllText(Path.Combine(Root, rel.Replace('/', Path.DirectorySeparatorChar)));

    [Fact]
    public void TheTrayPanelIsClosedForGoodNotKeptHidden()
    {
        var fly = Read("src/PersonalServer.App/Views/FlyoutWindow.cs");
        Assert.DoesNotContain("Hide()", fly);
        Assert.Contains("Close()", fly);
        var ctl = Read("src/PersonalServer.App/AppController.cs");
        Assert.DoesNotContain("??= new FlyoutWindow", ctl);
        Assert.Contains("_flyout = null", ctl);
    }

    [Fact]
    public void TheAppDrawsWithTheProcessorAndAsksWindowsForThePowerSavingChipBeforeAnyWindowExists()
    {
        var ctl = Read("src/PersonalServer.App/AppController.cs");
        int render = ctl.IndexOf("RenderOptions.ProcessRenderMode", StringComparison.Ordinal), app = ctl.IndexOf("new Application", StringComparison.Ordinal);
        Assert.True(render > 0 && app > render, "software drawing is chosen before the Application (and so any window) is made");
        Assert.Contains("RenderMode.SoftwareOnly", ctl);
        Assert.Contains("GraphicsPreference.EnsurePowerSaving", ctl);
        var prog = Read("src/PersonalServer.App/Program.cs");
        Assert.Contains("--set-graphics-preference", prog); Assert.Contains("--remove-graphics-preference", prog);
        var iss = Read("installer/PersonalServer.iss");
        Assert.Contains("--set-graphics-preference", iss); Assert.Contains("--remove-graphics-preference", iss);
    }

    [Fact]
    public void NoBlurredShadowsAndNoRunningAnimationsAreLeft()
    {
        foreach (var f in new[] { "Theme.cs", "Ui.cs", "FlyoutWindow.cs", "MainWindow.cs", "Cards.cs" })
        {
            var p = Path.Combine(Root, "src", "PersonalServer.App", "Views", f); if (!File.Exists(p)) continue;
            var text = File.ReadAllText(p);
            Assert.DoesNotContain("DropShadowEffect", text); Assert.DoesNotContain("BlurEffect", text); Assert.DoesNotContain("Storyboard", text); Assert.DoesNotContain("CompositionTarget", text);
        }
    }

    [Fact]
    public void EveryButtonStyleShowsHoverPressedDisabledAndAKeyboardRingAndADisabledButtonDoesNotReactToThePointer()
    {
        var t = Read("src/PersonalServer.App/Views/Theme.cs");
        foreach (var style in new[] { "PsButton", "PsIconButton", "PsFab", "PsMenuItem" })
        {
            int at = t.IndexOf($"x:Key=\"{style}\"", StringComparison.Ordinal); Assert.True(at > 0, style);
            int end = t.IndexOf("</Style>", at, StringComparison.Ordinal); var body = t.Substring(at, end - at);
            Assert.Contains("IsMouseOver", body); Assert.Contains("IsPressed", body); Assert.Contains("IsEnabled", body);
            Assert.Contains("Value=\"Arrow\"", body);                                 // no hand pointer on a disabled button
        }
        Assert.Contains("FocusVisualStyle", t);
    }

    [Fact]
    public void TheWindowsDriveIsNotOfferedAndTheUserFolderIsTheDefault()
    {
        Assert.Contains("UserFolderRules.Places", Read("src/PersonalServer.Windows/Volumes/WindowsVolumes.cs"));
        Assert.Contains("Volumes.IsPrivate", Read("src/PersonalServer.App/Services/AppHost.cs"));
    }

    [Fact]
    public void EveryDriveIconIsThereAndReadable()
    {
        foreach (var kind in new[] { "phone", "tablet", "laptop", "desktop", "common" })
        {
            var bytes = File.ReadAllBytes(Path.Combine(Root, "src", "PersonalServer.Windows", "Shell", "DriveIcons", $"drive-{kind}.ico"));
            Assert.Equal(0, BitConverter.ToUInt16(bytes, 0)); Assert.Equal(1, BitConverter.ToUInt16(bytes, 2));
            int count = BitConverter.ToUInt16(bytes, 4); Assert.True(count >= 8, kind + " has the usual sizes");
            for (int i = 0; i < count; i++) { int len = BitConverter.ToInt32(bytes, 6 + i * 16 + 8), off = BitConverter.ToInt32(bytes, 6 + i * 16 + 12); Assert.True(off + len <= bytes.Length); Assert.Equal(0x89, bytes[off]); }
        }
    }
}
