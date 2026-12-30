using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Text;

namespace PersonalServer.Protocol;

public enum StorageKind { NotFound, Denied, Exists, Offline, Unsupported, Io, NoSpace, Cancelled, Invalid }

public static class StorageKindNames
{
    public static string ToWire(this StorageKind k) => k switch
    {
        StorageKind.NotFound => "NOT_FOUND", StorageKind.Denied => "DENIED", StorageKind.Exists => "EXISTS", StorageKind.Offline => "OFFLINE",
        StorageKind.Unsupported => "UNSUPPORTED", StorageKind.Io => "IO", StorageKind.NoSpace => "NO_SPACE", StorageKind.Cancelled => "CANCELLED",
        _ => "INVALID",
    };

    /// <summary>Unknown names map to IO, like the Android client.</summary>
    public static StorageKind FromWire(string? name) => name switch
    {
        "NOT_FOUND" => StorageKind.NotFound, "DENIED" => StorageKind.Denied, "EXISTS" => StorageKind.Exists, "OFFLINE" => StorageKind.Offline,
        "UNSUPPORTED" => StorageKind.Unsupported, "IO" => StorageKind.Io, "NO_SPACE" => StorageKind.NoSpace, "CANCELLED" => StorageKind.Cancelled,
        "INVALID" => StorageKind.Invalid, _ => StorageKind.Io,
    };
}

/// <summary>An error that is sent to the other device as an ERROR frame (<c>kind</c> + <c>msg</c>).</summary>
public class StorageException : Exception
{
    public StorageKind Kind { get; }
    public StorageException(StorageKind kind, string message, Exception? inner = null) : base(message, inner) { Kind = kind; }
}

/// <summary>Message types of the file protocol (the secure channel uses 1-4 and 127). Common Storage sync uses 64 and up.</summary>
public static class Rpc
{
    public const int Ping = 16, Pong = 17, List = 32, ListR = 33, Stat = 34, StatR = 35, Read = 36, ReadR = 37, Space = 38, SpaceR = 39,
        Search = 40, SearchR = 41, Thumb = 42, ThumbR = 43, Mkdir = 44, MkdirR = 45, Rename = 46, RenameR = 47, Delete = 48, DeleteR = 49,
        Move = 50, MoveR = 51, Put = 52, PutR = 53;
    /// <summary>The last message type of the file protocol; LIST..LAST are answered by <see cref="FileRequestHandler"/>.</summary>
    public const int Last = PutR;
    public const int MaxChunk = 256 * 1024;
    public const int Page = 1500;
}

/// <summary>One row of a remote listing.</summary>
public sealed record RemoteEntry(string Name, bool IsDirectory, long Size, long ModifiedAt, bool Hidden, string Path = "");

public static class EntryCodec
{
    public static byte[] Encode(IReadOnlyList<RemoteEntry> entries)
    {
        using var ms = new MemoryStream();
        Span<byte> b8 = stackalloc byte[8];
        BinaryPrimitives.WriteInt32BigEndian(b8, entries.Count); ms.Write(b8[..4]);
        foreach (var e in entries)
        {
            ms.WriteByte((byte)((e.IsDirectory ? 1 : 0) | (e.Hidden ? 2 : 0)));
            BinaryPrimitives.WriteInt64BigEndian(b8, e.Size); ms.Write(b8);
            BinaryPrimitives.WriteInt64BigEndian(b8, e.ModifiedAt); ms.Write(b8);
            var n = Encoding.UTF8.GetBytes(e.Name); var p = Encoding.UTF8.GetBytes(e.Path);
            if (n.Length > 65535 || p.Length > 65535) throw new WireException("Name too long");
            BinaryPrimitives.WriteUInt16BigEndian(b8, (ushort)n.Length); ms.Write(b8[..2]); ms.Write(n);
            BinaryPrimitives.WriteUInt16BigEndian(b8, (ushort)p.Length); ms.Write(b8[..2]); ms.Write(p);
        }
        return ms.ToArray();
    }

