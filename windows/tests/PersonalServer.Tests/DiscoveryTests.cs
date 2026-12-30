using System.Net;
using System.Net.NetworkInformation;
using PersonalServer.Core.Discovery;
using PersonalServer.Protocol;

namespace PersonalServer.Tests;

/// <summary>An in-memory Wi-Fi: every packet one node multicasts reaches every node (itself included, like real multicast loopback).</summary>
internal sealed class FakeMdnsNetwork
{
    private readonly List<Node> _nodes = new();
    public List<(string From, byte[] Data)> Log { get; } = new();

    public Node Add(string name, params string[] addresses) { var n = new Node(this, name, addresses.Select(IPAddress.Parse).ToList()); _nodes.Add(n); return n; }

    public sealed class Node : IMdnsTransport
    {
        private readonly FakeMdnsNetwork _net;
        public string Name { get; }
        public IReadOnlyList<IPAddress> LocalAddresses { get; }
        public event Action<MdnsPacket>? Received;
        public int Sent;
        public Node(FakeMdnsNetwork net, string name, List<IPAddress> addresses) { _net = net; Name = name; LocalAddresses = addresses; }

        public void SendMulticast(byte[] packet, IPAddress? viaLocal = null)
        {
            Sent++;
            lock (_net.Log) _net.Log.Add((Name, packet));
            foreach (var local in viaLocal is null ? LocalAddresses : new[] { viaLocal })
                foreach (var other in _net._nodes.ToList())
                    foreach (var theirs in other.LocalAddresses.Where(a => SameNet(a, local)))
                        other.Received?.Invoke(new MdnsPacket(packet, new IPEndPoint(local, 5353), theirs));
        }

        public void SendUnicast(byte[] packet, IPEndPoint to, IPAddress viaLocal)
        {
            Sent++;
            lock (_net.Log) _net.Log.Add((Name + "->" + to.Address, packet));
            foreach (var other in _net._nodes.Where(n => n.LocalAddresses.Contains(to.Address)))
                other.Received?.Invoke(new MdnsPacket(packet, new IPEndPoint(viaLocal, 5353), to.Address));
        }

        /// <summary>Delivers a packet as if it came from <paramref name="from"/>.</summary>
        public void Inject(byte[] packet, string from, int fromPort = 5353) =>
            Received?.Invoke(new MdnsPacket(packet, new IPEndPoint(IPAddress.Parse(from), fromPort), LocalAddresses[0]));

        public void Dispose() { }
        private static bool SameNet(IPAddress a, IPAddress b) { var x = a.GetAddressBytes(); var y = b.GetAddressBytes(); return x[0] == y[0] && x[1] == y[1] && x[2] == y[2]; }
    }
}

public class DnsCodecTests
{
    private static DnsMessage Sample() => new(0x1234, true,
        new[] { new DnsQuestion("_universalfiles._tcp.local", DnsType.Ptr, true) },
        new DnsRecord[] { new PtrRecord("_universalfiles._tcp.local", DnsCodec.Join("UF-0123456789ab", "_universalfiles", "_tcp", "local"), 4500) },
        new DnsRecord[]
        {
            new SrvRecord(DnsCodec.Join("UF-0123456789ab", "_universalfiles", "_tcp", "local"), 0, 0, 40123, "uf-0123456789ab.local", 120),
            new TxtRecord(DnsCodec.Join("UF-0123456789ab", "_universalfiles", "_tcp", "local"), new[] { "id=0123456789abcdef0123456789abcdef", "ünï=✓" }, 4500),
            new ARecord("uf-0123456789ab.local", IPAddress.Parse("192.168.1.20"), 120),
        });

