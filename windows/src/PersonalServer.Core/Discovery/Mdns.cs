using System.Net;
using System.Net.Sockets;
using System.Text.RegularExpressions;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Discovery;

/// <summary>A packet received on one network interface. <see cref="LocalAddress"/> is this computer's address on that interface.</summary>
public sealed record MdnsPacket(byte[] Data, IPEndPoint From, IPAddress LocalAddress);

/// <summary>Sends and receives multicast DNS packets. The real one is <see cref="UdpMdnsTransport"/>; tests use an in-memory network.</summary>
public interface IMdnsTransport : IDisposable
{
    event Action<MdnsPacket>? Received;
    /// <summary>This computer's IPv4 addresses on interfaces that can reach a LAN.</summary>
    IReadOnlyList<IPAddress> LocalAddresses { get; }
    /// <summary>Sends to the mDNS group on one interface (<paramref name="viaLocal"/> = that interface's address), or on every interface when null.</summary>
    void SendMulticast(byte[] packet, IPAddress? viaLocal = null);
    void SendUnicast(byte[] packet, IPEndPoint to, IPAddress viaLocal);
}

public static class MdnsNames
{
    public const string ServiceType = "_universalfiles._tcp";                 // Android: NsdDirectory.TYPE = "_universalfiles._tcp."
    public const string Service = "_universalfiles._tcp.local";
    public const string Enumeration = "_services._dns-sd._udp.local";
    public const string Prefix = "UF-";

    public static string Instance(string deviceId) => Prefix + deviceId[..12];                    // UF-<first 12 hex of the device id>, as on Android
    public static string InstanceFull(string deviceId) => DnsCodec.Join(Instance(deviceId), "_universalfiles", "_tcp", "local");
    public static string HostName(string deviceId) => DnsCodec.Join("uf-" + deviceId[..12], "local");
    public static readonly Regex IdPattern = new("^[0-9a-f]{32}$", RegexOptions.Compiled);
}

/// <summary>A paired-device candidate found on the network. The id is unauthenticated hearsay: the secure channel proves who it really is.</summary>
public sealed record MdnsPeer(string DeviceId, string Instance, IReadOnlyList<Endpoint> Endpoints);

public static class LanAddress
{
    /// <summary>A private address a phone on the same Wi-Fi could reach: 10/8, 172.16/12, 192.168/16, and 100.64/10 (carrier-grade NAT, used by some hotspots, routers and VPN overlays). Same rule as Android.</summary>
    public static bool IsLan(IPAddress a)
    {
        if (a.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = a.GetAddressBytes();
        if (b[0] == 127 || b[0] == 0 || b[0] >= 224) return false;                   // loopback, "this host", multicast and reserved
        if (b[0] == 169 && b[1] == 254) return false;                                   // link-local (no DHCP)
        if (b[0] == 10) return true;
        if (b[0] == 172 && b[1] is >= 16 and <= 31) return true;
        if (b[0] == 192 && b[1] == 168) return true;
        return b[0] == 100 && (b[1] & 0xC0) == 0x40;
    }
}

/// <summary>
/// Announces this computer as <c>UF-&lt;12 hex&gt;._universalfiles._tcp.local</c> (SRV → host:port, TXT <c>id=&lt;device id&gt;</c>, A for each LAN address of the
/// interface the question came from) and answers questions about it, exactly the shape Android's NsdManager registers and resolves. Replies are
/// multicast (RFC 6762 §6.7 allows this and it works even when another program on the PC owns port 5353).
/// </summary>
public sealed class MdnsResponder : IDisposable
{
    private const uint LongTtl = 4500, ShortTtl = 120;
    private readonly IMdnsTransport _t; private readonly string _id; private readonly int _port; private readonly Random _rng = new();
    private readonly int _maxDelayMs; private readonly object _lock = new(); private readonly Dictionary<string, long> _lastSent = new();
    private readonly Func<long> _clock; private Timer? _refresh; private volatile bool _running;

    public MdnsResponder(IMdnsTransport transport, string deviceId, int port, int maxReplyDelayMs = 120, Func<long>? clock = null)
    {
        if (!MdnsNames.IdPattern.IsMatch(deviceId)) throw new ArgumentException("Not a device id", nameof(deviceId));
        _t = transport; _id = deviceId; _port = port; _maxDelayMs = maxReplyDelayMs; _clock = clock ?? (() => Environment.TickCount64);
    }

    public void Start()
    {
        if (_running) return;
        _running = true;
        _t.Received += OnPacket;
        Announce(ttlScale: 1);
        _refresh = new Timer(_ => { if (_running) Announce(1); }, null, 1_000, 100_000);        // again after a second (RFC: twice), then often enough that the short-lived records never expire
    }

