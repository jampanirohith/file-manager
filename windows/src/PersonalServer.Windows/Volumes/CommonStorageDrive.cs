using PersonalServer.Core.Drives;
using PersonalServer.Windows.Shell;

namespace PersonalServer.Windows.Volumes;

#pragma warning disable CA1416

public enum RecycleCheckResult { NotRun, Passed, PermanentOnDrive, Failed }

public sealed record RecycleCheck(RecycleCheckResult Result, string Message, DateTime At);

/// <summary>
/// The Common Storage folder shown as a drive letter (plan §7.3): <c>P:</c> by default. It exists while the app runs. Explorer and programs then work on the plain NTFS folder;
/// the Recycle Bin check says whether Explorer's Delete on that drive goes to the Recycle Bin (Windows doesn't always do that for SUBST-style drives).
/// </summary>
public sealed class CommonStorageDrive : IDisposable
{
    private readonly DosDrives _dos; private readonly DriveLetterAllocator _letters;
    public char? Letter { get; private set; }
    public string? Folder { get; private set; }
    public string? Problem { get; private set; }
    public RecycleCheck Check { get; private set; } = new(RecycleCheckResult.NotRun, "Not checked yet.", DateTime.MinValue);
    public event Action? Changed;
    /// <summary>Gives the drive its own picture and name in Explorer (instead of the C: drive's, which a SUBST drive otherwise shows).</summary>
    public IDriveDecorator? Decorator { get; set; }

    public CommonStorageDrive(DosDrives dos, DriveLetterAllocator letters) { _dos = dos; _letters = letters; }

    /// <summary>Makes the drive match the setting. Safe to call whenever the setting or the folder changes.</summary>
    public void Apply(bool enabled, string folder, bool showAsDrive)
    {
        try
        {
            if (!enabled || !showAsDrive || folder.Length == 0 || !Directory.Exists(folder)) { Remove(); Problem = enabled && showAsDrive && folder.Length > 0 ? "The Common Storage folder isn't available." : null; Changed?.Invoke(); return; }
            var full = Path.GetFullPath(folder).TrimEnd('\\');
            if (Letter is { } l && string.Equals(Folder, full, StringComparison.OrdinalIgnoreCase) && _dos.IsOurs(l)) return;      // already mapped
            Remove();
            var a = _letters.Allocate(DriveKeys.CommonStorage) ?? throw new InvalidOperationException("There is no free drive letter left for Common Storage.");
            try { Decorator?.Decorate(a.Letter, CommonLabel, "common", null); } catch (Exception) { }       // before the drive appears, so Explorer reads it at once
            try { _dos.Map(a.Letter, full); }
            catch (Exception) { try { Decorator?.Undecorate(a.Letter, null); } catch (Exception) { } throw; }     // nothing stays behind for a drive that didn't appear
            Letter = a.Letter; Folder = full; Problem = null;
        }
        catch (Exception e) { Problem = e.Message; Letter = null; }
        Changed?.Invoke();
    }

    public const string CommonLabel = "Common Storage";

    private void Remove()
    {
        if (Letter is { } l)
        {
            _dos.Unmap(l);
            try { Decorator?.Undecorate(l, null); } catch (Exception) { }
        }
        Letter = null; Folder = null;
    }

    /// <summary>Creates a small temporary file on the drive, sends it to the Recycle Bin the way Explorer would, and checks the Recycle Bin gained an item.</summary>
    public RecycleCheck RunCheck(WindowsRecycler recycler)
    {
        RecycleCheck Done(RecycleCheckResult r, string m) { Check = new RecycleCheck(r, m, DateTime.Now); Changed?.Invoke(); return Check; }
        if (Letter is not { } l) return Done(RecycleCheckResult.NotRun, "Common Storage isn't shown as a drive, so there is nothing to check.");
        var file = $"{l}:\\.personal-server-check-{Guid.NewGuid():N}.tmp";
        try
        {
            File.WriteAllText(file, "Personal Server Recycle Bin check. Safe to delete.");
            var r = recycler.Try(file);
            if (r.Success) return Done(RecycleCheckResult.Passed, $"Deleting on drive {l}: goes to the Recycle Bin.");
            if (r.ItemGone) return Done(RecycleCheckResult.PermanentOnDrive, $"Windows deletes files on drive {l}: permanently instead of using the Recycle Bin. Open the folder itself ({Folder}) to get the Recycle Bin. Deletions that arrive from your other devices are still recycled properly.");
            return Done(RecycleCheckResult.Failed, r.Problem ?? "The check didn't work.");
        }
        catch (Exception e) { return Done(RecycleCheckResult.Failed, "The check couldn't run: " + e.Message); }
        finally { try { if (File.Exists(file)) File.Delete(file); } catch (Exception) { } }
    }

    public void Dispose() => Remove();
}
