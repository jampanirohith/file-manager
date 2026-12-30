using System.Net;
using System.Text;
using System.Windows;
using PersonalServer.Core.Data;
using PersonalServer.Core.Discovery;
using PersonalServer.Core.Drives;
using PersonalServer.Core.Hub;
using PersonalServer.Core.Platform;
using PersonalServer.Filesystem;
using PersonalServer.Protocol;
using PersonalServer.Sync;
using PersonalServer.Windows.Identity;
using PersonalServer.Windows.Network;
using PersonalServer.Windows.Session;
using PersonalServer.Windows.Shell;
using PersonalServer.Windows.Volumes;
using HubType = PersonalServer.Core.Hub.Hub;

namespace PersonalServer.App.Services;

public sealed record VolumeRow(string Key, string Label, string Root, VolumeMode Mode);
public sealed record UploadRow(string DeviceId, string DeviceName, string JobId, string Name, long Size, JobState State, string? Error);
public sealed record AddressRow(string Adapter, string Address);

/// <summary>Everything about this PC and its settings that a screen shows. Read in the background, never by a screen.</summary>
public sealed record HostFacts
{
    public string DeviceName { get; init; } = "";
    public string DeviceId { get; init; } = "";
    /// <summary>What this PC is: <c>laptop</c> when it has a battery, otherwise <c>desktop</c>.</summary>
    public string Kind { get; init; } = "desktop";
    public int Port { get; init; }
    public bool DiscoveryRunning { get; init; }
    public string DiscoveryProblem { get; init; } = "";
    public bool SharingEnabled { get; init; }
    public bool SyncPaused { get; init; }

    public bool CommonEnabled { get; init; }
    public string CommonFolder { get; init; } = "";
    public string? CommonProblem { get; init; }
    public int CommonFiles { get; init; }
    public long CommonBytes { get; init; }
    public long CommonScanAt { get; init; }
    public IReadOnlyList<BlockedItem> Blocked { get; init; } = Array.Empty<BlockedItem>();
    public char? CommonLetter { get; init; }
    public string? CommonDriveProblem { get; init; }
    public RecycleCheck CommonCheck { get; init; } = new(RecycleCheckResult.NotRun, "Not checked yet.", DateTime.MinValue);

    public bool ShowAsDrive { get; init; } = true;
    public bool RemoteDrives { get; init; } = true;
    /// <summary><c>network</c> (the default: Explorer treats the drive like a network share and stays light) or <c>disk</c>.</summary>
    public string DriveStyle { get; init; } = "network";
    public string? WinFspMissing { get; init; }
    public bool? FirewallOpen { get; init; }

    public IReadOnlyList<VolumeRow> Volumes { get; init; } = Array.Empty<VolumeRow>();
    public IReadOnlyList<UploadRow> Uploads { get; init; } = Array.Empty<UploadRow>();
    public IReadOnlyList<string> Nearby { get; init; } = Array.Empty<string>();
    public PairingInvite? Invite { get; init; }
    public IReadOnlyList<AddressRow> Addresses { get; init; } = Array.Empty<AddressRow>();

    public string ThemeMode { get; init; } = "light";
    public bool Autostart { get; init; }
    public bool NotifyPairing { get; init; } = true;
    public bool NotifyRequests { get; init; } = true;
    public bool NotifyProblems { get; init; } = true;
}

/// <summary>
/// Everything the screens show at one moment, read once so a screen never mixes two moments. It is built on a background thread: a screen only ever receives a finished
/// copy, so the window can never wait for the database, the network, a drive that is being mounted or a disk that is slow.
/// </summary>
public sealed record AppState(IReadOnlyList<PeerInfo> Peers, IReadOnlyList<DriveRow> Drives, IReadOnlyList<PermissionRequest> Requests, StatusLine Status, HostFacts Host)
{
    /// <summary>Changes whenever something a screen shows has changed, so a screen isn't redrawn (and keyboard focus isn't disturbed) when nothing did.</summary>
    public string Fingerprint { get; init; } = "";

    public static AppState Empty { get; } = new(Array.Empty<PeerInfo>(), Array.Empty<DriveRow>(), Array.Empty<PermissionRequest>(),
        new StatusLine(StatusLevel.Idle, "Starting…", ""), new HostFacts());

