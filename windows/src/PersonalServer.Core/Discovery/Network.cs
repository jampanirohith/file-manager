using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Discovery;

/// <summary>What the app needs to know about one network adapter.</summary>
public sealed record NicInfo(string Name, string Description, NetworkInterfaceType Type, bool IsUp, bool SupportsMulticast, int Index,
    IReadOnlyList<(IPAddress Address, IPAddress Mask)> V4);

public static class Nics
{
    private static readonly string[] Virtual = { "vethernet", "hyper-v", "vmware", "virtualbox", "host-only", "wsl", "docker", "npcap", "loopback", "teredo", "isatap", "bluetooth", "pseudo", "miniport" };
    private static readonly string[] Overlay = { "tailscale", "zerotier", "wireguard", "wintun", "tap-windows", "openvpn", "vpn", "hamachi", "nordlynx" };

    public static bool IsVirtual(NicInfo n) =>
        n.Type is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel ||
        Virtual.Any(k => n.Name.Contains(k, StringComparison.OrdinalIgnoreCase) || n.Description.Contains(k, StringComparison.OrdinalIgnoreCase));

    public static bool IsOverlay(NicInfo n) => Overlay.Any(k => n.Name.Contains(k, StringComparison.OrdinalIgnoreCase) || n.Description.Contains(k, StringComparison.OrdinalIgnoreCase));

    /// <summary>Lower is better: Wi-Fi and Ethernet first, then everything else, then overlay networks (reachable only by devices on the same overlay).</summary>
    public static int Rank(NicInfo n) => IsOverlay(n) ? 9 : n.Type switch
    {
        NetworkInterfaceType.Wireless80211 => 0,
        NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet or NetworkInterfaceType.FastEthernetT => 1,
        _ => 5,
    };

    /// <summary>The adapters a phone on the same network could reach this computer through, best first.</summary>
    public static IReadOnlyList<NicInfo> Usable(IEnumerable<NicInfo> all) =>
        all.Where(n => n.IsUp && !IsVirtual(n) && n.V4.Any(a => LanAddress.IsLan(a.Address))).OrderBy(Rank).ThenBy(n => n.Name, StringComparer.Ordinal).ToList();

    /// <summary>Addresses for the pairing QR code and the "other devices can reach this PC at" list, best first, no duplicates.</summary>
    public static IReadOnlyList<Endpoint> LocalEndpoints(IEnumerable<NicInfo> all, int port) =>
        Usable(all).SelectMany(n => n.V4.Where(a => LanAddress.IsLan(a.Address)).Select(a => new Endpoint(a.Address.ToString(), port))).Distinct().ToList();

    /// <summary>True when <paramref name="remote"/> is on the same subnet as the local address (so a packet from it really came from this link).</summary>
    public static bool IsOnLink(IPAddress remote, IPAddress local, IPAddress mask)
    {
        var r = remote.GetAddressBytes(); var l = local.GetAddressBytes(); var m = mask.GetAddressBytes();
        if (r.Length != 4 || l.Length != 4 || m.Length != 4) return false;
        for (int i = 0; i < 4; i++) if ((r[i] & m[i]) != (l[i] & m[i])) return false;
        return true;
    }

    public static IReadOnlyList<NicInfo> Current()
    {
        var list = new List<NicInfo>();
        try
        {
            foreach (var n in NetworkInterface.GetAllNetworkInterfaces())
            {
                try
                {
                    var props = n.GetIPProperties();
                    int index = 0; try { index = props.GetIPv4Properties()?.Index ?? 0; } catch (Exception) { }
                    var v4 = props.UnicastAddresses.Where(u => u.Address.AddressFamily == AddressFamily.InterNetwork && u.IPv4Mask is not null).Select(u => (u.Address, u.IPv4Mask!)).ToList();
                    list.Add(new NicInfo(n.Name, n.Description, n.NetworkInterfaceType, n.OperationalStatus == OperationalStatus.Up, n.SupportsMulticast, index, v4));
                }
                catch (Exception) { /* an adapter that disappears while being read */ }
            }
        }
        catch (Exception) { }
        return list;
    }
}

/// <summary>
/// The real multicast DNS socket: one UDP socket on port 5353 (shared, so Windows' own DNS client and other programs can use it too) joined to
/// 224.0.0.251 on every usable adapter, with the receiving adapter recovered from the packet so answers carry the right address. Adapters are
/// re-read when the network changes.
/// </summary>
public sealed class UdpMdnsTransport : IMdnsTransport
{
    private static readonly IPAddress Group = IPAddress.Parse("224.0.0.251");
    private const int Port = 5353;
    private readonly Func<IReadOnlyList<NicInfo>> _nics;
    private readonly object _lock = new();
    private Socket? _socket; private Thread? _reader; private volatile bool _stop;
    private Dictionary<int, NicInfo> _byIndex = new();
    private readonly HashSet<IPAddress> _joined = new();
    private Timer? _poll;

    public event Action<MdnsPacket>? Received;
    public event Action? AdaptersChanged;