    [Fact]
    public void EverythingTheAppSendsRoundTrips()
    {
        var m = Sample();
        var back = DnsCodec.Decode(DnsCodec.Encode(m));
        Assert.True(back.IsResponse); Assert.Equal(0x1234, back.Id);
        Assert.Equal(DnsType.Ptr, back.Questions.Single().Type); Assert.True(back.Questions.Single().UnicastResponse);
        Assert.Equal(m.Answers[0], back.Answers[0]);
        Assert.Equal(m.Additional[0], back.Additional[0]);
        var txt = Assert.IsType<TxtRecord>(back.Additional[1]); Assert.Equal(new[] { "id=0123456789abcdef0123456789abcdef", "ünï=✓" }, txt.Entries);
        Assert.Equal(IPAddress.Parse("192.168.1.20"), Assert.IsType<ARecord>(back.Additional[2]).Address);
    }

    [Fact]
    public void ADotInsideALabelStaysInsideTheLabel()
    {
        var name = DnsCodec.Join("Tom's PC. Home", "_universalfiles", "_tcp", "local");
        var back = DnsCodec.Decode(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[] { new PtrRecord("_universalfiles._tcp.local", name, 10) }, Array.Empty<DnsRecord>())));
        Assert.Equal(name, ((PtrRecord)back.Answers[0]).Target);
    }

    [Fact]
    public void CompressedNamesFromOtherDevicesAreUnderstood()
    {
        // header: 1 answer; owner "a.local"; PTR rdata = "b" + pointer to "local" inside the owner name
        var bytes = new List<byte> { 0, 0, 0x84, 0, 0, 0, 0, 1, 0, 0, 0, 0 };
        bytes.AddRange(new byte[] { 1, (byte)'a', 5, (byte)'l', (byte)'o', (byte)'c', (byte)'a', (byte)'l', 0 });   // name at offset 12; "local" starts at 14
        bytes.AddRange(new byte[] { 0, 12, 0, 1, 0, 0, 0, 10, 0, 4, 1, (byte)'b', 0xC0, 14 });
        var r = (PtrRecord)DnsCodec.Decode(bytes.ToArray()).Answers[0];
        Assert.Equal("a.local", r.Name); Assert.Equal("b.local", r.Target);
    }

    [Fact]
    public void HostilePacketsAreRefusedNeverCrashOrHang()
    {
        static byte[] Header(int qd = 0, int an = 0, byte b2 = 0, byte b3 = 0) => new byte[] { 0, 0, b2, b3, 0, (byte)qd, 0, (byte)an, 0, 0, 0, 0 };
        Assert.Throws<DnsException>(() => DnsCodec.Decode(new byte[5]));
        Assert.Throws<DnsException>(() => DnsCodec.Decode(new byte[DnsCodec.MaxMessage + 1]));
        var tooMany = Header(); tooMany[5] = 1; tooMany[6] = 0xFF;
        Assert.Throws<DnsException>(() => DnsCodec.Decode(tooMany));
        Assert.Throws<DnsException>(() => DnsCodec.Decode(Header(b2: 0x78)));   // opcode ≠ 0
        Assert.Throws<DnsException>(() => DnsCodec.Decode(Header(b3: 0x03)));   // error code ≠ 0
        var truncated = Header(1).Concat(new byte[] { 5, (byte)'a', (byte)'b' }).ToArray();
        Assert.Throws<DnsException>(() => DnsCodec.Decode(truncated));
        var forward = Header(1).Concat(new byte[] { 0xC0, 0x20, 0, 1, 0, 1 }).ToArray();                 // pointer to later data
        Assert.Throws<DnsException>(() => DnsCodec.Decode(forward));
        var self = Header(1).Concat(new byte[] { 0xC0, 12, 0, 1, 0, 1 }).ToArray();                       // pointer to itself
        Assert.Throws<DnsException>(() => DnsCodec.Decode(self));
        var longLabel = Header(1).Concat(new byte[] { 64 }).Concat(new byte[64]).Concat(new byte[] { 0, 0, 1, 0, 1 }).ToArray();
        Assert.Throws<DnsException>(() => DnsCodec.Decode(longLabel));
        var badA = Header(0, 1).Concat(new byte[] { 0, 0, 1, 0, 1, 0, 0, 0, 1, 0, 3, 1, 2, 3 }).ToArray();  // A record with 3 bytes
        Assert.Throws<DnsException>(() => DnsCodec.Decode(badA));
    }

    [Fact]
    public void ThousandsOfDamagedPacketsOnlyEverRaiseTheDocumentedError()
    {
        var good = DnsCodec.Encode(Sample()); var rng = new Random(12345);
        for (int i = 0; i < 30_000; i++)
        {
            var p = (byte[])good.Clone();
            int flips = rng.Next(1, 6);
            for (int f = 0; f < flips; f++) p[rng.Next(p.Length)] = (byte)rng.Next(256);
            if (rng.Next(4) == 0) p = p[..rng.Next(12, p.Length)];
            try { DnsCodec.Decode(p); } catch (DnsException) { }
        }
        var junk = new byte[400];
        for (int i = 0; i < 20_000; i++) { rng.NextBytes(junk); try { DnsCodec.Decode(junk[..rng.Next(12, junk.Length)]); } catch (DnsException) { } }
    }
}

