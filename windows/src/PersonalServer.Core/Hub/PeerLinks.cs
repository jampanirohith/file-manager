using PersonalServer.Protocol;

namespace PersonalServer.Core.Hub;

/// <summary>
/// One live, authenticated session per paired device, opened on demand and shared by everything that needs it (the remote drive, the sync, the
/// browse window).
/// <para><see cref="Get"/> connects if needed and waits for it (for background work such as syncing). <see cref="Live"/> is for anything a person is waiting on
/// (Explorer asking the phone drive for a folder): it never waits longer than a moment. When the device isn't reachable it answers "offline" at once and a single
/// background attempt reconnects, with growing pauses, so a sleeping phone costs Explorer nothing instead of a timeout on every click.</para>
/// </summary>
public sealed class PeerLinks : IDisposable
{
    public delegate RpcClient Connector(IReadOnlyList<Endpoint> endpoints, ISigner signer, TrustedDevice device);

    private sealed class Link
    {
        public readonly object ConnectLock = new();            // one connection attempt at a time
        public readonly object State = new();                  // guards Attempt, FailedAt, Fails, FailMessage (held only for an instant)
        public volatile RpcClient? Client;
        public Task? Attempt;
        public long FailedAt; public int Fails; public string? FailMessage;
    }

    public const int LiveWaitMs = 1_500;
    public const long MaxCoolDownMs = 40_000;

    private readonly ISigner _signer; private readonly ITrustStore _trust; private readonly Func<string, IReadOnlyList<Endpoint>> _endpoints;
    private readonly Func<long> _clock; private readonly Action<string, bool> _onOnline; private readonly Connector _connect; private readonly long _coolDownMs;
    private readonly Dictionary<string, Link> _links = new(); private readonly object _lock = new();
    private volatile bool _disposed;

    public PeerLinks(ISigner signer, ITrustStore trust, Func<string, IReadOnlyList<Endpoint>> endpoints, Func<long>? clock = null,
        Action<string, bool>? onOnline = null, Connector? connect = null, long coolDownMs = 5_000)
    {
        _signer = signer; _trust = trust; _endpoints = endpoints; _clock = clock ?? Pairing.NowMs; _onOnline = onOnline ?? ((_, _) => { });
        _connect = connect ?? ((eps, s, d) => LanClient.Connect(eps, s, d)); _coolDownMs = coolDownMs;
    }

    private Link LinkFor(string id) { lock (_lock) { if (!_links.TryGetValue(id, out var l)) _links[id] = l = new Link(); return l; } }

    /// <summary>The pause after the Nth failure in a row: the base, then twice, four times, … at most <see cref="MaxCoolDownMs"/> (a sleeping phone isn't asked every few seconds).</summary>
    private long CoolDown(Link l) => Math.Min(MaxCoolDownMs, _coolDownMs * (1L << Math.Min(Math.Max(l.Fails - 1, 0), 3)));

    private bool InCoolDown(Link l, long now) { lock (l.State) return l.FailedAt != 0 && now - l.FailedAt < CoolDown(l); }

    /// <summary>The open session to the device, connecting if needed (waits for the connection). Throws <see cref="StorageKind.Offline"/> when it can't be reached.</summary>
    public RpcClient Get(string deviceId)
    {
        if (_disposed) throw new StorageException(StorageKind.Offline, "Personal Server is closing");
        var device = _trust.Get(deviceId) ?? throw new StorageException(StorageKind.Denied, "That device isn't paired any more");
        var link = LinkFor(deviceId);
        if (link.Client is { IsOpen: true } open) return open;
        lock (link.ConnectLock)
        {
            if (link.Client is { IsOpen: true } again) return again;
            if (link.Client is not null) { try { link.Client.Dispose(); } catch (Exception) { } link.Client = null; _onOnline(deviceId, false); }
            long now = _clock();
            string? message = null;
            lock (link.State) { if (link.FailedAt != 0 && now - link.FailedAt < CoolDown(link)) message = link.FailMessage ?? $"{device.Name} isn't reachable"; }
            if (message is not null) throw new StorageException(StorageKind.Offline, message);
            var eps = _endpoints(deviceId);
            if (eps.Count == 0)
            {
                // No address is known yet (the device was only just paired, or hasn't been seen). That costs nothing to find out and may change any moment, so it
                // doesn't start the pause that a real failed connection does: the first drive the owner opens after pairing must not be refused for seconds.
                var none = $"{device.Name} isn't on this network right now.";
                lock (link.State) link.FailMessage = none;
                throw new StorageException(StorageKind.Offline, none);
            }
            try
            {
                var client = _connect(eps, _signer, device);
                lock (link.State) { link.FailedAt = 0; link.Fails = 0; link.FailMessage = null; }
                link.Client = client;
            }
            catch (Exception e)
            {
                Fail(link, now, e is ChannelException ? e.Message : $"Couldn't reach {device.Name}.");
            }
            _onOnline(deviceId, true);
            return link.Client!;
        }
    }

