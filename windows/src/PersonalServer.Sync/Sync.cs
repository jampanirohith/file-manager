using System.Collections.Concurrent;
using PersonalServer.Protocol;

namespace PersonalServer.Sync;

/// <summary>Common Storage message types (64 and up). Same numbers as Android's <c>CsMsg</c>.</summary>
public static class CsMsg
{
    public const int Manifest = 64, ManifestR = 65, Read = 66, ReadR = 67, PutBegin = 68, PutBeginR = 69, PutData = 70, PutDataR = 71, PutEnd = 72, PutEndR = 73;
    public const int Page = 2500;
    public const int Chunk = 256 * 1024;
    /// <summary>A reply body must stay below the 1 MiB frame limit; a Windows host pages by size as well as by count (plan A3).</summary>
    public const int PageBytes = 900 * 1024;
}

/// <summary>What to do about one path, decided from the two manifests alone (no I/O), so every rule can be tested exhaustively.</summary>
public abstract record SyncAction(string Path)
{
    public sealed record Pull(CsEntry Remote) : SyncAction(Remote.Path);
    public sealed record Push(CsEntry Local) : SyncAction(Local.Path);
    public sealed record Conflict(CsEntry Local, CsEntry Remote) : SyncAction(Local.Path);
    public sealed record Same(CsEntry Local) : SyncAction(Local.Path);
}

public static class SyncPlanner
{
    public static List<SyncAction> Plan(IReadOnlyDictionary<string, CsEntry> local, IReadOnlyDictionary<string, CsEntry> remote)
    {
        var plan = new List<SyncAction>();
        foreach (var path in local.Keys.Union(remote.Keys).OrderBy(p => p, StringComparer.Ordinal))
        {
            local.TryGetValue(path, out var l); remote.TryGetValue(path, out var r);
            if (l is null && r is not null) { if (!r.Deleted) plan.Add(new SyncAction.Pull(r)); }               // a tombstone for something never seen here needs nothing
            else if (r is null && l is not null) { if (!l.Deleted) plan.Add(new SyncAction.Push(l)); }
            else if (l is not null && r is not null)
            {
                plan.Add(l.Vv.Compare(r.Vv) switch
                {
                    Order.Equal => new SyncAction.Same(l),
                    Order.After => new SyncAction.Push(l),
                    Order.Before => new SyncAction.Pull(r),
                    _ => new SyncAction.Conflict(l, r),
                });
            }
        }
        static CsEntry EntryOf(SyncAction a) => a switch { SyncAction.Pull p => p.Remote, SyncAction.Push p => p.Local, SyncAction.Conflict c => c.Local, SyncAction.Same s => s.Local, _ => throw new InvalidOperationException() };
        // Folders and files first (parents before children), deletions last and deepest first, so a folder is only removed once it is empty.
        return plan.OrderBy(a => EntryOf(a).Deleted ? 2 : EntryOf(a).IsDir ? 0 : 1)
            .ThenBy(a => EntryOf(a).Deleted ? -a.Path.Length : a.Path.Length)
            .ThenBy(a => a.Path, StringComparer.Ordinal).ToList();
    }

    /// <summary>Which side keeps the name in a real conflict: the newer file, ties broken by hash so both devices agree.</summary>
    public static bool RemoteWins(CsEntry l, CsEntry r)
    {
        int c = r.Mtime.CompareTo(l.Mtime);
        if (c == 0) c = string.CompareOrdinal(r.Hash, l.Hash);
        return c > 0;
    }
}

/// <summary>Answers Common Storage requests from a paired device that takes part in Common Storage.</summary>
public sealed class CsHandler : IRequestHandler
{
    private sealed class Upload
    {
        public CsEntry Entry { get; }
        public string Partial { get; }
        public string From { get; }
        public long Written; public long Started = Pairing.NowMs();
        public Upload(CsEntry entry, string partial, string from) { Entry = entry; Partial = partial; From = from; }
    }

    public const int MaxUploads = 16;
    private readonly CommonEngine _engine; private readonly ITrustStore _trust; private readonly Func<bool> _enabled;
    private readonly ConcurrentDictionary<string, Upload> _uploads = new();

    public CsHandler(CommonEngine engine, ITrustStore trust, Func<bool>? enabled = null)
    { _engine = engine; _trust = trust; _enabled = enabled ?? (() => true); }

