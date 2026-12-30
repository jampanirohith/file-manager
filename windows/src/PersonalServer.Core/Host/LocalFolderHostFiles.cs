using PersonalServer.Protocol;
using PersonalServer.Sync;

namespace PersonalServer.Core.Host;

/// <summary>
/// Shares one local folder (a volume root) with paired devices. It is the security boundary of the Windows host, so every rule is here and tested:
/// paths are relative with '/', never contain "..", drive or stream syntax, reserved device names or trailing dots/spaces (the things Win32 silently
/// re-interprets); links and junctions are never followed or listed; items the owner excluded (this app's own data) and Windows' private folders are invisible;
/// changes are only possible when <see cref="Writable"/>, go to the Recycle Bin, and never replace an existing item.
/// </summary>
public sealed class LocalFolderHostFiles : IHostFiles
{
    private readonly string _root; private readonly Func<string, bool> _excluded; private readonly IRecycler? _recycler; private readonly int _maxVisited;
    public bool Writable { get; }

    public LocalFolderHostFiles(string root, bool writable = true, IRecycler? recycler = null, Func<string, bool>? excluded = null, int maxSearchVisited = 200_000)
    {
        _root = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        if (_root.Length == 0) _root = Path.GetFullPath(root);
        Writable = writable; _recycler = recycler; _excluded = excluded ?? (_ => false); _maxVisited = maxSearchVisited;
    }

    public bool CanChange => Writable;

    private static readonly HashSet<string> Private = new(StringComparer.OrdinalIgnoreCase) { "$RECYCLE.BIN", "System Volume Information", "$Recycle.Bin", "Config.Msi", "$WinREAgent", "Recovery" };

    // ---- Paths -----------------------------------------------------------------------------------------------

    private static bool IsLink(FileSystemInfo f)
    {
        try { return (f.Attributes & FileAttributes.ReparsePoint) != 0 && f.LinkTarget is not null; } catch (Exception) { return true; }   // unreadable = not trusted
    }

    private static StorageException Bad(string why = "Bad path") => new(StorageKind.Invalid, why);

    private static string[] Segments(string path)
    {
        var segs = path.Split('/', StringSplitOptions.RemoveEmptyEntries);
        foreach (var s in segs)
        {
            if (s is "." or "..") throw Bad();
            if (s.Contains('\\') || s.Contains(':') || s.Any(char.IsControl)) throw Bad();
            if (NamePolicy.WindowsBlocker(s, 0, true) is not null) throw Bad();          // reserved device names, trailing dot/space, forbidden characters
        }
        return segs;
    }

    /// <summary>The full path of an existing item (or of the place a new item would go), after every check; null segments mean the root.</summary>
    private string Resolve(string path, bool mustExist = true)
    {
        var segs = Segments(path);
        var cur = _root;
        for (int i = 0; i < segs.Length; i++)
        {
            if (i == 0 && Private.Contains(segs[i])) throw new StorageException(StorageKind.NotFound, "Not found");
            if (segs[i].StartsWith(UploadPrefix, StringComparison.Ordinal) && segs[i].EndsWith(".tmp", StringComparison.Ordinal)) throw new StorageException(StorageKind.NotFound, "Not found");
            cur = Path.Combine(cur, segs[i]);
            if (_excluded(cur)) throw new StorageException(StorageKind.NotFound, "Not found");
            FileSystemInfo info = Directory.Exists(cur) ? new DirectoryInfo(cur) : new FileInfo(cur);
            if (info.Exists)
            {
                if (IsLink(info)) throw new StorageException(StorageKind.Denied, "Links are not followed");
            }
            else if (mustExist || i < segs.Length - 1) throw new StorageException(StorageKind.NotFound, "Not found");
        }
        return cur;
    }

    private string Rel(string full) => Path.GetRelativePath(_root, full).Replace(Path.DirectorySeparatorChar, '/');

    private static long Ms(DateTime utc) => new DateTimeOffset(DateTime.SpecifyKind(utc, DateTimeKind.Utc)).ToUnixTimeMilliseconds();

    private RemoteEntry Entry(FileSystemInfo f)
    {
        bool dir = f is DirectoryInfo;
        bool hidden = (f.Attributes & (FileAttributes.Hidden | FileAttributes.System)) != 0;
        return new RemoteEntry(f.Name, dir, dir ? 0 : ((FileInfo)f).Length, Ms(f.LastWriteTimeUtc), hidden, Rel(f.FullName));
    }

    private const string UploadPrefix = ".ps-upload-";

    private bool Visible(FileSystemInfo f, bool atRoot)
    {
        if (atRoot && Private.Contains(f.Name)) return false;
        if (f.Name.StartsWith(UploadPrefix, StringComparison.Ordinal) && f.Name.EndsWith(".tmp", StringComparison.Ordinal)) return false;   // a file still arriving
        if (_excluded(f.FullName)) return false;
        return !IsLink(f);
    }

