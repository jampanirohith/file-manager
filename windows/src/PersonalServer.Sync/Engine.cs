using System.Security.Cryptography;
using PersonalServer.Protocol;

namespace PersonalServer.Sync;

public enum Incoming { Accept, Skip, Stale }
/// <summary><c>RecycleFailed</c> and <c>Blocked</c> are additions of the Windows port; they are reported to a peer as "stale"/"bad", never as success.</summary>
public enum Installed { Done, Stale, BadContent, NoSpace, RecycleFailed, Blocked }

public sealed record ScanResult(int Changed, int Deleted, int Skipped);

/// <summary>Moves something to a place it can be recovered from (the Windows Recycle Bin). A failure is reported, never turned into a permanent delete.</summary>
public interface IRecycler
{
    bool Recycle(string fullPath);
}

/// <summary>For tests and non-Windows runs: moves the item into a bin folder.</summary>
public sealed class FolderRecycler : IRecycler
{
    private readonly string _bin;
    public FolderRecycler(string bin) { _bin = bin; Directory.CreateDirectory(bin); }
    public int Count => Directory.GetFileSystemEntries(_bin).Length;
    public bool Recycle(string fullPath)
    {
        try
        {
            var target = Path.Combine(_bin, Guid.NewGuid().ToString("N") + "-" + Path.GetFileName(fullPath));
            if (Directory.Exists(fullPath)) Directory.Move(fullPath, target); else File.Move(fullPath, target);
            return true;
        }
        catch (Exception) { return false; }
    }
}

/// <summary>A recycler that always fails: nothing may ever be deleted permanently by mistake.</summary>
public sealed class DenyingRecycler : IRecycler { public bool Recycle(string fullPath) => false; }

public static class Hashing
{
    public static string Sha256Hex(string file)
    {
        using var fs = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 128 * 1024, FileOptions.SequentialScan);
        using var h = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buf = new byte[128 * 1024];
        int n;
        while ((n = fs.Read(buf, 0, buf.Length)) > 0) h.AppendData(buf, 0, n);
        return Crypto.Hex(h.GetHashAndReset());
    }
}

public sealed class EngineOptions
{
    public Func<long> Clock { get; init; } = Pairing.NowMs;
    public Func<string, long> FreeSpace { get; init; } = root => new DriveInfoSpace().Free(root);
    public long LowSpaceReserve { get; init; } = 200L * 1024 * 1024;
    public long SettleMs { get; init; } = 2000;
    /// <summary>Names the engine never scans or syncs (Windows: $RECYCLE.BIN, Thumbs.db, desktop.ini, ~$ lock files …). Applied to every path segment.</summary>
    public Func<string, bool> IgnoreName { get; init; } = _ => false;
    /// <summary>Returns the reason a path can't be stored on this computer, or null. Items that can't are held back and reported, never renamed.</summary>
    public Func<string, string?> NameBlocker { get; init; } = _ => null;
    /// <summary>Whether two paths that differ only in case are the same file on this computer (true on Windows).</summary>
    public bool CaseInsensitive { get; init; } = OperatingSystem.IsWindows();
}

internal sealed class DriveInfoSpace
{
    public long Free(string root)
    {
        try { return new DriveInfo(Path.GetPathRoot(Path.GetFullPath(root))!).AvailableFreeSpace; } catch (Exception) { return long.MaxValue / 2; }
    }
}

/// <summary>An item that arrived from another device but can't be stored here, with the reason (shown in Settings).</summary>
public sealed record BlockedItem(string Path, string Reason, long Since);

/// <summary>
/// This device's copy of Common Storage: a folder, the version-vector entry of everything in it, and the rules for changing either.
/// A faithful port of the Android <c>CommonEngine</c> (docs/ANDROID_PROTOCOL_COMPATIBILITY.md §7) with the Windows additions of the plan:
/// recycling through <see cref="IRecycler"/> (and refusing to proceed when it fails), name policy, case-collision and reparse-point protection.
/// </summary>
public sealed class CommonEngine
{
    public const string PartialDir = ".uv-partial";
    public const int TombstoneDays = 30;

