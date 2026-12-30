namespace PersonalServer.Core.Hub;

/// <summary>Tells the sync scheduler that something in the Common Storage folder changed. The partial-download folder is ignored; bursts are left to the scheduler's debounce.</summary>
public sealed class ChangeWatcher : IDisposable
{
    private readonly FileSystemWatcher _w; private readonly Action _changed;

    public ChangeWatcher(string root, Action changed)
    {
        _changed = changed;
        _w = new FileSystemWatcher(root) { IncludeSubdirectories = true, InternalBufferSize = 64 * 1024, NotifyFilter = NotifyFilters.FileName | NotifyFilters.DirectoryName | NotifyFilters.LastWrite | NotifyFilters.Size };
        _w.Created += (_, e) => Note(e.FullPath); _w.Changed += (_, e) => Note(e.FullPath); _w.Deleted += (_, e) => Note(e.FullPath);
        _w.Renamed += (_, e) => { Note(e.FullPath); Note(e.OldFullPath); };
        _w.Error += (_, _) => Fire();                      // too many changes at once: just look at everything again
        _w.EnableRaisingEvents = true;
    }

    private void Note(string path)
    {
        if (path.Contains(Sync.CommonEngine.PartialDir, StringComparison.Ordinal)) return;
        Fire();
    }

    private void Fire() { try { _changed(); } catch (Exception) { } }

    public void Dispose() { try { _w.EnableRaisingEvents = false; _w.Dispose(); } catch (Exception) { } }
}