    // ---- Reading ----------------------------------------------------------------------------------------------

    public IReadOnlyList<RemoteEntry> List(string path)
    {
        var dir = Resolve(path);
        if (!Directory.Exists(dir)) throw Bad("Not a folder");
        bool atRoot = string.Equals(dir, _root, StringComparison.OrdinalIgnoreCase);
        try
        {
            return new DirectoryInfo(dir).EnumerateFileSystemInfos().Where(f => Visible(f, atRoot)).Select(Entry)
                .OrderByDescending(e => e.IsDirectory).ThenBy(e => e.Name, StringComparer.OrdinalIgnoreCase).ToList();
        }
        catch (UnauthorizedAccessException) { throw new StorageException(StorageKind.Denied, "Access is denied"); }
        catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't read the folder", e); }
    }

    public RemoteEntry Stat(string path)
    {
        var full = Resolve(path);
        if (full == _root) return new RemoteEntry("", true, 0, Ms(Directory.GetLastWriteTimeUtc(_root)), false, "");
        FileSystemInfo info = Directory.Exists(full) ? new DirectoryInfo(full) : new FileInfo(full);
        return Entry(info);
    }

    public byte[] Read(string path, long offset, int length)
    {
        var full = Resolve(path);
        if (Directory.Exists(full)) throw Bad("That is a folder");
        if (offset < 0 || length < 0) throw Bad("Bad range");
        try
        {
            using var fs = new FileStream(full, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 1, FileOptions.SequentialScan);
            if (offset >= fs.Length) return Array.Empty<byte>();
            fs.Seek(offset, SeekOrigin.Begin);
            var buf = new byte[(int)Math.Min(length, fs.Length - offset)];
            fs.ReadExactly(buf);
            return buf;
        }
        catch (UnauthorizedAccessException) { throw new StorageException(StorageKind.Denied, "Access is denied"); }
        catch (FileNotFoundException) { throw new StorageException(StorageKind.NotFound, "Not found"); }
        catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't read the file", e); }
    }

    public (long Total, long Free) Space(string path)
    {
        try { var d = new DriveInfo(Path.GetPathRoot(_root)!); return (d.TotalSize, d.AvailableFreeSpace); }
        catch (Exception) { return (-1, -1); }
    }

    public IReadOnlyList<RemoteEntry> Search(string path, string query, int limit)
    {
        var start = Resolve(path);
        var result = new List<RemoteEntry>(); int visited = 0;
        if (query.Length == 0 || limit <= 0) return result;
        var pending = new Stack<string>(); pending.Push(start);
        while (pending.Count > 0 && result.Count < limit && visited < _maxVisited)
        {
            var dir = pending.Pop(); bool atRoot = string.Equals(dir, _root, StringComparison.OrdinalIgnoreCase);
            IEnumerable<FileSystemInfo> kids;
            try { kids = new DirectoryInfo(dir).EnumerateFileSystemInfos().ToList(); } catch (Exception) { continue; }
            foreach (var k in kids)
            {
                if (++visited > _maxVisited || result.Count >= limit) break;
                if (!Visible(k, atRoot)) continue;
                if (k.Name.Contains(query, StringComparison.OrdinalIgnoreCase)) result.Add(Entry(k));
                if (k is DirectoryInfo) pending.Push(k.FullName);
            }
        }
        return result;
    }

    // ---- Changing ---------------------------------------------------------------------------------------------

    private static string CheckName(string name)
    {
        if (name.Length == 0 || name.Contains('/') || name is "." or "..") throw Bad("Bad name");
        var why = NamePolicy.WindowsBlocker(name, 0, true);
        if (why is not null) throw Bad(why);
        if (name.StartsWith(UploadPrefix, StringComparison.Ordinal) && name.EndsWith(".tmp", StringComparison.Ordinal)) throw Bad("That name is reserved");
        return name;
    }

    private void RequireWritable() { if (!Writable) throw HostErrors.NoChanges(); }

    public RemoteEntry Mkdir(string parent, string name)
    {
        RequireWritable(); CheckName(name);
        var dir = Resolve(parent); var target = Path.Combine(dir, name);
        if (File.Exists(target) || Directory.Exists(target)) throw new StorageException(StorageKind.Exists, "That name is already used");
        try { Directory.CreateDirectory(target); } catch (UnauthorizedAccessException) { throw new StorageException(StorageKind.Denied, "Access is denied"); } catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't make the folder", e); }
        return Entry(new DirectoryInfo(target));
    }

    public RemoteEntry Rename(string path, string newName)
    {
        RequireWritable(); CheckName(newName);
        var from = Resolve(path); if (from == _root) throw Bad("A whole drive can't be changed");
        var to = Path.Combine(Path.GetDirectoryName(from)!, newName);
        return MoveTo(from, to);
    }

