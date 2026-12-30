using System.Net;
using System.Net.Sockets;

namespace PersonalServer.Protocol;

/// <summary>
/// Accepts connections from paired devices on the local network. Each connection goes through <see cref="SecureChannel.Respond"/>: a session is
/// served only for a device in the trust store (and only while <c>sharing</c> is on); a pairing connection only while an offer is open.
/// Everything else is closed before a single file name is revealed. Hardening beyond the Android host (plan §14.6): a cap on connections
/// that have not finished the handshake yet.
/// </summary>
public sealed class LanHost
{
    public const int HandshakeTimeoutMs = 10_000;
    public const int IdleTimeoutMs = 70_000;
    public const int MaxUnauthenticated = 8;

    private readonly ISigner _signer; private readonly ITrustStore _trust; private readonly Func<string> _deviceName;
    private readonly Func<IReadOnlyList<IRequestHandler>> _handlers; private readonly Func<PairingOffer?> _currentOffer;
    private readonly Action<TrustedDevice> _onPaired; private readonly Func<bool> _sharing; private readonly Func<long> _clock;
    private readonly Action<TrustedDevice, Endpoint> _onPeerEndpoint;
    private readonly Action<SecureSession>? _onSession;

    private Socket? _server;
    private readonly List<SecureSession> _live = new();
    private readonly object _liveLock = new();
    private int _unauthenticated;

    public LanHost(ISigner signer, ITrustStore trust, Func<string> deviceName, Func<IReadOnlyList<IRequestHandler>> handlers,
        Func<PairingOffer?> currentOffer, Action<TrustedDevice> onPaired, Func<bool>? sharing = null, Func<long>? clock = null,
        Action<TrustedDevice, Endpoint>? onPeerEndpoint = null, Action<SecureSession>? onSession = null)
    {
        _signer = signer; _trust = trust; _deviceName = deviceName; _handlers = handlers; _currentOffer = currentOffer; _onPaired = onPaired;
        _sharing = sharing ?? (() => true); _clock = clock ?? Pairing.NowMs; _onPeerEndpoint = onPeerEndpoint ?? ((_, _) => { });
        _onSession = onSession;
    }

    public int Port => (_server?.LocalEndPoint as IPEndPoint)?.Port ?? -1;
    public bool IsRunning => _server is not null;

    /// <summary>Starts listening on <paramref name="port"/> (0 = any free one) and returns the port actually used.</summary>
    public int Start(int port = 0, IPAddress? bind = null)
    {
        Stop();
        var s = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        s.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        s.Bind(new IPEndPoint(bind ?? IPAddress.Any, port));
        s.Listen(64);
        _server = s;
        new Thread(() => AcceptLoop(s)) { IsBackground = true, Name = "ps-lan-accept" }.Start();
        return ((IPEndPoint)s.LocalEndPoint!).Port;
    }

    public void Stop()
    {
        var s = _server; _server = null;
        if (s is not null) { try { s.Close(); } catch (Exception) { } }
        DisconnectAll();
    }

    /// <summary>Ends every open session (sharing was turned off).</summary>
    public void DisconnectAll()
    {
        List<SecureSession> copy;
        lock (_liveLock) { copy = _live.ToList(); _live.Clear(); }
        foreach (var x in copy) x.Close();
    }

    /// <summary>Ends the sessions of one device (it was just removed from the trust store).</summary>
    public void Disconnect(string deviceId)
    {
        List<SecureSession> copy;
        lock (_liveLock) copy = _live.Where(x => x.Peer.DeviceId == deviceId).ToList();
        foreach (var x in copy) x.Close();
    }

    public IReadOnlyList<string> ConnectedDeviceIds() { lock (_liveLock) return _live.Select(x => x.Peer.DeviceId).Distinct().ToList(); }

