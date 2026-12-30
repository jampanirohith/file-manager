using System.Text;
using PersonalServer.Core.Hub;
using PersonalServer.Core.Platform;

namespace PersonalServer.Windows.Volumes;

#pragma warning disable CA1416

/// <summary>The drives of this PC that can be offered to other devices. The facts come from Windows; which ones qualify is <see cref="VolumeRules"/> (tested).</summary>
public sealed class WindowsVolumes : IVolumeSource
{
    private readonly Func<char, bool> _isOurs; private readonly string _profile, _userName, _systemRoot;
    public WindowsVolumes(Func<char, bool> isOurs, string? profile = null, string? userName = null, string? systemRoot = null)
    {
        _isOurs = isOurs;
        _profile = profile ?? Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        _userName = userName ?? Environment.UserName;
        _systemRoot = systemRoot ?? Path.GetPathRoot(Environment.GetFolderPath(Environment.SpecialFolder.Windows)) ?? "C:\\";
    }

    /// <summary>The folder of the signed-in user whose files paired devices may open (not the whole system drive).</summary>
    public string UserFolder => _profile;

    /// <summary>The user's folder first, then any other drive (a second disk, a USB drive) except the one Windows is on. See <see cref="UserFolderRules"/>.</summary>
    public IReadOnlyList<VolumeInfo> Volumes() => UserFolderRules.Places(Facts(), _profile, _userName, _systemRoot);

    /// <summary>True for the parts of the user folder that hold sign-ins and settings of programs, which are never shared.</summary>
    public bool IsPrivate(string fullPath) => UserFolderRules.IsPrivate(_profile, fullPath);

    public IEnumerable<DriveFacts> Facts()
    {
        foreach (var d in DriveInfo.GetDrives())
        {
            string type = d.DriveType.ToString();
            bool ready = false; string? label = null; string fs = ""; string? g = null;
            // Only local disks are ever offered. Asking a disconnected network drive or a CD drive whether it is ready can take many seconds, so they are not asked.
            if (d.DriveType is DriveType.Fixed or DriveType.Removable)
            {
                try { ready = d.IsReady; if (ready) { label = d.VolumeLabel; fs = d.DriveFormat; } } catch (Exception) { }        // a BitLocker-locked drive isn't ready
                var guid = new StringBuilder(64);
                g = Native.GetVolumeNameForVolumeMountPoint(d.Name, guid, (uint)guid.Capacity) ? guid.ToString() : null;
            }
            yield return new DriveFacts(d.Name, type, ready, label, g, IsSubst(d.Name), _isOurs(char.ToUpperInvariant(d.Name[0])), fs);
        }
    }

    /// <summary>A drive made with SUBST (or by this app) resolves to "\??\C:\folder" rather than to a device.</summary>
    internal static bool IsSubst(string root)
    {
        var sb = new StringBuilder(1024);
        var n = Native.QueryDosDevice(root.TrimEnd('\\'), sb, (uint)sb.Capacity);
        return n > 0 && sb.ToString().StartsWith(@"\??\", StringComparison.Ordinal);
    }

    /// <summary>Every drive letter Windows is using now (including network drives that are disconnected), for the letter allocator.</summary>
    public static IReadOnlySet<char> LettersInUse()
    {
        var mask = Native.GetLogicalDrives(); var set = new HashSet<char>();
        for (int i = 0; i < 26; i++) if ((mask & (1u << i)) != 0) set.Add((char)('A' + i));
        return set;
    }
}
