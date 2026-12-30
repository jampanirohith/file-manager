using Fsp;
using Microsoft.Win32;
using PersonalServer.Core.Drives;

namespace PersonalServer.Filesystem;

#pragma warning disable CA1416

/// <summary>Whether WinFsp (the free file-system driver the remote drives need) is installed, and mounting/unmounting a drive letter on it.</summary>
public static class WinFsp
{
    /// <summary>The folder WinFsp is installed in, or null. Checked in the registry because loading the library when it is missing would throw.</summary>
    public static string? InstallDir()
    {
        foreach (var view in new[] { RegistryView.Registry32, RegistryView.Registry64 })
        {
            try
            {
                using var k = RegistryKey.OpenBaseKey(RegistryHive.LocalMachine, view).OpenSubKey(@"SOFTWARE\WinFsp");
                if (k?.GetValue("InstallDir") is string dir && Directory.Exists(dir)) return dir;
            }
            catch (Exception) { }
        }
        return null;
    }

    public static bool IsInstalled() => InstallDir() is { } d && File.Exists(Path.Combine(d, "bin", Environment.Is64BitProcess ? "winfsp-x64.dll" : "winfsp-x86.dll"));
}

/// <summary>One mounted remote drive. Disposing unmounts it (Explorer sees the drive disappear).</summary>
public sealed class MountedDrive : IDisposable
{
    private readonly FileSystemHost _host; private bool _disposed;
    public char Letter { get; }
    public string Label { get; }
    public RemoteVolume Volume { get; }

    private MountedDrive(char letter, string label, RemoteVolume volume, FileSystemHost host) { Letter = letter; Label = label; Volume = volume; _host = host; }

    /// <summary>The <c>\server\share</c> a network-style drive is registered under (Explorer shows it next to the drive's name): see <see cref="DriveNames"/>.</summary>
    public static string NetworkPrefix(string label) => DriveNames.Prefix(label);

    /// <summary>
    /// Mounts <paramref name="volume"/> as drive <paramref name="letter"/>. Throws with a sentence for the owner when Windows or WinFsp refuses.
    /// With <paramref name="networkStyle"/> the drive is registered as a network drive; if Windows refuses that, an ordinary disk drive is made instead.
    /// </summary>
    public static MountedDrive Mount(RemoteVolume volume, string label, char letter, Action<string>? problem = null, bool networkStyle = true)
    {
        if (!WinFsp.IsInstalled()) throw new InvalidOperationException("WinFsp isn't installed. Remote drives need it (it's free); the installer can add it.");
        char L = char.ToUpperInvariant(letter);
        FileSystemHost? host = null; int status = -1;
        if (networkStyle)
        {
            var fs = new RemoteDriveFileSystem(volume, label); if (problem is not null) fs.Problem += problem;
            host = new FileSystemHost(fs) { Prefix = NetworkPrefix(label) };
            status = host.Mount(L + ":", null, false, 0);
            if (status < 0) { try { host.Dispose(); } catch (Exception) { } host = null; }
        }
        if (host is null)
        {
            var fs = new RemoteDriveFileSystem(volume, label); if (problem is not null) fs.Problem += problem;
            host = new FileSystemHost(fs);
            status = host.Mount(L + ":", null, false, 0);
            if (status < 0) { host.Dispose(); throw new InvalidOperationException($"Windows couldn't create drive {L}: (error 0x{status:X8})."); }
        }
        return new MountedDrive(L, label, volume, host);
    }

    public void Dispose()
    {
        if (_disposed) return; _disposed = true;
        // Unmounting waits for requests that are still being answered; it never holds the caller (or the app's exit) for more than a few seconds.
        var done = Task.Run(() => { try { _host.Unmount(); } catch (Exception) { } try { _host.Dispose(); } catch (Exception) { } });
        try { done.Wait(5_000); } catch (Exception) { }
    }
}
