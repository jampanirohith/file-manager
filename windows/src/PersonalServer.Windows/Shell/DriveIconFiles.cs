using System.Reflection;
using PersonalServer.Core.Drives;

namespace PersonalServer.Windows.Shell;

/// <summary>
/// The .ico files Explorer shows for the drives. Windows reads a drive's picture from a file path, so the pictures built into the program are written to a folder
/// of its own (<c>%LOCALAPPDATA%\PersonalServer\icons</c>) the first time they are needed, and again when a newer program has different ones.
/// </summary>
public sealed class DriveIconFiles : IDriveIcons
{
    public static readonly string[] Kinds = { "phone", "tablet", "laptop", "desktop", "common" };
    private const string ResourcePrefix = "PersonalServer.DriveIcons.drive-";

    private readonly string _dir; private readonly Assembly _assembly; private readonly object _gate = new();
    private readonly Dictionary<string, string?> _paths = new(StringComparer.OrdinalIgnoreCase);

    public DriveIconFiles(string folder) : this(folder, typeof(DriveIconFiles).Assembly) { }
    public DriveIconFiles(string folder, Assembly assembly) { _dir = folder; _assembly = assembly; }

    public string? PathFor(string kind)
    {
        lock (_gate)
        {
            if (_paths.TryGetValue(kind, out var known) && (known is null || File.Exists(known))) return known;
            return _paths[kind] = Extract(kind);
        }
    }

    private string? Extract(string kind)
    {
        if (Array.IndexOf(Kinds, kind.ToLowerInvariant()) < 0) return null;
        try
        {
            using var s = _assembly.GetManifestResourceStream(ResourcePrefix + kind.ToLowerInvariant() + ".ico");
            if (s is null) return null;
            Directory.CreateDirectory(_dir);
            var path = Path.Combine(_dir, "drive-" + kind.ToLowerInvariant() + ".ico");
            if (File.Exists(path) && new FileInfo(path).Length == s.Length) return path;
            var tmp = path + "." + Environment.ProcessId + ".tmp";
            using (var f = File.Create(tmp)) s.CopyTo(f);
            File.Move(tmp, path, overwrite: true);
            return path;
        }
        catch (Exception) { return null; }       // no picture is better than no drive
    }
}