    public static List<RemoteEntry> Decode(byte[] bytes)
    {
        int pos = 0;
        ReadOnlySpan<byte> Take(int n)
        {
            if (n < 0 || bytes.Length - pos < n) throw new WireException("Truncated listing");
            var s = bytes.AsSpan(pos, n); pos += n; return s;
        }
        int count = BinaryPrimitives.ReadInt32BigEndian(Take(4));
        if (count < 0 || count > 20_000) throw new WireException("Bad entry count");
        var list = new List<RemoteEntry>(count);
        var utf8 = new UTF8Encoding(false, false);
        for (int i = 0; i < count; i++)
        {
            int flags = Take(1)[0];
            long size = BinaryPrimitives.ReadInt64BigEndian(Take(8));
            long mtime = BinaryPrimitives.ReadInt64BigEndian(Take(8));
            var name = utf8.GetString(Take(BinaryPrimitives.ReadUInt16BigEndian(Take(2))));
            var path = utf8.GetString(Take(BinaryPrimitives.ReadUInt16BigEndian(Take(2))));
            list.Add(new RemoteEntry(name, (flags & 1) != 0, size, mtime, (flags & 2) != 0, path));
        }
        return list;
    }
}

/// <summary>What a host lets paired devices see. Paths are relative with '/' separators; "" is the root. Implementations must never leave their root.</summary>
public interface IHostFiles
{
    IReadOnlyList<RemoteEntry> List(string path);
    RemoteEntry Stat(string path);
    byte[] Read(string path, long offset, int length);
    /// <summary>Total and free bytes of the storage that holds <paramref name="path"/>; -1 when unknown.</summary>
    (long Total, long Free) Space(string path);
    IReadOnlyList<RemoteEntry> Search(string path, string query, int limit);
    byte[]? Thumbnail(string path, int maxPx) => null;

    bool CanChange => false;
    /// <summary>True when <paramref name="path"/> lists this host's storages (not files): nothing can be made or removed there.</summary>
    bool ListsStorages(string path) => false;
    RemoteEntry Mkdir(string parent, string name) => throw HostErrors.NoChanges();
    RemoteEntry Rename(string path, string newName) => throw HostErrors.NoChanges();
    RemoteEntry Move(string path, string newParent) => throw HostErrors.NoChanges();
    /// <summary>Returns true when the item went to a bin it can be restored from, false when it is gone for good.</summary>
    bool Delete(string path) => throw HostErrors.NoChanges();
    /// <summary>Starts a new file: nothing is visible under <paramref name="name"/> until <see cref="IHostUpload.Commit"/>.</summary>
    IHostUpload BeginUpload(string parent, string name, long modifiedAt, long size) => throw HostErrors.NoChanges();
}

public static class HostErrors
{
    public static StorageException NoChanges() => new(StorageKind.Unsupported, "This device can't be changed");
}

/// <summary>A file being received. <see cref="Abort"/> leaves no trace; <see cref="Commit"/> makes it appear and returns it.</summary>
public interface IHostUpload
{
    void Write(byte[] bytes);
    RemoteEntry Commit();
    void Abort();
}

/// <summary>Something that answers one family of requests from a paired device.</summary>
public interface IRequestHandler
{
    bool Handles(int type);
    /// <summary>Returns the answer (its id is set by the caller). Throw <see cref="StorageException"/> to send an error.</summary>
    Frame Handle(Frame request, PeerIdentity peer);
}

/// <summary>The files being received from paired devices right now, so the pieces of one file land in the same place. Idle uploads are cancelled.</summary>
public sealed class UploadBook
{
    public sealed class Entry
    {
        public string DeviceId { get; }
        public IHostUpload Upload { get; }
        public long Written; public long Touched;
        public Entry(string deviceId, IHostUpload upload) { DeviceId = deviceId; Upload = upload; }
    }

    private readonly Func<long> _clock; private readonly long _idleMs; private readonly int _maxPerDevice;
    private readonly ConcurrentDictionary<string, Entry> _open = new();

    public UploadBook(Func<long>? clock = null, long idleMs = 120_000L, int maxPerDevice = 4)
    { _clock = clock ?? Pairing.NowMs; _idleMs = idleMs; _maxPerDevice = maxPerDevice; }