    public DriveRow? DriveOf(string deviceId) => Drives.FirstOrDefault(d => d.DeviceId == deviceId);
}

public sealed record SelfTestItem(string Name, bool Ok, string Detail);

/// <summary>A value that is read on a background thread when it is older than <c>ttl</c>; callers always get the last value at once.</summary>
internal sealed class Cached<T>
{
    private readonly Func<T> _read; private readonly long _ttl; private readonly Action _changed; private readonly string _what;
    private T _value; private long _at; private int _busy;

    public Cached(Func<T> read, T initial, long ttlMs, Action changed, string what) { _read = read; _value = initial; _ttl = ttlMs; _changed = changed; _what = what; _at = long.MinValue / 2; }

    public T Get()
    {
        if (Environment.TickCount64 - _at >= _ttl && Interlocked.CompareExchange(ref _busy, 1, 0) == 0)
            Task.Run(() =>
            {
                try { _value = _read(); }
                catch (Exception e) { Log.Warn($"Reading {_what} failed: {e.Message}"); }
                finally { _at = Environment.TickCount64; Volatile.Write(ref _busy, 0); }
                try { _changed(); } catch (Exception) { }
            });
        return _value;
    }

    public void Expire() => _at = long.MinValue / 2;
}

/// <summary>
/// The composition root: builds the engine (Core), the Windows layer and the WinFsp drives and connects them. The screens only talk to this class, and only ever read
/// <see cref="State"/>, which is a finished copy rebuilt by one background worker whenever something changes. Anything a button does that touches the database, the
/// network or a drive runs through <see cref="Do(Action, Action?)"/>, so a click never waits.
/// </summary>
public sealed class AppHost : IDisposable
{
    public AppPaths Paths { get; }
    public AppDatabase Db { get; }
    public HubType Hub { get; }
    public WindowsRecycler Recycler { get; } = new();
    public DosDrives Dos { get; } = new();
    public DriveLetterAllocator Letters { get; }
    public CommonStorageDrive CommonDrive { get; }
    public DriveManager Drives { get; }
    /// <summary>The pictures and names File Explorer shows for the drives (phone, tablet, laptop, desktop, Common Storage).</summary>
    public DriveStyle ExplorerStyle { get; }
    public WinFspMounter Mounter { get; }
    public WindowsVolumes Volumes { get; }
    public string DiscoveryProblem { get; } = "";

    /// <summary>Raised on a background thread whenever anything the screens show may have changed.</summary>
    public event Action? Changed;
    public event Action<TrustedDevice>? Paired;

    private readonly IMdnsTransport? _transport;
    private readonly Timer _tick;
    private readonly Cached<IReadOnlyList<VolumeInfo>?> _volumes;
    private readonly Cached<IReadOnlyList<AddressRow>> _addresses;
    private readonly Cached<(int Files, long Bytes, IReadOnlyList<BlockedItem> Blocked)> _common;
    private readonly Cached<bool> _autostart;
    private readonly string _thisKind;
    private DriveManager? _drives;
    private volatile AppState _state = AppState.Empty;
    private volatile bool _networkStyle = true, _disposed;
    private volatile int _firewall; // 0 unknown, 1 open, 2 blocked
    private bool? _firewallOpen => _firewall switch { 1 => true, 2 => false, _ => null };
    private int _dirty, _busy, _firewallBusy; private long _firewallChecked;

