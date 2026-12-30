using Microsoft.Win32;
using PersonalServer.Core.Drives;

namespace PersonalServer.Windows.Shell;

#pragma warning disable CA1416 // Windows only, by project target

/// <summary>The current user's registry (HKCU) as the <see cref="IShellStore"/> the drive style writes to. No administrator rights are needed for anything here.</summary>
public sealed class ExplorerShellStore : IShellStore
{
    public string? GetValue(string key, string name)
    {
        using var k = Registry.CurrentUser.OpenSubKey(key, writable: false);
        return k?.GetValue(name, null) as string;
    }

    public void SetValue(string key, string name, string value)
    {
        using var k = Registry.CurrentUser.CreateSubKey(key, writable: true);
        k.SetValue(name, value, RegistryValueKind.String);
    }

    public void DeleteValue(string key, string name)
    {
        using var k = Registry.CurrentUser.OpenSubKey(key, writable: true);
        k?.DeleteValue(name, throwOnMissingValue: false);
    }

    public void DeleteTree(string key) => Registry.CurrentUser.DeleteSubKeyTree(key, throwOnMissingSubKey: false);

    public bool KeyExists(string key)
    {
        using var k = Registry.CurrentUser.OpenSubKey(key, writable: false);
        return k is not null;
    }

    public IReadOnlyList<string> ValueNames(string key)
    {
        using var k = Registry.CurrentUser.OpenSubKey(key, writable: false);
        return k?.GetValueNames() ?? Array.Empty<string>();
    }
}

/// <summary>Asks Explorer to redraw drive pictures and names that are already on screen.</summary>
public static class ShellRefresh
{
    private const int SHCNE_ASSOCCHANGED = 0x08000000;
    private const uint SHCNF_IDLIST = 0x0000, SHCNF_FLUSHNOWAIT = 0x3000;

    public static void IconsChanged() => Native.SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST | SHCNF_FLUSHNOWAIT, IntPtr.Zero, IntPtr.Zero);
}
