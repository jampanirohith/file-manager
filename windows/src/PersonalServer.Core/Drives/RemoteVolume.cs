using System.Globalization;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Drives;

public sealed class RemoteVolumeOptions
{
    public string StagingDir { get; init; } = "";
    public Func<long> Clock { get; init; } = () => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public long ListingTtlMs { get; init; } = 15_000;
    public long StaleListingMaxAgeMs { get; init; } = 10 * 60_000;
    /// <summary>How long the free-space numbers are reused (Explorer asks for them very often).</summary>
    public long SpaceTtlMs { get; init; } = 20_000;
    /// <summary>How many 256 KiB reads may be on their way to the device at once. Folders of photos make Explorer ask for dozens of thumbnails; the rest of the questions must not queue behind them.</summary>
    public int MaxParallelReads { get; init; } = 4;
    /// <summary>Largest existing file that can be changed in place (it is copied to this PC first). Bigger ones must be replaced as a whole.</summary>
    public long MaxHydrateBytes { get; init; } = 256L * 1024 * 1024;
    public int ReadAheadBlocks { get; init; } = 2;
    public long CacheBytes { get; init; } = 64L * 1024 * 1024;
    public int UploadBackoffUnitMs { get; init; } = 5_000;
    public bool StartUploads { get; init; } = true;
}

/// <summary>
/// What Explorer sees of one other device: its storages as folders, its files with Windows-safe names, reads served from the device in cached 256 KiB pieces with
/// read-ahead, and writes staged on this PC and sent when the file is closed (plan §6). It knows nothing about WinFsp (that adapter is a thin layer on top), which is why
/// it can be tested against the real Android and Windows host code on any machine.
/// Honest limits: no timestamps/attribute changes, no in-place writes into the device's file (the file is copied here, changed, and replaced as a whole), delete asks the device.
/// </summary>
public sealed class RemoteVolume : IDisposable
{
    private readonly IRemoteFiles _remote; private readonly RemoteVolumeOptions _o;
    private readonly object _lock = new();
    private readonly BlockCache _cache;
    private readonly Dictionary<string, DirCache> _dirs = new(StringComparer.Ordinal);
    private readonly Dictionary<string, Pending> _pending = new(StringComparer.Ordinal);           // by job id
    private readonly UploadQueue _queue;
    private readonly HashSet<string> _prefetching = new();
    private volatile bool _online = true; private volatile string? _problem;
    private bool _disposed;
    private readonly SemaphoreSlim _reads;
    private readonly Dictionary<string, Task<DirCache>> _loading = new(StringComparer.Ordinal);
    private int _epoch;                                        // raised whenever cached listings are thrown away, so an answer that was already on its way never brings an old state back
    private VolumeSpace? _space; private long _spaceAt; private int _spaceBusy;

    public event Action? Changed;
    public bool IsOnline => _online;
    public string? Problem => _problem;
    public UploadQueue Uploads => _queue;
    public string DeviceName => _remote.DeviceName;
    public int CacheCount => _cache.Count;

    private sealed class DirCache
    {
        public RemoteListing Listing = null!; public long At; public bool Stale;
        public List<(RemoteEntry Entry, string Win)> Items = new();
        public Dictionary<string, (RemoteEntry Entry, string Win)> ByName = new(StringComparer.OrdinalIgnoreCase);
    }

    /// <summary>A file on its way to the device (open for writing, or queued). Shown in listings under its final name straight away.</summary>
    private sealed class Pending
    {
        public string Id = ""; public string Parent = ""; public string Name = ""; public string Staging = "";
        public bool Dirty; public int Open; public bool Queued; public string? Replace; public long Mtime;
        public bool Hydrated; public long RemoteSize = -1; public long RemoteMtime; public string? RemotePath;
        public FileStream? Stream; public readonly object Lock = new();
        public bool MtimeFixed;
        public long Length => !Hydrated && RemoteSize >= 0 ? RemoteSize : Stream is not null ? Stream.Length : File.Exists(Staging) ? new FileInfo(Staging).Length : 0;
    }

