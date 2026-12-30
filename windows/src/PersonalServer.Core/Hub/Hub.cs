using System.Net;
using PersonalServer.Core.Data;
using PersonalServer.Core.Discovery;
using PersonalServer.Core.Host;
using PersonalServer.Protocol;
using PersonalServer.Sync;

namespace PersonalServer.Core.Hub;

/// <summary>A drive this PC could share (one Windows volume). <see cref="Key"/> is <c>v</c> + 8 hex of the volume GUID, so it stays the same when the letter changes.</summary>
public sealed record VolumeInfo(string Key, string Label, string Root);

public interface IVolumeSource { IReadOnlyList<VolumeInfo> Volumes(); }

public sealed class HubOptions
{
    public Func<long> Clock { get; init; } = Pairing.NowMs;
    public IPAddress Bind { get; init; } = IPAddress.Any;
    public IMdnsTransport? Transport { get; init; }
    public string DiscoveryProblem { get; init; } = "";
    /// <summary>The addresses printed in the pairing code, given the listening port. Default: this PC's LAN addresses.</summary>
    public Func<int, IReadOnlyList<Endpoint>>? EndpointsForPairing { get; init; }
    public string DefaultDeviceName { get; init; } = Environment.MachineName;
    public string DefaultCommonStorageFolder { get; init; } = "";
    public Func<bool> LongPaths { get; init; } = () => false;
    public bool Watch { get; init; } = true;
    public long SyncIntervalMs { get; init; } = SyncScheduler.IntervalMs;
    public long SyncDebounceMs { get; init; } = SyncScheduler.DebounceMs;
    public long SettleMs { get; init; } = 2000;
    /// <summary>How long after a change in the Common Storage folder (a burst counts as one) the other devices are told.</summary>
    public long NoticeDelayMs { get; init; } = 3_000;
    public Func<string, bool>? ExcludeFromSharing { get; init; }
    public long PairingTtlMs { get; init; } = Pairing.TtlMs;
    public bool StartScheduler { get; init; } = true;
    public Func<string, long>? FreeSpace { get; init; }
}

public sealed record PairingInvite(PairingLink Link, PairingOffer Offer)
{
    public string QrText => Link.ToQrText();
    public string TypedCode => Link.ToTypedCode();
}

/// <summary>What the tray panel shows for one paired device.</summary>
public sealed record PeerInfo(TrustedDevice Device, bool Online, bool Connected, long LastSeen, PeerSyncState Sync, IReadOnlyList<Endpoint> Endpoints, string Kind = "phone");

/// <summary>
/// The Windows counterpart of Android's DeviceHub (plan §5): owns this PC's identity, the listener that paired devices connect to, discovery, the
/// owner's permissions and questions, the Common Storage replica and its scheduler. Everything that needs Windows (volumes, Recycle Bin, key store)
/// is passed in, so the same code runs and is tested on any machine.
/// </summary>
public sealed class Hub : IDisposable
{
    private readonly ISigner _signer; private readonly AppDatabase _db; private readonly IRecycler _recycler; private readonly IVolumeSource _volumes; private readonly HubOptions _o;
    private readonly object _lock = new();
    private readonly Dictionary<string, IHostFiles> _volumeFiles = new();
    private readonly SharedVolumes _shared;
    private LanHost? _host; private MdnsResponder? _responder; private MdnsBrowser? _browser; private ChangeWatcher? _watcher;
    private PairingOffer? _offer; private PairingLink? _offerLink;
    private CommonEngine? _engine; private CsHandler? _csHandler; private IRequestHandler? _csAsking; private string? _csProblem;
    private readonly FileRequestHandler _fileHandler; private readonly BrowseGate _gate; private readonly SharingOffHandler _sharingOff; private readonly VolumesHostFiles _hostFiles;
    private HashSet<string> _lastSeenOnline = new();
    private readonly NoticeHandler _notice; private readonly Dictionary<string, long> _noticeAt = new();
    private readonly object _announceLock = new(); private bool _announcePending; private Timer? _announceTimer;
    private bool _started, _disposed;

