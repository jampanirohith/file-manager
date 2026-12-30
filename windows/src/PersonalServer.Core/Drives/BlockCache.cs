namespace PersonalServer.Core.Drives;

/// <summary>
/// Remembers the most recently read 256 KiB pieces of remote files (default 64 MiB in all), so Explorer's many small reads of one file become one request per
/// piece, and sequential reads (video, copying) find the next piece already there. A piece is keyed by path, size and modification time, so a changed file never serves old data.
/// </summary>
public sealed class BlockCache
{
    public const int BlockSize = 256 * 1024;
    private readonly long _maxBytes; private long _bytes;
    private readonly object _lock = new();
    private readonly Dictionary<(string, long, long, long), LinkedListNode<Entry>> _map = new();
    private readonly LinkedList<Entry> _lru = new();
    private sealed class Entry { public (string, long, long, long) Key; public Lazy<byte[]> Data = null!; public int Length; }

    public BlockCache(long maxBytes = 64L * 1024 * 1024) { _maxBytes = maxBytes; }

    public long Bytes { get { lock (_lock) return _bytes; } }
    public int Count { get { lock (_lock) return _map.Count; } }

    /// <summary>The piece, fetched with <paramref name="fetch"/> when it isn't cached. Two readers asking for the same piece at once cause one fetch.</summary>
    public byte[] Get(string path, long size, long mtime, long index, Func<byte[]> fetch)
    {
        var key = (path, size, mtime, index);
        Lazy<byte[]> lazy;
        lock (_lock)
        {
            if (_map.TryGetValue(key, out var node)) { _lru.Remove(node); _lru.AddFirst(node); lazy = node.Value.Data; }
            else
            {
                lazy = new Lazy<byte[]>(fetch, LazyThreadSafetyMode.ExecutionAndPublication);
                var e = new Entry { Key = key, Data = lazy };
                _map[key] = _lru.AddFirst(e);
            }
        }
        byte[] data;
        try { data = lazy.Value; }
        catch (Exception) { Remove(key); throw; }
        lock (_lock)
        {
            if (_map.TryGetValue(key, out var node) && node.Value.Length == 0) { node.Value.Length = data.Length; _bytes += data.Length; Trim(); }
        }
        return data;
    }

    public bool Contains(string path, long size, long mtime, long index) { lock (_lock) return _map.ContainsKey((path, size, mtime, index)); }

    private void Remove((string, long, long, long) key)
    {
        lock (_lock) if (_map.Remove(key, out var node)) { _lru.Remove(node); _bytes -= node.Value.Length; }
    }

    private void Trim()
    {
        while (_bytes > _maxBytes && _lru.Last is { } last && _lru.Count > 1) { _lru.RemoveLast(); _map.Remove(last.Value.Key); _bytes -= last.Value.Length; }
    }

    public void Invalidate(string path)
    {
        lock (_lock)
            foreach (var k in _map.Keys.Where(k => k.Item1 == path).ToList())
            { var n = _map[k]; _map.Remove(k); _lru.Remove(n); _bytes -= n.Value.Length; }
    }

    public void Clear() { lock (_lock) { _map.Clear(); _lru.Clear(); _bytes = 0; } }
}
