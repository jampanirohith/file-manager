using System.Globalization;
using System.Text;
using PersonalServer.Protocol;

namespace PersonalServer.Core.Drives;

public enum JobState { Waiting, Uploading, NeedsAttention }

/// <summary>A file written on a remote drive that is on its way to the device. It survives closing the app and the device being away; it is never dropped.</summary>
public sealed class UploadJob
{
    public string Id { get; init; } = "";
    public string StagingFile { get; init; } = "";
    public string ParentRemote { get; set; } = "";
    public string Name { get; set; } = "";
    public long MtimeMs { get; init; }
    public long Size { get; set; }
    /// <summary>When this replaces an existing file: its remote path (it is deleted only after the new content is complete on the device).</summary>
    public string? ReplacePath { get; init; }
    public string TempName { get; init; } = "";
    public int Phase { get; set; }
    public JobState State { get; set; }
    public int Attempts { get; set; }
    public string? LastError { get; set; }
    public long NextAt { get; set; }
    public long CreatedAt { get; init; }
    public long Sent { get; set; }
}

/// <summary>
/// The upload queue of one remote drive (plan §6.5.2). Files are written to <c>staging</c> first and sent in 256 KiB pieces; a replaced file is uploaded under a temporary
/// name, the old one is deleted (so it lands in the device's own bin) and the new one renamed into place. A device that is away makes a job wait and try again; a job
/// that can't succeed (the name was taken meanwhile, no room) stays with its data and asks for a decision. State lives in <c>&lt;id&gt;.job</c> files next to the data.
/// </summary>
public sealed class UploadQueue : IDisposable
{
    private readonly string _dir; private readonly IRemoteFiles _remote; private readonly Func<long> _clock;
    private readonly object _lock = new();
    private readonly List<UploadJob> _jobs = new();
    private readonly SemaphoreSlim _signal = new(0);
    private readonly CancellationTokenSource _stop = new();
    private Thread? _worker; private bool _disposed;
    private readonly int _backoffUnitMs;

    public event Action<UploadJob, RemoteEntry>? Completed;
    public event Action? Changed;