    public AppHost(AppPaths paths)
    {
        Paths = paths;
        Db = AppDatabase.Open(paths.Database);
        _thisKind = ThisPcKind();
        _addresses = new(ReadAddresses, Array.Empty<AddressRow>(), 15_000, Poke, "this PC's addresses");
        _common = new(ReadCommon, (0, 0, Array.Empty<BlockedItem>()), 3_000, Poke, "Common Storage");
        _autostart = new(() => { try { return Startup.IsEnabled(); } catch (Exception) { return false; } }, false, 5_000, Poke, "the start-up setting");
        try
        {
            var signer = DeviceKey.OpenOrCreate();
            Letters = new DriveLetterAllocator(new SqliteDriveLetterStore(Db),
                () => WindowsVolumes.LettersInUse().Except(Dos.Mapped.Keys).Except(_drives?.MountedLetters() ?? new HashSet<char>()).ToHashSet());
            Volumes = new WindowsVolumes(c => Dos.IsOurs(c) || (_drives?.MountedLetters().Contains(c) ?? false));
                _volumes = new(() => Volumes.Volumes(), null, 10_000, Poke, "this PC's drives");
            try { var t = new UdpMdnsTransport(); t.Start(); _transport = t; }
            catch (Exception e) { DiscoveryProblem = e.Message; Log.Warn("Device discovery isn't available: " + e.Message); }

            var hidden = new[] { paths.Data };
            Hub = new HubType(signer, Db, Recycler, Volumes, new HubOptions
            {
                Transport = _transport, DiscoveryProblem = DiscoveryProblem, Bind = IPAddress.Any,
                DefaultCommonStorageFolder = paths.DefaultCommonStorage, LongPaths = Startup.LongPathsEnabled,
                ExcludeFromSharing = p => Exclusions.IsInside(p, hidden) || Volumes.IsPrivate(p),
            });
            _networkStyle = Hub.Settings.Get(Keys.DriveStyle) != "disk";
            Mounter = new WinFspMounter(() => _networkStyle);
            ExplorerStyle = new DriveStyle(new ExplorerShellStore(), new DriveIconFiles(Path.Combine(paths.Data, "icons")),
                () => { try { ShellRefresh.IconsChanged(); } catch (Exception) { } });
            try { ExplorerStyle.Reset(); } catch (Exception e) { Log.Warn("Clearing the drive pictures an earlier run left behind: " + e.Message); }     // nothing is mounted yet, so nothing of ours should be set
            CommonDrive = new CommonStorageDrive(Dos, Letters) { Decorator = ExplorerStyle };
            Drives = _drives = new DriveManager(Hub, Letters, Mounter, paths.Staging, background: true) { Decorator = ExplorerStyle };
            Hub.Changed += Poke;
            Hub.Paired += d => { try { Paired?.Invoke(d); } catch (Exception e) { Log.Error("Pairing handler failed", e); } };
            CommonDrive.Changed += Poke;
            Drives.Changed += Poke;
            Hub.Start();
            Log.Info($"Started. Listening on port {Hub.Port}; discovery {(Hub.DiscoveryRunning ? "on" : "off")}; WinFsp {(Mounter.Unavailable is null ? "installed" : "not installed")}.");
        }
        catch (Exception)
        {
            try { Hub?.Dispose(); } catch (Exception) { }
            try { _transport?.Dispose(); } catch (Exception) { }
            Db.Dispose();
            throw;
        }
        try { _state = Build(); } catch (Exception e) { Log.Error("The first look at the settings failed", e); }
        Poke();
        _tick = new Timer(_ => Poke(), null, 10_000, 10_000);
    }

    // ---- The worker ----------------------------------------------------------------------------------------------------

    /// <summary>Something changed (any thread, any time, as often as you like): one worker brings the drives and the snapshot up to date and tells the screens.</summary>
    public void Poke()
    {
        if (_disposed) return;
        Interlocked.Exchange(ref _dirty, 1);
        if (Interlocked.CompareExchange(ref _busy, 1, 0) != 0) return;
        Task.Run(Work);
    }

    private void Work()
    {
        try
        {
            while (Interlocked.Exchange(ref _dirty, 0) == 1 && !_disposed)
            {
                try { Reconcile(); } catch (Exception e) { Log.Error("Updating drives failed", e); }
                try { _state = Build(); } catch (Exception e) { Log.Error("Reading the current state failed", e); }
                try { Changed?.Invoke(); } catch (Exception e) { Log.Error("A change handler failed", e); }
                if (!_disposed) Thread.Sleep(120);                      // a burst of changes is shown as one
            }
        }
        finally
        {
            Interlocked.Exchange(ref _busy, 0);
            if (Volatile.Read(ref _dirty) == 1 && !_disposed) Poke();
        }
    }

    private void Reconcile()
    {
        CommonDrive.Apply(Hub.CommonStorageEnabled && Hub.CommonStorageProblem is null, Hub.CommonStorageFolder, ShowAsDriveSetting());
        Drives.Kick();                                                  // mounting happens on the drive manager's own worker
        if (Environment.TickCount64 - _firewallChecked > 60_000) RefreshFirewall();
    }

