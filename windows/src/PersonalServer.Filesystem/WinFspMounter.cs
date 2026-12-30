using PersonalServer.Core.Drives;

namespace PersonalServer.Filesystem;

/// <summary>Mounts remote drives with WinFsp. Reports plainly when WinFsp isn't installed.</summary>
public sealed class WinFspMounter : IDriveMounter
{
    public const string DownloadPage = "https://winfsp.dev/rel/";
    private readonly Func<bool> _networkStyle;

    /// <param name="networkStyle">True (the default) shows a device's drive as a network drive, which keeps Explorer from treating it as a local disk (no Recycle Bin, no autorun, no
    /// disk indexing and scanning); false shows a local disk.</param>
    public WinFspMounter(Func<bool>? networkStyle = null) { _networkStyle = networkStyle ?? (() => true); }

    public string? Unavailable => WinFsp.IsInstalled() ? null : "Drives for your other devices need WinFsp, a free Windows file-system driver. It isn't installed on this PC.";
    public IDisposable Mount(RemoteVolume volume, string label, char letter, Action<string> problem) => MountedDrive.Mount(volume, label, letter, problem, _networkStyle());
}
