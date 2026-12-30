using System.Runtime.InteropServices;
using Microsoft.Win32;
using PersonalServer.Core.Platform;
using PersonalServer.Sync;

namespace PersonalServer.Windows.Shell;

#pragma warning disable CA1416 // Windows only, by project target

/// <summary>
/// Sends a file or folder to the real Windows Recycle Bin with the Shell's own <c>IFileOperation</c> (the same engine Explorer uses), never to a permanent delete.
/// Before asking Windows it checks the facts that make Windows delete permanently instead (<see cref="RecycleRules"/>); afterwards it checks the item is gone and that
/// the Recycle Bin's item count went up. Any doubt is a failure ("returns false"): the caller keeps the item and tries again, it never falls back to a permanent delete.
/// </summary>
public sealed class WindowsRecycler : IRecycler
{
    private readonly object _lock = new();
    public string? LastProblem { get; private set; }

    public bool Recycle(string fullPath)
    {
        var r = Try(fullPath);
        LastProblem = r.Problem;
        return r.Success;
    }

    /// <summary>What happened when an item was sent to the Recycle Bin: whether it worked, why not, and the Recycle Bin's item count before and after (-1 = unknown).</summary>
    public sealed record Outcome(bool Success, string? Problem, long BinBefore, long BinAfter, bool ItemGone);

    public Outcome Try(string fullPath)
    {
        lock (_lock)                                       // one at a time: the Recycle Bin count check below must not race our own deletes
        {
            long before = -1, after = -1; bool gone = false;
            try
            {
                fullPath = Path.GetFullPath(fullPath);
                bool isDir = Directory.Exists(fullPath);
                if (!isDir && !File.Exists(fullPath)) return new Outcome(true, null, -1, -1, true);          // already gone: nothing to do
                var facts = Facts(fullPath, isDir);
                if (RecycleRules.Problem(facts) is { } why) return new Outcome(false, why, -1, -1, false);

                var root = Path.GetPathRoot(fullPath)!;
                // a SUBST-style drive (the Common Storage drive) has no Recycle Bin of its own: count the whole bin
                string? binRoot = Volumes.WindowsVolumes.IsSubst(root) ? null : root;
                before = BinCount(binRoot);
                bool ok = false; Exception? error = null;
                var t = new Thread(() => { try { ok = RunDelete(fullPath); } catch (Exception e) { error = e; } }) { IsBackground = true };
                t.SetApartmentState(ApartmentState.STA); t.Start();
                if (!t.Join(TimeSpan.FromSeconds(60))) return new Outcome(false, "Windows took too long to move the item to the Recycle Bin.", before, -1, false);
                if (error is not null) return new Outcome(false, "Windows couldn't move the item to the Recycle Bin: " + error.Message, before, -1, false);
                gone = !File.Exists(fullPath) && !Directory.Exists(fullPath);
                after = BinCount(binRoot);
                if (!ok) return new Outcome(false, "Windows couldn't move the item to the Recycle Bin.", before, after, gone);
                if (!gone) return new Outcome(false, "The item is still there after the Recycle Bin was asked to take it.", before, after, false);
                if (before >= 0 && after >= 0 && after <= before) return new Outcome(false, "Windows removed the item but the Recycle Bin doesn't list it. It may have been deleted permanently.", before, after, true);
                return new Outcome(true, null, before, after, true);
            }
            catch (Exception e) { return new Outcome(false, "The item couldn't be moved to the Recycle Bin: " + e.Message, before, after, gone); }
        }
    }

    // ---- The facts Windows gives ---------------------------------------------------------------------------------------

    internal static RecycleFacts Facts(string fullPath, bool isDir)
    {
        var root = Path.GetPathRoot(fullPath) ?? "";
        var di = new DriveInfo(root);
        bool fixedVol = di.DriveType == DriveType.Fixed;
        string fs = ""; try { fs = di.DriveFormat; } catch (Exception) { }
        bool ntfs = fs.Equals("NTFS", StringComparison.OrdinalIgnoreCase) || fs.Equals("ReFS", StringComparison.OrdinalIgnoreCase);
        long total = 0; try { total = di.TotalSize; } catch (Exception) { }
        var (bypass, capacity) = BinSettings(root);
        return new RecycleFacts(fixedVol, ntfs, bypass, PolicyNoRecycle(), capacity, total, ItemBytes(fullPath, isDir, limit: (capacity ?? total / 20) + 1), root.TrimEnd('\\'));
    }