    private bool ShowAsDriveSetting() => Hub.Settings.GetBool(Keys.ShowAsDrive, true);

    /// <summary>Asks Windows Firewall whether this program is allowed (in the background; the answer arrives with the next snapshot).</summary>
    public void RefreshFirewall()
    {
        if (Interlocked.CompareExchange(ref _firewallBusy, 1, 0) != 0) return;
        _firewallChecked = Environment.TickCount64;
        Task.Run(() =>
        {
            try { ReadFirewall(); } finally { Volatile.Write(ref _firewallBusy, 0); Poke(); }
        });
    }

    private bool? ReadFirewall()
    {
        try { _firewall = Firewall.IsOpen(Paths.ExePath) ? 1 : 2; }
        catch (Exception e) { _firewall = 0; Log.Warn("Couldn't read the firewall rules: " + e.Message); }
        return _firewallOpen;
    }

    // ---- What the screens read -------------------------------------------------------------------------------------

    /// <summary>The latest finished snapshot. Returns at once, from any thread.</summary>
    public AppState State() => _state;

    private static T Safe<T>(Func<T> read, T fallback, string what)
    {
        try { return read(); } catch (Exception e) { Log.Warn($"Reading {what} failed: {e.Message}"); return fallback; }
    }

    private AppState Build()
    {
        var previous = _state;
        var peers = Safe(() => Hub.Peers(), previous.Peers, "the devices");
        var rows = Safe(() => Drives.Rows(), previous.Drives, "the drives");
        var requests = Safe(() => Hub.Requests.Pending(), previous.Requests, "the questions");
        var facts = Facts(rows, peers, previous.Host);
        var status = StatusOf(peers, rows, requests.Count, facts);
        var s = new AppState(peers, rows, requests, status, facts);
        return s with { Fingerprint = FingerprintOf(s) };
    }

    private HostFacts Facts(IReadOnlyList<DriveRow> rows, IReadOnlyList<PeerInfo> peers, HostFacts last)
    {
        var settings = Hub.Settings;
        var (files, bytes, blocked) = Hub.CommonStorageEnabled ? _common.Get() : (0, 0L, Array.Empty<BlockedItem>() as IReadOnlyList<BlockedItem>);
        var uploads = new List<UploadRow>();
        foreach (var r in rows)
        {
            try
            {
                if (Drives.VolumeOf(r.DeviceId) is not { } vol) continue;
                foreach (var j in vol.Uploads.Jobs()) uploads.Add(new UploadRow(r.DeviceId, r.DeviceName, j.Id, j.Name, j.Size, j.State, j.LastError));
            }
            catch (Exception e) { Log.Warn("Reading the waiting files failed: " + e.Message); }
        }
        string style = settings.Get(Keys.DriveStyle) == "disk" ? "disk" : "network"; _networkStyle = style == "network";
        return new HostFacts
        {
            DeviceName = Safe(() => Hub.DeviceName, last.DeviceName, "this PC's name"), DeviceId = Hub.DeviceId, Kind = _thisKind,
            Port = Hub.Port, DiscoveryRunning = Hub.DiscoveryRunning, DiscoveryProblem = DiscoveryProblem,
            SharingEnabled = Safe(() => Hub.SharingEnabled, last.SharingEnabled, "sharing"), SyncPaused = Safe(() => Hub.SyncPaused, last.SyncPaused, "the pause setting"),
            CommonEnabled = Hub.CommonStorageEnabled, CommonFolder = Hub.CommonStorageFolder, CommonProblem = Hub.CommonStorageProblem,
            CommonFiles = files, CommonBytes = bytes, CommonScanAt = Hub.Engine?.LastScanAt ?? 0, Blocked = blocked,
            CommonLetter = CommonDrive.Letter, CommonDriveProblem = CommonDrive.Problem, CommonCheck = CommonDrive.Check,
            ShowAsDrive = ShowAsDriveSetting(), RemoteDrives = Drives.Enabled, DriveStyle = style, WinFspMissing = Mounter.Unavailable, FirewallOpen = _firewallOpen,
            Volumes = (_volumes.Get() ?? Array.Empty<VolumeInfo>()).Select(v => new VolumeRow(v.Key, v.Label, v.Root, Safe(() => Hub.Shared.ModeOf(v.Key), VolumeMode.ReadOnly, "a drive's sharing"))).ToList(), Uploads = uploads,
            Nearby = Safe(() => (IReadOnlyList<string>)Hub.Nearby().Select(n => n.Instance).ToList(), last.Nearby, "devices nearby"),
            Invite = Hub.CurrentInvite(), Addresses = _addresses.Get(),
            ThemeMode = settings.Get(Keys.ThemeMode) is { Length: > 0 } m ? m : "light", Autostart = _autostart.Get(),
            NotifyPairing = settings.GetBool(Keys.NotifyPairing, true), NotifyRequests = settings.GetBool(Keys.NotifyRequests, true), NotifyProblems = settings.GetBool(Keys.NotifyProblems, true),
        };
    }