    public Entry Begin(string deviceId, string key, Func<IHostUpload> start)
    {
        Sweep();
        if (_open.ContainsKey(key)) throw new StorageException(StorageKind.Invalid, "That upload is already open");
        if (_open.Values.Count(e => e.DeviceId == deviceId) >= _maxPerDevice) throw new StorageException(StorageKind.Invalid, "Too many files are being sent at once");
        var entry = new Entry(deviceId, start()) { Touched = _clock() };
        _open[key] = entry;
        return entry;
    }

    public Entry? Get(string key) => _open.TryGetValue(key, out var e) ? e : null;
    public void Finish(string key) => _open.TryRemove(key, out _);
    public void Abort(string key) { if (_open.TryRemove(key, out var e)) { try { e.Upload.Abort(); } catch (Exception) { } } }
    public void AbortFor(string deviceId) { foreach (var kv in _open.ToArray()) if (kv.Value.DeviceId == deviceId) Abort(kv.Key); }
    public void AbortAll() { foreach (var k in _open.Keys.ToArray()) Abort(k); }
    public void Sweep() { long now = _clock(); foreach (var kv in _open.ToArray()) if (now - Interlocked.Read(ref kv.Value.Touched) > _idleMs) Abort(kv.Key); }
    public int Count => _open.Count;
}

public static class RemoteErrors
{
    /// <summary>What a device that is not sharing answers with. Part of the protocol.</summary>
    public const string NotSharing = "not-sharing";
    /// <summary>What a device answers a change with when its owner has not allowed changes from the asking device.</summary>
    public const string ChangesOff = "changes-off";

    private const string Fix = "open Personal Server, go to Settings, Devices, and turn on \"Make this device available\".";
    private const string Asking = "If Personal Server is open on it, it is asking its owner now: tap Allow there, then try again. Otherwise, on it, ";

    /// <summary>Turns what another device answers into a sentence that says what to do about it.</summary>
    public static StorageException Explain(StorageException e, string deviceName)
    {
        if (e.Kind == StorageKind.Denied && e.Message == ChangesOff)
            return new StorageException(StorageKind.Denied, $"{deviceName} doesn't allow this device to change its files yet. If Personal Server is open on {deviceName} it is asking now: tap Allow there, then try again. Otherwise, on {deviceName} open Settings, Devices, tap this device and choose \"Allow changes\".", e);
        if (e.Kind == StorageKind.Denied && e.Message == NotSharing)
            return new StorageException(StorageKind.Denied, $"{deviceName} isn't sharing its files yet. {Asking}{Fix}", e);
        if (e.Kind == StorageKind.Unsupported && e.Message == "Unknown request")
            return new StorageException(StorageKind.Denied, $"{deviceName} isn't sharing its files yet, or runs an older Personal Server. On {deviceName}, {Fix}", e);
        return e;
    }
}

/// <summary>
/// Answers file requests from <see cref="IHostFiles"/>. Reading is always allowed for a paired device while this device shares; changing only for
/// a device <c>mayChange</c> says yes to. A refused change tells <c>onChangeAsked</c> so the owner can be asked, and answers "changes-off".
/// </summary>
public sealed class FileRequestHandler : IRequestHandler
{
    private readonly IHostFiles _files; private readonly Func<PeerIdentity, bool> _mayChange; private readonly Action<PeerIdentity> _onChangeAsked; private readonly UploadBook _uploads;

    public FileRequestHandler(IHostFiles files, Func<PeerIdentity, bool>? mayChange = null, Action<PeerIdentity>? onChangeAsked = null, UploadBook? uploads = null)
    { _files = files; _mayChange = mayChange ?? (_ => false); _onChangeAsked = onChangeAsked ?? (_ => { }); _uploads = uploads ?? new UploadBook(); }

    public UploadBook Uploads => _uploads;

    public bool Handles(int type) => type is >= Rpc.List and <= Rpc.Last || type == Rpc.Ping;