    public bool Handles(int type) => type is >= CsMsg.Manifest and <= CsMsg.PutEndR;

    public Frame Handle(Frame request, PeerIdentity peer)
    {
        if (!_enabled() || _trust.Get(peer.DeviceId)?.CommonStorage != true) throw new StorageException(StorageKind.Denied, "Not part of Common Storage");
        switch (request.Type)
        {
            case CsMsg.Manifest:
            {
                int from = (int)Math.Max(0, Math.Min(request.Long("from", 0), int.MaxValue));
                if (from == 0) _engine.Scan(); else _engine.ScanIfStale();
                var all = _engine.Snapshot();
                var page = new List<CsEntry>(); long bytes = 0; int i = from;
                while (i < all.Count && page.Count < CsMsg.Page)
                {
                    int sz = CsCodec.EncodedSize(all[i]);
                    if (page.Count > 0 && bytes + sz > CsMsg.PageBytes) break;
                    page.Add(all[i]); bytes += sz; i++;
                }
                return new Frame(CsMsg.ManifestR, fields: Wire.Fields(("next", i < all.Count ? i.ToString() : ""), ("total", all.Count.ToString())), body: CsCodec.Encode(page));
            }
            case CsMsg.Read:
                return new Frame(CsMsg.ReadR, body: _engine.ReadChunk(request["path"] ?? "", request.Long("offset", 0), (int)Math.Min(request.Long("length", CsMsg.Chunk), CsMsg.Chunk)));
            case CsMsg.PutBegin: return Begin(request, peer);
            case CsMsg.PutData: return Data(request, peer);
            case CsMsg.PutEnd: return End(request, peer);
            default: throw new StorageException(StorageKind.Unsupported, "Unknown request");
        }
    }

    private static Frame Reply(int type, params (string, string)[] fields) => new(type, fields: Wire.Fields(fields));

    private static string ResultOf(Installed i) => i switch
    {
        Installed.Done => "ok", Installed.Stale => "stale", Installed.BadContent => "bad", Installed.NoSpace => "nospace",
        Installed.RecycleFailed => "stale", _ => "bad",
    };

    private Frame Begin(Frame request, PeerIdentity peer)
    {
        ExpireOldUploads();
        var list = CsCodec.Decode(request.Body);
        if (list.Count != 1) throw new StorageException(StorageKind.Invalid, "One entry expected");
        var e = list[0];
        _engine.CheckPath(e.Path);
        _engine.ScanIfStale();
        switch (_engine.Classify(e))
        {
            case Incoming.Skip: return Reply(CsMsg.PutBeginR, ("result", "skip"));
            case Incoming.Stale: return Reply(CsMsg.PutBeginR, ("result", "stale"));
        }
        if (!e.Deleted)
        {
            var blocked = _engine.WhyBlocked(e.Path);
            if (blocked is not null) { _engine.NoteBlocked(e.Path, blocked); return Reply(CsMsg.PutBeginR, ("result", "bad")); }
        }
        if (e.Deleted || e.IsDir) return Reply(CsMsg.PutBeginR, ("result", ResultOf(_engine.InstallMeta(e, peer.DeviceId))));
        var here = _engine.Entry(e.Path);
        if (here is not null && here.IsFile && here.Hash == e.Hash && here.Size == e.Size) return Reply(CsMsg.PutBeginR, ("result", ResultOf(_engine.InstallMeta(e, peer.DeviceId))));
        var source = _engine.FindLocalContent(e.Hash, e.Size);
        if (source is not null)
        {
            var partial = _engine.NewPartial();
            File.Copy(source, partial, overwrite: true);
            var r = _engine.InstallFile(e, partial, peer.DeviceId);
            if (r != Installed.Done) TryDelete(partial);
            return Reply(CsMsg.PutBeginR, ("result", ResultOf(r)));
        }
        if (!_engine.HasSpaceFor(e.Size)) { _engine.SetPaused(e.Path, true); throw new StorageException(StorageKind.NoSpace, "Not enough free space on this computer"); }
        if (_uploads.Count >= MaxUploads) throw new StorageException(StorageKind.Io, "Too many transfers at once");
        var token = Guid.NewGuid().ToString();
        _uploads[token] = new Upload(e, _engine.NewPartial(), peer.DeviceId);
        return Reply(CsMsg.PutBeginR, ("result", "need"), ("token", token));
    }

