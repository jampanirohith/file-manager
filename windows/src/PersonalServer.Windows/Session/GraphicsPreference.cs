using Microsoft.Win32;
using PersonalServer.Core.Platform;

namespace PersonalServer.Windows.Session;

#pragma warning disable CA1416

/// <summary>
/// Asks Windows to run this program on the power-saving graphics chip (see <see cref="GraphicsRules"/>). Only this program's own entry under the signed-in
/// user's key is touched, and a choice the owner already made is never changed.
/// </summary>
public static class GraphicsPreference
{
    /// <summary>Returns true when the entry now holds a power-saving choice (ours, or one the owner already had).</summary>
    public static bool EnsurePowerSaving(string exePath)
    {
        if (exePath.Length == 0) return false;
        try
        {
            using var k = Registry.CurrentUser.CreateSubKey(GraphicsRules.RegistryKey);
            var existing = k.GetValue(exePath) as string;
            var value = GraphicsRules.ValueToStore(existing);
            if (value is not null) k.SetValue(exePath, value, RegistryValueKind.String);
            return true;
        }
        catch (Exception) { return false; }
    }

    /// <summary>Takes back what <see cref="EnsurePowerSaving"/> added (the uninstaller runs this).</summary>
    public static bool Remove(string exePath)
    {
        try
        {
            using var k = Registry.CurrentUser.OpenSubKey(GraphicsRules.RegistryKey, writable: true);
            if (k?.GetValue(exePath) is not string existing || !GraphicsRules.IsOurs(existing)) return true;
            var rest = GraphicsRules.AfterRemoving(existing);
            if (rest.Length == 0) k.DeleteValue(exePath, throwOnMissingValue: false); else k.SetValue(exePath, rest, RegistryValueKind.String);
            return true;
        }
        catch (Exception) { return false; }
    }
}
