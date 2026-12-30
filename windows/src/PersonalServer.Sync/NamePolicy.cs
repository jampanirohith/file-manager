namespace PersonalServer.Sync;

/// <summary>
/// What Windows can and cannot store, and what Common Storage leaves alone. Names that Windows can't hold (an Android file called "aux.txt" or "a:b")
/// are never silently renamed: the item is held back and listed in Settings with the reason (plan D8).
/// </summary>
public static class NamePolicy
{
    private static readonly HashSet<string> Reserved = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "COM\u00B9", "COM\u00B2", "COM\u00B3",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "LPT\u00B9", "LPT\u00B2", "LPT\u00B3",
    };

    private const string BadChars = "<>:\"|?*";
    public const int MaxPathNoLongPaths = 259;   // MAX_PATH - 1 (the terminating NUL takes the last slot)
    public const int MaxPathLong = 32_000;

    /// <summary>Files and folders that Windows (or Office) creates for itself. They are never scanned, sent or accepted.</summary>
    public static bool IsIgnored(string name)
    {
        if (name.Length == 0) return false;
        if (name.StartsWith("~$", StringComparison.Ordinal)) return true;                                   // Office lock files
        return name.Equals("$RECYCLE.BIN", StringComparison.OrdinalIgnoreCase)
            || name.Equals("System Volume Information", StringComparison.OrdinalIgnoreCase)
            || name.Equals("Thumbs.db", StringComparison.OrdinalIgnoreCase)
            || name.Equals("desktop.ini", StringComparison.OrdinalIgnoreCase)
            || name.Equals(CommonEngine.PartialDir, StringComparison.Ordinal);
    }

    /// <summary>
    /// Why <paramref name="path"/> (forward-slash separated, relative to the replica root) can't exist on Windows, or null when it can.
    /// <paramref name="rootLength"/> is the length of the replica folder's full path; <paramref name="longPaths"/> whether the app and system allow paths over 259 characters.
    /// </summary>
    public static string? WindowsBlocker(string path, int rootLength, bool longPaths)
    {
        foreach (var seg in path.Split('/'))
        {
            if (seg.Length > 255) return $"The name \"{Shorten(seg)}\" is longer than 255 characters, which Windows can't store.";
            foreach (var c in seg)
            {
                if (BadChars.Contains(c)) return $"\"{Shorten(seg)}\" contains \"{c}\", which Windows doesn't allow in names.";
                if (c < 32) return $"\"{Shorten(seg)}\" contains a control character, which Windows doesn't allow in names.";
            }
            if (seg[^1] == ' ' || seg[^1] == '.') return $"\"{Shorten(seg)}\" ends with a {(seg[^1] == ' ' ? "space" : "dot")}, which Windows doesn't allow.";
            var stem = seg.Contains('.') ? seg[..seg.IndexOf('.')] : seg;
            if (Reserved.Contains(stem.TrimEnd(' '))) return $"\"{Shorten(seg)}\" is a reserved device name on Windows.";
        }
        int limit = longPaths ? MaxPathLong : MaxPathNoLongPaths;
        if (rootLength + 1 + path.Length > limit) return $"The full path would be {rootLength + 1 + path.Length} characters; Windows allows {limit}.";
        return null;
    }

    private static string Shorten(string s) => s.Length <= 40 ? s : s[..37] + "...";
}