    public RemoteVolume(IRemoteFiles remote, RemoteVolumeOptions options)
    {
        _remote = remote; _o = options;
        if (_o.StagingDir.Length == 0) throw new ArgumentException("A staging folder is required", nameof(options));
        Directory.CreateDirectory(_o.StagingDir);
        _cache = new BlockCache(_o.CacheBytes);
        _reads = new SemaphoreSlim(Math.Max(1, _o.MaxParallelReads));
        _queue = new UploadQueue(_o.StagingDir, remote, _o.Clock, _o.UploadBackoffUnitMs);
        foreach (var j in _queue.Jobs())
            _pending[j.Id] = new Pending { Id = j.Id, Parent = j.ParentRemote, Name = j.Name, Staging = j.StagingFile, Dirty = true, Queued = true, Replace = j.ReplacePath, Mtime = j.MtimeMs, Hydrated = true };
        _queue.Completed += OnUploaded; _queue.Changed += () => Changed?.Invoke();
        // staged files with no job are leftovers of a crash (never queued): they are removed after a day, the owner's data is only ever in jobs
        foreach (var f in Directory.GetFiles(_o.StagingDir, "*.part")) { try { if (DateTime.UtcNow - File.GetLastWriteTimeUtc(f) > TimeSpan.FromDays(1) && _queue.Jobs().All(j => j.StagingFile != f)) File.Delete(f); } catch (Exception) { } }
        if (_o.StartUploads) _queue.Start();
    }

    // ---- Paths and listings --------------------------------------------------------------------------------------------

    private static string[] Parts(string winPath) => winPath.Split(new[] { '\\', '/' }, StringSplitOptions.RemoveEmptyEntries);
    private static string Join(string parent, string name) => parent.Length == 0 ? name : parent.TrimEnd('/') + "/" + name;
    private static string JoinWin(IEnumerable<string> parts) => "\\" + string.Join("\\", parts);

    private VfsException Map(StorageException e)
    {
        if (e.Kind == StorageKind.Offline) { _online = false; _problem = e.Message; Changed?.Invoke(); }
        return VfsException.From(e);
    }

    private void Reached() { if (!_online || _problem is not null) { _online = true; _problem = null; Changed?.Invoke(); } }

    /// <summary>
    /// The listing of a folder. A listing younger than the time-to-live is used as it is. With <paramref name="quick"/> (looking up a name, opening a file: what Explorer does
    /// constantly) an older one is also used and refreshed in the background, so these questions are answered from memory. Asking for a new listing of a folder
    /// (<paramref name="quick"/> false) waits for the device. Many callers asking for the same folder at once cause ONE request.
    /// </summary>
    private DirCache GetDir(string remotePath, bool fresh = false, bool quick = false)
    {
        long now = _o.Clock();
        DirCache? old;
        lock (_lock) _dirs.TryGetValue(remotePath, out old);
        if (old is not null && !fresh && !old.Stale)
        {
            long age = now - old.At;
            if (age < _o.ListingTtlMs) return old;
            if (quick && age < _o.StaleListingMaxAgeMs) { RefreshInBackground(remotePath); return old; }
        }
        return Load(remotePath, old, now);
    }

    private DirCache Load(string remotePath, DirCache? old, long now)
    {
        Task<DirCache> task; bool mine = false;
        lock (_lock)
        {
            if (!_loading.TryGetValue(remotePath, out task!))
            {
                int epoch = _epoch;
                task = new Task<DirCache>(() => Fetch(remotePath, old, now, epoch));
                _loading[remotePath] = task; mine = true;
            }
        }
        if (mine)
        {
            try { task.RunSynchronously(); }
            finally { lock (_lock) { if (_loading.TryGetValue(remotePath, out var t) && ReferenceEquals(t, task)) _loading.Remove(remotePath); } }
        }
        return task.GetAwaiter().GetResult();
    }

    private void RefreshInBackground(string remotePath)
    {
        lock (_lock) { if (_disposed || _loading.ContainsKey(remotePath)) return; }
        Task.Run(() => { try { GetDir(remotePath, fresh: true); } catch (Exception) { /* the next question tries again */ } });
    }

    private DirCache Fetch(string remotePath, DirCache? old, long now, int epoch)
    {
        try
        {
            var listing = _remote.List(remotePath);
            Reached();
            var d = new DirCache { Listing = listing, At = now };
            foreach (var (entry, win) in NameMap.Unique(listing.Entries.Where(e => e.Name.Length > 0), e => e.Name, listing.IsStorageList ? NameMap.ToStorageFolder : null))
            {
                if (!d.ByName.TryAdd(win, (entry, win))) continue;
                d.Items.Add((entry, win));
            }
            lock (_lock) { if (_epoch == epoch) _dirs[remotePath] = d; }
            return d;
        }
        catch (StorageException e)
        {
            var ex = Map(e);
            if (e.Kind == StorageKind.Offline && old is not null && now - old.At < _o.StaleListingMaxAgeMs) { old.Stale = true; return old; }   // shown, flagged: nothing can be opened
            lock (_lock) _dirs.Remove(remotePath);
            throw ex;
        }
    }

    private void Invalidate(string remoteParent) { lock (_lock) { _dirs.Remove(remoteParent); _loading.Remove(remoteParent); _epoch++; } Changed?.Invoke(); }