    private readonly IRecycler _recycler; private readonly ICsMetaStore _store; private readonly EngineOptions _o;
    private readonly object _lock = new();
    private readonly Dictionary<string, CsEntry> _entries = new(StringComparer.Ordinal);
    private readonly Dictionary<string, string> _liveByFold = new(StringComparer.OrdinalIgnoreCase);   // live paths by case-folded name (case-collision check)
    private readonly HashSet<string> _paused = new(StringComparer.Ordinal);
    private readonly Dictionary<string, BlockedItem> _blocked = new(StringComparer.Ordinal);
    private long _lastScanAt;

    public string Root { get; }
    public string SelfId { get; }
    public string SelfName { get; set; }
    public long LowSpaceReserve => _o.LowSpaceReserve;
    public long LastScanAt => Interlocked.Read(ref _lastScanAt);

    public CommonEngine(string root, IRecycler recycler, string selfId, string selfName, ICsMetaStore store, EngineOptions? options = null)
    {
        _o = options ?? new EngineOptions();
        Directory.CreateDirectory(root);
        Root = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
        if (Root.Length == 0) Root = Path.GetFullPath(root);
        _recycler = recycler; _store = store; SelfId = selfId; SelfName = selfName;
        foreach (var e in store.Load()) SetEntry(e);
        CleanPartials();
    }

    /// <summary>Android wipes the partial folder when the engine starts. Windows keeps resumable partials (named by content) for a week, removes the rest.</summary>
    private void CleanPartials()
    {
        var dir = Path.Combine(Root, PartialDir);
        if (!Directory.Exists(dir)) return;
        var limit = DateTime.UtcNow.AddDays(-7);
        try
        {
            foreach (var f in new DirectoryInfo(dir).EnumerateFileSystemInfos())
            {
                bool keep = f is FileInfo && f.Name.EndsWith(".resume", StringComparison.Ordinal) && f.LastWriteTimeUtc > limit;
                if (keep) continue;
                try { if (f is DirectoryInfo d) d.Delete(true); else f.Delete(); } catch (Exception) { }
            }
        }
        catch (Exception) { }
    }

    // ---- Reading ----------------------------------------------------------------------------------------

    public List<CsEntry> Snapshot() { lock (_lock) return _entries.Values.OrderBy(e => e.Path, StringComparer.Ordinal).ToList(); }
    public CsEntry? Entry(string path) { lock (_lock) return _entries.GetValueOrDefault(path); }
    public int LiveFileCount() { lock (_lock) return _entries.Values.Count(e => e.IsFile); }
    public long LiveBytes() { lock (_lock) return _entries.Values.Where(e => e.IsFile).Sum(e => e.Size); }
    public IReadOnlyList<BlockedItem> Blocked() { lock (_lock) return _blocked.Values.OrderBy(b => b.Path, StringComparer.Ordinal).ToList(); }

    public enum SyncState { None, Synced, Pending, Paused }

    public SyncState StateOf(string path, IReadOnlySet<string> activePeers)
    {
        lock (_lock)
        {
            if (!_entries.TryGetValue(path, out var e)) return SyncState.None;
            if (_paused.Contains(path)) return SyncState.Paused;
            if (e.Deleted) return SyncState.None;
            if (activePeers.Count == 0) return SyncState.Synced;
            return activePeers.All(e.SyncedWith.Contains) ? SyncState.Synced : SyncState.Pending;
        }
    }

    public void SetPaused(string path, bool paused) { lock (_lock) { if (paused) _paused.Add(path); else _paused.Remove(path); } }
    public int PausedCount() { lock (_lock) return _paused.Count; }

    // ---- Paths ------------------------------------------------------------------------------------------

    public bool ValidPath(string path) { try { CheckPath(path); return true; } catch (StorageException) { return false; } }

