using PersonalServer.Protocol;

namespace PersonalServer.Core.Hub;

/// <summary>
/// The small "something changed here" message one paired device sends another (the same numbers and field as Android's <c>Notice</c>). It replaces checking on a timer:
/// the device that changed Common Storage tells the others once, and only then do they sync, with that device alone. It carries no file names or contents.
/// A device older than this message answers "Unknown request" (the sender then syncs with it directly).
/// </summary>
public static class Notice
{
    public const int Changed = 80, ChangedR = 81;
    public const string FieldKind = "kind";
    /// <summary>Common Storage changed on the sender: sync with it.</summary>
    public const string KindCommon = "cs";
    /// <summary>Files the sender shares changed (offline copies on a phone may be old). A PC keeps no offline copies, so it only notes it.</summary>
    public const string KindFiles = "files";
}

/// <summary>
/// Receives <see cref="Notice"/> messages. Only a paired device may send one, and only one that takes part in Common Storage may say Common Storage changed.
/// <paramref name="onNotice"/> must return at once (it only queues work); the answer goes back immediately.
/// </summary>
public sealed class NoticeHandler : IRequestHandler
{
    private readonly ITrustStore _trust; private readonly Action<string, string> _onNotice;
    public NoticeHandler(ITrustStore trust, Action<string, string> onNotice) { _trust = trust; _onNotice = onNotice; }

    public bool Handles(int type) => type == Notice.Changed;

    public Frame Handle(Frame request, PeerIdentity peer)
    {
        var device = _trust.Get(peer.DeviceId) ?? throw new StorageException(StorageKind.Denied, "Not a paired device");
        request.Fields.TryGetValue(Notice.FieldKind, out var kind);
        switch (kind)
        {
            case Notice.KindCommon: if (!device.CommonStorage) throw new StorageException(StorageKind.Denied, "Not part of Common Storage"); break;
            case Notice.KindFiles: break;
            default: throw new StorageException(StorageKind.Invalid, "Unknown notice");
        }
        _onNotice(peer.DeviceId, kind!);
        return new Frame(Notice.ChangedR);
    }
}

/// <summary>Who a notice reached: the devices that took it, the ones too old to understand it (to be synced directly) and the ones not reachable now.</summary>
public sealed record Announced(IReadOnlyList<string> Told, IReadOnlyList<string> NotUnderstood, IReadOnlyList<string> Unreachable);