    private IReadOnlyList<AddressRow> ReadAddresses()
    {
        var list = new List<AddressRow>();
        foreach (var nic in Nics.Current().Where(n => n.IsUp && !Nics.IsVirtual(n)).OrderBy(Nics.Rank))
            foreach (var ep in Nics.LocalEndpoints(new[] { nic }, Hub.Port)) list.Add(new AddressRow(nic.Name, ep.Host + ":" + ep.Port));
        return list;
    }

    private (int, long, IReadOnlyList<BlockedItem>) ReadCommon()
    {
        var e = Hub.Engine;
        return e is null ? (0, 0L, Array.Empty<BlockedItem>()) : (e.LiveFileCount(), e.LiveBytes(), e.Blocked());
    }

    private static string ThisPcKind()
    {
        try { return System.Windows.Forms.SystemInformation.PowerStatus.BatteryChargeStatus.HasFlag(System.Windows.Forms.BatteryChargeStatus.NoSystemBattery) ? "desktop" : "laptop"; }
        catch (Exception) { return "desktop"; }
    }

    private static string FingerprintOf(AppState s)
    {
        var sb = new StringBuilder(1024);
        foreach (var p in s.Peers)
            sb.Append(p.Device.DeviceId).Append(p.Device.Name).Append(p.Kind).Append(p.Online).Append(p.Connected).Append(p.Device.CommonStorage).Append(p.Device.MayBrowse).Append(p.Device.MayChange)
              .Append(p.Sync.Running).Append(p.Sync.Progress?.Done).Append(p.Sync.Progress?.Total).Append(p.Sync.Problem).Append(p.Sync.LastOkAt).Append(p.Sync.LastReport?.Conflicts).Append('|');
        foreach (var r in s.Drives) sb.Append(r).Append('|');
        foreach (var q in s.Requests) sb.Append(q.Id).Append('|');
        sb.Append(s.Status.Level).Append(s.Status.Headline).Append(s.Status.Detail);
        var h = s.Host;
        sb.Append(h.DeviceName).Append(h.Kind).Append(h.Port).Append(h.DiscoveryRunning).Append(h.SharingEnabled).Append(h.SyncPaused)
          .Append(h.CommonEnabled).Append(h.CommonFolder).Append(h.CommonProblem).Append(h.CommonFiles).Append(h.CommonBytes).Append(h.CommonScanAt).Append(h.Blocked.Count)
          .Append(h.CommonLetter).Append(h.CommonDriveProblem).Append(h.CommonCheck.Result).Append(h.CommonCheck.At.Ticks)
          .Append(h.ShowAsDrive).Append(h.RemoteDrives).Append(h.DriveStyle).Append(h.WinFspMissing).Append(h.FirewallOpen)
          .Append(h.ThemeMode).Append(h.Autostart).Append(h.NotifyPairing).Append(h.NotifyRequests).Append(h.NotifyProblems).Append(h.Invite?.TypedCode);
        foreach (var v in h.Volumes) sb.Append(v.Key).Append(v.Label).Append(v.Mode).Append('|');
        foreach (var u in h.Uploads) sb.Append(u.JobId).Append(u.State).Append(u.Error).Append('|');
        foreach (var n in h.Nearby) sb.Append(n).Append('|');
        foreach (var a in h.Addresses) sb.Append(a.Address).Append('|');
        return sb.ToString();
    }