    /// <summary>Android's <c>checkPath</c>: 1..2048 chars, no empty/./.. segments, no NUL/backslash/control chars, a segment is at most 255 UTF-8 bytes, no partial folder.</summary>
    public string CheckPath(string path)
    {
        static StorageException Bad() => new(StorageKind.Invalid, "Bad path");
        if (path.Length == 0 || path.Length > 2048) throw Bad();
        var segments = path.Split('/');
        foreach (var s in segments)
        {
            if (s.Length == 0 || s == "." || s == "..") throw Bad();
            if (s.Any(c => c == '\0' || c == '\\' || char.IsControl(c))) throw Bad();
            if (System.Text.Encoding.UTF8.GetByteCount(s) > 255) throw Bad();
        }
        if (segments[0] == PartialDir || segments[^1].EndsWith(".uvpartial", StringComparison.Ordinal)) throw Bad();
        return path;
    }

    private static bool IsLink(FileSystemInfo f)
    {
        try { return (f.Attributes & FileAttributes.ReparsePoint) != 0 && f.LinkTarget is not null; } catch (Exception) { return false; }
    }

    /// <summary>The full path for <paramref name="path"/>, never leaving the replica folder and never through a link.</summary>
    public string FileFor(string path)
    {
        CheckPath(path);
        var f = Root;
        foreach (var s in path.Split('/'))
        {
            f = Path.Combine(f, s);
            FileSystemInfo info = Directory.Exists(f) ? new DirectoryInfo(f) : new FileInfo(f);
            if (info.Exists && IsLink(info)) throw new StorageException(StorageKind.Denied, "Links are not followed");
        }
        return f;
    }

    // ---- Scanning ----------------------------------------------------------------------------------------

    private static long ToMs(DateTime utc) => new DateTimeOffset(DateTime.SpecifyKind(utc, DateTimeKind.Utc)).ToUnixTimeMilliseconds();
    private static DateTime FromMs(long ms) => DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime;
    public static long MtimeOf(string file) => ToMs(File.GetLastWriteTimeUtc(file));
    public static void SetMtime(string file, long ms) => File.SetLastWriteTimeUtc(file, FromMs(ms));

    /// <summary>Records what the user changed since the last scan. Cheap when nothing changed: only files whose size or time differ are hashed.</summary>
    public ScanResult Scan()
    {
        lock (_lock)
        {
            long now = _o.Clock();
            var present = new HashSet<string>(StringComparer.Ordinal);
            int changed = 0, skipped = 0;

            void Walk(string dir, string prefix)
            {
                List<FileSystemInfo> kids;
                try { kids = new DirectoryInfo(dir).EnumerateFileSystemInfos().ToList(); } catch (Exception) { return; }
                foreach (var f in kids)
                {
                    if (prefix.Length == 0 && f.Name == PartialDir) continue;
                    if (_o.IgnoreName(f.Name)) continue;
                    var path = prefix.Length == 0 ? f.Name : prefix + "/" + f.Name;
                    if (!ValidPath(path) || IsLink(f)) { skipped++; continue; }
                    if (f is DirectoryInfo d)
                    {
                        present.Add(path);
                        _entries.TryGetValue(path, out var e);
                        if (e is null || e.Deleted || !e.IsDir) { SetEntry(Fresh(path, true, 0, ToMs(d.LastWriteTimeUtc), "", e)); changed++; }
                        Walk(d.FullName, path);
                    }
                    else if (f is FileInfo fi)
                    {
                        long size, mtime;
                        try { size = fi.Length; mtime = ToMs(fi.LastWriteTimeUtc); } catch (Exception) { skipped++; if (_entries.TryGetValue(path, out var x) && !x.Deleted) present.Add(path); continue; }
                        _entries.TryGetValue(path, out var e);
                        long age = now - mtime;
                        if (age >= 0 && age < _o.SettleMs) { if (e is not null && !e.Deleted) present.Add(path); skipped++; continue; }   // still being written
                        present.Add(path);
                        if (e is not null && e.IsFile && e.Size == size && e.Mtime == mtime) continue;
                        string hash;
                        try { hash = Hashing.Sha256Hex(fi.FullName); } catch (Exception) { skipped++; continue; }                        // locked: try again next scan
                        if (e is not null && e.IsFile && e.Hash == hash) { SetEntry(e with { Size = size, Mtime = mtime }); continue; }   // touched only
                        SetEntry(Fresh(path, false, size, mtime, hash, e)); changed++;
                    }
                }
            }

            Walk(Root, "");
            int deleted = 0;
            foreach (var e in _entries.Values.ToList())
            {
                if (!e.Deleted && !present.Contains(e.Path))
                {
                    SetEntry(e with { Deleted = true, DeletedAt = now, Size = 0, Hash = "", Mtime = now, Vv = e.Vv.Bump(SelfId), Author = SelfName, SyncedWithSet = null });
                    deleted++;
                }
            }
            Interlocked.Exchange(ref _lastScanAt, now);
            if (changed + deleted > 0) Persist();
            return new ScanResult(changed, deleted, skipped);
        }
    }

