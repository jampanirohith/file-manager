using System.Text;
using PersonalServer.Core.Hub;

namespace PersonalServer.Core.Platform;

// Every decision the Windows layer makes lives here as a pure function of facts, so it can be tested on any machine. The Windows layer only gathers the facts.

/// <summary>What Windows says about the place a file is about to be recycled from.</summary>
public sealed record RecycleFacts(
    bool IsFixedVolume, bool IsNtfsOrRefs, bool BinBypassedForVolume, bool PolicyNoRecycle,
    long? BinCapacityBytes, long VolumeTotalBytes, long ItemBytes, string DriveName);

public static class RecycleRules
{
    /// <summary>When the Recycle Bin is not certain to take the item, a sentence saying why. Null when it is. Personal Server never deletes permanently: it refuses instead.</summary>
    public static string? Problem(RecycleFacts f)
    {
        if (!f.IsFixedVolume) return $"Drive {f.DriveName} has no Recycle Bin (removable and network drives delete permanently), so Personal Server won't remove files there.";
        if (!f.IsNtfsOrRefs) return $"Drive {f.DriveName} isn't an NTFS or ReFS drive, so its Recycle Bin can't be relied on.";
        if (f.PolicyNoRecycle) return "A Windows policy on this PC removes files without using the Recycle Bin.";
        if (f.BinBypassedForVolume) return $"Drive {f.DriveName} is set to \"Don't move files to the Recycle Bin. Remove files immediately when deleted.\" Turn that off in the Recycle Bin's Properties.";
        long limit = f.BinCapacityBytes is { } c && c > 0 ? c : f.VolumeTotalBytes / 20;       // unset: assume a conservative 5 % of the drive
        if (f.ItemBytes > limit) return $"This item ({Size(f.ItemBytes)}) is larger than the Recycle Bin allows on drive {f.DriveName} ({Size(limit)}), so Windows would delete it permanently. Raise the Recycle Bin's maximum size to let it through.";
        return null;
    }

    public static string Size(long b) => b >= 1L << 30 ? $"{b / (double)(1L << 30):0.#} GB" : b >= 1L << 20 ? $"{b / (double)(1L << 20):0.#} MB" : $"{Math.Max(b, 0) / 1024.0:0.#} KB";
}

public sealed record DriveFacts(string Root, string Type, bool Ready, string? Label, string? VolumeGuid, bool IsSubst, bool IsOurs, string Format = "NTFS");

public static class VolumeRules
{
    /// <summary>The drives this PC can offer to a phone: fixed and removable drives that are ready, that aren't network shares, optical drives, SUBST drives or this app's own drives.</summary>
    public static IReadOnlyList<VolumeInfo> Offerable(IEnumerable<DriveFacts> drives)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal); var result = new List<VolumeInfo>();
        foreach (var d in drives.OrderBy(d => d.Root, StringComparer.OrdinalIgnoreCase))
        {
            if (d.Type is not ("Fixed" or "Removable") || !d.Ready || d.IsSubst || d.IsOurs || d.Root.Length < 2) continue;
            var key = KeyFor(d);
            if (!seen.Add(key)) continue;                                     // the same volume mounted twice
            char letter = char.ToUpperInvariant(d.Root[0]);
            var kind = d.Type == "Removable" ? "Removable Disk" : "Local Disk";
            var label = string.IsNullOrWhiteSpace(d.Label) ? kind : d.Label!.Trim();
            result.Add(new VolumeInfo(key, $"{label} ({letter}:)", d.Root.TrimEnd('\\') + "\\"));
        }
        return result;
    }

    /// <summary>The same volume keeps the same key whatever letter Windows gives it: "v" and the first 8 hex digits of the volume GUID.</summary>
    public static string KeyFor(DriveFacts d)
    {
        var g = d.VolumeGuid ?? "";
        int open = g.IndexOf('{'); 
        if (open >= 0 && g.Length >= open + 9)
        {
            var hex = new string(g.Substring(open + 1, 8).Where(Uri.IsHexDigit).ToArray()).ToLowerInvariant();
            if (hex.Length == 8) return "v" + hex;
        }
        return "l" + char.ToLowerInvariant(d.Root[0]);                       // no GUID known: the letter, which is stable enough for a fixed drive
    }
}