    private sealed record Located(string RemotePath, string Parent, string WinName, RemoteEntry? Entry, Pending? Pending, bool IsRoot, DirCache? ParentDir);

    private Pending? PendingAt(string parent, string winName)
    {
        lock (_lock) return _pending.Values.FirstOrDefault(p => p.Parent == parent && string.Equals(NameMap.ToWindows(p.Name), winName, StringComparison.OrdinalIgnoreCase));
    }

    private Located Locate(string winPath)
    {
        var parts = Parts(winPath);
        if (parts.Length == 0) return new Located("", "", "", null, null, true, null);
        string cur = "";
        for (int i = 0; i < parts.Length; i++)
        {
            var dir = GetDir(cur, quick: true);
            bool last = i == parts.Length - 1;
            var pend = PendingAt(cur, parts[i]);
            if (dir.ByName.TryGetValue(parts[i], out var hit) && (pend is null || !last))
            {
                var next = hit.Entry.Path.Length > 0 ? hit.Entry.Path : Join(cur, hit.Entry.Name);
                if (last) return new Located(next, cur, hit.Win, hit.Entry, null, false, dir);
                if (!hit.Entry.IsDirectory) throw new VfsException(VfsError.NotDirectory, "Not a folder");
                cur = next; continue;
            }
            if (pend is not null && last) return new Located(Join(cur, pend.Name), cur, NameMap.ToWindows(pend.Name), dir.ByName.TryGetValue(parts[i], out var h2) ? h2.Entry : null, pend, false, dir);
            if (last) return new Located(Join(cur, NameMap.FromWindows(parts[i])), cur, parts[i], null, null, false, dir);
            throw new VfsException(VfsError.NotFound, "Not found");
        }
        throw new VfsException(VfsError.NotFound, "Not found");
    }

    private VfsNode NodeOf(Located l, string winPath)
    {
        if (l.IsRoot) return new VfsNode("\\", "", true, 0, _o.Clock(), false, false, "");
        if (l.Pending is { } p)
            return new VfsNode(winPath, l.WinName, false, p.Length, p.Mtime, false, true, l.RemotePath);
        var e = l.Entry ?? throw new VfsException(VfsError.NotFound, "Not found");
        return new VfsNode(winPath, l.WinName, e.IsDirectory, e.IsDirectory ? 0 : Math.Max(0, e.Size), e.ModifiedAt, e.Hidden, false, l.RemotePath);
    }

    public VfsNode GetNode(string winPath)
    {
        var l = Locate(winPath);
        if (l.IsRoot) return NodeOf(l, "\\");
        if (l.Entry is null && l.Pending is null) throw new VfsException(VfsError.NotFound, "Not found");
        return NodeOf(l, JoinWin(Parts(winPath)));
    }

    /// <summary>Whether <paramref name="winPath"/>'s folder listing came from memory because the device is away.</summary>
    public bool IsListingStale(string winPath)
    {
        try { var l = Locate(winPath); lock (_lock) return _dirs.TryGetValue(l.RemotePath, out var d) && d.Stale; } catch (VfsException) { return false; }
    }

    public IReadOnlyList<VfsNode> ReadDirectory(string winPath)
    {
        var l = Locate(winPath);
        if (!l.IsRoot && (l.Entry is null || !l.Entry.IsDirectory)) throw new VfsException(l.Entry is null ? VfsError.NotFound : VfsError.NotDirectory, "Not a folder");
        var dir = GetDir(l.RemotePath);
        var basePath = l.IsRoot ? "" : JoinWin(Parts(winPath));
        var nodes = new List<VfsNode>(dir.Items.Count);
        var shadowed = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        List<Pending> pend; lock (_lock) pend = _pending.Values.Where(p => p.Parent == l.RemotePath).ToList();
        foreach (var p in pend) shadowed.Add(NameMap.ToWindows(p.Name));
        foreach (var (e, win) in dir.Items)
        {
            if (shadowed.Contains(win)) continue;
            var rp = e.Path.Length > 0 ? e.Path : Join(l.RemotePath, e.Name);
            nodes.Add(new VfsNode(basePath + "\\" + win, win, e.IsDirectory, e.IsDirectory ? 0 : Math.Max(0, e.Size), e.ModifiedAt, e.Hidden, false, rp));
        }
        foreach (var p in pend) { var w = NameMap.ToWindows(p.Name); nodes.Add(new VfsNode(basePath + "\\" + w, w, false, p.Length, p.Mtime, false, true, Join(l.RemotePath, p.Name))); }
        return nodes.OrderByDescending(n => n.IsDirectory).ThenBy(n => n.Name, StringComparer.OrdinalIgnoreCase).ToList();
    }