    internal static bool PolicyNoRecycle()
    {
        foreach (var hive in new[] { Registry.CurrentUser, Registry.LocalMachine })
        {
            try { using var k = hive.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Policies\Explorer"); if (k?.GetValue("NoRecycleFiles") is int v && v != 0) return true; }
            catch (Exception) { }
        }
        return false;
    }

    /// <summary>"Remove files immediately" and the maximum size, as set per volume in the Recycle Bin's Properties.</summary>
    internal static (bool Bypass, long? CapacityBytes) BinSettings(string root)
    {
        try
        {
            var name = new System.Text.StringBuilder(64);
            if (!Native.GetVolumeNameForVolumeMountPoint(root, name, (uint)name.Capacity)) return (false, null);
            var s = name.ToString(); int open = s.IndexOf('{'), close = s.IndexOf('}');
            if (open < 0 || close < open) return (false, null);
            var guid = s.Substring(open, close - open + 1);
            using var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Explorer\BitBucket\Volume\" + guid);
            if (k is null) return (false, null);
            bool nuke = k.GetValue("NukeOnDelete") is int n && n != 0;
            long? cap = k.GetValue("MaxCapacity") is int mb && mb > 0 ? mb * 1024L * 1024L : null;
            return (nuke, cap);
        }
        catch (Exception) { return (false, null); }
    }

    private static long ItemBytes(string path, bool isDir, long limit)
    {
        try
        {
            if (!isDir) return new FileInfo(path).Length;
            long sum = 0;
            foreach (var f in new DirectoryInfo(path).EnumerateFiles("*", new EnumerationOptions { RecurseSubdirectories = true, IgnoreInaccessible = true, AttributesToSkip = FileAttributes.ReparsePoint }))
            { sum += f.Length; if (sum > limit) return sum; }
            return sum;
        }
        catch (Exception) { return 0; }
    }

    /// <summary>How many items the Recycle Bin of that drive holds, or -1 when Windows can't say.</summary>
    internal static long BinCount(string? root)
    {
        var info = new Native.SHQUERYRBINFO { cbSize = (uint)Marshal.SizeOf<Native.SHQUERYRBINFO>() };
        return Native.SHQueryRecycleBin(root, ref info) == 0 ? info.i64NumItems : -1;
    }

    // ---- IFileOperation ------------------------------------------------------------------------------------------------

    private const uint FOF_SILENT = 0x0004, FOF_NOERRORUI = 0x0400, FOFX_RECYCLEONDELETE = 0x00080000;
    // deliberately not FOF_NOCONFIRMATION: with it Windows deletes permanently without asking when the Recycle Bin can't take the item

    private static bool RunDelete(string path)
    {
        var iidItem = typeof(IShellItem).GUID;
        Native.SHCreateItemFromParsingName(path, IntPtr.Zero, ref iidItem, out var itemObj);
        var item = (IShellItem)itemObj;
        var op = (IFileOperation)Activator.CreateInstance(Type.GetTypeFromCLSID(new Guid("3ad05575-8857-4850-9277-11b85bdb8e09"))!)!;
        try
        {
            op.SetOperationFlags(FOF_SILENT | FOF_NOERRORUI | FOFX_RECYCLEONDELETE);
            op.DeleteItem(item, null);
            op.PerformOperations();
            return !op.GetAnyOperationsAborted();
        }
        finally { Marshal.FinalReleaseComObject(op); Marshal.FinalReleaseComObject(item); }
    }

    [ComImport, Guid("43826d1e-e718-42ee-bc55-a1e261c37bfe"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IShellItem
    {
        void BindToHandler(IntPtr pbc, ref Guid bhid, ref Guid riid, out IntPtr ppv);
        void GetParent(out IShellItem ppsi);
        void GetDisplayName(uint sigdnName, [MarshalAs(UnmanagedType.LPWStr)] out string name);
        void GetAttributes(uint mask, out uint attribs);
        void Compare(IShellItem psi, uint hint, out int order);
    }

    [ComImport, Guid("947aab5f-0a5c-4c13-b4d6-4bf7836fc9f8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IFileOperation
    {
        uint Advise([MarshalAs(UnmanagedType.Interface)] object? pfops);
        void Unadvise(uint cookie);
        void SetOperationFlags(uint flags);
        void SetProgressMessage([MarshalAs(UnmanagedType.LPWStr)] string message);
        void SetProgressDialog([MarshalAs(UnmanagedType.Interface)] object? dialog);
        void SetProperties([MarshalAs(UnmanagedType.Interface)] object? properties);
        void SetOwnerWindow(IntPtr owner);
        void ApplyPropertiesToItem(IShellItem item);
        void ApplyPropertiesToItems([MarshalAs(UnmanagedType.Interface)] object items);
        void RenameItem(IShellItem item, [MarshalAs(UnmanagedType.LPWStr)] string newName, [MarshalAs(UnmanagedType.Interface)] object? sink);
        void RenameItems([MarshalAs(UnmanagedType.Interface)] object items, [MarshalAs(UnmanagedType.LPWStr)] string newName);
        void MoveItem(IShellItem item, IShellItem destination, [MarshalAs(UnmanagedType.LPWStr)] string? newName, [MarshalAs(UnmanagedType.Interface)] object? sink);
        void MoveItems([MarshalAs(UnmanagedType.Interface)] object items, IShellItem destination);
        void CopyItem(IShellItem item, IShellItem destination, [MarshalAs(UnmanagedType.LPWStr)] string? copyName, [MarshalAs(UnmanagedType.Interface)] object? sink);
        void CopyItems([MarshalAs(UnmanagedType.Interface)] object items, IShellItem destination);
        void DeleteItem(IShellItem item, [MarshalAs(UnmanagedType.Interface)] object? sink);
        void DeleteItems([MarshalAs(UnmanagedType.Interface)] object items);
        uint NewItem(IShellItem destination, uint attributes, [MarshalAs(UnmanagedType.LPWStr)] string name, [MarshalAs(UnmanagedType.LPWStr)] string? template, [MarshalAs(UnmanagedType.Interface)] object? sink);
        void PerformOperations();
        [return: MarshalAs(UnmanagedType.Bool)] bool GetAnyOperationsAborted();
    }
}