    public RemoteEntry Move(string path, string newParent)
    {
        RequireWritable();
        var from = Resolve(path); if (from == _root) throw Bad("A whole drive can't be changed");
        var parent = Resolve(newParent);
        if (!Directory.Exists(parent)) throw Bad("Not a folder");
        if (Directory.Exists(from) && (parent + Path.DirectorySeparatorChar).StartsWith(from + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)) throw Bad("A folder can't be moved into itself");
        return MoveTo(from, Path.Combine(parent, Path.GetFileName(from)));
    }

    private RemoteEntry MoveTo(string from, string to)
    {
        // a name that differs only by case is the same item on NTFS: allowed as a rename of that item
        bool sameItem = string.Equals(from, to, StringComparison.OrdinalIgnoreCase);
        if (!sameItem && (File.Exists(to) || Directory.Exists(to))) throw new StorageException(StorageKind.Exists, "That name is already used");
        try
        {
            if (Directory.Exists(from)) Directory.Move(from, to); else File.Move(from, to, overwrite: false);
        }
        catch (UnauthorizedAccessException) { throw new StorageException(StorageKind.Denied, "Access is denied"); }
        catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't move it", e); }
        return Entry(Directory.Exists(to) ? new DirectoryInfo(to) : new FileInfo(to));
    }

    /// <summary>Sends the item to the Recycle Bin. When no bin is available the item is NOT deleted (never silently permanent).</summary>
    public bool Delete(string path)
    {
        RequireWritable();
        var full = Resolve(path); if (full == _root) throw Bad("A whole drive can't be changed");
        if (_recycler is null) throw new StorageException(StorageKind.Unsupported, "The Recycle Bin is not available here");
        if (!_recycler.Recycle(full)) throw new StorageException(StorageKind.Io, "Couldn't move it to the Recycle Bin");
        return true;
    }

    public IHostUpload BeginUpload(string parent, string name, long modifiedAt, long size)
    {
        RequireWritable(); CheckName(name);
        var dir = Resolve(parent);
        if (!Directory.Exists(dir)) throw Bad("Not a folder");
        var target = Path.Combine(dir, name);
        if (File.Exists(target) || Directory.Exists(target)) throw new StorageException(StorageKind.Exists, "That name is already used");
        return new Upload(this, target, modifiedAt, size);
    }

    private sealed class Upload : IHostUpload
    {
        private readonly LocalFolderHostFiles _owner; private readonly string _target, _temp; private readonly long _mtime, _size; private FileStream? _fs; private long _written;
        public Upload(LocalFolderHostFiles owner, string target, long mtime, long size)
        {
            _owner = owner; _target = target; _mtime = mtime; _size = size;
            _temp = Path.Combine(Path.GetDirectoryName(target)!, UploadPrefix + Guid.NewGuid().ToString("N") + ".tmp");
            try { _fs = new FileStream(_temp, FileMode.CreateNew, FileAccess.Write, FileShare.None); }
            catch (UnauthorizedAccessException) { throw new StorageException(StorageKind.Denied, "Access is denied"); }
            catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't create the file", e); }
        }

        public void Write(byte[] bytes)
        {
            if (_fs is null) throw new StorageException(StorageKind.Invalid, "The upload is closed");
            try
            {
                var free = new DriveInfo(Path.GetPathRoot(_temp)!).AvailableFreeSpace;
                if (bytes.Length > free) throw new StorageException(StorageKind.NoSpace, "Not enough free space on this PC");
            }
            catch (StorageException) { throw; } catch (Exception) { }
            try { _fs.Write(bytes); _written += bytes.Length; }
            catch (IOException e) { throw new StorageException(StorageKind.Io, "Couldn't write the file", e); }
        }

        public RemoteEntry Commit()
        {
            if (_fs is null) throw new StorageException(StorageKind.Invalid, "The upload is closed");
            if (_size >= 0 && _written != _size) { Abort(); throw new StorageException(StorageKind.Invalid, "The file is not complete"); }
            _fs.Flush(true); _fs.Dispose(); _fs = null;
            try
            {
                if (_mtime > 0) File.SetLastWriteTimeUtc(_temp, DateTimeOffset.FromUnixTimeMilliseconds(_mtime).UtcDateTime);
                if (File.Exists(_target) || Directory.Exists(_target)) { File.Delete(_temp); throw new StorageException(StorageKind.Exists, "That name is already used"); }
                File.Move(_temp, _target, overwrite: false);
            }
            catch (IOException e) { try { File.Delete(_temp); } catch (Exception) { } throw new StorageException(StorageKind.Io, "Couldn't finish the file", e); }
            return _owner.Entry(new FileInfo(_target));
        }

        public void Abort()
        {
            try { _fs?.Dispose(); } catch (Exception) { }
            _fs = null;
            try { File.Delete(_temp); } catch (Exception) { }
        }
    }
}
