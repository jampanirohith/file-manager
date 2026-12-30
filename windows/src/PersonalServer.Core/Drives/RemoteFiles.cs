using System.Globalization;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Drives;

/// <summary>Whether the other device lets this PC change its files: <c>write=1</c> yes, <c>ask</c> not yet (it is asking its owner), absent never.</summary>
public enum WriteAccess { No, Ask, Yes }

public sealed record RemoteListing(IReadOnlyList<RemoteEntry> Entries, WriteAccess Write, bool IsStorageList);

/// <summary>What a remote drive needs from another device. One implementation talks the protocol, another (tests) calls an <see cref="IHostFiles"/> directly.</summary>
public interface IRemoteFiles
{
    string DeviceName { get; }
    RemoteListing List(string path);
    RemoteEntry Stat(string path);
    /// <summary>Up to <see cref="Rpc.MaxChunk"/> bytes from <paramref name="offset"/>; fewer than asked means the end of the file.</summary>
    byte[] Read(string path, long offset, int length);
    (long Total, long Free) Space(string path);
    RemoteEntry Mkdir(string parent, string name);
    RemoteEntry Rename(string path, string newName);
    RemoteEntry Move(string path, string newParent);
    /// <summary>True when the device keeps the item in its own bin (Android's "Recently deleted").</summary>
    bool Delete(string path);
    /// <summary>Sends a whole file in order and returns it as the device now has it. Throws if the name is taken.</summary>
    RemoteEntry Upload(string parent, string name, long modifiedAt, Stream content, long size, Action<long>? progress = null, CancellationToken cancel = default);
}

/// <summary>The protocol side. <paramref name="client"/> is asked for a live session on every call (PeerLinks reconnects when needed).</summary>
public sealed class RpcRemoteFiles : IRemoteFiles
{
    private readonly Func<RpcClient> _client; private readonly Func<string> _deviceName;
    public RpcRemoteFiles(Func<RpcClient> client, Func<string> deviceName) { _client = client; _deviceName = deviceName; }
    public string DeviceName => _deviceName();

    /// <summary>How long a question about a folder, a file or free space may take before the device counts as away. Short on purpose: Explorer is waiting.</summary>
    public const int AskMs = 12_000, ListMs = 20_000, ReadMs = 30_000, SendMs = 60_000;

    private Frame Call(int type, Dictionary<string, string> fields, byte[]? body = null, bool retry = true, int timeoutMs = AskMs)
    {
        try { return _client().Call(type, fields, body, timeoutMs); }
        catch (StorageException e) when (e.Kind == StorageKind.Offline && retry && e.Message != RpcClient.NoAnswer)
        {
            // The session may simply have been dropped since the last call: one fresh attempt (only for requests that are safe to repeat,
            // and never after a time-out: the device didn't answer, asking it again would only double the wait).
            return CallOnce(type, fields, body, timeoutMs);
        }
        catch (StorageException e) { throw RemoteErrors.Explain(e, DeviceName); }
    }

    private Frame CallOnce(int type, Dictionary<string, string> fields, byte[]? body, int timeoutMs)
    {
        try { return _client().Call(type, fields, body, timeoutMs); }
        catch (StorageException e) { throw RemoteErrors.Explain(e, DeviceName); }
    }

    private static WriteAccess ParseWrite(Frame f) => f["write"] switch { "1" => WriteAccess.Yes, "ask" => WriteAccess.Ask, _ => WriteAccess.No };

    public RemoteListing List(string path)
    {
        var all = new List<RemoteEntry>(); long from = 0; var write = WriteAccess.No; bool top = false;
        while (true)
        {
            var f = Call(Rpc.List, new() { ["path"] = path, ["from"] = from.ToString(CultureInfo.InvariantCulture) }, timeoutMs: ListMs);
            if (from == 0) { write = ParseWrite(f); top = f["top"] == "1"; }
            all.AddRange(EntryCodec.Decode(f.Body));
            if (!long.TryParse(f["next"], out var next) || next <= from) break;
            from = next;
            if (all.Count > 2_000_000) throw new StorageException(StorageKind.Io, "The folder is too large to list");
        }
        // a device that can't be changed doesn't send "top"; its storages are still recognisable (folders of unknown size, at the root)
        if (!top && path.Trim('/').Length == 0 && all.Count > 0 && all.All(e => e.IsDirectory && e.Size < 0)) top = true;
        return new RemoteListing(all, write, top);
    }

    public RemoteEntry Stat(string path) => EntryCodec.Decode(Call(Rpc.Stat, new() { ["path"] = path }).Body).FirstOrDefault() ?? throw new StorageException(StorageKind.NotFound, "Not found");

    public byte[] Read(string path, long offset, int length) =>
        Call(Rpc.Read, new() { ["path"] = path, ["offset"] = offset.ToString(CultureInfo.InvariantCulture), ["length"] = Math.Min(length, Rpc.MaxChunk).ToString(CultureInfo.InvariantCulture) }, timeoutMs: ReadMs).Body;

    public (long Total, long Free) Space(string path)
    {
        var f = Call(Rpc.Space, new() { ["path"] = path });
        return (long.TryParse(f["total"], out var t) ? t : -1, long.TryParse(f["free"], out var fr) ? fr : -1);
    }

