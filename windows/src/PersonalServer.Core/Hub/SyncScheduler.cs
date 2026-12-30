using PersonalServer.Protocol;
using PersonalServer.Sync;

namespace PersonalServer.Core.Hub;

/// <summary>What the scheduler knows about syncing with one device (shown in the tray panel and Settings).</summary>
public sealed class PeerSyncState
{
    public string DeviceId { get; init; } = "";
    public bool Running { get; set; }
    public SyncProgress? Progress { get; set; }
    public long LastAttemptAt { get; set; }
    public long LastOkAt { get; set; }
    public SyncReport? LastReport { get; set; }
    public string? Problem { get; set; }
    /// <summary>True when the other device isn't taking part (or has Common Storage off): not an error, just waiting.</summary>
    public bool Waiting { get; set; }
    public int Failures { get; set; }
    public long NextAt { get; set; }
}

/// <summary>
/// Decides when to sync with whom (plan §7.6): a device that changed Common Storage tells the others (see <see cref="Notice"/>) and they sync with it at once; a device
/// that appears on the network is synced with at once; <see cref="IntervalMs"/> (10 minutes) is only a safety net for a notice that was missed. At most 3 devices
/// at a time and one sync per device; after a failure 30 s, then doubling to 10 minutes. It never syncs with a device that isn't a Common Storage participant.
/// Time is injected and <see cref="Tick"/> is public so the rules can be tested without waiting.
/// </summary>
public sealed class SyncScheduler : IDisposable
{
    public const long IntervalMs = 600_000, DebounceMs = 5_000, BackoffStartMs = 30_000, BackoffMaxMs = 600_000, WaitingRetryMs = 120_000;
    public const int MaxParallel = 3;

    private readonly Func<IReadOnlyList<TrustedDevice>> _eligible;
    private readonly Func<CommonEngine?> _engine;
    private readonly Func<string, RpcClient> _client;
    private readonly Func<long> _clock;
    private readonly object _lock = new();
    private readonly Dictionary<string, PeerSyncState> _state = new();
    private readonly Dictionary<string, CancellationTokenSource> _running = new();
    private Timer? _timer;
    private bool _disposed;
    private readonly long _interval, _debounce;

    public event Action<string>? Changed;
    public event Action<string, SyncReport>? Finished;

    public SyncScheduler(Func<IReadOnlyList<TrustedDevice>> eligible, Func<CommonEngine?> engine, Func<string, RpcClient> client, Func<long>? clock = null,
        long intervalMs = IntervalMs, long debounceMs = DebounceMs)
    { _eligible = eligible; _engine = engine; _client = client; _clock = clock ?? Pairing.NowMs; _interval = intervalMs; _debounce = debounceMs; }

    public void Start() { _timer ??= new Timer(_ => { try { Tick(); } catch (Exception) { } }, null, 1_000, 1_000); }

    public PeerSyncState StateOf(string deviceId) { lock (_lock) return Get(deviceId); }
    public IReadOnlyList<PeerSyncState> States() { lock (_lock) return _state.Values.ToList(); }
    /// <summary>While paused nothing starts by itself (a sync already running is cancelled by whoever pauses). "Sync now" still works.</summary>
    public volatile bool Paused;
    public int RunningCount { get { lock (_lock) return _running.Count; } }

    private PeerSyncState Get(string id) { if (!_state.TryGetValue(id, out var s)) _state[id] = s = new PeerSyncState { DeviceId = id, NextAt = 0 }; return s; }

    /// <summary>Sync with one device (or all) as soon as possible.</summary>
    public void Kick(string? deviceId = null)
    {
        lock (_lock)
        {
            long now = _clock();
            foreach (var d in _eligible()) if (deviceId is null || d.DeviceId == deviceId) { var s = Get(d.DeviceId); s.NextAt = now; s.Failures = 0; }
        }
        if (_timer is not null) _ = Task.Run(() => { try { Tick(); } catch (Exception) { } });      // not started (tests, shutdown): the owner drives it with Tick/RunNow
    }

    /// <summary>Something changed in the replica folder: sync with everyone in a few seconds (changes arriving in a burst become one sync).</summary>
    public void NoteLocalChange()
    {
        lock (_lock)
        {
            long at = _clock() + _debounce;
            foreach (var d in _eligible()) { var s = Get(d.DeviceId); if (!s.Running && s.Failures == 0 && !s.Waiting && (s.NextAt == 0 || s.NextAt > at)) s.NextAt = at; }
        }
    }

    /// <summary>A device was just seen on the network: try it now, unless it is mid-backoff because it refused us.</summary>
    public void PeerSeen(string deviceId)
    {
        lock (_lock)
        {
            if (!_eligible().Any(d => d.DeviceId == deviceId)) return;
            var s = Get(deviceId);
            if (s.Running) return;
            if (s.Waiting) return;
            s.NextAt = Math.Min(s.NextAt == 0 ? long.MaxValue : s.NextAt, _clock()); s.Failures = 0;
        }
    }