    /// <summary>Scans unless a scan finished within <paramref name="maxAgeMs"/>.</summary>
    public ScanResult? ScanIfStale(long maxAgeMs = 1500) => _o.Clock() - LastScanAt > maxAgeMs ? Scan() : null;

    private CsEntry Fresh(string path, bool dir, long size, long mtime, string hash, CsEntry? prev) =>
        new(path, dir, false, size, mtime, hash, (prev?.Vv ?? VersionVector.Empty).Bump(SelfId), SelfName);

    // ---- Applying what another device sends ------------------------------------------------------------

    public Incoming Classify(CsEntry incoming)
    {
        lock (_lock)
        {
            if (!_entries.TryGetValue(incoming.Path, out var local)) return Incoming.Accept;
            return incoming.Vv.Compare(local.Vv) switch
            {
                Order.After => Incoming.Accept,
                Order.Equal or Order.Before => Incoming.Skip,
                _ => Incoming.Stale,
            };
        }
    }

    public bool HasSpaceFor(long size) => _o.FreeSpace(Root) - size >= _o.LowSpaceReserve;

    private void SetEntry(CsEntry e)
    {
        _entries[e.Path] = e;
        if (!e.Deleted) _liveByFold.TryAdd(e.Path, e.Path);
        else if (_liveByFold.TryGetValue(e.Path, out var p) && p == e.Path) _liveByFold.Remove(e.Path);
    }

    /// <summary>Why <paramref name="path"/> can't be stored on this computer (system files, name rules, or a case collision with something already here), or null.</summary>
    public string? WhyBlocked(string path)
    {
        foreach (var seg in path.Split('/'))
            if (_o.IgnoreName(seg)) return $"\"{seg}\" is a system file on Windows and is not synced.";
        var byName = _o.NameBlocker(path);
        if (byName is not null) return byName;
        if (!_o.CaseInsensitive) return null;
        lock (_lock)
        {
            // every prefix (folders included) must not differ only by case from something that is already here
            int end = -1;
            while (true)
            {
                end = path.IndexOf('/', end + 1);
                var prefix = end < 0 ? path : path[..end];
                if (_liveByFold.TryGetValue(prefix, out var actual) && !string.Equals(actual, prefix, StringComparison.Ordinal))
                    return $"Another item here differs only by upper/lower case: \"{actual}\".";
                if (end < 0) break;
            }
        }
        return null;
    }

    public void NoteBlocked(string path, string reason) { lock (_lock) _blocked[path] = new BlockedItem(path, reason, _o.Clock()); }
    public void ClearBlocked(string path) { lock (_lock) _blocked.Remove(path); }

