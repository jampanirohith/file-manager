using PersonalServer.Core.Data;
using PersonalServer.Core.Hub;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Drives;

/// <summary>Puts a <see cref="RemoteVolume"/> on a drive letter. The Windows implementation uses WinFsp; tests use a fake.</summary>
public interface IDriveMounter
{
    /// <summary>Null when drives can be mounted, otherwise a sentence saying what is missing (for example that WinFsp isn't installed).</summary>
    string? Unavailable { get; }
    IDisposable Mount(RemoteVolume volume, string label, char letter, Action<string> problem);
}

public sealed record DriveRow(string DeviceId, string DeviceName, char? Letter, bool Mounted, bool Online, string? Problem, int Uploading, int NeedsAttention, bool Stale);

/// <summary>
/// One drive per paired device, mounted while the app runs (plan §6.1). Letters come from the allocator (remembered per device); the drive stays when the device is away
/// (reads then fail with "device not connected", plan §6.6). A device that is no longer paired loses its drive; files that were waiting to be sent to it stay on disk, untouched.
/// </summary>
public sealed class DriveManager : IDisposable
{
    private readonly Hub.Hub _hub; private readonly DriveLetterAllocator _letters; private readonly IDriveMounter _mounter; private readonly string _stagingRoot;
    private readonly Func<long> _clock; private readonly bool _background;
    private readonly object _lock = new();              // guards the dictionaries below, and is only ever held for an instant (never while mounting or unmounting)
    private readonly object _pass = new();              // one mounting/unmounting pass at a time
    private readonly Dictionary<string, Mounted> _drives = new();
    private readonly Dictionary<string, string> _problems = new();
    private readonly Dictionary<string, long> _retryAt = new();
    private volatile bool _disposed; private int _kick, _running;
    public event Action? Changed;
    public const long RetryMountMs = 30_000;

    /// <summary>What Explorer shows next to each drive (its picture and name). Optional; set before the first pass. Failures in it never stop a drive from mounting.</summary>
    public IDriveDecorator? Decorator { get; set; }

    private sealed class Mounted { public RemoteVolume Volume = null!; public IDisposable Drive = null!; public char Letter; public string Name = ""; public string Kind = ""; public string? Share; }

    /// <param name="background">When true, a change somewhere in the app never mounts or unmounts on the thread that reported it: the work is handed to one background worker.
    /// (The app uses true: a window that reported a change must never wait for Windows to finish mounting a drive. Tests use false and call <see cref="Reconcile"/> themselves.)</param>
    public DriveManager(Hub.Hub hub, DriveLetterAllocator letters, IDriveMounter mounter, string stagingRoot, Func<long>? clock = null, bool background = false)
    {
        _hub = hub; _letters = letters; _mounter = mounter; _stagingRoot = stagingRoot; _clock = clock ?? Pairing.NowMs; _background = background;
        Directory.CreateDirectory(stagingRoot);
        _hub.Changed += OnChange; _hub.Trust.Changed += OnChange;
    }

    private void OnChange() { if (_background) Kick(); else Reconcile(); }

    public bool Enabled => _hub.Settings.GetBool(Keys.RemoteDrivesEnabled, true);
    public string? Unavailable => _mounter.Unavailable;

    /// <summary>Asks the background worker to make the drives match the devices and settings. Returns at once.</summary>
    public void Kick()
    {
        if (_disposed) return;
        Interlocked.Exchange(ref _kick, 1);
        if (Interlocked.CompareExchange(ref _running, 1, 0) != 0) return;
        Task.Run(Pump);
    }

    private void Pump()
    {
        try { while (Interlocked.Exchange(ref _kick, 0) == 1 && !_disposed) { try { Reconcile(); } catch (Exception) { /* reported per device */ } } }
        finally { Interlocked.Exchange(ref _running, 0); if (Volatile.Read(ref _kick) == 1 && !_disposed) Kick(); }
    }

