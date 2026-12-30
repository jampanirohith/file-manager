using System.ComponentModel;
using System.Text;

namespace PersonalServer.Windows.Volumes;

#pragma warning disable CA1416

/// <summary>
/// Shows a folder as a drive letter the way <c>SUBST</c> does (<c>DefineDosDevice</c>), used for the Common Storage drive. The mapping belongs to the signed-in session, is gone when
/// the app exits or Windows restarts, and isn't seen by programs run "as administrator". Only mappings made by this class are ever removed.
/// </summary>
public sealed class DosDrives : IDisposable
{
    private readonly Dictionary<char, string> _mine = new();
    private static string Name(char letter) => char.ToUpperInvariant(letter) + ":";

    public IReadOnlyDictionary<char, string> Mapped => _mine;
    public bool IsOurs(char letter) => _mine.ContainsKey(char.ToUpperInvariant(letter));

    /// <summary>Maps <paramref name="letter"/> to <paramref name="folder"/>. Refuses a letter that is already in use.</summary>
    public void Map(char letter, string folder)
    {
        letter = char.ToUpperInvariant(letter);
        if (letter is < 'D' or > 'Z') throw new ArgumentException("Drive letters A to C are never used", nameof(letter));
        var full = Path.GetFullPath(folder).TrimEnd('\\');
        if (!Directory.Exists(full)) throw new DirectoryNotFoundException("The folder isn't there: " + full);
        if (QueryTarget(letter) is not null && !_mine.ContainsKey(letter)) throw new InvalidOperationException($"{Name(letter)} is already in use");
        if (_mine.ContainsKey(letter)) Unmap(letter);
        if (!Native.DefineDosDevice(Native.DDD_RAW_TARGET_PATH, Name(letter), @"\??\" + full))
            throw new Win32Exception(System.Runtime.InteropServices.Marshal.GetLastWin32Error(), $"Windows couldn't create drive {Name(letter)}");
        _mine[letter] = full;
    }

    public void Unmap(char letter)
    {
        letter = char.ToUpperInvariant(letter);
        if (!_mine.TryGetValue(letter, out var target)) return;
        Native.DefineDosDevice(Native.DDD_RAW_TARGET_PATH | Native.DDD_REMOVE_DEFINITION | Native.DDD_EXACT_MATCH_ON_REMOVE, Name(letter), @"\??\" + target);
        _mine.Remove(letter);
    }

    public static string? QueryTarget(char letter)
    {
        var sb = new StringBuilder(1024);
        return Native.QueryDosDevice(Name(letter), sb, (uint)sb.Capacity) > 0 ? sb.ToString().Split('\0')[0] : null;
    }

    public void Dispose() { foreach (var l in _mine.Keys.ToList()) Unmap(l); }
}