    public SqliteTrustStore Trust { get; }
    public SettingsStore Settings { get; }
    public EndpointBook Endpoints { get; }
    public RequestBroker Requests { get; }
    public PeerLinks Links { get; }
    public SyncScheduler Sync { get; }
    public string DeviceId { get; }
    public int Port { get; private set; } = -1;

    public event Action? Changed;
    public event Action<TrustedDevice>? Paired;
    /// <summary>A paired device said something changed there: its id and the kind (<see cref="Notice"/>).</summary>
    public event Action<string, string>? NoticeReceived;

    public Hub(ISigner signer, AppDatabase db, IRecycler recycler, IVolumeSource volumes, HubOptions? options = null)
    {
        _signer = signer; _db = db; _recycler = recycler; _volumes = volumes; _o = options ?? new HubOptions();
        DeviceId = Crypto.DeviceId(signer.PublicKey);
        Settings = new SettingsStore(db); Trust = new SqliteTrustStore(db); Endpoints = new EndpointBook(db); Requests = new RequestBroker(_o.Clock);
        _shared = new SharedVolumes(Settings);
        Links = new PeerLinks(signer, Trust, EndpointsOf, _o.Clock, (id, _) => NotifyChanged());
        Sync = new SyncScheduler(() => Trust.All().Where(d => d.CommonStorage).ToList(), () => _engine, Links.Get, _o.Clock, _o.SyncIntervalMs, _o.SyncDebounceMs);
        Sync.Changed += _ => NotifyChanged();

        _hostFiles = new VolumesHostFiles(HostMounts);
        _fileHandler = new FileRequestHandler(_hostFiles, p => Trust.Get(p.DeviceId)?.MayChange == true, p => Ask(RequestKind.ChangeFiles, p.DeviceId));
        _gate = new BrowseGate(_fileHandler, p => Trust.Get(p.DeviceId)?.MayBrowse == true, p => Ask(RequestKind.Browse, p.DeviceId));
        _sharingOff = new SharingOffHandler(p => Ask(RequestKind.Browse, p.DeviceId));
        _notice = new NoticeHandler(Trust, OnNotice);
        Trust.Changed += NotifyChanged;
        Requests.Changed += NotifyChanged;
    }

    // ---- Settings the UI binds to ---------------------------------------------------------------------------------

    public string DeviceName
    {
        get { var n = Settings.Get(Keys.DeviceName); return string.IsNullOrWhiteSpace(n) ? _o.DefaultDeviceName : n; }
        set { Settings.Set(Keys.DeviceName, Pairing.CleanName(value)); NotifyChanged(); }
    }

    /// <summary>"Make this PC available": until this is on (and the asking device may browse) nothing of this PC is visible to anyone.</summary>
    public bool SharingEnabled
    {
        get => Settings.GetBool(Keys.SharingEnabled, false);
        set { Settings.SetBool(Keys.SharingEnabled, value); if (!value) _fileHandler.Uploads.AbortAll(); NotifyChanged(); }
    }

    /// <summary>Pause or resume syncing Common Storage with other devices (the tray's Pause/Resume). Remote drives and browsing are unaffected.</summary>
    public bool SyncPaused
    {
        get => Settings.GetBool(Keys.SyncPaused, false);
        set { Settings.SetBool(Keys.SyncPaused, value); Sync.Paused = value; if (value) Sync.CancelAll(); NotifyChanged(); }
    }

    public bool CommonStorageEnabled => Settings.GetBool(Keys.CommonStorageEnabled, false);
    public string CommonStorageFolder => Settings.Get(Keys.CommonStorageFolder) is { Length: > 0 } f ? f : _o.DefaultCommonStorageFolder;
    public CommonEngine? Engine => _engine;
    public string? CommonStorageProblem => _csProblem;
    public bool DiscoveryRunning => _browser is not null;
    public string DiscoveryProblem => _o.DiscoveryProblem;
    public bool RecoveredFromDamage => _db.RecoveredFromDamage;
    public SharedVolumes Shared => _shared;

    public void SetCommonStorage(bool enabled, string? folder = null)
    {
        if (folder is not null) Settings.Set(Keys.CommonStorageFolder, folder);
        Settings.SetBool(Keys.CommonStorageEnabled, enabled);
        ConfigureCommonStorage();
        if (enabled) Sync.Kick();
    }