    /// <summary>"write=1": this device may change files here. "write=ask": it could, once the owner allows it. Missing: nothing here can be changed.</summary>
    private Dictionary<string, string> WriteField(PeerIdentity peer, string path)
    {
        var d = new Dictionary<string, string>();
        if (!_files.CanChange) return d;
        d["write"] = _mayChange(peer) ? "1" : "ask";
        if (path.Length == 0 && _files.ListsStorages(path)) d["top"] = "1";
        return d;
    }

    private void RequireChange(PeerIdentity peer)
    {
        if (!_files.CanChange) throw new StorageException(StorageKind.Unsupported, "This device can't be changed");
        if (!_mayChange(peer))
        {
            try { _onChangeAsked(peer); } catch (Exception) { }
            throw new StorageException(StorageKind.Denied, RemoteErrors.ChangesOff);
        }
    }

    private static Frame EntryReply(int type, RemoteEntry e, Dictionary<string, string>? extra = null) =>
        new(type, fields: extra ?? new Dictionary<string, string>(), body: EntryCodec.Encode(new[] { e }));

    public Frame Handle(Frame request, PeerIdentity peer)
    {
        string path = request["path"] ?? "";
        switch (request.Type)
        {
            case Rpc.Ping: return new Frame(Rpc.Pong);
            case Rpc.List:
            {
                var all = _files.List(path);
                int from = (int)Math.Clamp(request.Long("from", 0), 0, all.Count);
                int to = Math.Min(all.Count, from + Rpc.Page);
                var fields = new Dictionary<string, string> { ["total"] = all.Count.ToString(), ["next"] = to < all.Count ? to.ToString() : "" };
                foreach (var kv in WriteField(peer, path.Trim('/'))) fields[kv.Key] = kv.Value;
                return new Frame(Rpc.ListR, fields: fields, body: EntryCodec.Encode(all.Skip(from).Take(to - from).ToList()));
            }
            case Rpc.Stat:
                return new Frame(Rpc.StatR, fields: WriteField(peer, path.Trim('/')), body: EntryCodec.Encode(new[] { _files.Stat(path) }));
            case Rpc.Read:
            {
                long want = Math.Min(request.Long("length", Rpc.MaxChunk), Rpc.MaxChunk);
                return new Frame(Rpc.ReadR, body: _files.Read(path, request.Long("offset", 0), (int)want));
            }
            case Rpc.Space:
            {
                var (total, free) = _files.Space(path);
                return new Frame(Rpc.SpaceR, fields: Wire.Fields(("total", total.ToString()), ("free", free.ToString())));
            }
            case Rpc.Thumb:
                return new Frame(Rpc.ThumbR, body: _files.Thumbnail(path, (int)request.Long("px", 160)) ?? Wire.Empty);
            case Rpc.Search:
                return new Frame(Rpc.SearchR, body: EntryCodec.Encode(_files.Search(path, request["q"] ?? "", (int)request.Long("limit", 200)).ToList()));
            case Rpc.Mkdir:
                RequireChange(peer); return EntryReply(Rpc.MkdirR, _files.Mkdir(path, request["name"] ?? ""));
            case Rpc.Rename:
                RequireChange(peer); return EntryReply(Rpc.RenameR, _files.Rename(path, request["name"] ?? ""));
            case Rpc.Move:
                RequireChange(peer); return EntryReply(Rpc.MoveR, _files.Move(path, request["to"] ?? ""));
            case Rpc.Delete:
                RequireChange(peer); return new Frame(Rpc.DeleteR, fields: Wire.Fields(("trashed", _files.Delete(path) ? "1" : "0")));
            case Rpc.Put: return Put(request, peer);
            default: throw new StorageException(StorageKind.Unsupported, "Unknown request");
        }
    }