    public void Stop()
    {
        if (!_running) return;
        _running = false;
        _t.Received -= OnPacket;
        _refresh?.Dispose(); _refresh = null;
        Announce(ttlScale: 0);                                                                  // "goodbye": records with TTL 0 tell others to forget us now
    }

    public void Dispose() => Stop();

    private IEnumerable<DnsRecord> Records(IPAddress local, uint scale)
    {
        uint L = scale == 0 ? 0 : LongTtl, S = scale == 0 ? 0 : ShortTtl;
        yield return new PtrRecord(MdnsNames.Service, MdnsNames.InstanceFull(_id), L);
        yield return new SrvRecord(MdnsNames.InstanceFull(_id), 0, 0, (ushort)_port, MdnsNames.HostName(_id), S);
        yield return new TxtRecord(MdnsNames.InstanceFull(_id), new[] { "id=" + _id }, L);
        yield return new ARecord(MdnsNames.HostName(_id), local, S);
    }

    private void Announce(uint ttlScale)
    {
        foreach (var local in _t.LocalAddresses.Where(LanAddress.IsLan))
        {
            try
            {
                var all = Records(local, ttlScale).ToList();
                _t.SendMulticast(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), all, Array.Empty<DnsRecord>())), local);
            }
            catch (Exception) { /* an interface that vanished: the others still get it */ }
        }
    }

    private void OnPacket(MdnsPacket p)
    {
        if (!_running) return;
        DnsMessage m;
        try { m = DnsCodec.Decode(p.Data); } catch (DnsException) { return; } catch (Exception) { return; }
        if (m.IsResponse || m.Questions.Count == 0) return;
        if (_t.LocalAddresses.Contains(p.From.Address)) return;                                 // our own question looped back
        if (!LanAddress.IsLan(p.LocalAddress)) return;

        var answers = new List<DnsRecord>(); var extra = new List<DnsRecord>();
        var all = Records(p.LocalAddress, 1).ToList();
        var ptr = all[0]; var srv = all[1]; var txt = all[2]; var a = all[3];
        bool wantsUnicast = false;
        foreach (var q in m.Questions)
        {
            var name = DnsCodec.Normalize(q.Name); bool any = q.Type == DnsType.Any;
            if (name == DnsCodec.Normalize(MdnsNames.Service) && (q.Type == DnsType.Ptr || any))
            {
                if (KnownAnswer(m, ptr)) continue;                                              // the asker already has it with plenty of life left
                answers.Add(ptr); extra.Add(srv); extra.Add(txt); extra.Add(a);
            }
            else if (name == DnsCodec.Normalize(MdnsNames.Enumeration) && (q.Type == DnsType.Ptr || any))
                answers.Add(new PtrRecord(MdnsNames.Enumeration, MdnsNames.Service, LongTtl));
            else if (name == DnsCodec.Normalize(MdnsNames.InstanceFull(_id)) && (q.Type is DnsType.Srv or DnsType.Txt || any))
            {
                if (q.Type == DnsType.Srv || any) answers.Add(srv);
                if (q.Type == DnsType.Txt || any) answers.Add(txt);
                extra.Add(a);
            }
            else if (name == DnsCodec.Normalize(MdnsNames.HostName(_id)) && (q.Type == DnsType.A || any)) answers.Add(a);
            else continue;
            wantsUnicast |= q.UnicastResponse;
        }
        if (answers.Count == 0) return;
        answers = answers.DistinctBy(r => (r.Name, r.Type)).ToList();
        extra = extra.Where(e => !answers.Any(x => x.Name == e.Name && x.Type == e.Type)).DistinctBy(r => (r.Name, r.Type)).ToList();

        // A question from a program that is not an mDNS participant (source port other than 5353) wants a plain unicast answer.
        bool legacy = p.From.Port != 5353;
        var packet = DnsCodec.Encode(new DnsMessage(legacy ? m.Id : (ushort)0, true, legacy ? m.Questions : Array.Empty<DnsQuestion>(), answers, extra));
        if (legacy) { SafeSend(() => _t.SendUnicast(packet, p.From, p.LocalAddress)); return; }

        // Answers to a shared record wait 20–120 ms so that several responders don't all talk at once; the same answer is not repeated within a second.
        string key = p.LocalAddress + "|" + string.Join(",", answers.Select(r => r.Name + "/" + r.Type));
        lock (_lock)
        {
            long now = _clock();
            if (_lastSent.TryGetValue(key, out var last) && now - last < 1000) return;
            _lastSent[key] = now;
            if (_lastSent.Count > 64) foreach (var k in _lastSent.Where(kv => now - kv.Value > 10_000).Select(kv => kv.Key).ToList()) _lastSent.Remove(k);
        }
        int delay = _maxDelayMs <= 0 ? 0 : _rng.Next(20, Math.Max(21, _maxDelayMs));
        if (delay == 0) SafeSend(() => _t.SendMulticast(packet, p.LocalAddress));
        else _ = Task.Delay(delay).ContinueWith(_ => { if (_running) SafeSend(() => _t.SendMulticast(packet, p.LocalAddress)); });
    }

    private static bool KnownAnswer(DnsMessage q, DnsRecord ours) =>
        q.Answers.OfType<PtrRecord>().Any(k => DnsCodec.Normalize(k.Name) == DnsCodec.Normalize(ours.Name) && DnsCodec.Normalize(k.Target) == DnsCodec.Normalize(((PtrRecord)ours).Target) && k.Ttl >= ours.Ttl / 2);

    private static void SafeSend(Action a) { try { a(); } catch (Exception) { } }
}

