using PersonalServer.Protocol;

namespace PersonalServer.Tests.Support;

/// <summary>A tiny in-memory file system for host-side tests. Paths use '/', "" is the root.</summary>
public sealed class MemoryHostFiles : IHostFiles
{
    private sealed class Node { public bool Dir; public byte[] Data = Array.Empty<byte>(); public long Mtime; }
    private readonly object _lock = new();
    private readonly SortedDictionary<string, Node> _nodes = new(StringComparer.Ordinal);
    public bool CanChange { get; init; } = true;
    public bool StoragesAtRoot { get; init; }

    public MemoryHostFiles() { _nodes[""] = new Node { Dir = true }; }

    private static string Norm(string p) => string.Join("/", p.Split('/', StringSplitOptions.RemoveEmptyEntries));
    private static string Name(string p) => p.Contains('/') ? p[(p.LastIndexOf('/') + 1)..] : p;
    private static string Parent(string p) => p.Contains('/') ? p[..p.LastIndexOf('/')] : "";

    public void AddFile(string path, byte[] data, long mtime = 1_700_000_000_000)
    {
        lock (_lock)
        {
            path = Norm(path);
            var parent = Parent(path);
            while (parent.Length > 0 && !_nodes.ContainsKey(parent)) { _nodes[parent] = new Node { Dir = true }; parent = Parent(parent); }
            _nodes[path] = new Node { Data = data, Mtime = mtime };
        }
    }

    public byte[]? Get(string path) { lock (_lock) return _nodes.TryGetValue(Norm(path), out var n) && !n.Dir ? n.Data : null; }

    private RemoteEntry E(string path, Node n) => new(Name(path), n.Dir, n.Dir ? 0 : n.Data.Length, n.Mtime, false, path);

    private Node Need(string path)
    {
        if (path.Contains("..") || path.Contains('\\')) throw new StorageException(StorageKind.Invalid, "Bad path");
        return _nodes.TryGetValue(Norm(path), out var n) ? n : throw new StorageException(StorageKind.NotFound, "Not found");
    }

    public IReadOnlyList<RemoteEntry> List(string path)
    {
        lock (_lock)
        {
            path = Norm(path);
            if (!Need(path).Dir) throw new StorageException(StorageKind.Invalid, "Not a folder");
            return _nodes.Where(kv => kv.Key.Length > 0 && Parent(kv.Key) == path).Select(kv => E(kv.Key, kv.Value)).ToList();
        }
    }

    public RemoteEntry Stat(string path) { lock (_lock) { var n = Need(path); return E(Norm(path), n); } }

    public byte[] Read(string path, long offset, int length)
    {
        lock (_lock)
        {
            var n = Need(path);
            if (n.Dir) throw new StorageException(StorageKind.Invalid, "That is a folder");
            if (offset < 0 || length < 0) throw new StorageException(StorageKind.Invalid, "Bad range");
            if (offset >= n.Data.Length) return Array.Empty<byte>();
            int take = (int)Math.Min(length, n.Data.Length - offset);
            return n.Data.AsSpan((int)offset, take).ToArray();
        }
    }

    public (long Total, long Free) Space(string path) => (1_000_000, 500_000);

    public IReadOnlyList<RemoteEntry> Search(string path, string query, int limit)
    {
        lock (_lock)
            return _nodes.Where(kv => kv.Key.Length > 0 && kv.Key.StartsWith(Norm(path)) && Name(kv.Key).Contains(query, StringComparison.OrdinalIgnoreCase))
                .Take(limit).Select(kv => E(kv.Key, kv.Value)).ToList();
    }

    public bool ListsStorages(string path) => StoragesAtRoot && Norm(path).Length == 0;

    public RemoteEntry Mkdir(string parent, string name)
    {
        lock (_lock)
        {
            var p = Norm(parent); if (!Need(p).Dir) throw new StorageException(StorageKind.Invalid, "Not a folder");
            var path = p.Length == 0 ? name : p + "/" + name;
            if (_nodes.ContainsKey(path)) throw new StorageException(StorageKind.Exists, "exists");
            _nodes[path] = new Node { Dir = true };
            return E(path, _nodes[path]);
        }
    }

    public RemoteEntry Rename(string path, string newName)
    {
        lock (_lock)
        {
            path = Norm(path); var n = Need(path);
            var np = Parent(path).Length == 0 ? newName : Parent(path) + "/" + newName;
            if (_nodes.ContainsKey(np)) throw new StorageException(StorageKind.Exists, "exists");
            _nodes.Remove(path); _nodes[np] = n; return E(np, n);
        }
    }

    public RemoteEntry Move(string path, string newParent)
    {
        lock (_lock)
        {
            path = Norm(path); var n = Need(path); var p = Norm(newParent);
            var np = p.Length == 0 ? Name(path) : p + "/" + Name(path);
            if (_nodes.ContainsKey(np)) throw new StorageException(StorageKind.Exists, "exists");
            _nodes.Remove(path); _nodes[np] = n; return E(np, n);
        }
    }

    public bool Delete(string path) { lock (_lock) { path = Norm(path); Need(path); _nodes.Remove(path); return true; } }

    public IHostUpload BeginUpload(string parent, string name, long modifiedAt, long size)
    {
        lock (_lock)
        {
            var p = Norm(parent); if (!Need(p).Dir) throw new StorageException(StorageKind.Invalid, "Not a folder");
            var path = p.Length == 0 ? name : p + "/" + name;
            if (_nodes.ContainsKey(path)) throw new StorageException(StorageKind.Exists, $"\"{name}\" already exists");
            return new Upload(this, path, modifiedAt);
        }
    }

    private sealed class Upload : IHostUpload
    {
        private readonly MemoryHostFiles _fs; private readonly string _path; private readonly long _mtime; private readonly MemoryStream _ms = new();
        public Upload(MemoryHostFiles fs, string path, long mtime) { _fs = fs; _path = path; _mtime = mtime; }
        public void Write(byte[] bytes) => _ms.Write(bytes);
        public RemoteEntry Commit() { lock (_fs._lock) { var n = new Node { Data = _ms.ToArray(), Mtime = _mtime }; _fs._nodes[_path] = n; return _fs.E(_path, n); } }
        public void Abort() { }
    }
}