    public void Tick()
    {
        List<TrustedDevice> due = new();
        lock (_lock)
        {
            if (_disposed || Paused || _engine() is null) return;
            long now = _clock();
            var eligible = _eligible();
            foreach (var gone in _state.Keys.Where(k => eligible.All(d => d.DeviceId != k) && !_running.ContainsKey(k)).ToList()) _state.Remove(gone);
            foreach (var d in eligible)
            {
                if (_running.Count + due.Count >= MaxParallel) break;
                var s = Get(d.DeviceId);
                if (s.Running) continue;
                if (s.NextAt == 0) { s.NextAt = now; }
                if (now >= s.NextAt) due.Add(d);
            }
            foreach (var d in due) { var s = Get(d.DeviceId); s.Running = true; s.Problem = null; _running[d.DeviceId] = new CancellationTokenSource(); }
        }
        foreach (var d in due) { var dev = d; Task.Factory.StartNew(() => Run(dev), CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default); }
    }

    /// <summary>"Sync now": runs one sync with the device on this thread and returns its state. Null when a sync with it is already running or it isn't a participant.</summary>
    public PeerSyncState? RunNow(string deviceId)
    {
        TrustedDevice? device;
        lock (_lock)
        {
            if (_disposed || _engine() is null) return null;
            device = _eligible().FirstOrDefault(d => d.DeviceId == deviceId);
            if (device is null) return null;
            var s = Get(deviceId);
            if (s.Running) return null;
            s.Running = true; s.Problem = null; _running[deviceId] = new CancellationTokenSource();
        }
        Run(device);
        lock (_lock) return Get(deviceId);
    }

    private void Run(TrustedDevice device)
    {
        CancellationToken cancel; lock (_lock) cancel = _running[device.DeviceId].Token;
        SyncReport? report = null; string? problem = null; bool waiting = false;
        try
        {
            var engine = _engine() ?? throw new StorageException(StorageKind.Unsupported, "Common Storage is off");
            var rpc = _client(device.DeviceId);
            Changed?.Invoke(device.DeviceId);
            report = new CommonSync(engine, rpc, device.DeviceId).Run(cancel, p => { lock (_lock) Get(device.DeviceId).Progress = p; Changed?.Invoke(device.DeviceId); });
        }
        catch (StorageException e) when (e.Kind == StorageKind.Denied) { waiting = true; problem = Friendly(device, e); }
        catch (StorageException e) when (e.Kind == StorageKind.Offline) { problem = e.Message; }
        catch (StorageException e) when (e.Kind == StorageKind.Unsupported && e.Message == "Unknown request") { waiting = true; problem = $"{device.Name} doesn't support Common Storage (or runs an older version)."; }
        catch (StorageException e) { problem = e.Message; }
        catch (Exception e) { problem = e.Message; }

        lock (_lock)
        {
            var s = Get(device.DeviceId);
            long now = _clock();
            s.Running = false; s.Progress = null; s.LastAttemptAt = now; s.Waiting = waiting;
            _running.Remove(device.DeviceId);
            if (report is not null)
            {
                s.LastReport = report;
                if (report.Cancelled) { s.Problem = null; s.NextAt = now + _interval; }
                else if (report.Failed.Count == 0) { s.Problem = null; s.LastOkAt = now; s.Failures = 0; s.NextAt = now + _interval; }
                else { s.Failures++; s.Problem = $"{report.Failed.Count} item(s) couldn't be synced yet."; s.NextAt = now + Backoff(s.Failures); }
            }
            else if (waiting) { s.Problem = problem; s.NextAt = now + WaitingRetryMs; }
            else { s.Failures++; s.Problem = problem; s.NextAt = now + Backoff(s.Failures); }
        }
        Changed?.Invoke(device.DeviceId);
        if (report is not null) { try { Finished?.Invoke(device.DeviceId, report); } catch (Exception) { } }
    }

    private static string Friendly(TrustedDevice d, StorageException e) =>
        e.Message.Contains("Not part of Common Storage", StringComparison.OrdinalIgnoreCase) || e.Message.Contains("not-sharing", StringComparison.OrdinalIgnoreCase) || e.Message.Contains("Common Storage", StringComparison.OrdinalIgnoreCase)
            ? $"{d.Name} hasn't agreed to Common Storage yet. Open Personal Server there and turn on Common Storage for this PC."
            : e.Message;

    public static long Backoff(int failures) => Math.Min(BackoffMaxMs, BackoffStartMs << Math.Min(Math.Max(failures - 1, 0), 10));

    /// <summary>Stops syncing with one device now (it was removed, or Common Storage was turned off for it).</summary>
    public void Cancel(string deviceId) { lock (_lock) if (_running.TryGetValue(deviceId, out var c)) c.Cancel(); }
    public void CancelAll() { lock (_lock) foreach (var c in _running.Values) c.Cancel(); }

    /// <summary>Waits until nothing is running (tests, shutdown).</summary>
    public bool WaitIdle(int timeoutMs)
    {
        var until = Environment.TickCount64 + timeoutMs;
        while (Environment.TickCount64 < until) { lock (_lock) if (_running.Count == 0) return true; Thread.Sleep(10); }
        return false;
    }

    public void Dispose()
    {
        lock (_lock) { _disposed = true; foreach (var c in _running.Values) c.Cancel(); }
        _timer?.Dispose(); _timer = null;
        WaitIdle(5_000);
    }
}
