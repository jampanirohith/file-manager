using PersonalServer.Protocol;

namespace PersonalServer.Core.Host;

/// <summary>One storage this computer shows to paired devices (a Windows volume). <see cref="Key"/> is the first path segment.</summary>
public sealed record HostMount(string Key, string Label, IHostFiles Files)
{
    /// <summary>A path-safe key for a storage id: letters, digits, dot, dash and underscore only (the Android client requires this).</summary>
    public static string KeyFor(string storageId)
    {
        var k = new string(storageId.Select(c => char.IsLetterOrDigit(c) || c is '.' or '_' or '-' ? c : '-').ToArray());
        return k.Length == 0 ? "storage" : k;
    }
}

/// <summary>
/// What a PC with several volumes shows to a paired device: the root lists the volumes as folders (<c>top=1</c>, <c>size = -1</c>, key = <c>v</c> + 8 hex of the
/// volume GUID), everything below a volume is that volume's own files. A port of Android's <c>VolumesHostFiles</c>; the list of volumes is asked for on every
/// request because a USB drive can come or go while a session is open. Nothing here can leave a volume.
/// </summary>
public sealed class VolumesHostFiles : IHostFiles
{
    private readonly Func<IReadOnlyList<HostMount>> _mounts;
    public VolumesHostFiles(Func<IReadOnlyList<HostMount>> mounts) { _mounts = mounts; }

    private sealed record Target(HostMount? Mount, string Rest);

    private Target Split(string path)
    {
        var segments = path.Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (segments.Length == 0) return new Target(null, "");
        var mount = _mounts().FirstOrDefault(m => m.Key == segments[0]) ?? throw new StorageException(StorageKind.NotFound, "Not found");
        return new Target(mount, string.Join("/", segments.Skip(1)));
    }

    private static RemoteEntry Top(HostMount m) => new(m.Label, true, -1L, 0L, false, m.Key);
    private static RemoteEntry Prefixed(HostMount m, RemoteEntry e) => e with { Path = e.Path.Length == 0 ? m.Key : m.Key + "/" + e.Path };

    public IReadOnlyList<RemoteEntry> List(string path)
    {
        var t = Split(path);
        return t.Mount is null ? _mounts().Select(Top).ToList() : t.Mount.Files.List(t.Rest).Select(e => Prefixed(t.Mount, e)).ToList();
    }

    public RemoteEntry Stat(string path)
    {
        var t = Split(path);
        if (t.Mount is null) return new RemoteEntry("", true, -1L, 0L, false, "");
        return t.Rest.Length == 0 ? Top(t.Mount) : Prefixed(t.Mount, t.Mount.Files.Stat(t.Rest));
    }

    public byte[] Read(string path, long offset, int length)
    {
        var t = Split(path);
        if (t.Mount is null || t.Rest.Length == 0) throw new StorageException(StorageKind.Invalid, "That is a folder");
        return t.Mount.Files.Read(t.Rest, offset, length);
    }

    /// <summary>The volume's own figures; for the root, every volume added up. Unknown if any volume cannot say.</summary>
    public (long Total, long Free) Space(string path)
    {
        var t = Split(path);
        if (t.Mount is not null) return t.Mount.Files.Space(t.Rest);
        long total = 0, free = 0;
        foreach (var m in _mounts())
        {
            (long Total, long Free) s;
            try { s = m.Files.Space(""); } catch (Exception) { s = (-1, -1); }
            if (s.Total < 0 || s.Free < 0) return (-1, -1);
            total += s.Total; free += s.Free;
        }
        return (total, free);
    }

    public IReadOnlyList<RemoteEntry> Search(string path, string query, int limit)
    {
        var t = Split(path);
        if (t.Mount is not null) return t.Mount.Files.Search(t.Rest, query, limit).Select(e => Prefixed(t.Mount, e)).ToList();
        var all = new List<RemoteEntry>();
        foreach (var m in _mounts())
        {
            if (all.Count >= limit) break;
            try { all.AddRange(m.Files.Search("", query, limit - all.Count).Select(e => Prefixed(m, e))); } catch (Exception) { }
        }
        return all;
    }

    public byte[]? Thumbnail(string path, int maxPx)
    {
        var t = Split(path);
        return t.Mount is null || t.Rest.Length == 0 ? null : t.Mount.Files.Thumbnail(t.Rest, maxPx);
    }

    public bool CanChange => _mounts().Any(m => m.Files.CanChange);
    public bool ListsStorages(string path) => path.Split('/', StringSplitOptions.RemoveEmptyEntries).Length == 0;

    private (HostMount, string) Inside(string path)
    {
        var t = Split(path);
        if (t.Mount is null || t.Rest.Length == 0) throw new StorageException(StorageKind.Invalid, "A whole drive can't be changed");
        return (t.Mount, t.Rest);
    }

    private (HostMount, string) FolderIn(string path)
    {
        var t = Split(path);
        return (t.Mount ?? throw new StorageException(StorageKind.Invalid, "Choose a drive first"), t.Rest);
    }

    public RemoteEntry Mkdir(string parent, string name) { var (m, rest) = FolderIn(parent); return Prefixed(m, m.Files.Mkdir(rest, name)); }
    public RemoteEntry Rename(string path, string newName) { var (m, rest) = Inside(path); return Prefixed(m, m.Files.Rename(rest, newName)); }

    public RemoteEntry Move(string path, string newParent)
    {
        var (m, rest) = Inside(path); var (m2, rest2) = FolderIn(newParent);
        if (m.Key != m2.Key) throw new StorageException(StorageKind.Unsupported, "Between storages");   // the asking device copies + removes by itself
        return Prefixed(m, m.Files.Move(rest, rest2));
    }

    public bool Delete(string path) { var (m, rest) = Inside(path); return m.Files.Delete(rest); }

    public IHostUpload BeginUpload(string parent, string name, long modifiedAt, long size)
    {
        var (m, rest) = FolderIn(parent);
        var inner = m.Files.BeginUpload(rest, name, modifiedAt, size);
        return new PrefixedUpload(m, inner);
    }

    private sealed class PrefixedUpload : IHostUpload
    {
        private readonly HostMount _m; private readonly IHostUpload _inner;
        public PrefixedUpload(HostMount m, IHostUpload inner) { _m = m; _inner = inner; }
        public void Write(byte[] bytes) => _inner.Write(bytes);
        public RemoteEntry Commit() => Prefixed(_m, _inner.Commit());
        public void Abort() => _inner.Abort();
    }
}

/// <summary>
/// Per-peer "may browse this PC" (plan D8): while off for the asking device, every request except PING is answered like a device that is not sharing
/// (<c>DENIED not-sharing</c>) and the owner is told once through <c>onAsked</c>.
/// </summary>
public sealed class BrowseGate : IRequestHandler
{
    private readonly IRequestHandler _inner; private readonly Func<PeerIdentity, bool> _mayBrowse; private readonly Action<PeerIdentity> _onAsked;
    public BrowseGate(IRequestHandler inner, Func<PeerIdentity, bool> mayBrowse, Action<PeerIdentity>? onAsked = null)
    { _inner = inner; _mayBrowse = mayBrowse; _onAsked = onAsked ?? (_ => { }); }

    public bool Handles(int type) => _inner.Handles(type);

    public Frame Handle(Frame request, PeerIdentity peer)
    {
        if (request.Type == Rpc.Ping || _mayBrowse(peer)) return _inner.Handle(request, peer);
        if (request.Type != Rpc.Space) { try { _onAsked(peer); } catch (Exception) { } }
        throw new StorageException(StorageKind.Denied, RemoteErrors.NotSharing);
    }
}