    private void AcceptLoop(Socket s)
    {
        while (true)
        {
            Socket client;
            try { client = s.Accept(); } catch (Exception) { break; }
            if (Interlocked.Increment(ref _unauthenticated) > MaxUnauthenticated)
            {
                Interlocked.Decrement(ref _unauthenticated);
                try { client.Close(); } catch (Exception) { }
                continue;
            }
            Task.Factory.StartNew(() => Serve(client), CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
        }
    }

    private void Serve(Socket socket)
    {
        bool counted = true;
        void Authenticated() { if (counted) { counted = false; Interlocked.Decrement(ref _unauthenticated); } }
        try
        {
            socket.NoDelay = true;
            socket.ReceiveTimeout = HandshakeTimeoutMs;
            socket.SendTimeout = 30_000;
            using var session = SecureChannel.Respond(new SocketDuplex(socket), _signer, (purpose, peer) => purpose switch
            {
                Purpose.Session => _sharing() && _trust.Get(peer.DeviceId) is { } t && t.PublicKey.AsSpan().SequenceEqual(peer.PublicKey),
                Purpose.Pair => _currentOffer()?.IsOpen(_clock()) == true,
                _ => false,
            });
            Authenticated();
            if (session.Purpose == Purpose.Pair)
            {
                var offer = _currentOffer(); if (offer is null) return;
                var ip = (socket.RemoteEndPoint as IPEndPoint)?.Address is { AddressFamily: AddressFamily.InterNetwork } a ? a.ToString() : null;
                var paired = Pairing.Accept(session, _signer, offer, _deviceName(), _clock(), store: d => _trust.Put(d), peerHost: ip, onEndpoint: _onPeerEndpoint);
                if (paired is not null) _onPaired(paired);
                return;
            }
            socket.ReceiveTimeout = IdleTimeoutMs;
            lock (_liveLock) _live.Add(session);
            try { _onSession?.Invoke(session); HostLoop.Serve(session, _handlers); }
            finally { lock (_liveLock) _live.Remove(session); }
        }
        catch (ChannelException) { }
        catch (IOException) { }
        catch (ObjectDisposedException) { }
        finally { Authenticated(); try { socket.Close(); } catch (Exception) { } }
    }
}

public static class LanClient
{
    public const int ConnectTimeoutMs = 4_000;

    internal static string Tried(Endpoint e, Exception ex)
    {
        var reason = ex is TimeoutException or OperationCanceledException ? "timed out" : (ex.Message.Split('\n')[0] is { Length: > 90 } m ? m[..90] : ex.Message.Split('\n')[0]);
        return $"{e.Host}:{e.Port} ({reason})";
    }

    /// <summary>How long a device may take to answer the secure handshake. A phone that is asleep accepts the connection but never answers, so this must be short.</summary>
    public const int HandshakeWaitMs = 6_000;

    private static Socket Open(Endpoint endpoint, int connectTimeoutMs = ConnectTimeoutMs)
    {
        var socket = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
        try
        {
            var addr = IPAddress.TryParse(endpoint.Host, out var ip) ? ip
                : Dns.GetHostAddresses(endpoint.Host).FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork) ?? throw new IOException("Unknown host " + endpoint.Host);
            using var cts = new CancellationTokenSource(connectTimeoutMs);
            try { socket.ConnectAsync(new IPEndPoint(addr, endpoint.Port), cts.Token).AsTask().GetAwaiter().GetResult(); }
            catch (OperationCanceledException) { throw new TimeoutException("connect timed out"); }
            socket.ReceiveTimeout = HandshakeWaitMs;                 // raised to the idle timeout once the device has answered
            socket.SendTimeout = 15_000;
            KeepAlive(socket);
            return socket;
        }
        catch (Exception) { try { socket.Close(); } catch (Exception) { } throw; }
    }