    private Upload UploadOf(Frame request, PeerIdentity peer)
    {
        if (!_uploads.TryGetValue(request["token"] ?? "", out var u)) throw new StorageException(StorageKind.NotFound, "Unknown transfer");
        if (u.From != peer.DeviceId) throw new StorageException(StorageKind.Denied, "Not your transfer");
        return u;
    }

    private Frame Data(Frame request, PeerIdentity peer)
    {
        var u = UploadOf(request, peer);
        lock (u)
        {
            if (request.Long("offset", -1) != u.Written) throw new StorageException(StorageKind.Invalid, "Out of order");
            if (u.Written + request.Body.Length > u.Entry.Size) throw new StorageException(StorageKind.Invalid, "More data than announced");
            using (var fs = new FileStream(u.Partial, FileMode.Append, FileAccess.Write, FileShare.None)) fs.Write(request.Body);
            u.Written += request.Body.Length;
            return Reply(CsMsg.PutDataR, ("written", u.Written.ToString()));
        }
    }

    private Frame End(Frame request, PeerIdentity peer)
    {
        var u = UploadOf(request, peer);
        _uploads.TryRemove(request["token"] ?? "", out _);
        string result;
        lock (u)
        {
            if (u.Written != u.Entry.Size) { TryDelete(u.Partial); result = "bad"; }
            else
            {
                var r = _engine.InstallFile(u.Entry, u.Partial, peer.DeviceId);
                if (r != Installed.Done) TryDelete(u.Partial);
                result = ResultOf(r);
            }
        }
        return Reply(CsMsg.PutEndR, ("result", result));
    }

    private void ExpireOldUploads()
    {
        long limit = Pairing.NowMs() - 10 * 60_000L;
        foreach (var kv in _uploads.ToArray())
            if (kv.Value.Started < limit && _uploads.TryRemove(kv.Key, out var u)) TryDelete(u.Partial);
    }

    private static void TryDelete(string f) { try { File.Delete(f); } catch (Exception) { } }
}

public sealed class SyncReport
{
    public int Pulled, Pushed, Conflicts, Deletions, Unchanged, Paused, Blocked;
    public long Bytes;
    public List<string> Failed { get; } = new();
    public bool Cancelled;
    public bool DidAnything => Pulled + Pushed + Conflicts + Deletions > 0;
    public override string ToString() => $"pulled={Pulled} pushed={Pushed} conflicts={Conflicts} deletions={Deletions} unchanged={Unchanged} paused={Paused} blocked={Blocked} failed={Failed.Count}";
}

public sealed record SyncProgress(int Done, int Total, string Current);

/// <summary>One synchronisation with one paired device, driven from this side: pull what is newer there, push what is newer here, keep both on conflict.</summary>
public sealed class CommonSync
{
    private readonly CommonEngine _engine; private readonly RpcClient _rpc; private readonly string _peerId;
    private SyncReport _report = new();
    private CancellationToken _cancel;

    public CommonSync(CommonEngine engine, RpcClient rpc, string peerId) { _engine = engine; _rpc = rpc; _peerId = peerId; }

    public SyncReport Run(CancellationToken cancel = default, Action<SyncProgress>? progress = null)
    {
        _report = new SyncReport(); _cancel = cancel;
        _engine.Scan();
        var remote = FetchManifest();
        var local = _engine.Snapshot().ToDictionary(e => e.Path, StringComparer.Ordinal);
        var plan = SyncPlanner.Plan(local, remote);
        for (int i = 0; i < plan.Count; i++)
        {
            if (_cancel.IsCancellationRequested) { _report.Cancelled = true; continue; }
            var action = plan[i];
            progress?.Invoke(new SyncProgress(i, plan.Count, action.Path[(action.Path.LastIndexOf('/') + 1)..]));
            try { Execute(action); }
            catch (StorageException e)
            {
                if (e.Kind == StorageKind.Offline) throw;
                if (e.Kind == StorageKind.NoSpace) { _report.Paused++; _engine.SetPaused(action.Path, true); }
                else _report.Failed.Add(action.Path);
            }
        }
        _engine.PurgeTombstones();
        return _report;
    }