    /// <summary>A clean local file that already holds exactly this content (any path), so a rename or a copy costs no transfer.</summary>
    public string? FindLocalContent(string hash, long size)
    {
        lock (_lock)
        {
            foreach (var e in _entries.Values)
            {
                if (!e.IsFile || e.Hash != hash || e.Size != size) continue;
                string f; try { f = FileFor(e.Path); } catch (StorageException) { continue; }
                var fi = new FileInfo(f);
                if (fi.Exists && fi.Length == e.Size && ToMs(fi.LastWriteTimeUtc) == e.Mtime) return f;
            }
            return null;
        }
    }

    public string NewPartial()
    {
        var dir = Path.Combine(Root, PartialDir);
        Directory.CreateDirectory(dir);
        TryHide(dir);
        return Path.Combine(dir, Guid.NewGuid().ToString());
    }

    /// <summary>A partial file named by the content it will hold, so an interrupted download can continue (the final SHA-256 check makes this safe).</summary>
    public string ResumablePartial(string hash, long size)
    {
        var dir = Path.Combine(Root, PartialDir);
        Directory.CreateDirectory(dir);
        TryHide(dir);
        return Path.Combine(dir, $"{hash}.{size}.resume");
    }

    private static void TryHide(string dir)
    {
        try { if (OperatingSystem.IsWindows()) File.SetAttributes(dir, File.GetAttributes(dir) | FileAttributes.Hidden); } catch (Exception) { }
    }

    private void Trash(string fullPath)
    {
        if (!_recycler.Recycle(fullPath)) throw new StorageException(StorageKind.Io, "Couldn't move it to the Recycle Bin");
    }

    private bool IsClean(CsEntry? local, string target)
    {
        if (local is null || !local.IsFile) return false;
        var fi = new FileInfo(target);
        return fi.Exists && local.Size == fi.Length && local.Mtime == ToMs(fi.LastWriteTimeUtc);
    }

    /// <summary>Puts a verified file in place. <paramref name="partial"/> must be a file created by <see cref="NewPartial"/> (same volume, so the move is atomic).</summary>
    public Installed InstallFile(CsEntry incoming, string partial, string from)
    {
        if (!incoming.IsFile) return Installed.BadContent;
        var target = FileFor(incoming.Path);
        var pi = new FileInfo(partial);
        if (!pi.Exists || pi.Length != incoming.Size || Hashing.Sha256Hex(partial) != incoming.Hash) return Installed.BadContent;
        lock (_lock)
        {
            if (Classify(incoming) != Incoming.Accept) return Installed.Stale;
            var blocked = WhyBlocked(incoming.Path);
            if (blocked is not null) { NoteBlocked(incoming.Path, blocked); return Installed.Blocked; }
            var parent = Path.GetDirectoryName(target)!;
            if (!Directory.Exists(parent)) { try { Directory.CreateDirectory(parent); } catch (Exception) { return Installed.Stale; } }
            if (Directory.Exists(target))
            {
                if (Directory.EnumerateFileSystemEntries(target).Any()) return Installed.Stale;
                Directory.Delete(target);
            }
            try
            {
                if (File.Exists(target) && !IsClean(_entries.GetValueOrDefault(incoming.Path), target)) Trash(target);   // an edit that was never scanned: keep it recoverable
                File.Move(partial, target, overwrite: true);
            }
            catch (StorageException) { return Installed.RecycleFailed; }
            catch (IOException) { return Installed.Stale; }
            catch (UnauthorizedAccessException) { return Installed.Stale; }
            try { SetMtime(target, incoming.Mtime); } catch (Exception) { }
            SetEntry(incoming with { Mtime = MtimeOf(target), SyncedWithSet = new HashSet<string> { from } });
            _paused.Remove(incoming.Path);
            ClearBlocked(incoming.Path);
            Persist();
            return Installed.Done;
        }
    }

