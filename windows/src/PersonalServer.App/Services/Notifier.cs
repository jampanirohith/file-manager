using PersonalServer.Protocol;

namespace PersonalServer.App.Services;

/// <summary>
/// The few notifications Personal Server sends (plan §15): a device was added, a device is asking, something needs attention. Each is a Windows balloon
/// and can be switched off in Settings. Notifications never contain file names, and the same thing is never announced twice.
/// </summary>
public sealed class Notifier
{
    private readonly AppHost _host; private readonly Action<string, string> _balloon;
    private int _requests, _attention; private string? _csProblem;

    public Notifier(AppHost host, Action<string, string> balloon) { _host = host; _balloon = balloon; }

    public void Paired(TrustedDevice d)
    {
        if (_host.State().Host.NotifyPairing) _balloon("Device added", $"{d.Name} is now paired with this PC.");
    }

    public void Observe(AppState s)
    {
        var h = s.Host;
        int requests = s.Requests.Count;
        if (requests > _requests && h.NotifyRequests) _balloon("A device is asking", s.Requests[^1].Title + ". Click here to answer.");
        _requests = requests;

        int attention = s.Drives.Sum(d => d.NeedsAttention);
        if (attention > _attention && h.NotifyProblems) _balloon("A file couldn't be sent", "It is kept safely on this PC. Open Devices in Personal Server to try again or discard it.");
        _attention = attention;

        var cs = h.CommonProblem;
        if (cs is { Length: > 0 } && cs != _csProblem && h.NotifyProblems) _balloon("Common Storage needs attention", cs);
        _csProblem = cs;
    }
}
