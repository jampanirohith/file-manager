using Microsoft.Win32;

namespace PersonalServer.Windows.Session;

#pragma warning disable CA1416

/// <summary>Start with Windows (the signed-in user's Run key, no service, no scheduled task), one running copy, long-path support check.</summary>
public static class Startup
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run", ValueName = "PersonalServer";

    public static bool IsEnabled() { using var k = Registry.CurrentUser.OpenSubKey(RunKey); return k?.GetValue(ValueName) is string s && s.Length > 0; }

    public static void Set(bool enabled, string exePath, bool minimized = true)
    {
        using var k = Registry.CurrentUser.CreateSubKey(RunKey);
        if (enabled) k.SetValue(ValueName, $"\"{exePath}\"" + (minimized ? " --minimized" : ""));
        else k.DeleteValue(ValueName, throwOnMissingValue: false);
    }

    /// <summary>Whether Windows lets programs use paths longer than 260 characters (the owner can turn this on; we never change it).</summary>
    public static bool LongPathsEnabled()
    {
        try { using var k = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Control\FileSystem"); return k?.GetValue("LongPathsEnabled") is int v && v == 1; }
        catch (Exception) { return false; }
    }
}

/// <summary>Only one Personal Server runs per user; starting it again brings the first one forward. The installer uses the second signal to ask it to quit before an update.</summary>
public sealed class SingleInstance : IDisposable
{
    private readonly Mutex _mutex; private readonly EventWaitHandle _show, _quit; private readonly Thread _listener; private volatile bool _stop;
    public bool IsFirst { get; }
    public event Action? ShowRequested;
    public event Action? ExitRequested;

    private static string Prefix(string name) => $@"Local\{name}.{Environment.UserName.Replace('\\', '_')}";

    public SingleInstance(string name = "PersonalServer")
    {
        var p = Prefix(name);
        _mutex = new Mutex(true, p + ".lock", out var first); IsFirst = first;
        _show = new EventWaitHandle(false, EventResetMode.AutoReset, p + ".show");
        _quit = new EventWaitHandle(false, EventResetMode.AutoReset, p + ".quit");
        if (!first) { _show.Set(); _listener = new Thread(() => { }); return; }
        _listener = new Thread(() =>
        {
            var handles = new WaitHandle[] { _show, _quit };
            while (!_stop)
            {
                int i = WaitHandle.WaitAny(handles, 500);
                if (_stop || i == WaitHandle.WaitTimeout) continue;
                if (i == 0) ShowRequested?.Invoke(); else ExitRequested?.Invoke();
            }
        }) { IsBackground = true, Name = "single-instance" };
        _listener.Start();
    }

    /// <summary>Asks the running copy (if any) to exit cleanly. True when one was found.</summary>
    public static bool RequestExit(string name = "PersonalServer")
    {
        try { using var q = EventWaitHandle.OpenExisting(Prefix(name) + ".quit"); q.Set(); return true; }
        catch (WaitHandleCannotBeOpenedException) { return false; }
    }

    public void Dispose() { _stop = true; try { if (IsFirst) _mutex.ReleaseMutex(); } catch (Exception) { } _mutex.Dispose(); _show.Dispose(); _quit.Dispose(); }
}