    // ---- Life cycle ------------------------------------------------------------------------------------------------

    public void Start()
    {
        lock (_lock)
        {
            if (_started) return;
            _started = true;
            _host = new LanHost(_signer, Trust, () => DeviceName, Handlers, () => CurrentOffer(), OnPaired, () => true, _o.Clock,
                (d, ep) => Endpoints.Remember(d.DeviceId, ep, _o.Clock()), OnSession);
            int preferred = (int)Settings.GetLong("net.port", 0);
            try { Port = _host.Start(preferred, _o.Bind); }
            catch (Exception) when (preferred != 0) { Port = _host.Start(0, _o.Bind); }
            Settings.SetLong("net.port", Port);
            if (_o.Transport is { } t)
            {
                _responder = new MdnsResponder(t, DeviceId, Port); _responder.Start();
                _browser = new MdnsBrowser(t, DeviceId); _browser.Changed += OnDirectoryChanged; _browser.Start();
            }
        }
        ConfigureCommonStorage();
        Sync.Paused = Settings.GetBool(Keys.SyncPaused, false);
        if (_o.StartScheduler) Sync.Start();
        NotifyChanged();
    }

    public void Stop()
    {
        lock (_lock)
        {
            if (!_started) return;
            _started = false;
            try { _browser?.Dispose(); } catch (Exception) { } _browser = null;
            try { _responder?.Dispose(); } catch (Exception) { } _responder = null;
        }
        Sync.CancelAll();
        lock (_announceLock) { _announceTimer?.Dispose(); _announceTimer = null; _announcePending = false; }
        _watcher?.Dispose(); _watcher = null;
        _fileHandler.Uploads.AbortAll();
        _host?.Stop(); _host = null;
        Links.Dispose();
        Sync.Dispose();
    }

    public void Dispose() { if (_disposed) return; _disposed = true; Stop(); }

    private void NotifyChanged() { if (!_disposed) try { Changed?.Invoke(); } catch (Exception) { } }

    // ---- Host side ---------------------------------------------------------------------------------------------------

    private IReadOnlyList<IRequestHandler> Handlers()
    {
        var list = new List<IRequestHandler>(3) { _notice, SharingEnabled ? _gate : _sharingOff };
        if (_csAsking is { } cs) list.Add(cs);
        return list;
    }

    private IReadOnlyList<HostMount> HostMounts()
    {
        var mounts = new List<HostMount>();
        foreach (var v in _volumes.Volumes())
        {
            var mode = _shared.ModeOf(v.Key);
            if (mode == VolumeMode.Off) continue;
            var cacheKey = v.Key + "|" + v.Root + "|" + mode;
            IHostFiles files;
            lock (_volumeFiles)
            {
                if (!_volumeFiles.TryGetValue(cacheKey, out files!))
                    _volumeFiles[cacheKey] = files = new LocalFolderHostFiles(v.Root, mode == VolumeMode.ReadWrite, _recycler, _o.ExcludeFromSharing, 200_000);
            }
            mounts.Add(new HostMount(v.Key, v.Label, files));
        }
        return mounts;
    }

    private void Ask(RequestKind kind, string deviceId)
    {
        var d = Trust.Get(deviceId); if (d is null) return;
        if (kind == RequestKind.ChangeFiles && d.MayChange) return;
        Requests.Ask(kind, deviceId, d.Name);
    }

    private PairingOffer? CurrentOffer() { lock (_lock) return _offer; }

    private void OnSession(SecureSession s)
    {
        Trust.Touch(s.Peer.DeviceId, _o.Clock());
        Links.Retry(s.Peer.DeviceId);
        Sync.PeerSeen(s.Peer.DeviceId);
        NotifyChanged();
    }

    private void OnPaired(TrustedDevice d)
    {
        lock (_lock) { _offer = null; _offerLink = null; }
        AfterPairing(d);
    }