    /// <summary>Makes the drives match the paired devices and the settings (waits until done: mounting can take a few seconds). The app calls <see cref="Kick"/> instead.</summary>
    public void Reconcile()
    {
        bool changed = false;
        lock (_pass)
        {
            if (_disposed) return;
            var wanted = Enabled && _mounter.Unavailable is null ? _hub.Trust.All().ToDictionary(d => d.DeviceId) : new Dictionary<string, TrustedDevice>();
            var kinds = wanted.Values.ToDictionary(d => d.DeviceId, d => _hub.KindOf(d));                  // settings live in the database: read them before taking the lock
            var gone = new List<Mounted>(); var toMount = new List<TrustedDevice>(); var retag = new List<Mounted>();
            lock (_lock)
            {
                foreach (var id in _drives.Keys.Where(id => !wanted.ContainsKey(id)).ToList()) { gone.Add(_drives[id]); _drives.Remove(id); changed = true; }
                foreach (var d in wanted.Values)
                {
                    if (_drives.TryGetValue(d.DeviceId, out var m))
                    {
                        if (m.Name != d.Name) { gone.Add(m); _drives.Remove(d.DeviceId); toMount.Add(d); changed = true; continue; }      // Explorer's name for a drive is fixed when it is mounted: a renamed device gets its drive back under the new name
                        if (m.Kind != kinds[d.DeviceId]) { m.Kind = kinds[d.DeviceId]; retag.Add(m); changed = true; }
                        continue;
                    }
                    if (_retryAt.TryGetValue(d.DeviceId, out var at) && _clock() < at) continue;
                    toMount.Add(d);
                }
            }
            foreach (var m in gone) Dismount(m);                      // the slow parts run with no lock held, so the screens never wait for them
            foreach (var m in retag) Decorate(m.Letter, m.Name, m.Kind, m.Share);
            foreach (var d in toMount) { if (_disposed) break; changed |= TryMount(d, kinds[d.DeviceId]); }
        }
        if (changed) Changed?.Invoke();
    }

    private bool TryMount(TrustedDevice d, string kind)
    {
        RemoteVolume? vol = null; char? letter = null; string? share = null;
        try
        {
            var a = _letters.Allocate(DriveKeys.Device(d.DeviceId)) ?? throw new InvalidOperationException("There is no free drive letter left. Free one or turn off a drive in Settings.");
            var id = d.DeviceId; letter = a.Letter; share = DriveNames.Share(d.Name);
            // Explorer's questions get an answer at once ("not connected") when the device is away; reconnecting happens in the background (PeerLinks.Live)
            var remote = new RpcRemoteFiles(() => _hub.Links.Live(id), () => _hub.Trust.Get(id)?.Name ?? d.Name);
            vol = new RemoteVolume(remote, new RemoteVolumeOptions { StagingDir = Path.Combine(_stagingRoot, id), Clock = _clock });
            vol.Changed += () => Changed?.Invoke();
            _hub.Links.Warm(id);                                        // connect now, so the first folder Explorer opens is ready
            Decorate(a.Letter, d.Name, kind, share);                    // before the drive exists, so Explorer has its picture and name from the first moment
            var drive = _mounter.Mount(vol, d.Name, a.Letter, msg => { lock (_lock) _problems[id] = msg; Changed?.Invoke(); });
            lock (_lock) { _drives[id] = new Mounted { Volume = vol, Drive = drive, Letter = a.Letter, Name = d.Name, Kind = kind, Share = share }; _problems.Remove(id); _retryAt.Remove(id); }
            return true;
        }
        catch (Exception e)
        {
            vol?.Dispose();
            if (letter is { } l) Undecorate(l, share);
            lock (_lock) { _problems[d.DeviceId] = e.Message; _retryAt[d.DeviceId] = _clock() + RetryMountMs; }
            return true;
        }
    }

