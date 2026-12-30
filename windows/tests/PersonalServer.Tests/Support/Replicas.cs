using System.Security.Cryptography;
using PersonalServer.Protocol;
using PersonalServer.Sync;

namespace PersonalServer.Tests.Support;

/// <summary>One simulated computer: its own folder, Recycle Bin, history store, identity and clock.</summary>
public sealed class Replica : IDisposable
{
    public string Dir { get; }
    public string Root { get; }
    public string BinDir { get; }
    public SoftwareSigner Signer { get; } = SoftwareSigner.Generate();
    public string Id { get; }
    public string Name { get; }
    public MemoryMetaStore Store { get; } = new();
    public FolderRecycler Bin { get; }
    public CommonEngine Engine { get; private set; }
    public EngineOptions Options { get; }
    public MemoryTrustStore Trust { get; } = new();
    public long Now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public long Free = long.MaxValue / 4;

    public Replica(string name, Func<EngineOptions, EngineOptions>? tweak = null, IRecycler? recycler = null)
    {
        Name = name;
        Dir = Path.Combine(Path.GetTempPath(), "ps-test-" + Guid.NewGuid().ToString("N"));
        Root = Path.Combine(Dir, "root"); BinDir = Path.Combine(Dir, "bin");
        Directory.CreateDirectory(Root);
        Bin = new FolderRecycler(BinDir);
        Id = Crypto.DeviceId(Signer.PublicKey);
        Options = new EngineOptions { Clock = () => Interlocked.Read(ref Now), SettleMs = 0, FreeSpace = _ => Interlocked.Read(ref Free), CaseInsensitive = false };
        if (tweak is not null) Options = tweak(Options);
        Engine = new CommonEngine(Root, recycler ?? Bin, Id, name, Store, Options);
    }

    /// <summary>Simulates closing and re-opening the app: a fresh engine over the same folder and the same stored history.</summary>
    public void Restart(IRecycler? recycler = null) => Engine = new CommonEngine(Root, recycler ?? Bin, Id, Name, Store, Options);

    public string Full(string path) => Path.Combine(Root, path.Replace('/', Path.DirectorySeparatorChar));

    public void Write(string path, byte[] data, long mtimeMs = 1_700_000_000_000)
    {
        var f = Full(path);
        Directory.CreateDirectory(Path.GetDirectoryName(f)!);
        File.WriteAllBytes(f, data);
        CommonEngine.SetMtime(f, mtimeMs);
    }

    public void Write(string path, string text, long mtimeMs = 1_700_000_000_000) => Write(path, System.Text.Encoding.UTF8.GetBytes(text), mtimeMs);
    public string Read(string path) => File.ReadAllText(Full(path));
    public bool Has(string path) => File.Exists(Full(path)) || Directory.Exists(Full(path));
    public void Mkdir(string path) => Directory.CreateDirectory(Full(path));
    public void Remove(string path) { var f = Full(path); if (Directory.Exists(f)) Directory.Delete(f, true); else File.Delete(f); }

    /// <summary>Every file and folder (relative, forward slashes), except the engine's own partial folder.</summary>
    public List<string> Tree()
    {
        var all = new List<string>();
        foreach (var e in Directory.EnumerateFileSystemEntries(Root, "*", SearchOption.AllDirectories))
        {
            var rel = Path.GetRelativePath(Root, e).Replace(Path.DirectorySeparatorChar, '/');
            if (rel == CommonEngine.PartialDir || rel.StartsWith(CommonEngine.PartialDir + "/")) continue;
            all.Add(rel);
        }
        all.Sort(StringComparer.Ordinal);
        return all;
    }

    /// <summary>Everything on disk as "folder/" or "file|size|sha256", sorted: comparable with what the Android harness reports.</summary>
    public List<string> Listing()
    {
        var all = new List<string>();
        foreach (var rel in Tree())
        {
            var f = Full(rel);
            if (Directory.Exists(f)) all.Add(rel + "/");
            else { var d = File.ReadAllBytes(f); all.Add($"{rel}|{d.Length}|{Sha(d)}"); }
        }
        all.Sort(StringComparer.Ordinal); return all;
    }

    public static byte[] Det(int size, int seed) { var b = new byte[size]; for (int i = 0; i < size; i++) b[i] = (byte)(i * seed); return b; }

    public static byte[] Bytes(int length, int seed)
    {
        var rng = new Random(seed); var b = new byte[length]; rng.NextBytes(b); return b;
    }

    public static string Sha(byte[] data) => Crypto.Hex(SHA256.HashData(data));

    public void Dispose() { try { Directory.Delete(Dir, true); } catch (Exception) { } }
}

/// <summary>Runs one real encrypted session between two replicas and syncs from <c>client</c>'s side, like the app does.</summary>
public static class Link
{
    public sealed class Options
    {
        public Func<IRequestHandler, IRequestHandler>? WrapHost { get; init; }
        public CancellationToken Cancel { get; init; }
        public bool ServerAllowsCommonStorage { get; init; } = true;
    }

    public static SyncReport Sync(Replica client, Replica server, Options? options = null)
    {
        options ??= new Options();
        client.Trust.Put(new TrustedDevice(server.Id, server.Name, server.Signer.PublicKey, 1, CommonStorage: true, MayChange: true));
        server.Trust.Put(new TrustedDevice(client.Id, client.Name, client.Signer.PublicKey, 1, CommonStorage: options.ServerAllowsCommonStorage, MayChange: true));
        IRequestHandler handler = new CsHandler(server.Engine, server.Trust);
        if (options.WrapHost is not null) handler = options.WrapHost(handler);

        var pair = TestSupport.NewSocketPair();
        var (c, s) = TestSupport.Both(
            () => SecureChannel.Initiate(new SocketDuplex(pair.Client), client.Signer, Purpose.Session, p => p.DeviceId == server.Id),
            () => SecureChannel.Respond(new SocketDuplex(pair.Server), server.Signer, (_, p) => p.DeviceId == client.Id));
        var serverSession = s.GetOrThrow();
        var host = new Thread(() => HostLoop.Serve(serverSession, new[] { handler })) { IsBackground = true };
        host.Start();
        using var rpc = new RpcClient(c.GetOrThrow());
        try { return new CommonSync(client.Engine, rpc, server.Id).Run(options.Cancel); }
        finally { serverSession.Close(); host.Join(5000); }
    }

    /// <summary>Syncs both ways until nothing is left to do (like the app does over a few rounds). Returns the reports.</summary>
    public static List<SyncReport> Settle(Replica a, Replica b, int maxRounds = 6)
    {
        var reports = new List<SyncReport>();
        for (int i = 0; i < maxRounds; i++)
        {
            var r1 = Sync(a, b); var r2 = Sync(b, a);
            reports.Add(r1); reports.Add(r2);
            if (!r1.DidAnything && !r2.DidAnything && r1.Failed.Count == 0 && r2.Failed.Count == 0) break;
        }
        return reports;
    }

    /// <summary>A request handler that fails after <paramref name="allowedReads"/> READ requests, like a network drop in the middle of a download.</summary>
    public sealed class DropAfterReads : IRequestHandler
    {
        private readonly IRequestHandler _inner; private int _left;
        public DropAfterReads(IRequestHandler inner, int allowedReads) { _inner = inner; _left = allowedReads; }
        public bool Handles(int type) => _inner.Handles(type);
        public Frame Handle(Frame request, PeerIdentity peer)
        {
            if (request.Type == CsMsg.Read && Interlocked.Decrement(ref _left) < 0) throw new StorageException(StorageKind.Offline, "dropped");
            return _inner.Handle(request, peer);
        }
    }
}
