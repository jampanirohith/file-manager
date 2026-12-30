namespace PersonalServer.Core.Drives;

/// <summary>What File Explorer shows for a drive besides its files: a name and a picture. Set up before the drive appears and taken away when it goes.</summary>
public interface IDriveDecorator
{
    /// <summary>Tells Explorer what to show for drive <paramref name="letter"/>: <paramref name="label"/> and the picture for <paramref name="kind"/> (phone, tablet, laptop, desktop or common).
    /// <paramref name="share"/> is the name the drive is registered under when it is a network-style drive (see <see cref="DriveNames"/>), otherwise null.</summary>
    void Decorate(char letter, string label, string kind, string? share);
    /// <summary>Takes back everything <see cref="Decorate"/> set for that drive.</summary>
    void Undecorate(char letter, string? share);
}

/// <summary>The names a network-style drive is registered under. Explorer shows them as <c>share (\\server) (R:)</c>, and drops the line with the free space when that is too long for the tile.</summary>
public static class DriveNames
{
    /// <summary>The server part. Short on purpose: <c>realme narzo 20 (\\psrv) (R:)</c> fits on one line of an Explorer tile, <c>... (\\personal-server) (R:)</c> does not.</summary>
    public const string Server = "psrv";
    public const int MaxShare = 20;

    /// <summary>The share part for a device called <paramref name="label"/>: no characters Windows refuses in a share name, no longer than <see cref="MaxShare"/> (cut at a word when it can be).</summary>
    public static string Share(string label)
    {
        var bad = new HashSet<char>("\\/:*?\"<>|");
        var chars = (label ?? "").Select(c => char.IsControl(c) || bad.Contains(c) ? '-' : c).ToArray();
        var name = string.Join(' ', new string(chars).Split(' ', StringSplitOptions.RemoveEmptyEntries)).Trim('.', ' ');
        if (name.Length > MaxShare)
        {
            var cut = name[..MaxShare];
            int space = cut.LastIndexOf(' ');
            name = (space >= MaxShare - 8 ? cut[..space] : cut).TrimEnd('.', ' ', '-');
        }
        return name.Length == 0 ? "Device" : name;
    }

    /// <summary>The prefix WinFsp registers: <c>\psrv\share</c> (one leading backslash, WinFsp's own notation for \\psrv\share).</summary>
    public static string Prefix(string label) => "\\" + Server + "\\" + Share(label);
}

/// <summary>Where the pictures come from: the path of an .ico file for a kind, or null when there is none.</summary>
public interface IDriveIcons { string? PathFor(string kind); }

/// <summary>The few registry-like operations the drive style needs. Keys are relative to the current user's hive. Windows uses the registry; tests use memory.</summary>
public interface IShellStore
{
    string? GetValue(string key, string name);
    void SetValue(string key, string name, string value);
    void DeleteValue(string key, string name);
    void DeleteTree(string key);
    bool KeyExists(string key);
    IReadOnlyList<string> ValueNames(string key);
}

/// <summary>
/// Gives each device's drive its own picture (phone, tablet, laptop, desktop) and name in File Explorer, using the current user's settings only (no administrator rights).
/// It is careful to leave alone anything the user set up themselves: a picture they chose for a drive letter, or a name they gave a drive with Rename in Explorer.
/// Everything it writes is recorded, so it can be taken away again (when the drive goes, when the program ends and, after a crash, when it starts).
/// </summary>
public sealed class DriveStyle : IDriveDecorator
{
    public const string DrivesKey = @"Software\Classes\Applications\Explorer.exe\Drives";
    public const string MountPointsKey = @"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2";
    public const string OwnLetters = @"Software\PersonalServer\ExplorerStyle\Letters";
    public const string OwnLabels = @"Software\PersonalServer\ExplorerStyle\Labels";
    public const string LabelValue = "_LabelFromReg";

    private readonly IShellStore _store; private readonly IDriveIcons _icons; private readonly Action? _refresh; private readonly object _gate = new();

    /// <param name="refresh">Asks Explorer to redraw pictures that are already on screen (only needed when a picture changes while its drive is shown).</param>
    public DriveStyle(IShellStore store, IDriveIcons icons, Action? refresh = null) { _store = store; _icons = icons; _refresh = refresh; }

    private static string MountPointName(char letter, string? share) => share is null ? char.ToUpperInvariant(letter).ToString() : "##" + DriveNames.Server + "#" + share;

    public void Decorate(char letter, string label, string kind, string? share)
    {
        char L = char.ToUpperInvariant(letter);
        bool redraw = false;
        lock (_gate)
        {
            // the picture (and the name Explorer uses for a drive that has none)
            var drive = DrivesKey + "\\" + L;
            bool ours = _store.GetValue(OwnLetters, L.ToString()) is not null;
            if (_icons.PathFor(kind) is { Length: > 0 } icon && (ours || !_store.KeyExists(drive)))      // never replace a picture the user chose for that letter
            {
                var wanted = "\"" + icon + "\"";
                var before = _store.GetValue(drive + @"\DefaultIcon", "");
                if (before != wanted) { _store.SetValue(drive + @"\DefaultIcon", "", wanted); redraw = ours; }
                _store.SetValue(drive + @"\DefaultLabel", "", label);
                _store.SetValue(OwnLetters, L.ToString(), kind);
            }
            // the name, for network-style drives and for a folder shown as a drive
            var mp = MountPointName(L, share); var mpKey = MountPointsKey + "\\" + mp;
            var existing = _store.GetValue(mpKey, LabelValue); var written = _store.GetValue(OwnLabels, mp);
            if (existing is null || existing == written)                                                    // never replace a name the user gave the drive
            {
                if (existing != label) { _store.SetValue(mpKey, LabelValue, label); redraw |= existing is not null; }
                _store.SetValue(OwnLabels, mp, label);
            }
        }
        if (redraw) { try { _refresh?.Invoke(); } catch (Exception) { } }
    }

    public void Undecorate(char letter, string? share)
    {
        char L = char.ToUpperInvariant(letter);
        lock (_gate) { RemoveLetter(L); RemoveLabel(MountPointName(L, share)); }
    }

    private void RemoveLetter(char L)
    {
        if (_store.GetValue(OwnLetters, L.ToString()) is null) return;
        _store.DeleteTree(DrivesKey + "\\" + L);
        _store.DeleteValue(OwnLetters, L.ToString());
    }

    private void RemoveLabel(string mp)
    {
        var written = _store.GetValue(OwnLabels, mp);
        if (written is null) return;
        var key = MountPointsKey + "\\" + mp;
        if (_store.GetValue(key, LabelValue) == written) _store.DeleteValue(key, LabelValue);        // only our own; a name the user typed since is theirs
        _store.DeleteValue(OwnLabels, mp);
    }

    /// <summary>Removes everything an earlier run left behind (nothing is mounted when the program starts).</summary>
    public void Reset()
    {
        lock (_gate)
        {
            foreach (var l in _store.ValueNames(OwnLetters).ToList()) if (l.Length == 1) RemoveLetter(char.ToUpperInvariant(l[0]));
            foreach (var mp in _store.ValueNames(OwnLabels).ToList()) RemoveLabel(mp);
        }
    }
}
