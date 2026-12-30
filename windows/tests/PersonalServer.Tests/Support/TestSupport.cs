using System.Net;
using System.Net.Sockets;
using PersonalServer.Protocol;

namespace PersonalServer.Tests.Support;

/// <summary>Real loopback sockets, so framing and timing behave like the real thing.</summary>
public static class TestSupport
{
    public sealed class SocketPair : IDisposable
    {
        public Socket Client { get; }
        public Socket Server { get; }
        public SocketPair(Socket c, Socket s) { Client = c; Server = s; }
        public void Dispose() { try { Client.Close(); } catch { } try { Server.Close(); } catch { } }
    }

    public static SocketPair NewSocketPair()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        var client = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
        client.Connect(IPAddress.Loopback, port);
        var server = listener.AcceptSocket();
        client.ReceiveTimeout = 10_000; server.ReceiveTimeout = 10_000;
        client.NoDelay = true; server.NoDelay = true;
        return new SocketPair(client, server);
    }

    /// <summary>Runs <paramref name="serverSide"/> on a thread and returns both results (exceptions captured) once both have finished.</summary>
    public static (Result<A> Client, Result<B> Server) Both<A, B>(Func<A> clientSide, Func<B> serverSide)
    {
        Result<B> server = Result<B>.Fail(new InvalidOperationException("server side did not finish"));
        var t = new Thread(() => server = Result<B>.Run(serverSide)) { IsBackground = true };
        t.Start();
        var client = Result<A>.Run(clientSide);
        t.Join(15_000);
        return (client, server);
    }

    public readonly struct Result<T>
    {
        public T? Value { get; }
        public Exception? Error { get; }
        private Result(T? v, Exception? e) { Value = v; Error = e; }
        public bool IsSuccess => Error is null;
        public bool IsFailure => Error is not null;
        public static Result<T> Fail(Exception e) => new(default, e);
        public static Result<T> Run(Func<T> f) { try { return new(f(), null); } catch (Exception e) { return new(default, e); } }
        public T GetOrThrow() => Error is null ? Value! : throw new Exception("Result failed: " + Error.Message, Error);
    }

    /// <summary>A TCP relay that can flip one bit of the client-to-server stream, to simulate an attacker on the network.</summary>
    public sealed class Relay : IDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly Func<long, int, int> _mutate;
        private readonly List<Socket> _sockets = new();
        public int Port { get; }
        public int UpstreamPort { get; set; }
        public Relay(Func<long, int, int>? mutate = null) { _mutate = mutate ?? ((_, b) => b); _listener.Start(); Port = ((IPEndPoint)_listener.LocalEndpoint).Port; }

        public void Start() => new Thread(() =>
        {
            try
            {
                var front = _listener.AcceptSocket();
                var back = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
                back.Connect(IPAddress.Loopback, UpstreamPort);
                lock (_sockets) { _sockets.Add(front); _sockets.Add(back); }
                Pump(front, back, true); Pump(back, front, false);
            }
            catch { }
        }) { IsBackground = true }.Start();

        private void Pump(Socket from, Socket to, bool mutate) => new Thread(() =>
        {
            try
            {
                long index = 0; var buf = new byte[4096];
                while (true)
                {
                    int n = from.Receive(buf);
                    if (n <= 0) break;
                    if (mutate) for (int i = 0; i < n; i++) buf[i] = (byte)_mutate(index++, buf[i]);
                    to.Send(buf.AsSpan(0, n));
                }
            }
            catch { }
            finally { try { to.Shutdown(SocketShutdown.Send); } catch { } }
        }) { IsBackground = true }.Start();

        public void Dispose()
        {
            try { _listener.Stop(); } catch { }
            lock (_sockets) foreach (var s in _sockets) { try { s.Close(); } catch { } }
        }
    }
}
