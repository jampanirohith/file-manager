using Fsp;
using Fsp.Interop;
using PersonalServer.Core.Drives;
using VolumeInfo = Fsp.Interop.VolumeInfo;
using FileInfo = Fsp.Interop.FileInfo;

namespace PersonalServer.Filesystem;

/// <summary>
/// The thin layer between the Windows file-system driver (WinFsp) and <see cref="RemoteVolume"/>, which holds every rule (names, caching, staging, replace, rename, errors).
/// What happens here is only translation: paths, times, attributes, buffers and status codes. It can be compiled anywhere but only runs on Windows with WinFsp installed.
/// </summary>
public sealed class RemoteDriveFileSystem : FileSystemBase
{
    private const uint FILE_ATTRIBUTE_READONLY = 0x1, FILE_ATTRIBUTE_HIDDEN = 0x2, FILE_ATTRIBUTE_DIRECTORY = 0x10, FILE_ATTRIBUTE_NORMAL = 0x80;
        private const uint FILE_WRITE_DATA = 0x2, FILE_APPEND_DATA = 0x4, GENERIC_WRITE = 0x40000000;
    private const string RootSecurity = "O:BAG:BAD:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;FA;;;WD)";

    private readonly RemoteVolume _volume; private readonly string _label; private readonly byte[] _security;
    public event Action<string>? Problem;

    public RemoteDriveFileSystem(RemoteVolume volume, string label)
    {
        _volume = volume; _label = label;
        var sd = new System.Security.AccessControl.RawSecurityDescriptor(RootSecurity);
        _security = new byte[sd.BinaryLength]; sd.GetBinaryForm(_security, 0);
    }

    /// <summary>Everything one open handle needs. A directory has no <see cref="Handle"/>.</summary>
    private sealed class OpenItem
    {
        public string Path = ""; public VfsNode Node = null!; public IVfsHandle? Handle; public List<VfsNode>? Listing; public bool Disposed;
    }

    // ---- Volume ----------------------------------------------------------------------------------------------------------

    public override int Init(object host)
    {
        var h = (FileSystemHost)host;
        h.SectorSize = 4096; h.SectorsPerAllocationUnit = 1; h.MaxComponentLength = 255;
        // Windows may keep what it was told for a few seconds, so Explorer's repeated questions about the same file or folder are not asked of this program at all.
        h.FileInfoTimeout = 5000; h.VolumeInfoTimeout = 10_000; h.DirInfoTimeout = 5000; h.SecurityTimeout = 60_000;
        h.PostCleanupWhenModifiedOnly = true;          // Windows only calls Cleanup for files that were changed or deleted: far fewer calls while browsing
        h.CaseSensitiveSearch = false; h.CasePreservedNames = true; h.UnicodeOnDisk = true; h.PersistentAcls = false; h.ReparsePoints = false; h.NamedStreams = false;
        h.FileSystemName = "PersonalServer";
        h.VolumeCreationTime = (ulong)DateTime.UtcNow.ToFileTimeUtc();
        h.VolumeSerialNumber = StableSerial(_label);          // the same number every time this device's drive is mounted (string.GetHashCode changes with every run)
        return STATUS_SUCCESS;
    }

    private static uint StableSerial(string text)
    {
        uint h = 2166136261;
        foreach (var c in text) { h ^= c; h *= 16777619; }
        return h & 0x7fffffff;
    }

    public override int GetVolumeInfo(out VolumeInfo info)
    {
        info = default;
        try
        {
            var s = _volume.GetSpace();
            info.TotalSize = (ulong)Math.Max(0, s.Total); info.FreeSize = (ulong)Math.Max(0, s.Free);
        }
        catch (VfsException) { info.TotalSize = 0; info.FreeSize = 0; }          // an away device shows an empty size, never an error on the drive itself
        info.SetVolumeLabel(_label);
        return STATUS_SUCCESS;
    }

    public override int SetVolumeLabel(string volumeLabel, out VolumeInfo info) { GetVolumeInfo(out info); return STATUS_ACCESS_DENIED; }

    // ---- Names and attributes --------------------------------------------------------------------------------------------