public class MdnsTests
{
    private const string IdA = "0123456789abcdef0123456789abcdef";
    private const string IdB = "fedcba9876543210fedcba9876543210";

    private static DnsMessage ParseQuery(byte[] data) => DnsCodec.Decode(data);

    [Fact]
    public void TheAnnouncementMatchesWhatAndroidRegistersAndResolves()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20");
        using var responder = new MdnsResponder(pc, IdA, 40123, maxReplyDelayMs: 0);
        responder.Start();
        var m = DnsCodec.Decode(net.Log[0].Data);
        Assert.True(m.IsResponse);
        var ptr = m.Answers.OfType<PtrRecord>().Single();
        Assert.Equal("_universalfiles._tcp.local", ptr.Name);
        Assert.Equal("UF-0123456789ab._universalfiles._tcp.local", ptr.Target);          // UF-<first 12 hex>, as NsdDirectory.advertise()
        var srv = m.AllRecords.OfType<SrvRecord>().Single(); Assert.Equal(40123, srv.Port); Assert.Equal("uf-0123456789ab.local", srv.Target);
        Assert.Equal(new[] { "id=" + IdA }, m.AllRecords.OfType<TxtRecord>().Single().Entries);   // TXT id=<32 hex>
        Assert.Equal(IPAddress.Parse("192.168.1.20"), m.AllRecords.OfType<ARecord>().Single().Address);
    }

    [Fact]
    public void StoppingSaysGoodbyeWithZeroLifetime()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20");
        var responder = new MdnsResponder(pc, IdA, 40123, 0); responder.Start(); responder.Stop();
        var last = DnsCodec.Decode(net.Log[^1].Data);
        Assert.All(last.AllRecords, r => Assert.Equal(0u, r.Ttl));
    }

    [Fact]
    public void QuestionsAboutTheServiceTheInstanceAndTheHostAreAnswered()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        using var responder = new MdnsResponder(pc, IdA, 40123, 0, clock: () => Environment.TickCount64 + Random.Shared.Next()); responder.Start();
        var heard = new List<DnsMessage>();
        phone.Received += p => { var m = DnsCodec.Decode(p.Data); if (m.IsResponse) heard.Add(m); };
        net.Log.Clear();

        void Ask(string name, ushort type) { phone.SendMulticast(DnsCodec.Encode(new DnsMessage(0, false, new[] { new DnsQuestion(name, type) }, Array.Empty<DnsRecord>(), Array.Empty<DnsRecord>()))); }
        Ask("_universalfiles._tcp.local", DnsType.Ptr);
        var a1 = heard.Last();
        Assert.Single(a1.Answers.OfType<PtrRecord>()); Assert.NotEmpty(a1.Additional.OfType<SrvRecord>()); Assert.NotEmpty(a1.Additional.OfType<ARecord>());
        Ask("UF-0123456789AB._universalfiles._tcp.local", DnsType.Srv);                    // names are case-insensitive
        Assert.Contains(heard.Last().Answers, r => r is SrvRecord);
        Ask("UF-0123456789ab._universalfiles._tcp.local", DnsType.Txt);
        Assert.Contains(heard.Last().Answers, r => r is TxtRecord);
        Ask("uf-0123456789ab.local", DnsType.A);
        Assert.Contains(heard.Last().Answers, r => r is ARecord);
        int before = heard.Count;
        Ask("somebody-elses.local", DnsType.A); Ask("_http._tcp.local", DnsType.Ptr);
        Assert.Equal(before, heard.Count);
    }

    [Fact]
    public void AnAskerThatAlreadyKnowsTheAnswerIsNotTold()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        using var responder = new MdnsResponder(pc, IdA, 40123, 0); responder.Start();
        int replies = 0; phone.Received += p => { if (DnsCodec.Decode(p.Data).IsResponse) replies++; };
        var known = new PtrRecord("_universalfiles._tcp.local", "UF-0123456789ab._universalfiles._tcp.local", 4400);
        phone.SendMulticast(DnsCodec.Encode(new DnsMessage(0, false, new[] { new DnsQuestion("_universalfiles._tcp.local", DnsType.Ptr) }, new DnsRecord[] { known }, Array.Empty<DnsRecord>())));
        Assert.Equal(0, replies);
    }

    [Fact]
    public void AProgramThatIsNotAnMdnsParticipantGetsAUnicastAnswerToTheSamePacket()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var tool = net.Add("tool", "192.168.1.31");
        using var responder = new MdnsResponder(pc, IdA, 40123, 0); responder.Start();
        net.Log.Clear();
        var q = DnsCodec.Encode(new DnsMessage(0x4242, false, new[] { new DnsQuestion("_universalfiles._tcp.local", DnsType.Ptr) }, Array.Empty<DnsRecord>(), Array.Empty<DnsRecord>()));
        pc.Inject(q, "192.168.1.31", fromPort: 51234);
        var (who, data) = net.Log.Single();
        Assert.Equal("pc->192.168.1.31", who);
        Assert.Equal(0x4242, DnsCodec.Decode(data).Id);
    }

    [Fact]
    public void TheSameAnswerIsNotRepeatedWithinASecond()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        long now = 1_000_000;
        using var responder = new MdnsResponder(pc, IdA, 40123, 0, clock: () => now); responder.Start();
        int replies = 0; phone.Received += p => { if (DnsCodec.Decode(p.Data).IsResponse) replies++; };
        var q = DnsCodec.Encode(new DnsMessage(0, false, new[] { new DnsQuestion("_universalfiles._tcp.local", DnsType.Ptr) }, Array.Empty<DnsRecord>(), Array.Empty<DnsRecord>()));
        phone.SendMulticast(q); phone.SendMulticast(q); phone.SendMulticast(q);
        Assert.Equal(1, replies);
        now += 1500; phone.SendMulticast(q);
        Assert.Equal(2, replies);
    }

    [Fact]
    public void ABrowserFindsAnnouncingDevicesAndLosesThemWhenTheySayGoodbye()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        long now = 1_000_000;
        using var browser = new MdnsBrowser(pc, IdA, () => now);
        int changes = 0; browser.Changed += () => changes++;
        browser.Start();
        Assert.Empty(browser.Peers());
        using var phoneResponder = new MdnsResponder(phone, IdB, 40999, 0, clock: () => now);
        phoneResponder.Start();                                                              // its announcement is heard
        var peer = Assert.Single(browser.Peers());
        Assert.Equal(IdB, peer.DeviceId); Assert.Equal(new Endpoint("192.168.1.30", 40999), Assert.Single(peer.Endpoints));
        Assert.True(changes > 0);
        phoneResponder.Stop();
        Assert.Empty(browser.Peers());
    }

    [Fact]
    public void ABrowserThatStartsLateAsksAndGetsAnswers()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        using var phoneResponder = new MdnsResponder(phone, IdB, 40999, 0, clock: () => Environment.TickCount64 + 5); phoneResponder.Start();
        using var browser = new MdnsBrowser(pc, IdA);
        browser.Start();                                                                    // sends its question; the phone answers
        Assert.Equal(IdB, Assert.Single(browser.Peers()).DeviceId);
    }

    [Fact]
    public void RecordsExpireAndTheDeviceDisappears()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        long now = 1_000_000;
        using var browser = new MdnsBrowser(pc, IdA, () => now); browser.Start();
        using var r = new MdnsResponder(phone, IdB, 40999, 0, clock: () => now); r.Start();
        Assert.Single(browser.Peers());
        now += 121_000;                                                                      // A/SRV lifetime is 120 s
        Assert.Empty(browser.Peers());
    }

    [Fact]
    public void ItNeverListsItselfAndIgnoresInvalidIds()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var other = net.Add("other", "192.168.1.30");
        using var browser = new MdnsBrowser(pc, IdA); browser.Start();
        using var self = new MdnsResponder(other, IdA, 40000, 0); self.Start();              // someone announcing OUR id
        Assert.Empty(browser.Peers());
        var bad = DnsCodec.Join("UF-bad", "_universalfiles", "_tcp", "local");
        other.SendMulticast(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[]
        {
            new PtrRecord("_universalfiles._tcp.local", bad, 100),
            new SrvRecord(bad, 0, 0, 1234, "x.local", 100), new TxtRecord(bad, new[] { "id=NOT-A-DEVICE-ID" }, 100), new ARecord("x.local", IPAddress.Parse("192.168.1.30"), 100),
        }, Array.Empty<DnsRecord>())));
        Assert.Empty(browser.Peers());
    }

    [Fact]
    public void AnswersFromOutsideTheLanAreNotBelievedAndAddressesAreFiltered()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20");
        using var browser = new MdnsBrowser(pc, IdA); browser.Start();
        var inst = DnsCodec.Join("UF-fedcba987654", "_universalfiles", "_tcp", "local");
        byte[] Announce(string ip) => DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[]
        {
            new PtrRecord("_universalfiles._tcp.local", inst, 100), new SrvRecord(inst, 0, 0, 1234, "h.local", 100),
            new TxtRecord(inst, new[] { "id=" + IdB }, 100), new ARecord("h.local", IPAddress.Parse(ip), 100),
        }, Array.Empty<DnsRecord>()));
        pc.Inject(Announce("192.168.1.40"), "8.8.8.8");                                       // the sender is not on a private network
        Assert.Empty(browser.Peers());
        pc.Inject(Announce("8.8.4.4"), "192.168.1.40");                                       // announces a public address as the place to connect
        Assert.Empty(browser.Peers());
        pc.Inject(Announce("169.254.7.7"), "192.168.1.40");                                   // link-local
        Assert.Empty(browser.Peers());
        pc.Inject(Announce("192.168.1.40"), "192.168.1.40");
        Assert.Equal("192.168.1.40", Assert.Single(browser.Peers()).Endpoints.Single().Host);
    }

    [Fact]
    public void MissingPiecesAreRequestedAndGarbageIsIgnored()
    {
        var net = new FakeMdnsNetwork(); var pc = net.Add("pc", "192.168.1.20"); var phone = net.Add("phone", "192.168.1.30");
        using var browser = new MdnsBrowser(pc, IdA); browser.Start();
        net.Log.Clear();
        var inst = DnsCodec.Join("UF-fedcba987654", "_universalfiles", "_tcp", "local");
        pc.Inject(new byte[] { 1, 2, 3 }, "192.168.1.30"); pc.Inject(new byte[200], "192.168.1.30");           // garbage
        pc.Inject(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[] { new PtrRecord("_universalfiles._tcp.local", inst, 100) }, Array.Empty<DnsRecord>())), "192.168.1.30");
        var ask1 = DnsCodec.Decode(net.Log.Last(l => l.From == "pc").Data);
        Assert.Contains(ask1.Questions, q => q.Type == DnsType.Srv); Assert.Contains(ask1.Questions, q => q.Type == DnsType.Txt);
        pc.Inject(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[]
            { new SrvRecord(inst, 0, 0, 1234, "h.local", 100), new TxtRecord(inst, new[] { "id=" + IdB }, 100) }, Array.Empty<DnsRecord>())), "192.168.1.30");
        var ask2 = DnsCodec.Decode(net.Log.Last(l => l.From == "pc").Data);
        Assert.Contains(ask2.Questions, q => q.Type == DnsType.A && q.Name == "h.local");
        Assert.Empty(browser.Peers());
        pc.Inject(DnsCodec.Encode(new DnsMessage(0, true, Array.Empty<DnsQuestion>(), new DnsRecord[] { new ARecord("h.local", IPAddress.Parse("192.168.1.30"), 100) }, Array.Empty<DnsRecord>())), "192.168.1.30");
        Assert.Single(browser.Peers());
    }
}