    /// <summary>One piece of a file. The first piece (offset 0) opens the file, every piece must follow the one before exactly, the piece marked last commits it.</summary>
    private Frame Put(Frame request, PeerIdentity peer)
    {
        RequireChange(peer);
        var id = request["id"] ?? "";
        if (id.Length == 0 || id.Length > 64 || id.Any(c => !(char.IsLetterOrDigit(c) || c == '-' || c == '_'))) throw new StorageException(StorageKind.Invalid, "Bad upload id");
        var key = peer.DeviceId + "/" + id;
        if (request["abort"] == "1") { _uploads.Abort(key); return new Frame(Rpc.PutR); }
        _uploads.Sweep();
        long offset = request.Long("offset", 0);
        var entry = offset == 0
            ? _uploads.Begin(peer.DeviceId, key, () => _files.BeginUpload(request["path"] ?? "", request["name"] ?? "", request.Long("mtime", 0), request.Long("size", -1)))
            : _uploads.Get(key) ?? throw new StorageException(StorageKind.Invalid, "That upload is not open");
        lock (entry)
        {
            try
            {
                if (entry.Written != offset) throw new StorageException(StorageKind.Invalid, "A piece of the file arrived out of order");
                if (request.Body.Length > Rpc.MaxChunk) throw new StorageException(StorageKind.Invalid, "Piece too large");
                if (request.Body.Length > 0) entry.Upload.Write(request.Body);
                entry.Written += request.Body.Length;
                Interlocked.Exchange(ref entry.Touched, Pairing.NowMs());
                if (request["last"] == "1")
                {
                    var done = entry.Upload.Commit();
                    _uploads.Finish(key);
                    return EntryReply(Rpc.PutR, done, new Dictionary<string, string> { ["written"] = entry.Written.ToString() });
                }
            }
            catch (Exception) { _uploads.Abort(key); throw; }
        }
        return new Frame(Rpc.PutR, fields: Wire.Fields(("written", entry.Written.ToString())));
    }
}

/// <summary>Stands in for <see cref="FileRequestHandler"/> while this device is not sharing, so a paired device gets the reason instead of "Unknown request".</summary>
public sealed class SharingOffHandler : IRequestHandler
{
    private readonly Action<PeerIdentity> _onAsked;
    public SharingOffHandler(Action<PeerIdentity>? onAsked = null) { _onAsked = onAsked ?? (_ => { }); }
    public bool Handles(int type) => type is >= Rpc.List and <= Rpc.Last || type == Rpc.Ping;

    public Frame Handle(Frame request, PeerIdentity peer)
    {
        if (request.Type == Rpc.Ping) return new Frame(Rpc.Pong);
        if (request.Type != Rpc.Space) { try { _onAsked(peer); } catch (Exception) { } }
        throw new StorageException(StorageKind.Denied, RemoteErrors.NotSharing);
    }
}

/// <summary>Serves one authenticated session until it ends: each request runs on its own worker so a slow read never blocks a listing.</summary>
public static class HostLoop
{
    public const int MaxInFlight = 8;

    public static void Serve(SecureSession session, IReadOnlyList<IRequestHandler> handlers) => Serve(session, () => handlers);

    /// <summary><paramref name="handlers"/> is asked on every request, so what a session may do can change while it is open.</summary>
    public static void Serve(SecureSession session, Func<IReadOnlyList<IRequestHandler>> handlers)
    {
        using var inFlight = new SemaphoreSlim(MaxInFlight);
        try
        {
            while (session.IsOpen)
            {
                var request = session.Receive();
                var handler = handlers().FirstOrDefault(h => h.Handles(request.Type));
                if (handler is null) { Reply(session, request.Id, Error(new StorageException(StorageKind.Unsupported, "Unknown request"))); continue; }
                inFlight.Wait();
                Task.Factory.StartNew(() =>
                {
                    try
                    {
                        Frame answer;
                        try { answer = handler.Handle(request, session.Peer); }
                        catch (StorageException e) { answer = Error(e); }
                        catch (Exception e) { answer = Error(new StorageException(StorageKind.Io, "Request failed", e)); }
                        Reply(session, request.Id, answer);
                    }
                    finally { try { inFlight.Release(); } catch (ObjectDisposedException) { } }
                }, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
            }
        }
        catch (ChannelException) { }
        finally { session.Close(); }
    }

    private static void Reply(SecureSession session, int id, Frame frame)
    {
        try { session.Send(new Frame(frame.Type, id, frame.Fields, frame.Body)); } catch (ChannelException) { }
    }

    public static Frame Error(StorageException e)
    {
        var msg = e.Message;
        if (msg.Length > 500) msg = msg[..500];
        return new Frame(SecureChannel.TError, fields: Wire.Fields(("kind", e.Kind.ToWire()), ("msg", msg)));
    }
}

/// <summary>The calling side of the protocol over one session. Several calls may be in flight at once; answers are matched by id.</summary>
public sealed class RpcClient : IDisposable
{
    private readonly SecureSession _session;
    private readonly ConcurrentDictionary<int, TaskCompletionSource<Frame>> _pending = new();
    private int _ids;
    private volatile Exception? _failed;
    private readonly CancellationTokenSource _stop = new();

