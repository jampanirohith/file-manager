using System.Text;

namespace PersonalServer.Core.Drives;

/// <summary>
/// Android allows names Windows can't hold (<c>a:b</c>, <c>what?.txt</c>, <c>name.</c>, <c>aux</c>). On a remote drive they are shown with the same private-use
/// look-alike characters Windows itself uses for such names (U+F0xx, "Services for Macintosh" mapping), reversible and never silently renamed on the device.
/// Names that differ only by case on the device (Android is case-sensitive) are told apart with " (2)" so Explorer can show both.
/// </summary>
public static class NameMap
{
    private const char Base = '\uF000';
    private const char ReservedMark = '\uF02F';       // appended to the stem of a reserved device name: "aux.txt" shows as "aux\uF02F.txt"

    private static readonly HashSet<string> Reserved = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "COM\u00B9", "COM\u00B2", "COM\u00B3", "LPT\u00B9", "LPT\u00B2", "LPT\u00B3",
    };

    private static char? Look(char c) => c switch
    {
        '"' => '\uF020', '*' => '\uF021', ':' => '\uF022', '<' => '\uF023', '>' => '\uF024', '?' => '\uF025', '\\' => '\uF026', '|' => '\uF027',
        _ => c < 32 ? (char)(Base + c) : null,
    };

    /// <summary>The name Windows shows for a name on the device.</summary>
    public static string ToWindows(string name)
    {
        if (name.Length == 0) return name;
        var sb = new StringBuilder(name.Length + 2);
        foreach (var c in name) sb.Append(Look(c) ?? c);
        // a name Windows would strip: trailing space or dot
        int last = sb.Length - 1;
        if (sb[last] == ' ') sb[last] = '\uF028'; else if (sb[last] == '.' && name != "." && name != "..") sb[last] = '\uF029';
        var s = sb.ToString();
        int dot = s.IndexOf('.');
        var stem = (dot < 0 ? s : s[..dot]).TrimEnd(' ');
        if (Reserved.Contains(stem)) s = s.Insert(stem.Length, ReservedMark.ToString());
        return s;
    }

    /// <summary>
    /// The folder name for a whole drive of the other device ("Local Disk (C:)" from a Windows PC, "SD card" from a phone). Its colon is simply left out, because a name that is
    /// only ever picked from the list (never typed) reads better without a look-alike character.
    /// </summary>
    public static string ToStorageFolder(string label) => ToWindows(label.Replace(":", "").Trim());

    /// <summary>The name on the device for a name typed or copied in Windows.</summary>
    public static string FromWindows(string name)
    {
        if (name.Length == 0) return name;
        var sb = new StringBuilder(name.Length);
        foreach (var c in name)
        {
            if (c == ReservedMark) continue;
            if (c >= '\uF020' && c <= '\uF027') sb.Append(c switch { '\uF020' => '"', '\uF021' => '*', '\uF022' => ':', '\uF023' => '<', '\uF024' => '>', '\uF025' => '?', '\uF026' => '\\', _ => '|' });
            else if (c == '\uF028') sb.Append(' ');
            else if (c == '\uF029') sb.Append('.');
            else if (c >= '\uF001' && c <= '\uF01F') sb.Append((char)(c - Base));
            else sb.Append(c);
        }
        return sb.ToString();
    }

    /// <summary>Windows names for a whole listing: stable, unique ignoring case. The first of two names that clash (in ordinal order) keeps its name.</summary>
    public static IReadOnlyList<(T Item, string Name)> Unique<T>(IEnumerable<T> items, Func<T, string> nameOf, Func<string, string>? map = null)
    {
        map ??= ToWindows;
        var ordered = items.Select(i => (Item: i, Name: map(nameOf(i)))).OrderBy(x => nameOf(x.Item), StringComparer.Ordinal).ToList();
        var used = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var result = new List<(T, string)>(ordered.Count);
        foreach (var (item, name) in ordered)
        {
            var n = name; int k = 2;
            while (!used.Add(n))
            {
                int dot = name.LastIndexOf('.');
                n = dot > 0 ? $"{name[..dot]} ({k}){name[dot..]}" : $"{name} ({k})";
                k++;
            }
            result.Add((item, n));
        }
        return result;
    }
}
