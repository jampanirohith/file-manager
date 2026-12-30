namespace PersonalServer.Core.Hub;

public enum StatusLevel { Idle, Ok, Busy, Attention }

public sealed record StatusLine(StatusLevel Level, string Headline, string Detail);

/// <summary>What the tray icon and the top of the status panel say. One place, one priority order, so the wording and the icon always agree.</summary>
public sealed record StatusFacts(
    int Devices, int DevicesOnline, int Requests, bool CommonStorageOn, string? CommonStorageProblem, int Syncing, string? SyncProblem,
    int UploadsWaiting, int UploadsNeedAttention, bool Paused, bool SharingOn, bool FirewallClosed, string? DriveProblem);

public static class StatusSummary
{
    public static StatusLine Of(StatusFacts f)
    {
        if (f.Requests > 0)
            return new(StatusLevel.Attention, f.Requests == 1 ? "1 request is waiting for you" : $"{f.Requests} requests are waiting for you", "Your other devices are asking before they use this PC.");
        if (f.CommonStorageProblem is { Length: > 0 } cs) return new(StatusLevel.Attention, "Common Storage needs attention", cs);
        if (f.UploadsNeedAttention > 0)
            return new(StatusLevel.Attention, f.UploadsNeedAttention == 1 ? "1 file couldn't be sent to a device" : $"{f.UploadsNeedAttention} files couldn't be sent to devices", "Open Devices to retry or discard them. Nothing has been lost.");
        if (f.FirewallClosed && f.Devices > 0)
            return new(StatusLevel.Attention, "Windows Firewall is blocking other devices", "Choose Allow under Windows Firewall in Settings.");
        if (f.Paused) return new(StatusLevel.Idle, "Syncing is paused", "Common Storage won't change until you resume.");
        if (f.Syncing > 0) return new(StatusLevel.Busy, f.Syncing == 1 ? "Syncing with 1 device" : $"Syncing with {f.Syncing} devices", "Common Storage is being brought up to date.");
        if (f.UploadsWaiting > 0) return new(StatusLevel.Busy, f.UploadsWaiting == 1 ? "1 file is being sent to a device" : $"{f.UploadsWaiting} files are being sent to devices", "They are kept safely on this PC until they arrive.");
        if (f.SyncProblem is { Length: > 0 } sp) return new(StatusLevel.Attention, "Some items couldn't be synced yet", sp);
        if (f.DriveProblem is { Length: > 0 } dp) return new(StatusLevel.Attention, "A device drive isn't available", dp);
        if (f.Devices == 0) return new(StatusLevel.Idle, "No devices yet", "Add your phone or another PC to start.");
        if (f.DevicesOnline == 0) return new(StatusLevel.Idle, f.Devices == 1 ? "Your device isn't connected" : "None of your devices are connected", "They connect by themselves when they are on the same network.");
        return new(StatusLevel.Ok, f.CommonStorageOn ? "Everything is up to date" : "Connected", f.DevicesOnline == 1 ? "1 device is connected." : $"{f.DevicesOnline} devices are connected.");
    }
}