    private static StatusLine StatusOf(IReadOnlyList<PeerInfo> peers, IReadOnlyList<DriveRow> rows, int requests, HostFacts h)
    {
        string? syncProblem = null;
        foreach (var p in peers.Where(p => p.Device.CommonStorage && p.Online))
        {
            if (p.Sync.Problem is { Length: > 0 } pr) { syncProblem = pr; break; }
            if (p.Sync.LastReport is { Failed.Count: > 0 } r) { syncProblem = Fmt(r.Failed.Count); break; }
        }
        return StatusSummary.Of(new StatusFacts(
            Devices: peers.Count, DevicesOnline: peers.Count(p => p.Online), Requests: requests,
            CommonStorageOn: h.CommonEnabled, CommonStorageProblem: h.CommonProblem ?? (h.CommonEnabled ? h.CommonDriveProblem : null),
            Syncing: peers.Count(p => p.Sync.Running), SyncProblem: syncProblem,
            UploadsWaiting: rows.Sum(r => r.Uploading), UploadsNeedAttention: rows.Sum(r => r.NeedsAttention),
            Paused: h.SyncPaused, SharingOn: h.SharingEnabled, FirewallClosed: h.FirewallOpen == false,
            DriveProblem: h.RemoteDrives && h.WinFspMissing is null ? rows.FirstOrDefault(r => r.Problem is { Length: > 0 })?.Problem : null));

        static string Fmt(int n) => n == 1 ? "1 item couldn't be synced yet. It will be tried again." : $"{n} items couldn't be synced yet. They will be tried again.";
    }

    // ---- Actions: none of these waits for the database, the network or a drive -----------------------------------------------

    /// <summary>Runs work on a background thread, then brings the screens up to date and (on the screen thread) calls <paramref name="done"/>.</summary>
    public void Do(Action work, Action? done = null)
    {
        var dispatcher = Application.Current?.Dispatcher;
        Task.Run(() =>
        {
            try { work(); } catch (Exception e) { Log.Error("An action failed", e); }
            Poke();
            if (done is not null) { try { dispatcher?.BeginInvoke(done); } catch (Exception) { } }
        });
    }

    /// <summary>Like <see cref="Do(Action, Action?)"/> for work that has an answer for the screen.</summary>
    public void Do<T>(Func<T> work, Action<T> done, T onFailure)
    {
        var dispatcher = Application.Current?.Dispatcher;
        Task.Run(() =>
        {
            T result;
            try { result = work(); } catch (Exception e) { Log.Error("An action failed", e); result = onFailure; }
            Poke();
            try { dispatcher?.BeginInvoke(new Action(() => done(result))); } catch (Exception) { }
        });
    }

    public void SetPermissions(string deviceId, bool? commonStorage = null, bool? mayChange = null, bool? mayBrowse = null) =>
        Do(() => Hub.SetPermissions(deviceId, commonStorage, mayChange, mayBrowse));
    public void RenameDevice(string deviceId, string name) => Do(() => Hub.SetPermissions(deviceId, name: name));
    public void SetKind(string deviceId, string kind) => Do(() => Hub.SetKind(deviceId, kind));
    public void RemoveDevice(string deviceId) => Do(() => Hub.Remove(deviceId));
    public void Resolve(string requestId, bool allow) => Do(() => Hub.Resolve(requestId, allow));
    public void ChangeLetter(string deviceId, char letter, Action<string?> done) => Do(() => Drives.ChangeLetter(deviceId, letter), done, "Couldn't change the letter.");

    public void SetDeviceName(string name) => Do(() => Hub.DeviceName = name);
    public void SetSharing(bool on) => Do(() => Hub.SharingEnabled = on);
    public void SetVolumeMode(string key, VolumeMode mode) => Do(() => Hub.Shared.Set(key, mode));
    public void SetSyncPaused(bool paused) => Do(() => Hub.SyncPaused = paused);
    public void SetCommonStorage(bool on, string? folder = null) => Do(() => Hub.SetCommonStorage(on, folder));
    public void SetShowAsDrive(bool on) => Do(() => Hub.Settings.SetBool(Keys.ShowAsDrive, on));
    public void SetRemoteDrives(bool on) => Do(() => Hub.Settings.SetBool(Keys.RemoteDrivesEnabled, on));
    public void SetNotify(string key, bool on) => Do(() => Hub.Settings.SetBool(key, on));
    public void SetThemeMode(string mode) => Do(() => Hub.Settings.Set(Keys.ThemeMode, mode));
    public void SetAutostart(bool on) => Do(() => { Startup.Set(on, Paths.ExePath, minimized: true); Hub.Settings.SetBool(Keys.StartWithWindows, on); _autostart.Expire(); });