    /// <summary>Free space and size. Answered from memory for 20 seconds (and from the last answer when the device is away), the rest of the time with one request.</summary>
    public VolumeSpace GetSpace()
    {
        long now = _o.Clock();
        VolumeSpace? cached; long at; lock (_lock) { cached = _space; at = _spaceAt; }
        if (cached is { } fresh && now - at < _o.SpaceTtlMs) return fresh;
        if (cached is { } known)
        {
            if (Interlocked.CompareExchange(ref _spaceBusy, 1, 0) == 0)
                Task.Run(() => { try { FetchSpace(); } catch (Exception) { } finally { Interlocked.Exchange(ref _spaceBusy, 0); } });
            return known;
        }
        return FetchSpace();
    }

    private VolumeSpace FetchSpace()
    {
        try
        {
            var (t, f) = _remote.Space(""); Reached();
            var v = t < 0 || f < 0 ? new VolumeSpace(0, 0) : new VolumeSpace(t, Math.Min(f, t));
            lock (_lock) { _space = v; _spaceAt = _o.Clock(); }
            return v;
        }
        catch (StorageException e) { throw Map(e); }
    }

    /// <summary>The device's answer to "may this PC change files here": yes, ask (it is asking its owner) or no.</summary>
    public WriteAccess WriteAccessAt(string winPath)
    {
        var l = Locate(winPath);
        return GetDir(l.RemotePath).Listing.Write;
    }

    public void Refresh() { lock (_lock) { _dirs.Clear(); _loading.Clear(); _epoch++; _space = null; } _cache.Clear(); Changed?.Invoke(); }

    // ---- Reading -------------------------------------------------------------------------------------------------------

    public IVfsHandle OpenFile(string winPath, bool forWrite = false, bool truncate = false)
    {
        var l = Locate(winPath);
        if (l.IsRoot || (l.Entry?.IsDirectory ?? false)) throw new VfsException(VfsError.IsDirectory, "That is a folder");
        if (l.Entry is null && l.Pending is null) throw new VfsException(VfsError.NotFound, "Not found");
        var node = NodeOf(l, JoinWin(Parts(winPath)));
        if (l.Pending is { } p && !p.Queued) return OpenPending(p, node, forWrite);
        if (l.Pending is { Queued: true }) { if (forWrite) throw new VfsException(VfsError.Busy, "The file is still being sent to the device"); return new StagedReadHandle(l.Pending, node); }
        if (!forWrite) return new RemoteReadHandle(this, node, l.Entry!);
        return BeginEdit(l, node, truncate);
    }

    private sealed class StagedReadHandle : IVfsHandle
    {
        private readonly FileStream _fs; public VfsNode Node { get; }
        public StagedReadHandle(Pending p, VfsNode node) { Node = node; _fs = new FileStream(p.Staging, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete); }
        public bool CanWrite => false; public long Length => _fs.Length;
        public int Read(long offset, Span<byte> dst) { _fs.Position = offset; return _fs.Read(dst); }
        public int Write(long offset, ReadOnlySpan<byte> src) => throw new VfsException(VfsError.AccessDenied, "Read only");
        public void SetLength(long length) => throw new VfsException(VfsError.AccessDenied, "Read only");
        public void SetModified(long unixMs) { }
        public void Dispose() => _fs.Dispose();
    }

    private sealed class RemoteReadHandle : IVfsHandle
    {
        private readonly RemoteVolume _v; private readonly RemoteEntry _e; private long _lastEnd = -1;
        public VfsNode Node { get; }
        public RemoteReadHandle(RemoteVolume v, VfsNode node, RemoteEntry e) { _v = v; Node = node; _e = e; }
        public bool CanWrite => false; public long Length => Math.Max(0, _e.Size);
        public int Read(long offset, Span<byte> dst)
        {
            int n = _v.ReadRemote(Node.RemotePath, _e, offset, dst, _lastEnd == offset || _lastEnd < 0 && offset == 0);
            if (n > 0) _lastEnd = offset + n;
            return n;
        }
        public int Write(long offset, ReadOnlySpan<byte> src) => throw new VfsException(VfsError.AccessDenied, "Read only");
        public void SetLength(long length) => throw new VfsException(VfsError.AccessDenied, "Read only");
        public void SetModified(long unixMs) { }
        public void Dispose() { }
    }