    /// <summary>Lets the operating system notice a vanished device (Wi-Fi off, phone asleep) in about 20 seconds instead of minutes.</summary>
    private static void KeepAlive(Socket socket)
    {
        try
        {
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveTime, 10);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveInterval, 3);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveRetryCount, 3);
        }
        catch (Exception) { /* an older system: the application-level ping still notices */ }
    }

    private static RpcClient ConnectOne(Endpoint endpoint, ISigner signer, TrustedDevice expected, CancellationToken cancel)
    {
        var socket = Open(endpoint);
        try
        {
            if (cancel.IsCancellationRequested) throw new OperationCanceledException();
            var session = SecureChannel.Initiate(new SocketDuplex(socket), signer, Purpose.Session, p => p.PublicKey.AsSpan().SequenceEqual(expected.PublicKey));
            socket.ReceiveTimeout = LanHost.IdleTimeoutMs;
            socket.SendTimeout = 30_000;
            return new RpcClient(session);
        }
        catch (Exception) { try { socket.Close(); } catch (Exception) { } throw; }
    }

    /// <summary>
    /// Opens a session to an already paired device and checks it is that device. Every known address is tried at the same time and the first device that answers
    /// correctly wins, so an old address of the phone (another network, a changed IP) costs nothing.
    /// </summary>
    public static RpcClient Connect(IEnumerable<Endpoint> endpoints, ISigner signer, TrustedDevice expected)
    {
        var list = endpoints.Distinct().Take(8).ToList();
        if (list.Count == 0) throw new ChannelException($"Couldn't reach {expected.Name}");
        var tried = new System.Collections.Concurrent.ConcurrentBag<string>();
        Exception? last = null;
        if (list.Count == 1)
        {
            try { return ConnectOne(list[0], signer, expected, CancellationToken.None); }
            catch (Exception e) { last = e; tried.Add(Tried(list[0], e)); }
        }
        else
        {
            var winner = new TaskCompletionSource<RpcClient>(TaskCreationOptions.RunContinuationsAsynchronously);
            using var stop = new CancellationTokenSource(); var token = stop.Token;
            int left = list.Count; Exception? lastError = null;
            foreach (var endpoint in list)
            {
                var ep = endpoint;
                Task.Factory.StartNew(() =>
                {
                    try
                    {
                        var client = ConnectOne(ep, signer, expected, token);
                        if (!winner.TrySetResult(client)) client.Dispose();
                    }
                    catch (Exception e)
                    {
                        lastError = e; tried.Add(Tried(ep, e));
                        if (Interlocked.Decrement(ref left) == 0) winner.TrySetException(e);
                    }
                }, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
            }
            try { return winner.Task.GetAwaiter().GetResult(); }
            catch (Exception) { last = lastError; }
            finally { stop.Cancel(); }
        }
        throw last is ChannelException ? last : new ChannelException($"Couldn't reach {expected.Name}" + (tried.IsEmpty ? "" : ". Tried " + string.Join(", ", tried)), last);
    }

    /// <summary>Runs the pairing exchange against the address in <paramref name="link"/> (or the given endpoints when a typed code has none).</summary>
    public static TrustedDevice Pair(PairingLink link, IReadOnlyList<Endpoint> endpoints, ISigner signer, string myName, long? now = null, int myPort = 0)
    {
        Exception last = new IOException("No address");
        var tried = new List<string>();
        foreach (var endpoint in endpoints.Count > 0 ? endpoints : link.Endpoints)
        {
            try { var socket = Open(endpoint, 2_500); socket.ReceiveTimeout = 20_000; return Pairing.Scan(new SocketDuplex(socket), signer, link, myName, now, myPort); }
            catch (Exception e) { last = e; tried.Add(Tried(endpoint, e)); }
        }
        throw last is ChannelException ? last : new ChannelException(
            "Couldn't reach the other device" + (tried.Count == 0 ? "" : " (tried " + string.Join(", ", tried) + ")") +
            ". Both devices need to be on the same network. Guest networks and some routers stop devices from talking to each other.", last);
    }
}