    private RemoteEntry One(Frame f) => EntryCodec.Decode(f.Body).FirstOrDefault() ?? throw new StorageException(StorageKind.Io, "The device sent no answer");

    public RemoteEntry Mkdir(string parent, string name) => One(Call(Rpc.Mkdir, new() { ["path"] = parent, ["name"] = name }, retry: false));
    public RemoteEntry Rename(string path, string newName) => One(Call(Rpc.Rename, new() { ["path"] = path, ["name"] = newName }, retry: false));
    public RemoteEntry Move(string path, string newParent) => One(Call(Rpc.Move, new() { ["path"] = path, ["to"] = newParent }, retry: false));
    public bool Delete(string path) => Call(Rpc.Delete, new() { ["path"] = path }, retry: false)["trashed"] == "1";

    public RemoteEntry Upload(string parent, string name, long modifiedAt, Stream content, long size, Action<long>? progress = null, CancellationToken cancel = default)
    {
        var id = Convert.ToHexString(Crypto.RandomBytes(8)).ToLowerInvariant();
        long offset = 0; var buffer = new byte[Rpc.MaxChunk];
        try
        {
            while (true)
            {
                cancel.ThrowIfCancellationRequested();
                int n = 0;
                while (n < buffer.Length) { int r = content.Read(buffer, n, buffer.Length - n); if (r == 0) break; n += r; }
                bool last = offset + n >= size || n == 0;
                var fields = new Dictionary<string, string> { ["id"] = id, ["offset"] = offset.ToString(CultureInfo.InvariantCulture) };
                if (offset == 0)
                {
                    fields["path"] = parent; fields["name"] = name;
                    fields["mtime"] = modifiedAt.ToString(CultureInfo.InvariantCulture); fields["size"] = size.ToString(CultureInfo.InvariantCulture);
                }
                if (last) fields["last"] = "1";
                var f = Call(Rpc.Put, fields, n == buffer.Length ? buffer : buffer.AsSpan(0, n).ToArray(), retry: false, timeoutMs: SendMs);
                offset += n; progress?.Invoke(offset);
                if (last) return One(f);
            }
        }
        catch (Exception)
        {
            try { _client().Call(Rpc.Put, new Dictionary<string, string> { ["id"] = id, ["abort"] = "1" }, null, 5_000); } catch (Exception) { }
            throw;
        }
    }
}

/// <summary>Calls an <see cref="IHostFiles"/> directly. Used by tests to exercise the drive logic against the same code Android and Windows hosts run, without a network.</summary>
public sealed class HostRemoteFiles : IRemoteFiles
{
    private readonly IHostFiles _files; private readonly Func<bool> _mayChange;
    public HostRemoteFiles(IHostFiles files, string deviceName = "Test device", Func<bool>? mayChange = null) { _files = files; DeviceName = deviceName; _mayChange = mayChange ?? (() => true); }
    public string DeviceName { get; }
    public Func<string, StorageException?>? Fault { get; set; }

    private void Check(string op) { if (Fault?.Invoke(op) is { } e) throw e; }

    public RemoteListing List(string path)
    {
        Check("list");
        var entries = _files.List(path);
        var w = !_files.CanChange ? WriteAccess.No : _mayChange() ? WriteAccess.Yes : WriteAccess.Ask;
        return new RemoteListing(entries, w, path.Trim('/').Length == 0 && _files.ListsStorages(path));
    }
    public RemoteEntry Stat(string path) { Check("stat"); return _files.Stat(path); }
    public byte[] Read(string path, long offset, int length) { Check("read"); return _files.Read(path, offset, Math.Min(length, Rpc.MaxChunk)); }
    public (long Total, long Free) Space(string path) { Check("space"); return _files.Space(path); }
    private void Change(string op) { Check(op); if (!_files.CanChange) throw HostErrors.NoChanges(); if (!_mayChange()) throw RemoteErrors.Explain(new StorageException(StorageKind.Denied, RemoteErrors.ChangesOff), DeviceName); }
    public RemoteEntry Mkdir(string parent, string name) { Change("mkdir"); return _files.Mkdir(parent, name); }
    public RemoteEntry Rename(string path, string newName) { Change("rename"); return _files.Rename(path, newName); }
    public RemoteEntry Move(string path, string newParent) { Change("move"); return _files.Move(path, newParent); }
    public bool Delete(string path) { Change("delete"); return _files.Delete(path); }

    public RemoteEntry Upload(string parent, string name, long modifiedAt, Stream content, long size, Action<long>? progress = null, CancellationToken cancel = default)
    {
        Change("upload");
        var up = _files.BeginUpload(parent, name, modifiedAt, size);
        try
        {
            var buf = new byte[Rpc.MaxChunk]; long done = 0;
            while (true)
            {
                cancel.ThrowIfCancellationRequested();
                int n = content.Read(buf, 0, buf.Length); if (n == 0) break;
                up.Write(buf.AsSpan(0, n).ToArray()); done += n; progress?.Invoke(done);
                Check("upload-piece");
            }
            return up.Commit();
        }
        catch (Exception) { up.Abort(); throw; }
    }
}