    internal int ReadRemote(string path, RemoteEntry e, long offset, Span<byte> dst, bool sequential)
    {
        long size = Math.Max(0, e.Size);
        if (offset < 0) throw new VfsException(VfsError.Invalid, "Bad offset");
        if (offset >= size || dst.Length == 0) return 0;
        int want = (int)Math.Min(dst.Length, size - offset), done = 0;
        while (done < want)
        {
            long pos = offset + done, index = pos / BlockCache.BlockSize; int within = (int)(pos % BlockCache.BlockSize);
            var block = BlockAt(path, e, index);
            if (within >= block.Length) throw new VfsException(VfsError.Io, "The device sent less data than the file has");
            int take = Math.Min(want - done, block.Length - within);
            block.AsSpan(within, take).CopyTo(dst.Slice(done)); done += take;
        }
        if (sequential) for (int k = 1; k <= _o.ReadAheadBlocks; k++) Prefetch(path, e, (offset + done - 1) / BlockCache.BlockSize + k);
        return done;
    }

    private byte[] BlockAt(string path, RemoteEntry e, long index)
    {
        long start = index * BlockCache.BlockSize; long size = Math.Max(0, e.Size);
        int expected = (int)Math.Min(BlockCache.BlockSize, size - start);
        return _cache.Get(path, size, e.ModifiedAt, index, () =>
        {
            // At most a few reads are on their way at once: a folder full of photos makes Explorer ask for dozens, and every other question (a folder, a name) would
            // otherwise wait behind them on the one connection. (The slot is taken only by the code that really asks the device, never while waiting for someone
            // else's fetch of the same piece, so two readers can never wait for each other.)
            if (!_reads.Wait(40_000)) throw new VfsException(VfsError.Io, "The device is busy sending other files. Try again in a moment.");
            try
            {
                var buf = new byte[expected]; int got = 0;
                try
                {
                    while (got < expected)
                    {
                        var part = _remote.Read(path, start + got, expected - got);
                        if (part.Length == 0) throw new VfsException(VfsError.Io, "The device sent less data than the file has");
                        int n = Math.Min(part.Length, expected - got); Buffer.BlockCopy(part, 0, buf, got, n); got += n;
                    }
                    Reached();
                }
                catch (StorageException ex) { throw Map(ex); }
                return buf;
            }
            finally { _reads.Release(); }
        });
    }

    private void Prefetch(string path, RemoteEntry e, long index)
    {
        long size = Math.Max(0, e.Size);
        if (index * BlockCache.BlockSize >= size || _cache.Contains(path, size, e.ModifiedAt, index)) return;
        var key = path + "#" + index + "#" + size + "#" + e.ModifiedAt;
        lock (_lock) if (!_prefetching.Add(key)) return;
        Task.Run(() =>
        {
            try { if (_reads.CurrentCount > 0) BlockAt(path, e, index); }                // read-ahead only starts when the line is free: it never queues in front of a real read
            catch (Exception) { }
            finally { lock (_lock) _prefetching.Remove(key); }
        });
    }

    // ---- Writing ---------------------------------------------------------------------------------------------------------

    private WriteAccess EnsureMayChange(Located parent)
    {
        var dir = GetDir(parent.RemotePath, fresh: false);
        if (dir.Listing.Write == WriteAccess.Yes) return WriteAccess.Yes;
        if (dir.Listing.Write == WriteAccess.No) throw new VfsException(VfsError.AccessDenied, $"{DeviceName} can't be changed from this PC.");
        // "ask": the device only asks its owner when a change is actually attempted, so make a harmless one now (a folder that is removed again)
        var probe = ".personal-server-check-" + Guid.NewGuid().ToString("N")[..6];
        try
        {
            var made = _remote.Mkdir(parent.RemotePath, probe);
            try { _remote.Delete(made.Path.Length > 0 ? made.Path : Join(parent.RemotePath, probe)); } catch (StorageException) { }
            Invalidate(parent.RemotePath);
            return WriteAccess.Yes;
        }
        catch (StorageException e) { throw Map(e); }
    }

    private Located ParentOf(string winPath, out string name)
    {
        var parts = Parts(winPath);
        if (parts.Length == 0) throw new VfsException(VfsError.Invalid, "Not allowed on the drive's root");
        name = parts[^1];
        var parent = Locate(JoinWin(parts.Take(parts.Length - 1)));
        if (!parent.IsRoot && (parent.Entry is null || !parent.Entry.IsDirectory)) throw new VfsException(VfsError.NotFound, "Not found");
        if (parent.IsRoot) throw new VfsException(VfsError.AccessDenied, "Choose a storage first");
        return parent;
    }

    private static void ValidateName(string name)
    {
        if (name.Length == 0 || name.Length > 255 || name.Any(c => c is '/' or '\0')) throw new VfsException(VfsError.Invalid, "Not a valid name");
    }

    private Pending NewPending(string parent, string name, string? replace, long mtime)
    {
        var id = Guid.NewGuid().ToString("N");
        var p = new Pending { Id = id, Parent = parent, Name = name, Staging = Path.Combine(_o.StagingDir, id + ".part"), Replace = replace, Mtime = mtime, Hydrated = true };
        p.Stream = new FileStream(p.Staging, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.ReadWrite | FileShare.Delete);
        return p;
    }