/// <summary>
/// Looks for other devices' <c>_universalfiles._tcp</c> announcements: asks at once and again at growing intervals, learns the PTR/SRV/TXT/A records from
/// every answer it hears (also unasked ones), asks for any missing piece, and forgets a device when its records expire or it says goodbye.
/// </summary>
public sealed class MdnsBrowser : IDisposable
{
    private sealed class Instance { public string Name = ""; public string? Host; public ushort Port; public string? Id; public long ExpiresAt; public long SrvExpires; public long TxtExpires; }
    private readonly IMdnsTransport _t; private readonly string _selfId; private readonly Func<long> _clock;
    private readonly object _lock = new();
    private readonly Dictionary<string, Instance> _instances = new();                          // by normalized instance name
    private readonly Dictionary<string, Dictionary<IPAddress, long>> _hosts = new();           // normalized host name → address → expiry (ms)
    private readonly Dictionary<string, long> _asked = new();
    private Timer? _timer; private int _round; private volatile bool _running;

    public event Action? Changed;

    public MdnsBrowser(IMdnsTransport transport, string selfDeviceId, Func<long>? clock = null)
    { _t = transport; _selfId = selfDeviceId; _clock = clock ?? (() => Environment.TickCount64); }

    public void Start()
    {
        if (_running) return;
        _running = true; _round = 0;
        _t.Received += OnPacket;
        Ask();
        _timer = new Timer(_ => Tick(), null, 1_000, 1_000);
    }

    public void Stop()
    {
        _running = false; _t.Received -= OnPacket; _timer?.Dispose(); _timer = null;
        lock (_lock) { _instances.Clear(); _hosts.Clear(); _asked.Clear(); }
    }

    public void Dispose() => Stop();

    /// <summary>Asks again right now (the user pressed "scan").</summary>
    public void Refresh() { _round = 0; Ask(); }

    private long _nextAsk;
    private void Tick()
    {
        if (!_running) return;
        long now = _clock();
        if (now < _nextAsk) { Prune(now); return; }
        Ask(); Prune(now);
    }

    private void Ask()
    {
        _round++;
        long gap = Math.Min(60_000, 1_000L << Math.Min(_round, 6));                            // 2 s, 4 s … then once a minute
        _nextAsk = _clock() + gap;
        var q = new DnsMessage(0, false, new[] { new DnsQuestion(MdnsNames.Service, DnsType.Ptr) }, Array.Empty<DnsRecord>(), Array.Empty<DnsRecord>());
        try { _t.SendMulticast(DnsCodec.Encode(q)); } catch (Exception) { }
    }

    private void Prune(long now)
    {
        bool changed = false;
        lock (_lock)
        {
            foreach (var k in _instances.Where(kv => kv.Value.ExpiresAt <= now).Select(kv => kv.Key).ToList()) { _instances.Remove(k); changed = true; }
            foreach (var h in _hosts.Values)
                foreach (var a in h.Where(kv => kv.Value <= now).Select(kv => kv.Key).ToList()) { h.Remove(a); changed = true; }
        }
        if (changed) Changed?.Invoke();
    }