    public UdpMdnsTransport(Func<IReadOnlyList<NicInfo>>? nics = null) { _nics = nics ?? Nics.Current; }

    public IReadOnlyList<IPAddress> LocalAddresses
    {
        get { lock (_lock) return _byIndex.Values.SelectMany(n => n.V4.Select(a => a.Address)).ToList(); }
    }

    /// <summary>Opens the socket. Throws <see cref="IOException"/> when port 5353 can't be shared; callers then run without discovery.</summary>
    public void Start()
    {
        if (_socket is not null) return;
        var s = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        try
        {
            s.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            s.Bind(new IPEndPoint(IPAddress.Any, Port));
            s.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastTimeToLive, 255);
            s.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastLoopback, true);
            s.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.PacketInformation, true);
        }
        catch (Exception e) { s.Dispose(); throw new IOException("Port 5353 is not available for device discovery: " + e.Message, e); }
        _socket = s; _stop = false;
        Refresh();
        _reader = new Thread(ReadLoop) { IsBackground = true, Name = "ps-mdns" };
        _reader.Start();
        try { System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged += OnNetworkChanged; } catch (Exception) { }
        _poll = new Timer(_ => Refresh(), null, 30_000, 30_000);
    }

    private void OnNetworkChanged(object? sender, EventArgs e) => Refresh();

    /// <summary>Re-reads the adapters and joins the multicast group on any new one.</summary>
    public void Refresh()
    {
        var s = _socket; if (s is null) return;
        var usable = Nics.Usable(_nics());
        bool changed;
        lock (_lock)
        {
            var next = usable.Where(n => n.Index != 0).ToDictionary(n => n.Index);
            changed = !(next.Count == _byIndex.Count && next.All(kv => _byIndex.TryGetValue(kv.Key, out var o) && o.V4.Select(a => a.Address).SequenceEqual(kv.Value.V4.Select(a => a.Address))));
            _byIndex = next;
            foreach (var addr in usable.SelectMany(n => n.V4.Where(a => LanAddress.IsLan(a.Address)).Select(a => a.Address)))
            {
                if (!_joined.Add(addr)) continue;
                try { s.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.AddMembership, new MulticastOption(Group, addr)); }
                catch (Exception) { _joined.Remove(addr); }
            }
            _joined.RemoveWhere(a => !usable.Any(n => n.V4.Any(x => x.Address.Equals(a))));
        }
        if (changed) AdaptersChanged?.Invoke();
    }

    private void ReadLoop()
    {
        var buffer = new byte[DnsCodec.MaxMessage];
        while (!_stop)
        {
            try
            {
                var s = _socket; if (s is null) return;
                EndPoint ep = new IPEndPoint(IPAddress.Any, 0); var flags = SocketFlags.None;
                int n = s.ReceiveMessageFrom(buffer, 0, buffer.Length, ref flags, ref ep, out var info);
                if (n <= 0 || ep is not IPEndPoint from) continue;
                NicInfo? nic; lock (_lock) _byIndex.TryGetValue(info.Interface, out nic);
                if (nic is null) continue;
                var local = nic.V4.FirstOrDefault(a => LanAddress.IsLan(a.Address) && Nics.IsOnLink(from.Address, a.Address, a.Mask));
                if (local.Address is null) continue;                                    // not from this link: ignored (RFC 6762 §11)
                var handler = Received; if (handler is null) continue;
                var data = buffer.AsSpan(0, n).ToArray();
                try { handler(new MdnsPacket(data, from, local.Address)); } catch (Exception) { /* a handler bug never ends discovery */ }
            }
            catch (SocketException) { if (_stop) return; Thread.Sleep(200); }
            catch (ObjectDisposedException) { return; }
            catch (Exception) { if (_stop) return; Thread.Sleep(200); }
        }
    }

    public void SendMulticast(byte[] packet, IPAddress? viaLocal = null)
    {
        var s = _socket; if (s is null) return;
        IEnumerable<IPAddress> targets = viaLocal is not null ? new[] { viaLocal } : Nics.Usable(_nics()).SelectMany(n => n.V4.Where(a => LanAddress.IsLan(a.Address)).Select(a => a.Address)).ToList();
        foreach (var local in targets)
        {
            try
            {
                lock (_lock)   // the outgoing interface is a property of the socket, so sends are serialised
                {
                    s.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastInterface, local.GetAddressBytes());
                    s.SendTo(packet, new IPEndPoint(Group, Port));
                }
            }
            catch (Exception) { /* this adapter is gone or refuses; the others are still tried */ }
        }
    }

    public void SendUnicast(byte[] packet, IPEndPoint to, IPAddress viaLocal)
    {
        var s = _socket; if (s is null) return;
        try { lock (_lock) s.SendTo(packet, to); } catch (Exception) { }
    }

    public void Dispose()
    {
        _stop = true;
        try { System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged -= OnNetworkChanged; } catch (Exception) { }
        _poll?.Dispose();
        var s = _socket; _socket = null;
        try { s?.Close(); } catch (Exception) { }
    }
}