    private void Dismount(Mounted m)
    {
        try { m.Drive.Dispose(); } catch (Exception) { }
        try { m.Volume.Dispose(); } catch (Exception) { }
        Undecorate(m.Letter, m.Share);
    }

    private void Decorate(char letter, string name, string kind, string? share) { try { Decorator?.Decorate(letter, name, kind, share); } catch (Exception) { /* a picture is never worth a drive */ } }
    private void Undecorate(char letter, string? share) { try { Decorator?.Undecorate(letter, share); } catch (Exception) { } }

    public IReadOnlyList<DriveRow> Rows()
    {
        var devices = _hub.Trust.All().OrderBy(d => d.Name, StringComparer.OrdinalIgnoreCase).ToList();
        bool enabled = Enabled; var unavailable = _mounter.Unavailable;           // read before taking the lock: settings live in the database, which may be busy
        lock (_lock)
        {
            return devices.Select(d =>
            {
                _drives.TryGetValue(d.DeviceId, out var m); _problems.TryGetValue(d.DeviceId, out var p);
                var jobs = m?.Volume.Uploads.Jobs() ?? Array.Empty<UploadJob>();
                return new DriveRow(d.DeviceId, d.Name, m?.Letter ?? _letters.Remembered(DriveKeys.Device(d.DeviceId)), m is not null, _hub.Links.IsConnected(d.DeviceId) || (m?.Volume.IsOnline ?? false),
                    p ?? (enabled ? unavailable : null), jobs.Count(j => j.State != JobState.NeedsAttention), jobs.Count(j => j.State == JobState.NeedsAttention), false);
            }).ToList();
        }
    }

    /// <summary>The letters of the drives this app has mounted (so they are never offered to other devices as if they were local disks).</summary>
    public IReadOnlySet<char> MountedLetters() { lock (_lock) return _drives.Values.Select(m => m.Letter).ToHashSet(); }

    public RemoteVolume? VolumeOf(string deviceId) { lock (_lock) return _drives.TryGetValue(deviceId, out var m) ? m.Volume : null; }

    /// <summary>Moves a device's drive to another letter: unmounts, saves the new letter, mounts again. Returns a sentence when it can't.</summary>
    public string? ChangeLetter(string deviceId, char letter)
    {
        Mounted? old;
        lock (_lock)
        {
            if (!_letters.TryChange(DriveKeys.Device(deviceId), letter, out var why)) return why;
            _drives.Remove(deviceId, out old); _retryAt.Remove(deviceId); _problems.Remove(deviceId);
        }
        void Finish() { lock (_pass) { if (old is not null) Dismount(old); } Reconcile(); }
        if (_background) Task.Run(Finish); else Finish();
        Changed?.Invoke();
        return null;
    }

    /// <summary>Takes every drive down and brings it up again, in the background (used when the way drives are shown is changed).</summary>
    public void Remount()
    {
        Task.Run(() =>
        {
            try
            {
                List<Mounted> gone;
                lock (_pass)
                {
                    lock (_lock) { gone = _drives.Values.ToList(); _drives.Clear(); _retryAt.Clear(); _problems.Clear(); }
                    foreach (var m in gone) Dismount(m);
                }
                if (!_disposed) { Changed?.Invoke(); Kick(); }
            }
            catch (Exception) { /* the next pass tries again */ }
        });
    }

    /// <summary>Tries again now (after WinFsp was installed, or a letter freed up).</summary>
    public void Retry() { lock (_lock) _retryAt.Clear(); if (_background) Kick(); else Reconcile(); }

    public void Dispose()
    {
        if (_disposed) return; _disposed = true;
        _hub.Changed -= OnChange; _hub.Trust.Changed -= OnChange;
        List<Mounted> all; lock (_lock) { all = _drives.Values.ToList(); _drives.Clear(); }
        lock (_pass) { foreach (var m in all) Dismount(m); }
    }
}