public class NetworkInfoTests
{
    private static NicInfo Nic(string name, NetworkInterfaceType type, string ip, string desc = "", bool up = true) =>
        new(name, desc.Length == 0 ? name : desc, type, up, true, 1, new[] { (IPAddress.Parse(ip), IPAddress.Parse("255.255.255.0")) });

    [Theory]
    [InlineData("192.168.1.5", true)] [InlineData("10.0.0.7", true)] [InlineData("172.16.0.1", true)] [InlineData("172.31.255.1", true)] [InlineData("100.64.1.1", true)] [InlineData("100.127.1.1", true)]
    [InlineData("172.32.0.1", false)] [InlineData("100.128.0.1", false)] [InlineData("169.254.3.4", false)] [InlineData("127.0.0.1", false)] [InlineData("8.8.8.8", false)] [InlineData("224.0.0.251", false)] [InlineData("0.0.0.0", false)]
    public void LanAddressesFollowTheAndroidRule(string ip, bool lan) => Assert.Equal(lan, LanAddress.IsLan(IPAddress.Parse(ip)));

    [Fact]
    public void RealAdaptersComeFirstVirtualOnesAreDroppedOverlaysLast()
    {
        var all = new[]
        {
            Nic("vEthernet (WSL)", NetworkInterfaceType.Ethernet, "172.20.0.1"),
            Nic("Tailscale", NetworkInterfaceType.Ethernet, "100.100.1.2", "Tailscale Tunnel"),
            Nic("Ethernet", NetworkInterfaceType.Ethernet, "192.168.1.20", "Realtek PCIe GbE"),
            Nic("Wi-Fi", NetworkInterfaceType.Wireless80211, "192.168.1.21"),
            Nic("VMware Network Adapter VMnet8", NetworkInterfaceType.Ethernet, "192.168.88.1"),
            Nic("Loopback", NetworkInterfaceType.Loopback, "127.0.0.1"),
            Nic("Old Wi-Fi", NetworkInterfaceType.Wireless80211, "192.168.9.9", up: false),
            Nic("No DHCP", NetworkInterfaceType.Ethernet, "169.254.1.1"),
        };
        Assert.Equal(new[] { "Wi-Fi", "Ethernet", "Tailscale" }, Nics.Usable(all).Select(n => n.Name).ToArray());
        Assert.Equal(new[] { "192.168.1.21:40123", "192.168.1.20:40123", "100.100.1.2:40123" }, Nics.LocalEndpoints(all, 40123).Select(e => $"{e.Host}:{e.Port}").ToArray());
    }

    [Fact]
    public void OnLinkChecksTheSubnetMask()
    {
        var mask = IPAddress.Parse("255.255.255.0");
        Assert.True(Nics.IsOnLink(IPAddress.Parse("192.168.1.99"), IPAddress.Parse("192.168.1.20"), mask));
        Assert.False(Nics.IsOnLink(IPAddress.Parse("192.168.2.99"), IPAddress.Parse("192.168.1.20"), mask));
        Assert.True(Nics.IsOnLink(IPAddress.Parse("192.168.2.99"), IPAddress.Parse("192.168.1.20"), IPAddress.Parse("255.255.0.0")));
    }

    [Fact]
    public void ThisComputersAdaptersCanBeReadWithoutAnError() => Assert.NotNull(Nics.Current());
}