    private void AfterPairing(TrustedDevice d)
    {
        var now = Trust.Get(d.DeviceId) ?? d;
        if (!now.CommonStorage) Requests.Ask(RequestKind.CommonStorage, d.DeviceId, d.Name);
        if (!SharingEnabled) Requests.Ask(RequestKind.MakeAvailable, d.DeviceId, d.Name);
        try { Paired?.Invoke(now); } catch (Exception) { }
        NotifyChanged();
    }

    // ---- Pairing -------------------------------------------------------------------------------------------------------

    /// <summary>Starts showing a pairing code (QR + typed). Valid for 2 minutes, three wrong tries, one use.</summary>
    public PairingInvite BeginPairing()
    {
        if (Port <= 0) throw new InvalidOperationException("Personal Server isn't running");
        var offer = Pairing.NewOffer(_o.Clock(), _o.PairingTtlMs);
        var endpoints = (_o.EndpointsForPairing ?? (p => Nics.LocalEndpoints(Nics.Current(), p)))(Port);
        var link = new PairingLink(DeviceName, PairingLink.FingerprintOf(DeviceId), offer.Code, offer.ExpiresAt, endpoints);
        lock (_lock) { _offer = offer; _offerLink = link; }
        NotifyChanged();
        return new PairingInvite(link, offer);
    }

    public void CancelPairing() { lock (_lock) { _offer = null; _offerLink = null; } NotifyChanged(); }
    public PairingInvite? CurrentInvite() { lock (_lock) return _offer is { } o && _offerLink is { } l && o.IsOpen(_o.Clock()) ? new PairingInvite(l, o) : null; }

    /// <summary>The other device shows the code: connect to it and pair. Blocks until done (run it off the UI thread). Throws <see cref="ChannelException"/> with a sentence to show.</summary>
    public TrustedDevice PairWith(PairingLink link, IReadOnlyList<Endpoint>? typedEndpoints = null)
    {
        var now = _o.Clock();
        var device = LanClient.Pair(link, typedEndpoints ?? Array.Empty<Endpoint>(), _signer, DeviceName, now, Port > 0 ? Port : 0);
        var old = Trust.Get(device.DeviceId);
        if (old is not null) device = device with { CommonStorage = old.CommonStorage, MayChange = old.MayChange, MayBrowse = old.MayBrowse };
        Trust.Put(device);
        foreach (var ep in (typedEndpoints is { Count: > 0 } ? typedEndpoints : link.Endpoints).Take(6)) Endpoints.Remember(device.DeviceId, ep, now);
        AfterPairing(device);
        return device;
    }

    /// <summary>Devices on this network that run Personal Server (Windows or Android) and aren't paired with this PC yet.</summary>
    public IReadOnlyList<MdnsPeer> Nearby() => _browser?.Peers().Where(p => Trust.Get(p.DeviceId) is null).ToList() ?? new List<MdnsPeer>();

    /// <summary>The nearby device whose identity starts with the typed code's fingerprint.</summary>
    public static MdnsPeer? Match(PairingLink typed, IEnumerable<MdnsPeer> peers) =>
        peers.FirstOrDefault(p => PairingLink.FingerprintOf(p.DeviceId).StartsWith(typed.Fingerprint, StringComparison.OrdinalIgnoreCase));

    /// <summary>
    /// Pairs using what a person typed from the other device's screen. The address isn't in the typed code, so the device is found on the network by the first part of the code
    /// (or at <paramref name="manual"/> when the owner typed an address). Blocks until done; throws <see cref="ChannelException"/> with a sentence to show.
    /// </summary>
    public TrustedDevice PairWithTypedCode(string typed, IReadOnlyList<Endpoint>? manual = null)
    {
        var link = PairingLink.ParseTyped(typed) ?? throw new ChannelException("That isn't a complete code. It has 42 letters and digits, in groups of six.");
        IReadOnlyList<Endpoint> where = manual is { Count: > 0 } ? manual : Match(link, Nearby())?.Endpoints ?? Array.Empty<Endpoint>();
        if (where.Count == 0)
            throw new ChannelException("Couldn't find a device showing that code on this network. Check that it is showing the code, that both devices are on the same Wi-Fi or network, or type its address.");
        return PairWith(link, where);
    }