    private Dictionary<string, CsEntry> FetchManifest()
    {
        var output = new Dictionary<string, CsEntry>(StringComparer.Ordinal);
        long from = 0;
        while (true)
        {
            var r = _rpc.Call(CsMsg.Manifest, Wire.Fields(("from", from.ToString())));
            foreach (var e in CsCodec.Decode(r.Body)) if (_engine.ValidPath(e.Path)) output[e.Path] = e;
            if (!long.TryParse(r["next"], out var next)) break;
            if (next <= from) break;
            from = next;
        }
        return output;
    }

    private void Execute(SyncAction a)
    {
        switch (a)
        {
            case SyncAction.Same s: _engine.MarkSynced(s.Path, s.Local.Vv, _peerId); _report.Unchanged++; break;
            case SyncAction.Pull p: Pull(p.Remote, p.Remote.Path); break;
            case SyncAction.Push p: Push(p.Local); break;
            case SyncAction.Conflict c: Conflict(c.Local, c.Remote); break;
        }
    }

    // ---- Pull ------------------------------------------------------------------------------------------

    private void Pull(CsEntry entry, string sourcePath)
    {
        if (_engine.Classify(entry) != Incoming.Accept) return;
        if (entry.Deleted || entry.IsDir)
        {
            var r = _engine.InstallMeta(entry, _peerId);
            if (r == Installed.Done) { if (entry.Deleted) _report.Deletions++; else _report.Pulled++; }
            else if (r == Installed.Blocked) _report.Blocked++;
            else _report.Failed.Add(entry.Path);
            return;
        }
        var here = _engine.Entry(entry.Path);
        if (here is not null && here.IsFile && here.Hash == entry.Hash && here.Size == entry.Size)
        {
            if (_engine.InstallMeta(entry, _peerId) == Installed.Done) _report.Unchanged++;
            return;
        }
        var blocked = _engine.WhyBlocked(entry.Path);
        if (blocked is not null) { _engine.NoteBlocked(entry.Path, blocked); _report.Blocked++; return; }
        var reuse = _engine.FindLocalContent(entry.Hash, entry.Size);
        var partial = reuse is not null ? _engine.NewPartial() : _engine.ResumablePartial(entry.Hash, entry.Size);
        bool keepPartial = false;
        try
        {
            if (reuse is not null) File.Copy(reuse, partial, overwrite: true);
            else
            {
                if (!_engine.HasSpaceFor(entry.Size)) { _engine.SetPaused(entry.Path, true); _report.Paused++; return; }
                try { Download(sourcePath, entry, partial); }
                catch (StorageException e) when (e.Kind is StorageKind.Offline or StorageKind.Cancelled) { keepPartial = true; throw; }   // resumable
            }
            switch (_engine.InstallFile(entry, partial, _peerId))
            {
                case Installed.Done: _report.Pulled++; break;
                case Installed.Blocked: _report.Blocked++; break;
                case Installed.NoSpace: _engine.SetPaused(entry.Path, true); _report.Paused++; break;
                default: _report.Failed.Add(entry.Path); break;   // stale / bad content (changed while copying: next round) / recycle failed
            }
        }
        finally { if (!keepPartial) { try { File.Delete(partial); } catch (Exception) { } } }
    }

    private void Download(string sourcePath, CsEntry entry, string partial)
    {
        long offset = File.Exists(partial) ? new FileInfo(partial).Length : 0;
        if (offset > entry.Size) { File.Delete(partial); offset = 0; }
        using var fs = new FileStream(partial, offset > 0 ? FileMode.Append : FileMode.Create, FileAccess.Write, FileShare.None);
        while (offset < entry.Size)
        {
            if (_cancel.IsCancellationRequested) throw new StorageException(StorageKind.Cancelled, "Cancelled");
            var chunk = _rpc.Call(CsMsg.Read, Wire.Fields(("path", sourcePath), ("offset", offset.ToString()),
                ("length", Math.Min(CsMsg.Chunk, entry.Size - offset).ToString()))).Body;
            if (chunk.Length == 0) break;
            fs.Write(chunk); offset += chunk.Length; _report.Bytes += chunk.Length;
        }
    }

    // ---- Push ------------------------------------------------------------------------------------------