    /// <summary>Creates a new file (or, with <paramref name="overwrite"/>, an empty replacement of an existing one). It appears at once; it is sent when closed.</summary>
    public IVfsHandle CreateFile(string winPath, bool overwrite)
    {
        var parent = ParentOf(winPath, out var winName);
        var name = NameMap.FromWindows(winName); ValidateName(name);
        var existing = Locate(JoinWin(Parts(winPath)));
        if (existing.Entry is { IsDirectory: true }) throw new VfsException(VfsError.IsDirectory, "A folder with that name exists");
        if (existing.Pending is { } already)
        {
            if (!overwrite) throw new VfsException(VfsError.Exists, "That name is already used");
            if (already.Queued) throw new VfsException(VfsError.Busy, "The file is still being sent to the device");
            lock (already.Lock) { already.Stream?.SetLength(0); already.Dirty = true; already.Open++; }
            return new PendingHandle(this, already, NodeOf(Locate(JoinWin(Parts(winPath))), JoinWin(Parts(winPath))), true);
        }
        if (existing.Entry is not null && !overwrite) throw new VfsException(VfsError.Exists, "That name is already used");
        EnsureMayChange(parent);
        string? replace = existing.Entry is not null ? (existing.Entry.Path.Length > 0 ? existing.Entry.Path : Join(parent.RemotePath, existing.Entry.Name)) : null;
        var p = NewPending(parent.RemotePath, name, replace, _o.Clock());
        p.Dirty = true; p.Open = 1;
        lock (_lock) _pending[p.Id] = p;
        Changed?.Invoke();
        return new PendingHandle(this, p, NodeOf(Locate(JoinWin(Parts(winPath))), JoinWin(Parts(winPath))), true);
    }

    private IVfsHandle OpenPending(Pending p, VfsNode node, bool forWrite)
    {
        lock (p.Lock) { p.Open++; }
        return new PendingHandle(this, p, node, forWrite);
    }

    /// <summary>An existing device file opened for changing: the file is copied here on the first change, then replaced as a whole when closed.</summary>
    private IVfsHandle BeginEdit(Located l, VfsNode node, bool truncate)
    {
        var e = l.Entry!;
        EnsureMayChange(new Located(l.Parent, "", "", null, null, false, null));
        var p = NewPending(l.Parent, e.Name, l.RemotePath, _o.Clock());
        p.Hydrated = truncate; p.RemoteSize = e.Size; p.RemoteMtime = e.ModifiedAt; p.RemotePath = l.RemotePath; p.Open = 1; p.Dirty = truncate;
        lock (_lock) _pending[p.Id] = p;
        Changed?.Invoke();
        return new PendingHandle(this, p, node with { Pending = true }, true);
    }

    private void Hydrate(Pending p)
    {
        lock (p.Lock)
        {
            if (p.Hydrated) return;
            if (p.RemoteSize > _o.MaxHydrateBytes)
                throw new VfsException(VfsError.TooLarge, $"This file is too large to change in place ({p.RemoteSize / (1024 * 1024)} MB). Copy it to this PC, change it there and copy it back. (Replacing it with a new file works.)");
            var entry = new RemoteEntry(p.Name, false, p.RemoteSize, p.RemoteMtime, false, p.RemotePath!);
            long off = 0;
            while (off < p.RemoteSize)
            {
                var block = BlockAt(p.RemotePath!, entry, off / BlockCache.BlockSize);
                p.Stream!.Position = off; p.Stream.Write(block); off += block.Length;
            }
            p.Stream!.Flush(); p.Hydrated = true;
        }
    }

    private sealed class PendingHandle : IVfsHandle
    {
        private readonly RemoteVolume _v; private readonly Pending _p; private readonly bool _write; private bool _closed;
        public VfsNode Node { get; }
        public PendingHandle(RemoteVolume v, Pending p, VfsNode node, bool write) { _v = v; _p = p; Node = node; _write = write; }
        public bool CanWrite => _write;
        public long Length { get { lock (_p.Lock) return _p.Hydrated ? _p.Stream?.Length ?? _p.Length : _p.RemoteSize; } }

        public int Read(long offset, Span<byte> dst)
        {
            if (!_p.Hydrated)
            {
                // not copied yet: reads come from the device
                var e = new RemoteEntry(_p.Name, false, _p.RemoteSize, _p.RemoteMtime, false, _p.RemotePath!);
                return _v.ReadRemote(_p.RemotePath!, e, offset, dst, false);
            }
            lock (_p.Lock)
            {
                if (_p.Stream is null) return 0;
                if (offset >= _p.Stream.Length) return 0;
                _p.Stream.Position = offset; int n = _p.Stream.Read(dst); return n;
            }
        }