    /// <summary>Network drive or local disk look for the devices' drives; the drives are taken down and shown again so the change is visible at once.</summary>
    public void SetDriveStyle(string style) => Do(() =>
    {
        style = style == "disk" ? "disk" : "network";
        if ((Hub.Settings.Get(Keys.DriveStyle) is "disk" ? "disk" : "network") == style) return;
        Hub.Settings.Set(Keys.DriveStyle, style); _networkStyle = style == "network";
        Drives.Remount();
    });

    public void RetryDrives() => Do(() => Drives.Retry());
    public void RescanNetwork() => Do(() => Hub.RescanNetwork());

    private readonly object _chainLock = new(); private Task _chain = Task.CompletedTask;

    /// <summary>Runs work one after another, in the order it was asked for, off the screen thread.</summary>
    private void InOrder(Action work)
    {
        lock (_chainLock)
            _chain = _chain.ContinueWith(_ => { try { work(); } catch (Exception e) { Log.Error("An action failed", e); } Poke(); }, TaskScheduler.Default);
    }

    /// <summary>Creates a pairing code (it looks at the network adapters, so it never runs on the screen thread). Asking for a code and cancelling it keep their order.</summary>
    public void BeginPairing(Action<Exception?> done)
    {
        var dispatcher = Application.Current?.Dispatcher;
        InOrder(() =>
        {
            Exception? error = null;
            try { Hub.BeginPairing(); } catch (Exception e) { error = e; }
            try { dispatcher?.BeginInvoke(new Action(() => done(error))); } catch (Exception) { }
        });
    }

    public void CancelPairing() => InOrder(() => Hub.CancelPairing());

    public void SyncNow(string deviceId) => Task.Run(() => { try { Hub.Sync.RunNow(deviceId); } catch (Exception e) { Log.Error("Sync now failed", e); } });
    public void SyncAllNow() => Do(() => { if (Hub.SyncPaused) Hub.SyncPaused = false; Hub.Sync.Kick(); });

    public void RetryUploads(string deviceId) => Do(() => Drives.VolumeOf(deviceId)?.Uploads.RetryAll());
    public void DiscardUpload(string deviceId, string jobId) => Do(() => Drives.VolumeOf(deviceId)?.Uploads.Discard(jobId));

    /// <summary>Adds the firewall rules (one Windows permission prompt). Runs on the calling background thread; returns false when the owner said no.</summary>
    public bool AllowFirewall()
    {
        var ok = Firewall.ElevatedScript(Paths.ExePath);
        ReadFirewall(); Poke();
        return ok && _firewallOpen != false;
    }

    public RecycleCheck RunRecycleCheck() => CommonDrive.RunCheck(Recycler);