    private void Push(CsEntry entry)
    {
        var begin = _rpc.Call(CsMsg.PutBegin, body: CsCodec.Encode(new[] { entry }));
        switch (begin["result"])
        {
            case "ok": Done(entry); if (entry.Deleted) _report.Deletions++; else _report.Pushed++; break;
            case "skip": _engine.MarkSynced(entry.Path, entry.Vv, _peerId); break;
            case "stale": _report.Failed.Add(entry.Path); break;
            case "need":
            {
                var token = begin["token"] ?? "";
                long offset = 0;
                while (offset < entry.Size)
                {
                    if (_cancel.IsCancellationRequested) throw new StorageException(StorageKind.Cancelled, "Cancelled");
                    var chunk = _engine.ReadChunk(entry.Path, offset, (int)Math.Min(CsMsg.Chunk, entry.Size - offset));
                    if (chunk.Length == 0) break;
                    _rpc.Call(CsMsg.PutData, Wire.Fields(("token", token), ("offset", offset.ToString())), chunk);
                    offset += chunk.Length; _report.Bytes += chunk.Length;
                }
                var end = _rpc.Call(CsMsg.PutEnd, Wire.Fields(("token", token)));
                if (end["result"] == "ok") { Done(entry); _report.Pushed++; } else _report.Failed.Add(entry.Path);
                break;
            }
            default: _report.Failed.Add(entry.Path); break;
        }
    }

    private void Done(CsEntry entry) => _engine.MarkSynced(entry.Path, entry.Vv, _peerId);

    // ---- Conflict --------------------------------------------------------------------------------------

    private VersionVector Merged(CsEntry l, CsEntry r) => l.Vv.Merge(r.Vv).Bump(_engine.SelfId);

    private void Conflict(CsEntry l, CsEntry r)
    {
        if (l.Deleted && r.Deleted)
        {
            var m = r with { Vv = Merged(l, r), Author = _engine.SelfName };
            if (_engine.InstallMeta(m, _peerId) == Installed.Done) Push(_engine.Entry(m.Path) ?? m);
        }
        else if (l.Deleted != r.Deleted)
        {
            // Someone edited what someone else deleted: the edit is kept.
            if (l.Deleted) { var m = r with { Vv = Merged(l, r) }; Pull(m, r.Path); var e = _engine.Entry(m.Path); if (e is { IsFile: true }) Push(e); }
            else { var u = UpdateLocal(l, r); if (u is not null) Push(u); }
        }
        else if (l.IsDir && r.IsDir) { var u = UpdateLocal(l, r); if (u is not null) Push(u); }
        else if (l.IsDir != r.IsDir) _report.Failed.Add(l.Path);          // a file on one device, a folder on the other: left alone, reported
        else if (l.Hash == r.Hash) { var u = UpdateLocal(l, r); if (u is not null) Push(u); }
        else
        {
            _report.Conflicts++;
            if (SyncPlanner.RemoteWins(l, r))
            {
                // Their file keeps the name; ours is kept next to it.
                var copy = _engine.MoveLocalToConflict(l);
                Pull(r with { Vv = Merged(l, r) }, r.Path);
                Push(copy);
                var e = _engine.Entry(l.Path);
                if (e is { IsFile: true } && e.Hash == r.Hash) Push(e);
            }
            else
            {
                // Our file keeps the name; theirs is copied here under the conflict name and pushed back so it survives on their device too.
                var cpath = _engine.ConflictPath(l.Path, r.Author, r.Hash);
                var theirs = r with { Path = cpath, Vv = VersionVector.Empty.Bump(_engine.SelfId) };
                Pull(theirs, r.Path);
                var ce = _engine.Entry(cpath);
                if (ce is { IsFile: true }) Push(ce);
                var u = UpdateLocal(l, r); if (u is not null) Push(u);
            }
        }
    }

    /// <summary>Gives <paramref name="l"/> a version that has seen the other device's history too, so the next push is a plain "newer".</summary>
    private CsEntry? UpdateLocal(CsEntry l, CsEntry r)
    {
        if (_engine.ReplaceEntry(l, l with { Vv = Merged(l, r) })) return _engine.Entry(l.Path);
        _report.Failed.Add(l.Path);
        return null;
    }
}
