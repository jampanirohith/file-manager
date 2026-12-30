using PersonalServer.Protocol;

namespace PersonalServer.Core.Hub;

public enum RequestKind
{
    /// <summary>A paired device tried to create, rename or delete files on this PC.</summary>
    ChangeFiles,
    /// <summary>A paired device tried to open this PC's drives while this PC isn't available to it.</summary>
    Browse,
    /// <summary>Just paired: add the device to Common Storage?</summary>
    CommonStorage,
    /// <summary>Just paired: make this PC's drives available to the device?</summary>
    MakeAvailable,
}

/// <summary>A question for the owner, shown as a card in the tray panel. Nothing happens until it is answered; it expires by itself.</summary>
public sealed record PermissionRequest(string Id, RequestKind Kind, string DeviceId, string DeviceName, long CreatedAt)
{
    public string Title => Kind switch
    {
        RequestKind.ChangeFiles => $"{DeviceName} wants to change files on this PC",
        RequestKind.Browse => $"{DeviceName} wants to browse this PC",
        RequestKind.CommonStorage => $"Add {DeviceName} to Common Storage?",
        RequestKind.MakeAvailable => $"Make this PC's drives available to {DeviceName}?",
        _ => DeviceName,
    };

    public string Detail => Kind switch
    {
        RequestKind.ChangeFiles => "It can then create, rename and delete files and folders. Deleted items go to the Recycle Bin.",
        RequestKind.Browse => "It can then see this PC's drives and open files. Nothing is changed unless you also allow that.",
        RequestKind.CommonStorage => "Files in Common Storage are kept identical on both devices and stay available offline.",
        RequestKind.MakeAvailable => "It will be able to see and open files on this PC's drives. It can't change anything unless you allow that separately.",
        _ => "",
    };

    public string AllowLabel => Kind switch { RequestKind.CommonStorage => "Share", RequestKind.MakeAvailable => "Make available", _ => "Allow" };
    public string DenyLabel => "Not now";
}

/// <summary>
/// The owner's questions (plan §4.14): the same question about the same device is asked at most once every 5 minutes (even after "Not now"),
/// and an unanswered question disappears after 10 minutes, so a device that keeps trying can't flood the panel.
/// </summary>
public sealed class RequestBroker
{
    public const long ThrottleMs = 5 * 60_000L;
    public const long ExpiryMs = 10 * 60_000L;

    private readonly Func<long> _clock; private readonly long _throttle, _expiry;
    private readonly object _lock = new();
    private readonly List<PermissionRequest> _pending = new();
    private readonly Dictionary<(RequestKind, string), long> _lastAsked = new();
    private long _seq;
    public event Action? Changed;

    public RequestBroker(Func<long>? clock = null, long throttleMs = ThrottleMs, long expiryMs = ExpiryMs)
    { _clock = clock ?? Pairing.NowMs; _throttle = throttleMs; _expiry = expiryMs; }

    /// <summary>Asks the owner. Returns false when the same question was asked a moment ago (it is not asked again).</summary>
    public bool Ask(RequestKind kind, string deviceId, string deviceName)
    {
        bool added;
        lock (_lock)
        {
            long now = _clock(); Prune(now);
            if (_lastAsked.TryGetValue((kind, deviceId), out var last) && now - last < _throttle) return false;
            if (_pending.Any(r => r.Kind == kind && r.DeviceId == deviceId)) return false;
            _lastAsked[(kind, deviceId)] = now;
            _pending.Add(new PermissionRequest("r" + (++_seq), kind, deviceId, Pairing.CleanName(deviceName), now));
            added = true;
        }
        if (added) Changed?.Invoke();
        return added;
    }

    public IReadOnlyList<PermissionRequest> Pending() { lock (_lock) { Prune(_clock()); return _pending.ToList(); } }

    /// <summary>Removes and returns the request (the caller applies the answer). Null when it already expired or was answered.</summary>
    public PermissionRequest? Take(string id)
    {
        PermissionRequest? r;
        lock (_lock) { Prune(_clock()); r = _pending.FirstOrDefault(x => x.Id == id); if (r is not null) _pending.Remove(r); }
        if (r is not null) Changed?.Invoke();
        return r;
    }

    /// <summary>The question is moot (the permission was granted in Settings, or the device was removed).</summary>
    public void Withdraw(RequestKind? kind, string deviceId)
    {
        int n;
        lock (_lock) n = _pending.RemoveAll(r => r.DeviceId == deviceId && (kind is null || r.Kind == kind));
        if (n > 0) Changed?.Invoke();
    }

    public void Forget(string deviceId)
    {
        Withdraw(null, deviceId);
        lock (_lock) foreach (var k in _lastAsked.Keys.Where(k => k.Item2 == deviceId).ToList()) _lastAsked.Remove(k);
    }

    private void Prune(long now) { _pending.RemoveAll(r => now - r.CreatedAt >= _expiry); }
}