    // ---- Devices and permissions ---------------------------------------------------------------------------------------

    public IReadOnlyList<PeerInfo> Peers()
    {
        var seen = SeenOnNetwork(); var connected = Links.Connected().ToHashSet(); var inbound = _host?.ConnectedDeviceIds().ToHashSet() ?? new HashSet<string>();
        return Trust.All().Select(d => new PeerInfo(d, seen.Contains(d.DeviceId) || connected.Contains(d.DeviceId) || inbound.Contains(d.DeviceId),
            connected.Contains(d.DeviceId) || inbound.Contains(d.DeviceId), Trust.LastSeen(d.DeviceId), Sync.StateOf(d.DeviceId), EndpointsOf(d.DeviceId), KindOf(d))).ToList();
    }

    /// <summary>What kind of device this is (phone, tablet, laptop, desktop): what the owner chose, otherwise worked out from its name.</summary>
    public string KindOf(TrustedDevice d) => DeviceKinds.Normalize(Settings.Get(Keys.KindPrefix + d.DeviceId)) is { Length: > 0 } k ? k : DeviceKinds.Guess(d.Name);

    /// <summary>The owner says what a device is. Null or anything else goes back to working it out from the name.</summary>
    public void SetKind(string deviceId, string? kind) { Settings.Set(Keys.KindPrefix + deviceId, DeviceKinds.Normalize(kind)); NotifyChanged(); }

    private HashSet<string> SeenOnNetwork() => _browser?.Peers().Select(p => p.DeviceId).ToHashSet() ?? new HashSet<string>();

    private IReadOnlyList<Endpoint> EndpointsOf(string deviceId)
    {
        var list = new List<Endpoint>();
        if (_browser?.Peers().FirstOrDefault(p => p.DeviceId == deviceId) is { } p) list.AddRange(p.Endpoints);
        foreach (var e in Endpoints.For(deviceId)) if (!list.Contains(e)) list.Add(e);
        return list;
    }

    public void SetPermissions(string deviceId, bool? commonStorage = null, bool? mayChange = null, bool? mayBrowse = null, string? name = null)
    {
        var d = Trust.Update(deviceId, x => x with
        {
            CommonStorage = commonStorage ?? x.CommonStorage, MayChange = mayChange ?? x.MayChange, MayBrowse = mayBrowse ?? x.MayBrowse,
            Name = name is { Length: > 0 } ? Pairing.CleanName(name) : x.Name,
        });
        if (d is null) return;
        if (mayChange == false || mayBrowse == false) _fileHandler.Uploads.AbortFor(deviceId);        // switching off stops what is being received right now
        if (commonStorage == false) Sync.Cancel(deviceId);
        if (commonStorage == true) { Requests.Withdraw(RequestKind.CommonStorage, deviceId); if (CommonStorageEnabled) Sync.Kick(deviceId); }
        if (mayChange == true) Requests.Withdraw(RequestKind.ChangeFiles, deviceId);
        if (mayBrowse == true) Requests.Withdraw(RequestKind.Browse, deviceId);
        NotifyChanged();
    }

    /// <summary>Unpairing (plan 14.5): the key is removed, sessions and uploads end, addresses and the drive letter are forgotten. Files stay where they are.</summary>
    public void Remove(string deviceId)
    {
        Trust.Remove(deviceId);
        _host?.Disconnect(deviceId);
        _fileHandler.Uploads.AbortFor(deviceId);
        Sync.Cancel(deviceId);
        Links.Drop(deviceId);
        Endpoints.Forget(deviceId);
        Settings.Set(Keys.KindPrefix + deviceId, "");
        Requests.Forget(deviceId);
        NotifyChanged();
    }

    /// <summary>The owner answered a card.</summary>
    public void Resolve(string requestId, bool allow)
    {
        var r = Requests.Take(requestId);
        if (r is null || !allow) return;
        switch (r.Kind)
        {
            case RequestKind.ChangeFiles: SetPermissions(r.DeviceId, mayChange: true); break;
            case RequestKind.Browse: SharingEnabled = true; SetPermissions(r.DeviceId, mayBrowse: true); break;
            case RequestKind.MakeAvailable: SharingEnabled = true; SetPermissions(r.DeviceId, mayBrowse: true); break;
            case RequestKind.CommonStorage:
                if (!CommonStorageEnabled && CommonStorageFolder.Length > 0) SetCommonStorage(true);
                SetPermissions(r.DeviceId, commonStorage: true);
                break;
        }
    }