    public bool IsOpen => _failed is null && _session.IsOpen;
    public PeerIdentity Peer => _session.Peer;

    /// <summary>The message of the error thrown when a request got no answer in time. A caller that sees it must not simply repeat the request: the session has been closed.</summary>
    public const string NoAnswer = "The device did not answer";

    public RpcClient(SecureSession session, int keepAliveMs = 12_000)
    {
        _session = session;
        new Thread(ReadLoop) { IsBackground = true, Name = "ps-rpc-reader" }.Start();
        new Thread(() => PingLoop(keepAliveMs)) { IsBackground = true, Name = "ps-rpc-ping" }.Start();
    }

    private void ReadLoop()
    {
        try
        {
            while (true)
            {
                var f = _session.Receive();
                if (_pending.TryRemove(f.Id, out var box)) box.TrySetResult(f);
            }
        }
        catch (Exception e) { Fail(e); }
    }

    /// <summary>Marks the session as dead and answers every waiting request with "offline" at once.</summary>
    private void Fail(Exception e)
    {
        _failed ??= e;
        try { _session.Close(); } catch (Exception) { }
        var offline = new Frame(SecureChannel.TError, fields: Wire.Fields(("kind", "OFFLINE"), ("msg", "The device is not reachable")));
        foreach (var box in _pending.Values) box.TrySetResult(offline);
    }

    /// <summary>
    /// A session that stopped answering is closed straight away (not left "open" for the next caller to wait on too): every later request fails at once and
    /// the owner of the session reconnects. This is what keeps Explorer from waiting a full timeout again and again on a phone that went to sleep.
    /// </summary>
    private void PingLoop(int keepAliveMs)
    {
        try
        {
            while (IsOpen)
            {
                if (_stop.Token.WaitHandle.WaitOne(keepAliveMs)) return;
                if (IsOpen) Call(Rpc.Ping, timeoutMs: 8_000);
            }
        }
        catch (Exception) { }
    }

    public Frame Call(int type, IReadOnlyDictionary<string, string>? fields = null, byte[]? body = null, int timeoutMs = 30_000)
    {
        if (!IsOpen) throw new StorageException(StorageKind.Offline, "The device is not reachable");
        int id = Interlocked.Increment(ref _ids) & 0x7FFFFFFF;
        if (id == 0) id = Interlocked.Increment(ref _ids) & 0x7FFFFFFF;
        var box = new TaskCompletionSource<Frame>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pending[id] = box;
        try
        {
            try { _session.Send(new Frame(type, id, fields, body)); }
            catch (ChannelException e) { throw new StorageException(StorageKind.Offline, "The device is not reachable", e); }
            if (!box.Task.Wait(timeoutMs)) { Fail(new TimeoutException(NoAnswer)); throw new StorageException(StorageKind.Offline, NoAnswer); }
            var answer = box.Task.Result;
            if (answer.Type == SecureChannel.TError)
                throw new StorageException(StorageKindNames.FromWire(answer["kind"]), answer["msg"] ?? "Failed");
            return answer;
        }
        finally { _pending.TryRemove(id, out _); }
    }

    public void Dispose()
    {
        _failed ??= new IOException("closed");
        try { _stop.Cancel(); } catch (ObjectDisposedException) { }
        _session.Close();
    }
}
