using PersonalServer.Core.Data;

namespace PersonalServer.Core.Drives;

/// <summary>Where letter assignments are remembered between runs.</summary>
public interface IDriveLetterStore
{
    IReadOnlyDictionary<string, char> All();
    void Set(string key, char letter);
    void Remove(string key);
}

public sealed class MemoryDriveLetterStore : IDriveLetterStore
{
    private readonly Dictionary<string, char> _m = new();
    public IReadOnlyDictionary<string, char> All() => new Dictionary<string, char>(_m);
    public void Set(string key, char letter) => _m[key] = letter;
    public void Remove(string key) => _m.Remove(key);
}

public sealed class SqliteDriveLetterStore : IDriveLetterStore
{
    private readonly AppDatabase _db;
    public SqliteDriveLetterStore(AppDatabase db) { _db = db; }

    public IReadOnlyDictionary<string, char> All() => _db.Use(c =>
    {
        var d = new Dictionary<string, char>();
        using var cmd = AppDatabase.Cmd(c, "SELECT key, letter FROM drive_letters", null);
        using var r = cmd.ExecuteReader();
        while (r.Read()) { var l = (string)r["letter"]; if (l.Length == 1) d[(string)r["key"]] = l[0]; }
        return d;
    });

    public void Set(string key, char letter) => _db.Transaction((c, tx) =>
    {
        AppDatabase.Cmd(c, "DELETE FROM drive_letters WHERE letter = $l AND key <> $k", tx, ("$l", letter.ToString()), ("$k", key)).ExecuteNonQuery();
        AppDatabase.Cmd(c, "INSERT INTO drive_letters(key, letter) VALUES($k,$l) ON CONFLICT(key) DO UPDATE SET letter=$l", tx, ("$k", key), ("$l", letter.ToString())).ExecuteNonQuery();
    });

    public void Remove(string key) => _db.Use(c => AppDatabase.Cmd(c, "DELETE FROM drive_letters WHERE key = $k", null, ("$k", key)).ExecuteNonQuery());
}

/// <summary>What was decided for one drive: the letter, and whether it differs from the one remembered earlier (so Settings can say so).</summary>
public sealed record LetterAssignment(char Letter, bool Changed, char? Previous);

public static class DriveKeys
{
    public const string CommonStorage = "cs";
    public static string Device(string deviceId) => "drive:" + deviceId;
}

/// <summary>
/// Plan §6.7 / D6. Common Storage prefers P:, devices prefer R:–Z:, then any free D:–Q:; never A:–C:. A letter used by Windows (a real volume,
/// a network drive, another subst) is never taken. A remembered letter stays with its owner even while that device is away, so letters don't shuffle
/// between sessions; if Windows has taken it meanwhile, another is chosen and the change is reported.
/// </summary>
public sealed class DriveLetterAllocator
{
    public const char CommonStoragePreferred = 'P';
    private static readonly char[] DevicePreference = "RSTUVWXYZ".ToCharArray();
    private static readonly char[] Fallback = "DEFGHIJKLMNOQ".ToCharArray();          // P is kept for Common Storage

    private readonly IDriveLetterStore _store; private readonly Func<IReadOnlySet<char>> _usedByWindows;
    private readonly object _lock = new();

    /// <param name="usedByWindows">The letters Windows is using right now by anything other than this app's own mappings.</param>
    public DriveLetterAllocator(IDriveLetterStore store, Func<IReadOnlySet<char>> usedByWindows) { _store = store; _usedByWindows = usedByWindows; }

    public static bool IsAllowed(char letter) => letter is >= 'D' and <= 'Z';

    private static char Norm(char c) => char.ToUpperInvariant(c);

    public IReadOnlyDictionary<string, char> Assignments() { lock (_lock) return _store.All(); }

    public char? Remembered(string key) { lock (_lock) return _store.All().TryGetValue(key, out var c) ? c : null; }

    /// <summary>The letter for <paramref name="key"/>, or null when every letter is taken.</summary>
    public LetterAssignment? Allocate(string key)
    {
        lock (_lock)
        {
            var all = _store.All(); var used = _usedByWindows();
            all.TryGetValue(key, out var remembered); bool had = all.ContainsKey(key);
            var ownedByOthers = all.Where(kv => kv.Key != key).Select(kv => kv.Value).ToHashSet();
            bool IsFree(char c) => IsAllowed(c) && !used.Contains(c) && !ownedByOthers.Contains(c);

            if (had && IsFree(remembered)) return new LetterAssignment(remembered, false, remembered);

            IEnumerable<char> order = key == DriveKeys.CommonStorage
                ? new[] { CommonStoragePreferred }.Concat(DevicePreference).Concat(Fallback)
                : DevicePreference.Concat(Fallback);
            foreach (var c in order)
            {
                if (key != DriveKeys.CommonStorage && c == CommonStoragePreferred) continue;   // P: is kept for Common Storage even before it is switched on
                if (!IsFree(c)) continue;
                _store.Set(key, c);
                return new LetterAssignment(c, had, had ? remembered : null);
            }
            return null;
        }
    }

    /// <summary>Settings → choose a letter. False with the reason when it can't be used.</summary>
    public bool TryChange(string key, char wanted, out string reason)
    {
        lock (_lock)
        {
            wanted = Norm(wanted);
            if (wanted is >= 'A' and <= 'C') { reason = $"{wanted}: is reserved for Windows' own drives."; return false; }
            if (!IsAllowed(wanted)) { reason = "Choose a letter from D to Z."; return false; }
            if (_usedByWindows().Contains(wanted)) { reason = $"{wanted}: is already used by another drive on this PC."; return false; }
            var all = _store.All();
            var other = all.FirstOrDefault(kv => kv.Key != key && kv.Value == wanted);
            if (other.Key is not null) { reason = $"{wanted}: is already used by another Personal Server drive."; return false; }
            _store.Set(key, wanted); reason = ""; return true;
        }
    }

    public void Forget(string key) { lock (_lock) _store.Remove(key); }
}
