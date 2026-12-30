using System.Security.Cryptography;
using System.Text;
using PersonalServer.App.Services;
using PersonalServer.Core.Platform;
using PersonalServer.Windows.Session;

namespace PersonalServer.App;

public static class Program
{
    [STAThread]
    public static int Main(string[] args)
    {
        // Switches used by the installer. They never open a window.
        if (args.Contains("--quit")) { SingleInstance.RequestExit(); return 0; }
        if (args.Contains("--allow-firewall")) return PersonalServer.Windows.Network.Firewall.ElevatedScript(Environment.ProcessPath ?? "") ? 0 : 1;
        if (args.Contains("--remove-firewall")) return PersonalServer.Windows.Network.Firewall.ElevatedRemove(Environment.ProcessPath ?? "") ? 0 : 1;

        if (args.Contains("--set-graphics-preference")) return PersonalServer.Windows.Session.GraphicsPreference.EnsurePowerSaving(Environment.ProcessPath ?? "") ? 0 : 1;
        if (args.Contains("--remove-graphics-preference")) return PersonalServer.Windows.Session.GraphicsPreference.Remove(Environment.ProcessPath ?? "") ? 0 : 1;

        var paths = AppPaths.Resolve(args);
        Log.Init(paths.Logs);

        // One copy per user. A copy started with its own --data-dir (for testing) has its own name so it doesn't hand over to the real one.
        var custom = args.Any(a => a.StartsWith("--data-dir=", StringComparison.OrdinalIgnoreCase));
        var name = custom ? "PersonalServer.T" + Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(paths.Data.ToLowerInvariant())))[..8] : "PersonalServer";
        using var single = new SingleInstance(name);
        if (!single.IsFirst) return 0;                                     // the running copy was asked to come forward

        AppDomain.CurrentDomain.UnhandledException += (_, e) => Log.Error("Crash", e.ExceptionObject as Exception);
        TaskScheduler.UnobservedTaskException += (_, e) => { Log.Error("A background task failed", e.Exception?.GetBaseException()); e.SetObserved(); };
        Log.Info($"Starting {typeof(Program).Assembly.GetName().Version} ({(args.Contains("--minimized") ? "minimised" : "normal")}).");

        var hardware = GraphicsRules.HardwareRequested(args, Environment.GetEnvironmentVariable("PERSONALSERVER_HARDWARE_GRAPHICS"));
        return new AppController(paths, single, minimized: args.Contains("--minimized"), hardwareGraphics: hardware).Run();
    }
}