    public IReadOnlyList<SelfTestItem> SelfTest()
    {
        var list = new List<SelfTestItem>();
        void Add(string n, bool ok, string d) => list.Add(new SelfTestItem(n, ok, d));
        var h = State().Host;
        try { Add("Device key", DeviceKey.Exists(), DeviceKey.Exists() ? "This PC's identity is kept in Windows' key store and can't be copied out." : "The identity key is missing."); } catch (Exception e) { Add("Device key", false, e.Message); }
        Add("Listening for devices", Hub.Port > 0, Hub.Port > 0 ? $"Port {Hub.Port}." : "Not listening.");
        Add("Finding devices on the network", Hub.DiscoveryRunning, Hub.DiscoveryRunning ? "Devices on the same network are found automatically." : (DiscoveryProblem.Length > 0 ? DiscoveryProblem : "Off. Add devices by typing their address."));
        var fw = ReadFirewall();
        Add("Windows Firewall", fw != false, fw switch { true => "Personal Server is allowed on private networks.", false => "Other devices are blocked. Allow it in Settings.", _ => "Couldn't read the firewall settings." });
        Add("Drives for other devices (WinFsp)", Mounter.Unavailable is null, Mounter.Unavailable is null ? "WinFsp is installed." : "WinFsp isn't installed. Files on other devices can't be shown as drives until it is.");
        try
        {
            var f = Path.Combine(Paths.Data, "recycle-test-" + Guid.NewGuid().ToString("N")[..8] + ".tmp");
            File.WriteAllText(f, "Personal Server test. Safe to delete.");
            var r = Recycler.Try(f);
            Add("Recycle Bin", r.Success, r.Success ? "Files deleted by other devices go to the Recycle Bin. (A tiny test file is now in it.)" : (r.Problem ?? "Couldn't send a test file to the Recycle Bin."));
            try { if (File.Exists(f)) File.Delete(f); } catch (Exception) { }
        }
        catch (Exception e) { Add("Recycle Bin", false, e.Message); }
        Add("Common Storage", !h.CommonEnabled || h.CommonProblem is null, !h.CommonEnabled ? "Off." : (h.CommonProblem ?? $"Working in {h.CommonFolder}."));
        Add("Long file paths", Startup.LongPathsEnabled(), Startup.LongPathsEnabled() ? "Windows allows paths longer than 260 characters." : "Windows limits paths to 260 characters; longer ones are skipped and reported.");
        Add("Saved data", !Hub.RecoveredFromDamage, Hub.RecoveredFromDamage ? "The saved data was damaged, so a fresh copy was started and the old one was kept aside." : "Healthy.");
        return list;
    }

    /// <summary>A text summary the owner can paste into a message. Contains no file names, no keys and no addresses. Runs the self-check, so call it from a background thread.</summary>
    public string DiagnosticsText()
    {
        var s = State(); var h = s.Host; var sb = new StringBuilder();
        sb.AppendLine($"Personal Server {typeof(AppHost).Assembly.GetName().Version}");
        sb.AppendLine($"Windows {Environment.OSVersion.Version}, {(Environment.Is64BitOperatingSystem ? "64" : "32")}-bit");
        sb.AppendLine($"Devices: {s.Peers.Count} paired, {s.Peers.Count(p => p.Online)} reachable");
        sb.AppendLine($"Status: {s.Status.Headline}");
        sb.AppendLine($"Listening port: {h.Port}; discovery: {(h.DiscoveryRunning ? "on" : "off")}; firewall: {h.FirewallOpen?.ToString() ?? "unknown"}");
        sb.AppendLine($"WinFsp: {(h.WinFspMissing is null ? "installed" : "missing")}; drive style: {h.DriveStyle}; drives: {s.Drives.Count(d => d.Mounted)} mounted");
        sb.AppendLine($"Common Storage: {(h.CommonEnabled ? "on" : "off")}; files: {h.CommonFiles}; blocked: {h.Blocked.Count}");
        sb.AppendLine($"Sharing this PC: {(h.SharingEnabled ? "on" : "off")}; syncing paused: {h.SyncPaused}");
        foreach (var t in SelfTest()) sb.AppendLine($"{(t.Ok ? "OK  " : "FAIL")} {t.Name}: {t.Detail}");
        sb.AppendLine("Recent log:");
        foreach (var l in Log.Recent(40)) sb.AppendLine("  " + l);
        return sb.ToString();
    }

    public void Dispose()
    {
        if (_disposed) return; _disposed = true;
        _tick?.Dispose();
        try { Drives.Dispose(); } catch (Exception e) { Log.Error("Unmounting drives", e); }
        try { CommonDrive.Dispose(); } catch (Exception e) { Log.Error("Removing the Common Storage drive", e); }
        try { Hub.Dispose(); } catch (Exception e) { Log.Error("Stopping the hub", e); }
        try { ExplorerStyle?.Reset(); } catch (Exception) { }               // whatever is left of the drive pictures and names
        try { Dos.Dispose(); } catch (Exception) { }
        try { _transport?.Dispose(); } catch (Exception) { }
        try { Db.Dispose(); } catch (Exception) { }
        Log.Info("Stopped.");
    }
}