    private void OnPacket(MdnsPacket p)
    {
        if (!_running) return;
        DnsMessage m;
        try { m = DnsCodec.Decode(p.Data); } catch (Exception) { return; }
        if (!m.IsResponse) return;
        if (!LanAddress.IsLan(p.From.Address)) return;                                          // answers from outside the LAN are not believed
        bool changed = false; var follow = new List<DnsQuestion>();
        long now = _clock();
        lock (_lock)
        {
            foreach (var r in m.AllRecords)
            {
                var name = DnsCodec.Normalize(r.Name); long expiry = now + (long)Math.Min(r.Ttl, 4500u) * 1000;
                switch (r)
                {
                    case PtrRecord ptr when name == DnsCodec.Normalize(MdnsNames.Service):
                    {
                        var key = DnsCodec.Normalize(ptr.Target);
                        if (ptr.Ttl == 0) { changed |= _instances.Remove(key); break; }
                        if (!_instances.TryGetValue(key, out var i)) { i = new Instance { Name = ptr.Target }; _instances[key] = i; changed = true; }
                        i.ExpiresAt = Math.Max(i.ExpiresAt, expiry);
                        break;
                    }
                    case SrvRecord srv when name.EndsWith("._universalfiles._tcp.local", StringComparison.Ordinal):
                    {
                        if (srv.Ttl == 0) { changed |= _instances.Remove(name); break; }
                        if (!_instances.TryGetValue(name, out var i)) { i = new Instance { Name = r.Name }; _instances[name] = i; }
                        if (i.Host != DnsCodec.Normalize(srv.Target) || i.Port != srv.Port) changed = true;
                        i.Host = DnsCodec.Normalize(srv.Target); i.Port = srv.Port; i.SrvExpires = expiry; i.ExpiresAt = Math.Max(i.ExpiresAt, expiry);
                        break;
                    }
                    case TxtRecord txt when name.EndsWith("._universalfiles._tcp.local", StringComparison.Ordinal):
                    {
                        if (txt.Ttl == 0) break;
                        if (!_instances.TryGetValue(name, out var i)) { i = new Instance { Name = r.Name }; _instances[name] = i; }
                        var id = txt.Entries.Select(e => e.Split('=', 2)).Where(kv => kv.Length == 2 && kv[0].Equals("id", StringComparison.OrdinalIgnoreCase)).Select(kv => kv[1].ToLowerInvariant()).FirstOrDefault();
                        if (id is not null && MdnsNames.IdPattern.IsMatch(id)) { if (i.Id != id) changed = true; i.Id = id; i.TxtExpires = expiry; i.ExpiresAt = Math.Max(i.ExpiresAt, expiry); }
                        break;
                    }
                    case ARecord a:
                    {
                        if (!_hosts.TryGetValue(name, out var h)) { h = new Dictionary<IPAddress, long>(); _hosts[name] = h; }
                        if (a.Ttl == 0) { changed |= h.Remove(a.Address); break; }
                        if (!h.ContainsKey(a.Address)) changed = true;
                        h[a.Address] = expiry;
                        if (_hosts.Count > 256) _hosts.Remove(_hosts.Keys.First());
                        break;
                    }
                }
            }
            if (_instances.Count > 256) foreach (var k in _instances.Keys.Skip(256).ToList()) _instances.Remove(k);
            // ask for whatever is still missing, at most once a second per question
            foreach (var (key, i) in _instances)
            {
                if (i.Host is null || i.Id is null)
                {
                    if (CanAsk("srv" + key, now)) { follow.Add(new DnsQuestion(i.Name, DnsType.Srv)); follow.Add(new DnsQuestion(i.Name, DnsType.Txt)); }
                }
                else if ((!_hosts.TryGetValue(i.Host, out var h) || h.Count == 0) && CanAsk("a" + i.Host, now)) follow.Add(new DnsQuestion(i.Host, DnsType.A));
            }
        }
        if (follow.Count > 0)
            try { _t.SendMulticast(DnsCodec.Encode(new DnsMessage(0, false, follow, Array.Empty<DnsRecord>(), Array.Empty<DnsRecord>()))); } catch (Exception) { }
        if (changed) Changed?.Invoke();
    }

    private bool CanAsk(string key, long now)
    {
        if (_asked.TryGetValue(key, out var t) && now - t < 1000) return false;
        _asked[key] = now; if (_asked.Count > 512) _asked.Clear();
        return true;
    }

    /// <summary>Everything that can be reached now (other devices only), with at most one entry per device.</summary>
    public IReadOnlyList<MdnsPeer> Peers()
    {
        lock (_lock)
        {
            long now = _clock();                                                              // expiry is checked here, not only by the timer
            var byId = new Dictionary<string, (string Instance, List<Endpoint> Eps)>();
            foreach (var i in _instances.Values)
            {
                if (i.Id is null || i.Id == _selfId || i.Host is null || i.Port == 0) continue;
                if (i.ExpiresAt <= now || i.SrvExpires <= now || i.TxtExpires <= now) continue;
                if (!_hosts.TryGetValue(i.Host, out var addrs)) continue;
                var eps = addrs.Where(kv => kv.Value > now).Select(kv => kv.Key).Where(LanAddress.IsLan).Select(a => new Endpoint(a.ToString(), i.Port)).ToList();
                if (eps.Count == 0) continue;
                if (!byId.TryGetValue(i.Id, out var cur)) byId[i.Id] = (i.Name, eps);
                else foreach (var e in eps) if (!cur.Eps.Contains(e)) cur.Eps.Add(e);
            }
            return byId.Select(kv => new MdnsPeer(kv.Key, kv.Value.Instance, kv.Value.Eps)).OrderBy(p => p.DeviceId, StringComparer.Ordinal).ToList();
        }
    }
}
