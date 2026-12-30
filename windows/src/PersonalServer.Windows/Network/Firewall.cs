using PersonalServer.Core.Platform;

namespace PersonalServer.Windows.Network;

#pragma warning disable CA1416

/// <summary>Reads and adds the Windows Firewall rules (<see cref="FirewallRules"/>) through the firewall's COM interface, which doesn't depend on the Windows display language.</summary>
public static class Firewall
{
    private const int Inbound = 1, Allow = 1, ProfilePrivate = 2, ProfileDomain = 1;

    /// <summary>True when an enabled inbound allow rule for this program exists for TCP and UDP and covers private networks.</summary>
    public static bool IsOpen(string exePath)
    {
        try
        {
            var t = Type.GetTypeFromProgID("HNetCfg.FwPolicy2"); if (t is null) return false;
            dynamic policy = Activator.CreateInstance(t)!;
            bool tcp = false, udp = false;
            foreach (dynamic rule in policy.Rules)
            {
                try
                {
                    string? app = rule.ApplicationName;
                    if (app is null || !string.Equals(Path.GetFullPath(app), Path.GetFullPath(exePath), StringComparison.OrdinalIgnoreCase)) continue;
                    if (!(bool)rule.Enabled || (int)rule.Direction != Inbound || (int)rule.Action != Allow) continue;
                    if (((int)rule.Profiles & ProfilePrivate) == 0) continue;
                    int proto = (int)rule.Protocol;
                    if (proto == 6) tcp = true; else if (proto == 17) udp = true; else if (proto == 256) { tcp = true; udp = true; }
                }
                catch (Exception) { }
            }
            return tcp && udp;
        }
        catch (Exception) { return false; }
    }

    /// <summary>Adds the rules. Needs administrator rights; the caller runs it elevated (see <see cref="ElevatedScript"/>) and re-checks <see cref="IsOpen"/>.</summary>
    public static void Add(string exePath)
    {
        var t = Type.GetTypeFromProgID("HNetCfg.FwPolicy2") ?? throw new InvalidOperationException("The Windows Firewall isn't available");
        dynamic policy = Activator.CreateInstance(t)!;
        var ruleType = Type.GetTypeFromProgID("HNetCfg.FWRule")!;
        foreach (var r in FirewallRules.For(exePath))
        {
            dynamic rule = Activator.CreateInstance(ruleType)!;
            rule.Name = r.Name; rule.Description = "Lets your other devices connect to Personal Server on this network.";
            rule.ApplicationName = r.Program; rule.Protocol = r.Protocol == "TCP" ? 6 : 17;
            rule.Direction = Inbound; rule.Action = Allow; rule.Enabled = true;
            rule.Profiles = ProfilePrivate | ProfileDomain; rule.RemoteAddresses = "LocalSubnet";
            policy.Rules.Add(rule);
        }
    }

    /// <summary>Runs the same rules as a script in an elevated command prompt (one Windows "Do you want to allow…" prompt). Returns false if the owner declined.</summary>
    public static bool ElevatedScript(string exePath) => RunElevated(FirewallRules.Script(exePath));

    /// <summary>The uninstaller's counterpart: removes this program's rules (one permission prompt).</summary>
    public static bool ElevatedRemove(string exePath) => RunElevated(FirewallRules.RemoveScript(exePath));

    private static bool RunElevated(string script)
    {
        var file = Path.Combine(Path.GetTempPath(), "personal-server-firewall-" + Guid.NewGuid().ToString("N")[..8] + ".cmd");
        File.WriteAllText(file, "@echo off\r\n" + script.Replace("\n", "\r\n") + "exit /b 0\r\n");
        try
        {
            var p = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("cmd.exe", $"/c \"{file}\"") { Verb = "runas", UseShellExecute = true, WindowStyle = System.Diagnostics.ProcessWindowStyle.Hidden });
            p?.WaitForExit(30_000);
            return true;
        }
        catch (System.ComponentModel.Win32Exception) { return false; }           // "No" on the prompt
        finally { try { File.Delete(file); } catch (Exception) { } }
    }
}