    // ---- Telling the other devices (no checking on a timer) -----------------------------------------------------------------

    private void OnNotice(string deviceId, string kind)
    {
        long now = _o.Clock();
        lock (_noticeAt) { if (_noticeAt.TryGetValue(deviceId, out var at) && now - at < 1_000) return; _noticeAt[deviceId] = now; }     // a burst from one device is one notice
        try { NoticeReceived?.Invoke(deviceId, kind); } catch (Exception) { }
        if (kind == Notice.KindCommon && CommonStorageEnabled) Sync.Kick(deviceId);                       // sync with that device only; it syncs both ways
    }

    /// <summary>Something in the Common Storage folder changed: after a short pause (a burst is one change) the other devices are told, once.</summary>
    private void OnLocalChange()
    {
        lock (_announceLock)
        {
            if (_announcePending || !_started) return;
            _announcePending = true;
            _announceTimer?.Dispose();
            _announceTimer = new Timer(_ => { try { AnnounceNow(); } catch (Exception) { } }, null, Math.Max(0, _o.NoticeDelayMs), Timeout.Infinite);
        }
    }

    private void AnnounceNow()
    {
        lock (_announceLock) _announcePending = false;
        if (!CommonStorageEnabled || Sync.Paused) return;
        var told = AnnounceCommonChange();
        // A device that is too old to understand the notice is synced directly; that also sends it this PC's changes.
        foreach (var id in told.NotUnderstood) Sync.Kick(id);
    }

    /// <summary>
    /// Tells every paired device that takes part in Common Storage that it changed here, all at once so an unreachable one does not delay the rest.
    /// One that is off or away is simply not told; it catches up when it is next seen on the network. Blocks for at most about <paramref name="timeoutMs"/>.
    /// </summary>
    public Announced AnnounceCommonChange(int timeoutMs = 10_000)
    {
        var told = new List<string>(); var old = new List<string>(); var away = new List<string>();
        var fields = new Dictionary<string, string> { [Notice.FieldKind] = Notice.KindCommon };
        var tasks = Trust.All().Where(d => d.CommonStorage).Select(d => Task.Run(() =>
        {
            try { Links.Get(d.DeviceId).Call(Notice.Changed, fields, null, 6_000); lock (told) told.Add(d.DeviceId); }
            catch (StorageException e) when (e.Kind == StorageKind.Unsupported) { lock (old) old.Add(d.DeviceId); }
            catch (Exception) { lock (away) away.Add(d.DeviceId); }
        })).ToArray();
        try { Task.WaitAll(tasks, timeoutMs); } catch (Exception) { }
        lock (told) lock (old) lock (away) return new Announced(told.ToList(), old.ToList(), away.ToList());
    }

    // ---- Discovery -------------------------------------------------------------------------------------------------------

    private void OnDirectoryChanged()
    {
        var seen = SeenOnNetwork();
        var fresh = seen.Where(id => !_lastSeenOnline.Contains(id) && Trust.Get(id) is not null).ToList();
        _lastSeenOnline = seen;
        foreach (var id in fresh) { Links.Retry(id); Sync.PeerSeen(id); }
        NotifyChanged();
    }

    public void RescanNetwork() => _browser?.Refresh();

    // ---- Common Storage --------------------------------------------------------------------------------------------------