/// <summary>
/// What this PC offers to other devices: the signed-in user's own folder (Documents, Pictures, Downloads, Desktop and the rest of <c>C:\Users\name</c>), not the whole
/// system drive. Other drives (a second disk, a USB drive) are listed too but start switched off. The Windows folder, Program Files and other users' folders are never reachable.
/// </summary>
public static class UserFolderRules
{
    /// <summary>The key of the user folder as a storage: "u" and 8 hex digits taken from its path, so it stays the same from one run to the next.</summary>
    public static string KeyFor(string profile)
    {
        var bytes = System.Security.Cryptography.SHA256.HashData(Encoding.UTF8.GetBytes(profile.TrimEnd('\\', '/').ToLowerInvariant()));
        return "u" + Convert.ToHexString(bytes, 0, 4).ToLowerInvariant();
    }

    /// <summary>"komal" becomes "Komal"; a domain prefix ("PC\\komal") is dropped. Never empty.</summary>
    public static string LabelFor(string userName)
    {
        var n = userName.Contains('\\') ? userName[(userName.LastIndexOf('\\') + 1)..] : userName;
        n = n.Trim();
        if (n.Length == 0) return "User folder";
        return char.ToUpperInvariant(n[0]) + n[1..];
    }

    /// <summary>Folders and files at the top of a profile that hold sign-ins, keys and settings of programs. They are never listed, read or changed, even by a device the owner trusts.</summary>
    private static readonly HashSet<string> Private = new(StringComparer.OrdinalIgnoreCase)
    {
        "AppData", "Application Data", "Local Settings", ".ssh", ".aws", ".azure", ".gnupg", ".kube", ".docker", ".config", ".gcloud", ".npmrc", ".netrc", ".pypirc", ".git-credentials", ".gitconfig",
        "NetHood", "PrintHood", "Recent", "SendTo", "Start Menu", "Templates", "Cookies", "IntelGraphicsProfiles",
    };

    /// <summary>True when <paramref name="fullPath"/> is, or is inside, one of the private items at the top of <paramref name="profile"/>.</summary>
    public static bool IsPrivate(string profile, string fullPath)
    {
        var root = profile.Replace('/', '\\').TrimEnd('\\'); var p = fullPath.Replace('/', '\\');
        if (root.Length == 0 || !p.StartsWith(root + "\\", StringComparison.OrdinalIgnoreCase)) return false;
        var first = p[(root.Length + 1)..].Split('\\', 2)[0];
        return Private.Contains(first) || first.StartsWith("NTUSER.", StringComparison.OrdinalIgnoreCase) || first.StartsWith("ntuser.", StringComparison.OrdinalIgnoreCase)
            || first.StartsWith("UsrClass.", StringComparison.OrdinalIgnoreCase);
    }

    /// <summary>The storages to offer: the user folder first, then every other offerable drive except the one Windows is on and the one that holds the user folder.</summary>
    public static IReadOnlyList<VolumeInfo> Places(IEnumerable<DriveFacts> drives, string profile, string userName, string systemRoot, Func<string, bool>? profileExists = null)
    {
        var result = new List<VolumeInfo>();
        profile = profile.TrimEnd('\\', '/');
        bool there = profile.Length > 0 && (profileExists?.Invoke(profile) ?? Directory.Exists(profile));
        if (there) result.Add(new VolumeInfo(KeyFor(profile), LabelFor(userName), profile + "\\"));
        string Letter(string root) => root.Length > 0 ? root[..1].ToUpperInvariant() : "";
        var skip = new HashSet<string> { Letter(systemRoot) };
        if (there) skip.Add(Letter(profile));
        foreach (var v in VolumeRules.Offerable(drives)) if (!skip.Contains(Letter(v.Root))) result.Add(v);
        return result;
    }
}

