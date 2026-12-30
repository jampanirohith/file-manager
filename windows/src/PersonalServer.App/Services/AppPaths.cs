namespace PersonalServer.App.Services;

/// <summary>Where everything lives. Per user, never machine-wide: <c>%LOCALAPPDATA%\PersonalServer</c> (override for testing with <c>--data-dir=…</c>).</summary>
public sealed record AppPaths(string Data, string Database, string Logs, string Staging, string DefaultCommonStorage, string ExePath)
{
    public static AppPaths Resolve(string[] args)
    {
        var over = args.FirstOrDefault(a => a.StartsWith("--data-dir=", StringComparison.OrdinalIgnoreCase))?["--data-dir=".Length..].Trim('"');
        var data = over is { Length: > 0 } ? Path.GetFullPath(over) : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PersonalServer");
        Directory.CreateDirectory(data);
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        return new AppPaths(data, Path.Combine(data, "personalserver.db"), Path.Combine(data, "logs"), Path.Combine(data, "staging"),
            Path.Combine(home, "Personal Server", "Common Storage"), Environment.ProcessPath ?? "");
    }
}