    public override int GetSecurityByName(string fileName, out uint fileAttributes, ref byte[] securityDescriptor)
    {
        fileAttributes = 0;
        try
        {
            var n = _volume.GetNode(fileName);
            fileAttributes = Attributes(n);
            if (securityDescriptor != null) securityDescriptor = _security;
            return STATUS_SUCCESS;
        }
        catch (VfsException e) when (e.Error == VfsError.NotFound)
        {
            // Windows needs to know whether the parent folder is missing (path not found) or only the name (name not found)
            var cut = fileName.LastIndexOf('\\');
            if (cut > 0) { try { _volume.GetNode(fileName[..cut]); } catch (VfsException) { return VfsStatus.ObjectPathNotFound; } }
            return VfsStatus.ObjectNameNotFound;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override int GetSecurity(object fileNode, object fileDesc, ref byte[] securityDescriptor) { securityDescriptor = _security; return STATUS_SUCCESS; }
    public override int SetSecurity(object fileNode, object fileDesc, System.Security.AccessControl.AccessControlSections sections, byte[] securityDescriptor) => STATUS_SUCCESS;     // ACLs are the other device's; accepted and not stored

    // ---- Open, create, close -----------------------------------------------------------------------------------------------

    public override int Open(string fileName, uint createOptions, uint grantedAccess, out object fileNode, out object fileDesc, out FileInfo fileInfo, out string normalizedName)
    {
        fileNode = null!; fileDesc = null!; fileInfo = default; normalizedName = null!;
        try
        {
            var node = _volume.GetNode(fileName);
            if (node.IsDirectory && (createOptions & FILE_NON_DIRECTORY_FILE) != 0) return VfsStatus.FileIsADirectory;
            if (!node.IsDirectory && (createOptions & FILE_DIRECTORY_FILE) != 0) return VfsStatus.NotADirectory;
            var o = new OpenItem { Path = fileName, Node = node };
            if (!node.IsDirectory)
            {
                bool write = (grantedAccess & (FILE_WRITE_DATA | FILE_APPEND_DATA | GENERIC_WRITE)) != 0;
                o.Handle = _volume.OpenFile(fileName, write);
                o.Node = o.Handle.Node;
            }
            fileNode = o; fileDesc = null!; FillInfo(o, out fileInfo);
            return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override int Create(string fileName, uint createOptions, uint grantedAccess, uint fileAttributes, byte[] securityDescriptor, ulong allocationSize,
        out object fileNode, out object fileDesc, out FileInfo fileInfo, out string normalizedName)
    {
        fileNode = null!; fileDesc = null!; fileInfo = default; normalizedName = null!;
        try
        {
            OpenItem o;
            if ((createOptions & FILE_DIRECTORY_FILE) != 0) o = new OpenItem { Path = fileName, Node = _volume.CreateDirectory(fileName) };
            else { var h = _volume.CreateFile(fileName, overwrite: false); o = new OpenItem { Path = fileName, Node = h.Node, Handle = h }; }
            fileNode = o; fileDesc = null!; FillInfo(o, out fileInfo);
            return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override int Overwrite(object fileNode, object fileDesc, uint fileAttributes, bool replaceFileAttributes, ulong allocationSize, out FileInfo fileInfo)
    {
        fileInfo = default;
        var o = (OpenItem)fileNode;
        try
        {
            if (o.Handle is null) return STATUS_ACCESS_DENIED;
            if (!o.Handle.CanWrite) { o.Handle.Dispose(); o.Handle = _volume.OpenFile(o.Path, forWrite: true, truncate: true); }
            o.Handle.SetLength(0);
            FillInfo(o, out fileInfo);
            return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override void Cleanup(object fileNode, object fileDesc, string fileName, uint flags)
    {
        var o = (OpenItem)fileNode;
        try
        {
            // the last user handle is gone: a changed file is queued for sending now (not whenever Windows releases its own reference)
            CloseHandle(o);
            if ((flags & CleanupDelete) != 0) _volume.Delete(o.Path);
        }
        catch (Exception e) { Fail(e); }
    }

    public override void Close(object fileNode, object fileDesc) => CloseHandle((OpenItem)fileNode);

    private static void CloseHandle(OpenItem o) { lock (o) { if (o.Handle is { } h && !o.Disposed) { o.Disposed = true; try { h.Dispose(); } catch (Exception) { } } } }

    // ---- Data ----------------------------------------------------------------------------------------------------------------

    public override unsafe int Read(object fileNode, object fileDesc, IntPtr buffer, ulong offset, uint length, out uint bytesTransferred)
    {
        bytesTransferred = 0;
        var o = (OpenItem)fileNode;
        try
        {
            if (o.Handle is null) return VfsStatus.FileIsADirectory;
            long size = o.Handle.Length;
            if ((long)offset >= size) return VfsStatus.EndOfFile;
            int want = (int)Math.Min(length, (ulong)(size - (long)offset));
            int n = o.Handle.Read((long)offset, new Span<byte>((void*)buffer, want));
            bytesTransferred = (uint)n;
            return n == 0 ? VfsStatus.EndOfFile : STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override unsafe int Write(object fileNode, object fileDesc, IntPtr buffer, ulong offset, uint length, bool writeToEndOfFile, bool constrainedIo, out uint bytesTransferred, out FileInfo fileInfo)
    {
        bytesTransferred = 0; fileInfo = default;
        var o = (OpenItem)fileNode;
        try
        {
            if (o.Handle is not { CanWrite: true } h) return STATUS_ACCESS_DENIED;
            long size = h.Length; long at = writeToEndOfFile ? size : (long)offset;
            int count = (int)length;
            if (constrainedIo) { if (at >= size) { FillInfo(o, out fileInfo); return STATUS_SUCCESS; } count = (int)Math.Min(length, (ulong)(size - at)); }
            int n = h.Write(at, new ReadOnlySpan<byte>((void*)buffer, count));
            bytesTransferred = (uint)n; FillInfo(o, out fileInfo);
            return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override int Flush(object fileNode, object fileDesc, out FileInfo fileInfo)
    {
        fileInfo = default;
        if (fileNode is OpenItem o) FillInfo(o, out fileInfo);               // data is already in the local staging file; it is sent when the file is closed
        return STATUS_SUCCESS;
    }

    public override int GetFileInfo(object fileNode, object fileDesc, out FileInfo fileInfo) { FillInfo((OpenItem)fileNode, out fileInfo); return STATUS_SUCCESS; }

    public override int SetBasicInfo(object fileNode, object fileDesc, uint fileAttributes, ulong creationTime, ulong lastAccessTime, ulong lastWriteTime, ulong changeTime, out FileInfo fileInfo)
    {
        var o = (OpenItem)fileNode;
        try
        {
            // The only thing a device keeps is the modified time, and only when a file is sent. Explorer and copy tools set it right after copying.
            if (lastWriteTime != 0 && lastWriteTime != ulong.MaxValue && o.Handle is not null) o.Handle.SetModified(new DateTimeOffset(DateTime.FromFileTimeUtc((long)lastWriteTime)).ToUnixTimeMilliseconds());
        }
        catch (Exception) { }
        FillInfo(o, out fileInfo);
        return STATUS_SUCCESS;
    }

    public override int SetFileSize(object fileNode, object fileDesc, ulong newSize, bool setAllocationSize, out FileInfo fileInfo)
    {
        fileInfo = default; var o = (OpenItem)fileNode;
        try
        {
            if (!setAllocationSize)
            {
                if (o.Handle is not { CanWrite: true } h) return STATUS_ACCESS_DENIED;
                h.SetLength((long)newSize);
            }
            FillInfo(o, out fileInfo); return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    // ---- Delete and rename -------------------------------------------------------------------------------------------------------

    public override int CanDelete(object fileNode, object fileDesc, string fileName)
    {
        var o = (OpenItem)fileNode;
        try
        {
            if (_volume.WriteAccessAt(ParentOf(fileName)) == WriteAccess.No) return STATUS_ACCESS_DENIED;
            if (o.Node.IsDirectory && !_volume.IsEmptyFolder(fileName)) return VfsStatus.DirectoryNotEmpty;
            return STATUS_SUCCESS;
        }
        catch (Exception e) { return Fail(e); }
    }

    public override int Rename(object fileNode, object fileDesc, string fileName, string newFileName, bool replaceIfExists)
    {
        var o = (OpenItem)fileNode;
        try { CloseHandle(o); _volume.Rename(fileName, newFileName, replaceIfExists); o.Path = newFileName; return STATUS_SUCCESS; }
        catch (Exception e) { return Fail(e); }
    }

    // ---- Folders ----------------------------------------------------------------------------------------------------------------------

    public override bool ReadDirectoryEntry(object fileNode, object fileDesc, string pattern, string marker, ref object context, out string fileName, out FileInfo fileInfo)
    {
        var o = (OpenItem)fileNode; fileName = null!; fileInfo = default;
        try
        {
            if (context is not IEnumerator<(string Name, VfsNode? Node)> it)
            {
                if (marker is null || o.Listing is null) o.Listing = _volume.ReadDirectory(o.Path).ToList();          // a new enumeration looks again; continuing one keeps its snapshot
                var entries = new List<(string, VfsNode?)>();
                bool root = o.Path is "\\" or "";
                if (!root) { entries.Add((".", o.Node)); entries.Add(("..", null)); }
                foreach (var n in o.Listing) entries.Add((n.Name, n));
                int start = 0;
                if (marker is not null) { start = entries.FindIndex(e => string.Equals(e.Item1, marker, StringComparison.OrdinalIgnoreCase)); start = start < 0 ? entries.Count : start + 1; }
                it = entries.Skip(start).GetEnumerator(); context = it;
            }
            if (!it.MoveNext()) return false;
            var (name, node) = it.Current;
            fileName = name;
            if (node is null) { fileInfo = DirectoryInfo(); }
            else fileInfo = Info(node);
            return true;
        }
        catch (Exception e) { Fail(e); return false; }
    }

    // ---- Translation ------------------------------------------------------------------------------------------------------------------

    private static string ParentOf(string path) { var i = path.LastIndexOf('\\'); return i <= 0 ? "\\" : path[..i]; }

    private static uint Attributes(VfsNode n) => (n.IsDirectory ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_NORMAL) | (n.Hidden ? FILE_ATTRIBUTE_HIDDEN : 0);

    private static ulong Time(long unixMs) => (ulong)DateTimeOffset.FromUnixTimeMilliseconds(Math.Max(0, unixMs)).UtcDateTime.ToFileTimeUtc();

    private static FileInfo Info(VfsNode n, long? size = null)
    {
        long len = size ?? (n.IsDirectory ? 0 : n.Size);
        var t = Time(n.ModifiedMs);
        return new FileInfo
        {
            FileAttributes = Attributes(n), ReparseTag = 0,
            AllocationSize = (ulong)((len + 4095) / 4096 * 4096), FileSize = (ulong)len,
            CreationTime = t, LastAccessTime = t, LastWriteTime = t, ChangeTime = t, IndexNumber = IndexOf(n.Path), HardLinks = 0,
        };
    }

    /// <summary>A number that is the same for the same path and different for different paths (Windows uses it to tell files apart; zero for all of them made "same file" checks wrong).</summary>
    private static ulong IndexOf(string path)
    {
        ulong h = 14695981039346656037UL;
        foreach (var c in path.ToUpperInvariant()) { h ^= c; h *= 1099511628211UL; }
        return h == 0 ? 1 : h;
    }

    private static FileInfo DirectoryInfo() { var t = (ulong)DateTime.UtcNow.ToFileTimeUtc(); return new FileInfo { FileAttributes = FILE_ATTRIBUTE_DIRECTORY, CreationTime = t, LastAccessTime = t, LastWriteTime = t, ChangeTime = t }; }

    private static void FillInfo(OpenItem o, out FileInfo info) => info = Info(o.Node, o.Handle is { } h ? h.Length : null);

    private int Fail(Exception e)
    {
        if (e is VfsException v) { if (v.Error is VfsError.Io or VfsError.Offline) Problem?.Invoke(v.Message); return VfsStatus.Of(v.Error); }
        Problem?.Invoke(e.Message);
        return VfsStatus.UnexpectedIoError;
    }
}