public static class Exclusions
{
    /// <summary>True when <paramref name="path"/> is one of <paramref name="roots"/> or inside it (case-insensitive, either slash). The app's own data is never offered to other devices.</summary>
    public static bool IsInside(string path, IEnumerable<string> roots)
    {
        var p = Normal(path);
        foreach (var r in roots)
        {
            var n = Normal(r);
            if (n.Length == 0) continue;
            if (p.Equals(n, StringComparison.OrdinalIgnoreCase) || p.StartsWith(n + "\\", StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    private static string Normal(string s) => s.Replace('/', '\\').TrimEnd('\\');
}

public sealed record FirewallRule(string Name, string Program, string Protocol);

/// <summary>The inbound rules Personal Server needs: its own program only (never a fixed port), Private and Domain networks only, the local subnet only.</summary>
public static class FirewallRules
{
    public const string RuleName = "Personal Server";
    public const string Profiles = "private,domain";

    public static IReadOnlyList<FirewallRule> For(string exePath)
    {
        if (exePath.Length == 0 || exePath.Any(c => c is '"' or '\r' or '\n' or '\0' or '%' or '^' or '&' or '|' or '<' or '>')) throw new ArgumentException("The program path can't be used in a firewall rule", nameof(exePath));
        return new[] { new FirewallRule(RuleName + " (TCP)", exePath, "TCP"), new FirewallRule(RuleName + " (UDP)", exePath, "UDP") };
    }

    /// <summary>A script the installer or a one-time elevated prompt runs. Idempotent: older rules for the same program are removed first.</summary>
    public static string Script(string exePath)
    {
        var sb = new StringBuilder();
        foreach (var r in For(exePath))
        {
            sb.AppendLine($"netsh advfirewall firewall delete rule name=\"{r.Name}\" program=\"{r.Program}\" >nul 2>&1");
            sb.AppendLine($"netsh advfirewall firewall add rule name=\"{r.Name}\" dir=in action=allow program=\"{r.Program}\" enable=yes profile={Profiles} protocol={r.Protocol} remoteip=localsubnet");
        }
        return sb.ToString();
    }

    /// <summary>The uninstaller's script: removes only the rules this app added (by name and program).</summary>
    public static string RemoveScript(string exePath)
    {
        var sb = new StringBuilder();
        foreach (var r in For(exePath)) sb.AppendLine($"netsh advfirewall firewall delete rule name=\"{r.Name}\" program=\"{r.Program}\" >nul 2>&1");
        return sb.ToString();
    }
}

/// <summary>
/// How the app stays out of the way of the graphics card. On a laptop with two graphics chips (Intel/AMD for the screen, NVIDIA for games) a program that
/// wakes the NVIDIA chip can make the NVIDIA driver refuse to change display modes ("applications preventing display mode change"). Two things keep us off it:
/// the app draws with the processor (so it makes no Direct3D device at all), and Windows is asked to run it on the power-saving chip (the same setting as
/// Settings → System → Display → Graphics → Personal Server → Power saving). We never overwrite a choice the owner already made there.
/// </summary>
public static class GraphicsRules
{
    public const string RegistryKey = @"Software\Microsoft\DirectX\UserGpuPreferences";
    public const string PowerSavingToken = "GpuPreference=1;";

    /// <summary>True when the owner asked for hardware drawing (a shortcut with --hardware-graphics, or PERSONALSERVER_HARDWARE_GRAPHICS=1).</summary>
    public static bool HardwareRequested(IEnumerable<string> args, string? environmentValue)
        => args.Any(a => string.Equals(a, "--hardware-graphics", StringComparison.OrdinalIgnoreCase)) || environmentValue == "1";

    /// <summary>The value to store, or null when nothing should change (the owner already has a GPU choice for this program, or ours is already there).</summary>
    public static string? ValueToStore(string? existing)
    {
        existing = existing?.Trim() ?? "";
        if (existing.Length == 0) return PowerSavingToken;
        if (existing.Contains("GpuPreference=", StringComparison.OrdinalIgnoreCase)) return null;           // the owner's own choice (or ours): leave it
        return (existing.EndsWith(';') ? existing : existing + ";") + PowerSavingToken;                      // other Windows graphics options are kept
    }

    /// <summary>What remains after taking back only what we added; empty means the whole value can go. A value we didn't write is returned unchanged.</summary>
    public static string AfterRemoving(string? existing)
    {
        existing = existing?.Trim() ?? "";
        if (existing.Equals(PowerSavingToken, StringComparison.OrdinalIgnoreCase)) return "";
        if (existing.EndsWith(PowerSavingToken, StringComparison.OrdinalIgnoreCase) && existing.Length > PowerSavingToken.Length)
        {
            var rest = existing[..^PowerSavingToken.Length];
            if (rest.Length > 0 && !rest.Contains("GpuPreference=", StringComparison.OrdinalIgnoreCase)) return rest;
        }
        return existing;
    }

    /// <summary>True when the stored value is exactly or partly ours, i.e. <see cref="AfterRemoving"/> would change it.</summary>
    public static bool IsOurs(string? existing) => !string.Equals(AfterRemoving(existing), existing?.Trim() ?? "", StringComparison.Ordinal);
}