    /// <summary>Creates, replaces or removes the replica engine to match the settings. Safe to call at any time.</summary>
    public void ConfigureCommonStorage()
    {
        lock (_lock)
        {
            var wantFolder = CommonStorageFolder; bool want = CommonStorageEnabled && wantFolder.Length > 0;
            if (_engine is not null && want && string.Equals(_engine.Root, Path.GetFullPath(wantFolder).TrimEnd('\\', '/'), StringComparison.OrdinalIgnoreCase)) return;
            _watcher?.Dispose(); _watcher = null; _engine = null; _csHandler = null; _csAsking = null; _csProblem = null;
            if (!want) return;
            try
            {
                var full = Path.GetFullPath(wantFolder);
                var rootLen = full.TrimEnd('\\', '/').Length;
                var options = new EngineOptions
                {
                    Clock = _o.Clock, SettleMs = _o.SettleMs, CaseInsensitive = true,
                    LowSpaceReserve = Settings.GetLong(Keys.LowSpaceReserveMb, 200) * 1024 * 1024,
                    IgnoreName = NamePolicy.IsIgnored,
                    NameBlocker = p => NamePolicy.WindowsBlocker(p, rootLen, _o.LongPaths()),
                    FreeSpace = _o.FreeSpace ?? (root => { try { return new DriveInfo(Path.GetPathRoot(Path.GetFullPath(root))!).AvailableFreeSpace; } catch (Exception) { return long.MaxValue / 2; } }),
                };
                _engine = new CommonEngine(full, _recycler, DeviceId, DeviceName, new SqliteMetaStore(_db), options);
                _csHandler = new CsHandler(_engine, Trust, () => CommonStorageEnabled);
                _csAsking = new AskingHandler(_csHandler, p => { if (CommonStorageEnabled) Ask(RequestKind.CommonStorage, p.DeviceId); });
                if (_o.Watch) _watcher = new ChangeWatcher(full, OnLocalChange);
            }
            catch (Exception e)
            {
                _engine = null; _csHandler = null; _csAsking = null;
                _csProblem = e is UnauthorizedAccessException ? "Personal Server isn't allowed to use the Common Storage folder." : e is IOException ? $"The Common Storage folder isn't available: {e.Message}" : e.Message;
            }
        }
        NotifyChanged();
    }
}

public enum VolumeMode { Off, ReadOnly, ReadWrite }

/// <summary>What is shared and whether paired devices that are allowed to change files may change it. Default: the user folder, view only; other drives off.</summary>
public sealed class SharedVolumes
{
    private readonly SettingsStore _s;
    public SharedVolumes(SettingsStore s) { _s = s; }

    private Dictionary<string, VolumeMode> Read()
    {
        var m = new Dictionary<string, VolumeMode>(StringComparer.Ordinal);
        foreach (var part in (_s.Get(Keys.SharedVolumes) ?? "").Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            int i = part.IndexOf('='); if (i <= 0) continue;
            m[part[..i]] = part[(i + 1)..] switch { "rw" => VolumeMode.ReadWrite, "off" => VolumeMode.Off, _ => VolumeMode.ReadOnly };
        }
        return m;
    }

    /// <summary>What the owner chose; when nothing was chosen, the user folder is "View only" and any other drive is off (nothing beyond the user folder is shared until the owner says so).</summary>
    public VolumeMode ModeOf(string key) => Read().TryGetValue(key, out var m) ? m : key.StartsWith('u') ? VolumeMode.ReadOnly : VolumeMode.Off;

    public void Set(string key, VolumeMode mode)
    {
        var m = Read(); m[key] = mode;
        _s.Set(Keys.SharedVolumes, string.Join(";", m.Select(kv => kv.Key + "=" + kv.Value switch { VolumeMode.ReadWrite => "rw", VolumeMode.Off => "off", _ => "ro" })));
    }
}


/// <summary>Passes requests through and tells the owner when a device that isn't a Common Storage participant tried (so the "Add it?" card appears).</summary>
internal sealed class AskingHandler : IRequestHandler
{
    private readonly IRequestHandler _inner; private readonly Action<PeerIdentity> _onDenied;
    public AskingHandler(IRequestHandler inner, Action<PeerIdentity> onDenied) { _inner = inner; _onDenied = onDenied; }
    public bool Handles(int type) => _inner.Handles(type);
    public Frame Handle(Frame request, PeerIdentity peer)
    {
        try { return _inner.Handle(request, peer); }
        catch (StorageException e) when (e.Kind == StorageKind.Denied) { try { _onDenied(peer); } catch (Exception) { } throw; }
    }
}