    /// <summary>
    /// For work a person is waiting on: the open session, or — when there is none — a short wait (at most <paramref name="waitMs"/>) for the one background connection attempt,
    /// then "offline". Never starts a second attempt while one is running, and none at all during the pause after a failure.
    /// </summary>
    public RpcClient Live(string deviceId, int waitMs = LiveWaitMs)
    {
        if (_disposed) throw new StorageException(StorageKind.Offline, "Personal Server is closing");
        var device = _trust.Get(deviceId) ?? throw new StorageException(StorageKind.Denied, "That device isn't paired any more");
        var link = LinkFor(deviceId);
        if (link.Client is { IsOpen: true } open) return open;
        Task? attempt;
        lock (link.State)
        {
            if (link.Attempt is null)
            {
                if (link.FailedAt != 0 && _clock() - link.FailedAt < CoolDown(link)) throw new StorageException(StorageKind.Offline, link.FailMessage ?? $"{device.Name} isn't reachable right now");
                link.Attempt = Task.Run(() =>
                {
                    try { Get(deviceId); }
                    catch (Exception) { /* the failure is kept in the link and shown by the caller */ }
                    finally { lock (link.State) link.Attempt = null; }
                });
            }
            attempt = link.Attempt;
        }
        try { attempt?.Wait(waitMs); } catch (Exception) { }
        if (link.Client is { IsOpen: true } now) return now;
        string why; lock (link.State) why = link.FailMessage ?? $"{device.Name} isn't reachable right now";
        throw new StorageException(StorageKind.Offline, why);
    }

    /// <summary>Starts connecting in the background without waiting (a drive is about to be shown, a device was just seen on the network).</summary>
    public void Warm(string deviceId)
    {
        try { Live(deviceId, waitMs: 0); } catch (StorageException) { }
    }

    private static void Fail(Link link, long now, string message)
    {
        lock (link.State) { link.FailedAt = now == 0 ? 1 : now; link.FailMessage = message; link.Fails++; }
        throw new StorageException(StorageKind.Offline, message);
    }

    /// <summary>Never waits (the screens call this).</summary>
    public bool IsConnected(string deviceId)
    {
        Link? l; lock (_lock) _links.TryGetValue(deviceId, out l);
        return l?.Client is { IsOpen: true };
    }

    public IReadOnlyList<string> Connected() { lock (_lock) return _links.Where(kv => kv.Value.Client is { IsOpen: true }).Select(kv => kv.Key).ToList(); }

    /// <summary>Forgets a failure so the next <see cref="Get"/> tries at once (the device was just seen on the network).</summary>
    public void Retry(string deviceId) { var l = LinkFor(deviceId); lock (l.State) { l.FailedAt = 0; l.Fails = 0; } }

    public void Drop(string deviceId)
    {
        Link? l; lock (_lock) { _links.TryGetValue(deviceId, out l); _links.Remove(deviceId); }
        if (l is null) return;
        var c = l.Client; l.Client = null;
        try { c?.Dispose(); } catch (Exception) { }
        _onOnline(deviceId, false);
    }

    public void Dispose()
    {
        _disposed = true;
        List<string> ids; lock (_lock) ids = _links.Keys.ToList();
        foreach (var id in ids) Drop(id);
    }
}