    /// <summary>Applies a folder, a deletion, or a file whose content is already here (only its history changes).</summary>
    public Installed InstallMeta(CsEntry incoming, string from)
    {
        var target = FileFor(incoming.Path);
        lock (_lock)
        {
            if (Classify(incoming) != Incoming.Accept) return Installed.Stale;
            if (incoming.Deleted)
            {
                if (Directory.Exists(target))
                {
                    if (Directory.EnumerateFileSystemEntries(target).Any()) return Installed.Stale;   // children are deleted first; try again
                    try { Directory.Delete(target); } catch (Exception) { return Installed.Stale; }
                }
                else if (File.Exists(target))
                {
                    if (!IsClean(_entries.GetValueOrDefault(incoming.Path), target)) return Installed.Stale;   // changed since the last scan: the next scan will make it a conflict
                    try { Trash(target); } catch (StorageException) { return Installed.RecycleFailed; }
                }
                SetEntry(incoming with { SyncedWithSet = new HashSet<string> { from } });
            }
            else if (incoming.IsDir)
            {
                var blocked = WhyBlocked(incoming.Path);
                if (blocked is not null) { NoteBlocked(incoming.Path, blocked); return Installed.Blocked; }
                if (File.Exists(target)) return Installed.Stale;
                try { Directory.CreateDirectory(target); } catch (Exception) { return Installed.Stale; }
                SetEntry(incoming with { SyncedWithSet = new HashSet<string> { from } });
            }
            else
            {
                var fi = new FileInfo(target);
                if (!fi.Exists || fi.Length != incoming.Size) return Installed.BadContent;
                _entries.TryGetValue(incoming.Path, out var local);
                var hash = IsClean(local, target) ? local!.Hash : Hashing.Sha256Hex(target);
                if (hash != incoming.Hash) return Installed.BadContent;
                SetEntry(incoming with { Mtime = MtimeOf(target), SyncedWithSet = new HashSet<string> { from } });
            }
            _paused.Remove(incoming.Path);
            ClearBlocked(incoming.Path);
            Persist();
            return Installed.Done;
        }
    }

    // ---- Conflicts --------------------------------------------------------------------------------------

    /// <summary>Android's PathUtil.splitName: no extension when the only dot is the first or the last character.</summary>
    public static (string Base, string Ext) SplitName(string name)
    {
        int dot = name.LastIndexOf('.');
        return dot <= 0 || dot == name.Length - 1 ? (name, "") : (name[..dot], name[(dot + 1)..]);
    }

    /// <summary>"Name (conflict from Device).ext", numbered if that name holds something else. The same inputs always give the same name.</summary>
    public string ConflictPath(string path, string author, string hash)
    {
        lock (_lock)
        {
            int slash = path.LastIndexOf('/');
            var dir = slash < 0 ? "" : path[..slash];
            var (b, ext) = SplitName(path[(slash + 1)..]);
            var who = new string(author.Where(c => !char.IsControl(c) && c != '/' && c != '\\').ToArray()).Trim();
            if (who.Length > 30) who = who[..30];
            if (who.Length == 0) who = "another device";
            int n = 1; string candidate; bool free;
            do
            {
                var label = "conflict from " + who + (n > 1 ? " " + n : "");
                var name = $"{b} ({label})" + (ext.Length == 0 ? "" : "." + ext);
                candidate = dir.Length == 0 ? name : dir + "/" + name;
                _entries.TryGetValue(candidate, out var e);
                free = e is null || e.Deleted || (e.IsFile && e.Hash == hash);
                n++;
            } while (!free);
            return candidate;
        }
    }