        public int Write(long offset, ReadOnlySpan<byte> src)
        {
            if (!_write) throw new VfsException(VfsError.AccessDenied, "Opened read-only");
            _v.Hydrate(_p);
            lock (_p.Lock)
            {
                try
                {
                    _p.Stream!.Position = offset; _p.Stream.Write(src); _p.Dirty = true; if (!_p.MtimeFixed) _p.Mtime = _v._o.Clock();
                }
                catch (IOException e) when (IsDiskFull(e)) { throw new VfsException(VfsError.DiskFull, "There is no space left on this PC to hold the file", e); }
            }
            return src.Length;
        }

        public void SetLength(long length)
        {
            if (!_write) throw new VfsException(VfsError.AccessDenied, "Opened read-only");
            if (length != 0) _v.Hydrate(_p); else lock (_p.Lock) _p.Hydrated = true;
            lock (_p.Lock) { _p.Stream!.SetLength(length); _p.Dirty = true; if (!_p.MtimeFixed) _p.Mtime = _v._o.Clock(); }
        }

        public void SetModified(long unixMs) { if (!_write) return; lock (_p.Lock) { _p.Mtime = unixMs; _p.MtimeFixed = true; } }

        public void Dispose() { if (_closed) return; _closed = true; _v.ClosePending(_p); }
    }

    private static bool IsDiskFull(IOException e) => (e.HResult & 0xFFFF) is 112 or 39 || e.Message.Contains("No space", StringComparison.OrdinalIgnoreCase);

    private void ClosePending(Pending p)
    {
        UploadJob? job = null;
        lock (p.Lock)
        {
            p.Open--;
            if (p.Open > 0) return;
            try { p.Stream?.Flush(true); p.Stream?.Dispose(); } catch (IOException) { }
            p.Stream = null;
            if (p.Dirty && p.Hydrated)
            {
                p.Queued = true; p.Mtime = p.Mtime == 0 ? _o.Clock() : p.Mtime;
                job = new UploadJob
                {
                    Id = p.Id, StagingFile = p.Staging, ParentRemote = p.Parent, Name = p.Name, MtimeMs = p.Mtime, Size = new FileInfo(p.Staging).Length, ReplacePath = p.Replace,
                    TempName = "." + p.Name + ".ps-new-" + p.Id[..8], CreatedAt = _o.Clock(), State = JobState.Waiting,
                };
            }
        }
        if (job is not null) { _queue.Enqueue(job); return; }
        // nothing was changed: forget it
        lock (_lock) _pending.Remove(p.Id);
        try { File.Delete(p.Staging); } catch (Exception) { }
        Changed?.Invoke();
    }

    private void OnUploaded(UploadJob job, RemoteEntry entry)
    {
        lock (_lock) { _pending.Remove(job.Id); _dirs.Remove(job.ParentRemote); }
        _cache.Invalidate(entry.Path.Length > 0 ? entry.Path : Join(job.ParentRemote, job.Name));
        if (job.ReplacePath is not null) _cache.Invalidate(job.ReplacePath);
        Reached(); Changed?.Invoke();
    }

    // ---- Folders, delete, rename -------------------------------------------------------------------------------------------

    public VfsNode CreateDirectory(string winPath)
    {
        var parent = ParentOf(winPath, out var winName);
        var name = NameMap.FromWindows(winName); ValidateName(name);
        var existing = Locate(JoinWin(Parts(winPath)));
        if (existing.Entry is not null || existing.Pending is not null) throw new VfsException(VfsError.Exists, "That name is already used");
        try { _remote.Mkdir(parent.RemotePath, name); Reached(); }
        catch (StorageException e) { throw Map(e); }
        Invalidate(parent.RemotePath);
        return GetNode(winPath);
    }

    /// <summary>Whether a folder has anything in it (Windows only deletes empty folders; the device would delete the contents too).</summary>
    public bool IsEmptyFolder(string winPath)
    {
        var l = Locate(winPath);
        if (l.Entry is not { IsDirectory: true }) return true;
        var dir = GetDir(l.RemotePath, fresh: true);
        lock (_lock) return dir.Items.Count == 0 && !_pending.Values.Any(p => p.Parent == l.RemotePath);
    }