    public UploadQueue(string dir, IRemoteFiles remote, Func<long>? clock = null, int backoffUnitMs = 5_000)
    {
        _dir = dir; _remote = remote; _clock = clock ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()); _backoffUnitMs = backoffUnitMs;
        Directory.CreateDirectory(dir);
        foreach (var f in Directory.GetFiles(dir, "*.job")) { var j = Load(f); if (j is not null) _jobs.Add(j); }
    }

    public IReadOnlyList<UploadJob> Jobs() { lock (_lock) return _jobs.ToList(); }
    public UploadJob? Find(string id) { lock (_lock) return _jobs.FirstOrDefault(j => j.Id == id); }
    public UploadJob? FindByName(string parent, string name) { lock (_lock) return _jobs.FirstOrDefault(j => j.ParentRemote == parent && string.Equals(j.Name, name, StringComparison.OrdinalIgnoreCase)); }
    public int Count { get { lock (_lock) return _jobs.Count; } }

    public void Start()
    {
        if (_worker is not null) return;
        _worker = new Thread(Loop) { IsBackground = true, Name = "ps-upload" }; _worker.Start();
        _signal.Release();
    }

    public void Enqueue(UploadJob job)
    {
        lock (_lock) { _jobs.Add(job); Save(job); }
        Changed?.Invoke(); Kick();
    }

    public void Kick() { try { _signal.Release(); } catch (SemaphoreFullException) { } catch (ObjectDisposedException) { } }

    /// <summary>"Try again" (the owner pressed it, or the device just came back).</summary>
    public void RetryAll()
    {
        lock (_lock) foreach (var j in _jobs) if (j.State != JobState.Uploading) { j.State = JobState.Waiting; j.NextAt = 0; j.Attempts = 0; }
        Kick();
    }

    /// <summary>The owner decided to drop the file. The staged data is deleted.</summary>
    public void Discard(string id)
    {
        UploadJob? j; lock (_lock) { j = _jobs.FirstOrDefault(x => x.Id == id); if (j is null || j.State == JobState.Uploading) return; _jobs.Remove(j); }
        TryDelete(j.StagingFile); TryDelete(JobFile(j.Id)); Changed?.Invoke();
    }

    /// <summary>Changes where a job that hasn't started will put its file (a file was renamed or moved while still queued).</summary>
    public bool Retarget(string id, string parent, string name)
    {
        lock (_lock)
        {
            var j = _jobs.FirstOrDefault(x => x.Id == id); if (j is null || j.State == JobState.Uploading || j.Phase != 0) return false;
            j.ParentRemote = parent; j.Name = name; Save(j);
        }
        Changed?.Invoke(); return true;
    }

    private string JobFile(string id) => Path.Combine(_dir, id + ".job");

    private void Loop()
    {
        while (!_stop.IsCancellationRequested)
        {
            try { _signal.Wait(2_000, _stop.Token); } catch (OperationCanceledException) { return; }
            while (!_stop.IsCancellationRequested)
            {
                UploadJob? job;
                lock (_lock) { job = _jobs.Where(j => j.State == JobState.Waiting && j.NextAt <= _clock()).OrderBy(j => j.CreatedAt).FirstOrDefault(); if (job is not null) job.State = JobState.Uploading; }
                if (job is null) break;
                Changed?.Invoke();
                Run(job);
            }
        }
    }

    private void Run(UploadJob job)
    {
        try
        {
            if (!File.Exists(job.StagingFile)) throw new StorageException(StorageKind.Io, "The staged copy of the file is missing");
            RemoteEntry? result = null;
            if (job.Phase == 0)
            {
                var target = job.ReplacePath is null ? job.Name : job.TempName;
                using (var fs = new FileStream(job.StagingFile, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, 128 * 1024, FileOptions.SequentialScan))
                {
                    try { result = _remote.Upload(job.ParentRemote, target, job.MtimeMs, fs, job.Size, n => job.Sent = n, _stop.Token); }
                    catch (StorageException e) when (e.Kind == StorageKind.Exists && job.ReplacePath is not null && SameAsUploaded(job)) { /* an earlier attempt finished the upload */ }
                }
                if (job.ReplacePath is null) { Finish(job, result!); return; }
                job.Phase = 1; lock (_lock) Save(job);
            }
            if (job.Phase == 1)
            {
                try { _remote.Delete(job.ReplacePath!); } catch (StorageException e) when (e.Kind == StorageKind.NotFound) { }
                job.Phase = 2; lock (_lock) Save(job);
            }
            var renamed = _remote.Rename(Join(job.ParentRemote, job.TempName), job.Name);
            Finish(job, renamed);
        }
        catch (StorageException e) when (e.Kind is StorageKind.Offline or StorageKind.Cancelled)
        {
            if (_stop.IsCancellationRequested) { Release(job, null); return; }
            Release(job, e.Message, wait: true);
        }
        catch (StorageException e) when (e.Kind == StorageKind.Denied) { Release(job, e.Message, wait: true, slow: true); }
        catch (StorageException e) { Release(job, e.Kind switch { StorageKind.Exists => "A file with that name appeared on the device in the meantime.", StorageKind.NoSpace => "There isn't enough free space on the device.", _ => e.Message }, wait: false); }
        catch (OperationCanceledException) { Release(job, null); }
        catch (Exception e) { Release(job, e.Message, wait: false); }
    }

    private bool SameAsUploaded(UploadJob job)
    {
        try { var e = _remote.Stat(Join(job.ParentRemote, job.TempName)); return !e.IsDirectory && e.Size == job.Size; }
        catch (StorageException) { return false; }
    }

    private static string Join(string parent, string name) => parent.Length == 0 ? name : parent.TrimEnd('/') + "/" + name;

    private void Finish(UploadJob job, RemoteEntry entry)
    {
        lock (_lock) _jobs.Remove(job);
        TryDelete(job.StagingFile); TryDelete(JobFile(job.Id));
        try { Completed?.Invoke(job, entry); } catch (Exception) { }
        Changed?.Invoke();
    }

    private void Release(UploadJob job, string? error, bool wait = false, bool slow = false)
    {
        lock (_lock)
        {
            job.LastError = error; job.Attempts++;
            if (wait) { job.State = JobState.Waiting; job.NextAt = _clock() + Math.Min(slow ? 60_000L : 30_000L, (long)_backoffUnitMs << Math.Min(job.Attempts, 4)); }
            else job.State = error is null ? JobState.Waiting : JobState.NeedsAttention;
            Save(job);
        }
        Changed?.Invoke();
        if (job.State == JobState.Waiting && job.NextAt <= _clock()) Kick();
    }

    // ---- Persistence -------------------------------------------------------------------------------------------------

    private static string B(string s) => Convert.ToBase64String(Encoding.UTF8.GetBytes(s));
    private static string UnB(string s) => Encoding.UTF8.GetString(Convert.FromBase64String(s));

    private void Save(UploadJob j)
    {
        var lines = new[]
        {
            "v=1", "id=" + j.Id, "file=" + B(j.StagingFile), "parent=" + B(j.ParentRemote), "name=" + B(j.Name), "mtime=" + j.MtimeMs.ToString(CultureInfo.InvariantCulture),
            "size=" + j.Size.ToString(CultureInfo.InvariantCulture), "replace=" + (j.ReplacePath is null ? "" : B(j.ReplacePath)), "temp=" + B(j.TempName), "phase=" + j.Phase,
            "created=" + j.CreatedAt.ToString(CultureInfo.InvariantCulture), "attention=" + (j.State == JobState.NeedsAttention ? "1" : "0"), "error=" + B(j.LastError ?? ""),
        };
        var tmp = JobFile(j.Id) + ".tmp";
        File.WriteAllLines(tmp, lines, new UTF8Encoding(false));
        File.Move(tmp, JobFile(j.Id), overwrite: true);
    }

    private static UploadJob? Load(string file)
    {
        try
        {
            var d = File.ReadAllLines(file).Select(l => l.Split('=', 2)).Where(p => p.Length == 2).ToDictionary(p => p[0], p => p[1]);
            if (d.GetValueOrDefault("v") != "1") return null;
            var staging = UnB(d["file"]);
            if (!File.Exists(staging)) return null;
            return new UploadJob
            {
                Id = d["id"], StagingFile = staging, ParentRemote = UnB(d["parent"]), Name = UnB(d["name"]), MtimeMs = long.Parse(d["mtime"], CultureInfo.InvariantCulture),
                Size = new FileInfo(staging).Length, ReplacePath = d["replace"].Length == 0 ? null : UnB(d["replace"]), TempName = UnB(d["temp"]), Phase = int.Parse(d["phase"]),
                CreatedAt = long.Parse(d["created"], CultureInfo.InvariantCulture), State = d["attention"] == "1" ? JobState.NeedsAttention : JobState.Waiting, LastError = d["error"].Length == 0 ? null : UnB(d["error"]),
            };
        }
        catch (Exception) { return null; }
    }

    private static void TryDelete(string file) { try { File.Delete(file); } catch (Exception) { } }

    public bool WaitIdle(int timeoutMs)
    {
        var until = Environment.TickCount64 + timeoutMs;
        while (Environment.TickCount64 < until)
        {
            lock (_lock) if (_jobs.All(j => j.State == JobState.NeedsAttention) ) return true;
            Thread.Sleep(10);
        }
        return false;
    }

    public void Dispose()
    {
        if (_disposed) return; _disposed = true;
        _stop.Cancel();
        _worker?.Join(3_000);
        _signal.Dispose();
    }
}