    /// <summary>The local version loses a conflict: its file moves to the conflict name and becomes a new file of its own.</summary>
    public CsEntry MoveLocalToConflict(CsEntry local)
    {
        lock (_lock)
        {
            var target = ConflictPath(local.Path, local.Author, local.Hash);
            if (_entries.TryGetValue(target, out var existing) && existing.IsFile && existing.Hash == local.Hash)
            {
                // The copy was made by an earlier, interrupted round: just make sure the original path is free.
                var src = FileFor(local.Path); if (File.Exists(src)) Trash(src);
                return existing;
            }
            var from = FileFor(local.Path); var to = FileFor(target);
            Directory.CreateDirectory(Path.GetDirectoryName(to)!);
            File.Move(from, to, overwrite: true);
            var fi = new FileInfo(to);
            var e = new CsEntry(target, false, false, fi.Length, ToMs(fi.LastWriteTimeUtc), local.Hash, VersionVector.Empty.Bump(SelfId), local.Author);
            SetEntry(e);
            Persist();
            return e;
        }
    }

    // ---- Deleted files, housekeeping --------------------------------------------------------------------

    /// <summary>The user deleted <paramref name="path"/> through the app: it goes to the bin, and the next scan records the tombstone.</summary>
    public void DeleteToBin(string path)
    {
        var f = FileFor(path);
        lock (_lock) { if (File.Exists(f) || Directory.Exists(f)) Trash(f); }
        Scan();
    }

    /// <summary>Changes only the history of a path (after a merge), and only if it is still exactly <paramref name="expected"/>.</summary>
    public bool ReplaceEntry(CsEntry expected, CsEntry updated)
    {
        lock (_lock)
        {
            if (!_entries.TryGetValue(expected.Path, out var cur)) return false;
            if (cur.Vv.Compare(expected.Vv) != Order.Equal || !cur.SameContentAs(expected)) return false;
            SetEntry(updated with { SyncedWithSet = null });
            Persist();
            return true;
        }
    }

    /// <summary>Records that <paramref name="peerId"/> holds exactly this version.</summary>
    public void MarkSynced(string path, VersionVector vv, string peerId)
    {
        lock (_lock)
        {
            if (!_entries.TryGetValue(path, out var e)) return;
            _paused.Remove(path);                                      // the peer now holds this version: no longer waiting for space
            if (e.Vv.Compare(vv) == Order.Equal && !e.SyncedWith.Contains(peerId)) { SetEntry(e.WithSynced(e.SyncedWith.Append(peerId))); Persist(); }
        }
    }

    /// <summary>Forgets tombstones older than <paramref name="days"/>. A device that was offline longer may bring a deleted file back as a new one.</summary>
    public int PurgeTombstones(int days = TombstoneDays)
    {
        lock (_lock)
        {
            long limit = _o.Clock() - days * 86_400_000L;
            var old = _entries.Values.Where(e => e.Deleted && e.DeletedAt > 0 && e.DeletedAt < limit).Select(e => e.Path).ToList();
            foreach (var p in old) _entries.Remove(p);
            if (old.Count > 0) Persist();
            return old.Count;
        }
    }

    /// <summary>Forgets everything: this device leaves Common Storage. The files stay where they are.</summary>
    public void ResetEntries() { lock (_lock) { _entries.Clear(); _liveByFold.Clear(); _paused.Clear(); _blocked.Clear(); Persist(); } }

    /// <summary>Reads up to <paramref name="length"/> bytes of a live file for a peer.</summary>
    public byte[] ReadChunk(string path, long offset, int length)
    {
        var e = Entry(path);
        if (e is null || !e.IsFile) throw new StorageException(StorageKind.NotFound, "Not found");
        var f = FileFor(path);
        if (!File.Exists(f)) throw new StorageException(StorageKind.NotFound, "Not found");
        try
        {
            using var fs = new FileStream(f, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            if (offset < 0 || offset > fs.Length) throw new StorageException(StorageKind.Invalid, "Bad range");
            fs.Seek(offset, SeekOrigin.Begin);
            int want = (int)Math.Max(0, Math.Min(length, fs.Length - offset));
            var buf = new byte[want];
            fs.ReadExactly(buf);
            return buf;
        }
        catch (IOException ex) { throw new StorageException(StorageKind.Io, "Couldn't read the file", ex); }
    }

    private void Persist() => _store.Save(_entries.Values.ToList());
}