    public void Delete(string winPath)
    {
        var l = Locate(winPath);
        if (l.IsRoot) throw new VfsException(VfsError.AccessDenied, "The drive can't be deleted");
        if (l.Entry is null && l.Pending is null) throw new VfsException(VfsError.NotFound, "Not found");
        if (l.Pending is { } p && l.Entry is null)
        {
            if (p.Queued && _queue.Find(p.Id) is { State: JobState.Uploading }) throw new VfsException(VfsError.Busy, "The file is being sent to the device");
            if (p.Queued) _queue.Discard(p.Id);
            else lock (p.Lock) { p.Dirty = false; }
            lock (_lock) _pending.Remove(p.Id);
            Changed?.Invoke(); return;
        }
        if (l.Entry!.IsDirectory && !IsEmptyFolder(winPath)) throw new VfsException(VfsError.NotEmpty, "The folder isn't empty");
        try { _remote.Delete(l.RemotePath); Reached(); }
        catch (StorageException e) { throw Map(e); }
        _cache.Invalidate(l.RemotePath);
        Invalidate(l.Parent);
    }

    public void Rename(string winFrom, string winTo, bool replace)
    {
        var src = Locate(winFrom);
        if (src.IsRoot || (src.Entry is null && src.Pending is null)) throw new VfsException(VfsError.NotFound, "Not found");
        var dstParent = ParentOf(winTo, out var dstWinName);
        var newName = NameMap.FromWindows(dstWinName); ValidateName(newName);
        var dst = Locate(JoinWin(Parts(winTo)));
        bool sameItem = dst.RemotePath == src.RemotePath || (dst.Entry is not null && src.Entry is not null && dst.Entry.Path == src.Entry.Path && dst.Entry.Path.Length > 0);
        if ((dst.Entry is not null || dst.Pending is not null) && !sameItem)
        {
            if (!replace) throw new VfsException(VfsError.Exists, "That name is already used");
            if (dst.Entry?.IsDirectory == true || src.Entry?.IsDirectory == true) throw new VfsException(VfsError.AccessDenied, "A folder can't be replaced");
            Delete(winTo);
        }
        if (src.Pending is { } p && src.Entry is null)
        {
            if (p.Queued) { if (!_queue.Retarget(p.Id, dstParent.RemotePath, newName)) throw new VfsException(VfsError.Busy, "The file is being sent to the device"); }
            lock (p.Lock) { p.Parent = dstParent.RemotePath; p.Name = newName; }
            Changed?.Invoke(); return;
        }
        if (src.Pending is not null) throw new VfsException(VfsError.Busy, "The file is open for writing");
        var entry = src.Entry!;
        string oldParent = src.Parent, newParent = dstParent.RemotePath;
        bool sameFolder = oldParent == newParent;
        try
        {
            if (sameFolder) { if (entry.Name != newName) _remote.Rename(src.RemotePath, newName); }
            else
            {
                if (TopOf(oldParent, src.RemotePath) != TopOf(newParent, newParent)) throw new VfsException(VfsError.NotSameDevice, "Between storages");
                // a name clash in the destination would make MOVE fail half way: go through a unique temporary name
                string current = src.RemotePath;
                if (entry.Name != newName)
                {
                    var temp = ".ps-mv-" + Guid.NewGuid().ToString("N")[..8];
                    var r1 = _remote.Rename(current, temp); current = r1.Path.Length > 0 ? r1.Path : Join(oldParent, temp);
                    try
                    {
                        var r2 = _remote.Move(current, newParent); current = r2.Path.Length > 0 ? r2.Path : Join(newParent, temp);
                        _remote.Rename(current, newName);
                    }
                    catch (StorageException) { TryRestore(current, oldParent, temp, entry.Name); throw; }
                }
                else _remote.Move(current, newParent);
            }
            Reached();
        }
        catch (StorageException e) { throw Map(e); }
        _cache.Invalidate(src.RemotePath);
        Invalidate(oldParent); if (!sameFolder) Invalidate(newParent);
    }

    private static string TopOf(string parent, string path)
    {
        var first = (parent.Length > 0 ? parent : path).Split('/', StringSplitOptions.RemoveEmptyEntries).FirstOrDefault();
        return first ?? "";
    }

    private void TryRestore(string current, string oldParent, string tempName, string originalName)
    {
        try
        {
            if (!current.StartsWith(oldParent + "/", StringComparison.Ordinal) && oldParent.Length > 0) { var moved = _remote.Move(current, oldParent); current = moved.Path.Length > 0 ? moved.Path : Join(oldParent, tempName); }
            _remote.Rename(current, originalName);
        }
        catch (StorageException) { /* left under its temporary name: the device still has the data */ }
    }

    public void Dispose()
    {
        if (_disposed) return; _disposed = true;
        _queue.Dispose();
        List<Pending> open; lock (_lock) open = _pending.Values.Where(p => !p.Queued).ToList();
        foreach (var p in open) { lock (p.Lock) { try { p.Stream?.Dispose(); } catch (Exception) { } } }
    }
}
