using System.Globalization;
using Microsoft.Data.Sqlite;
using PersonalServer.Protocol;
using PersonalServer.Sync;

namespace PersonalServer.Core.Data;

/// <summary>Paired devices in SQLite. A device is stored only if its id really is the hash of its key, so a damaged or tampered row can never grant access to another identity.</summary>
public sealed class SqliteTrustStore : ITrustStore
{
    private readonly AppDatabase _db;
    public event Action? Changed;
    public SqliteTrustStore(AppDatabase db) { _db = db; }

    private static TrustedDevice? Read(SqliteDataReader r)
    {
        var key = (byte[])r["public_key"]; var id = (string)r["device_id"];
        if (Crypto.DeviceId(key) != id) return null;
        return new TrustedDevice(id, (string)r["name"], key, (long)r["paired_at"], (long)r["common_storage"] != 0, (long)r["may_change"] != 0, (long)r["may_browse"] != 0);
    }

    public IReadOnlyList<TrustedDevice> All() => _db.Use(c =>
    {
        var list = new List<TrustedDevice>();
        using var cmd = AppDatabase.Cmd(c, "SELECT * FROM devices ORDER BY paired_at, device_id", null);
        using var r = cmd.ExecuteReader();
        while (r.Read()) { var d = Read(r); if (d is not null) list.Add(d); }
        return list;
    });

    public TrustedDevice? Get(string deviceId) => _db.Use(c =>
    {
        using var cmd = AppDatabase.Cmd(c, "SELECT * FROM devices WHERE device_id = $id", null, ("$id", deviceId));
        using var r = cmd.ExecuteReader();
        return r.Read() ? Read(r) : null;
    });

    public void Put(TrustedDevice d)
    {
        if (Crypto.DeviceId(d.PublicKey) != d.DeviceId) throw new ArgumentException("The device id is not the hash of its key.", nameof(d));
        _db.Use(c =>
        {
            using var cmd = AppDatabase.Cmd(c,
                @"INSERT INTO devices(device_id, name, public_key, paired_at, common_storage, may_change, may_browse) VALUES($id,$n,$k,$p,$cs,$mc,$mb)
                  ON CONFLICT(device_id) DO UPDATE SET name=$n, public_key=$k, paired_at=$p, common_storage=$cs, may_change=$mc, may_browse=$mb", null,
                ("$id", d.DeviceId), ("$n", d.Name), ("$k", d.PublicKey), ("$p", d.PairedAt), ("$cs", d.CommonStorage ? 1 : 0), ("$mc", d.MayChange ? 1 : 0), ("$mb", d.MayBrowse ? 1 : 0));
            cmd.ExecuteNonQuery();
        });
        Changed?.Invoke();
    }

    /// <summary>Removing a device also forgets its addresses and drive letters; its files in Common Storage stay (they are the user's files).</summary>
    public void Remove(string deviceId)
    {
        _db.Transaction((c, tx) =>
        {
            AppDatabase.Cmd(c, "DELETE FROM endpoints WHERE device_id = $id", tx, ("$id", deviceId)).ExecuteNonQuery();
            AppDatabase.Cmd(c, "DELETE FROM drive_letters WHERE key = $k", tx, ("$k", "drive:" + deviceId)).ExecuteNonQuery();
            AppDatabase.Cmd(c, "DELETE FROM devices WHERE device_id = $id", tx, ("$id", deviceId)).ExecuteNonQuery();
        });
        Changed?.Invoke();
    }

    public void Touch(string deviceId, long now) => _db.Use(c => AppDatabase.Cmd(c, "UPDATE devices SET last_seen = $t WHERE device_id = $id", null, ("$t", now), ("$id", deviceId)).ExecuteNonQuery());

    public long LastSeen(string deviceId) => _db.Use(c =>
    {
        using var cmd = AppDatabase.Cmd(c, "SELECT last_seen FROM devices WHERE device_id = $id", null, ("$id", deviceId));
        return cmd.ExecuteScalar() is long l ? l : 0;
    });

    /// <summary>Edits one device's permissions or name in a single step.</summary>
    public TrustedDevice? Update(string deviceId, Func<TrustedDevice, TrustedDevice> change)
    {
        var d = Get(deviceId); if (d is null) return null;
        var n = change(d); Put(n); return n;
    }
}

/// <summary>
/// Common Storage history in SQLite. <c>Save</c> writes only what changed since the last load/save (a diff inside one transaction), so a folder with
/// 100,000 entries doesn't rewrite 100,000 rows after every scan, and a crash leaves the previous complete state.
/// </summary>
public sealed class SqliteMetaStore : ICsMetaStore
{
    private readonly AppDatabase _db;
    private Dictionary<string, CsEntry>? _last;
    private readonly object _lock = new();
    public SqliteMetaStore(AppDatabase db) { _db = db; }

    public IReadOnlyList<CsEntry> Load()
    {
        lock (_lock)
        {
            var list = _db.Use(c =>
            {
                var l = new List<CsEntry>();
                using var cmd = AppDatabase.Cmd(c, "SELECT * FROM cs_entries ORDER BY path", null);
                using var r = cmd.ExecuteReader();
                while (r.Read())
                {
                    try
                    {
                        l.Add(new CsEntry((string)r["path"], (long)r["is_dir"] != 0, (long)r["deleted"] != 0, (long)r["size"], (long)r["mtime"], (string)r["hash"],
                            VersionVector.Decode((string)r["vv"]), (string)r["author"], (long)r["deleted_at"],
                            ((string)r["synced_with"]).Split(',', StringSplitOptions.RemoveEmptyEntries).ToHashSet()));
                    }
                    catch (Exception) { /* a damaged row is skipped: the next scan and sync rebuild it */ }
                }
                return l;
            });
            _last = list.ToDictionary(e => e.Path, StringComparer.Ordinal);
            return list;
        }
    }

    public void Save(IReadOnlyCollection<CsEntry> entries)
    {
        lock (_lock)
        {
            _last ??= Load().ToDictionary(e => e.Path, StringComparer.Ordinal);
            var now = new Dictionary<string, CsEntry>(entries.Count, StringComparer.Ordinal);
            foreach (var e in entries) now[e.Path] = e;
            var upserts = now.Values.Where(e => !_last.TryGetValue(e.Path, out var old) || !old.Equals(e)).ToList();
            var removed = _last.Keys.Where(p => !now.ContainsKey(p)).ToList();
            if (upserts.Count == 0 && removed.Count == 0) return;
            _db.Transaction((c, tx) =>
            {
                using (var del = AppDatabase.Cmd(c, "DELETE FROM cs_entries WHERE path = $p", tx, ("$p", "")))
                    foreach (var p in removed) { del.Parameters["$p"].Value = p; del.ExecuteNonQuery(); }
                using var up = AppDatabase.Cmd(c,
                    @"INSERT INTO cs_entries(path,is_dir,deleted,size,mtime,hash,vv,author,deleted_at,synced_with) VALUES($p,$d,$x,$s,$m,$h,$v,$a,$t,$w)
                      ON CONFLICT(path) DO UPDATE SET is_dir=$d, deleted=$x, size=$s, mtime=$m, hash=$h, vv=$v, author=$a, deleted_at=$t, synced_with=$w", tx,
                    ("$p", ""), ("$d", 0), ("$x", 0), ("$s", 0L), ("$m", 0L), ("$h", ""), ("$v", ""), ("$a", ""), ("$t", 0L), ("$w", ""));
                foreach (var e in upserts)
                {
                    up.Parameters["$p"].Value = e.Path; up.Parameters["$d"].Value = e.IsDir ? 1 : 0; up.Parameters["$x"].Value = e.Deleted ? 1 : 0;
                    up.Parameters["$s"].Value = e.Size; up.Parameters["$m"].Value = e.Mtime; up.Parameters["$h"].Value = e.Hash; up.Parameters["$v"].Value = e.Vv.Encode();
                    up.Parameters["$a"].Value = e.Author; up.Parameters["$t"].Value = e.DeletedAt; up.Parameters["$w"].Value = string.Join(",", e.SyncedWith.OrderBy(x => x, StringComparer.Ordinal));
                    up.ExecuteNonQuery();
                }
            });
            _last = now;
        }
    }
}

/// <summary>Settings as text key/value pairs with typed helpers. Reading never throws: a missing or unreadable value gives the default.</summary>
public sealed class SettingsStore
{
    private readonly AppDatabase _db;
    public event Action<string>? Changed;
    public SettingsStore(AppDatabase db) { _db = db; }

    public string? Get(string key) => _db.Use(c =>
    {
        using var cmd = AppDatabase.Cmd(c, "SELECT value FROM settings WHERE key = $k", null, ("$k", key));
        return cmd.ExecuteScalar() as string;
    });

    public void Set(string key, string? value)
    {
        _db.Use(c =>
        {
            if (value is null) AppDatabase.Cmd(c, "DELETE FROM settings WHERE key = $k", null, ("$k", key)).ExecuteNonQuery();
            else AppDatabase.Cmd(c, "INSERT INTO settings(key,value) VALUES($k,$v) ON CONFLICT(key) DO UPDATE SET value=$v", null, ("$k", key), ("$v", value)).ExecuteNonQuery();
        });
        Changed?.Invoke(key);
    }

    public bool GetBool(string key, bool fallback) => Get(key) switch { "1" => true, "0" => false, _ => fallback };
    public void SetBool(string key, bool value) => Set(key, value ? "1" : "0");
    public long GetLong(string key, long fallback) => long.TryParse(Get(key), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var v) ? v : fallback;
    public void SetLong(string key, long value) => Set(key, value.ToString(CultureInfo.InvariantCulture));
}

/// <summary>Well-known setting names and their defaults (plan: sharing on, Common Storage off until a folder is chosen, no auto-delete anywhere).</summary>
public static class Keys
{
    public const string DeviceName = "device.name";
    public const string SharingEnabled = "sharing.enabled";
    public const string CommonStorageEnabled = "cs.enabled";
    public const string CommonStorageFolder = "cs.folder";
    public const string StartWithWindows = "app.autostart";
    public const string StartMinimized = "app.minimized";
    public const string HideTrayHint = "app.trayHint.done";
    public const string SharedVolumes = "sharing.volumes";          // "key=rw;key=ro" — volumes shared with paired devices (default: every fixed drive, read-only)
    public const string RemoteDrivesEnabled = "drives.enabled";
    /// <summary>How other devices' drives look in Explorer: "network" (default; light on Explorer) or "disk".</summary>
    public const string DriveStyle = "drives.style";
    public const string KindPrefix = "peer.kind.";
    public const string ThemeMode = "ui.theme";                      // system | dark | light
    public const string LowSpaceReserveMb = "cs.reserveMb";
    public const string SyncPaused = "sync.paused";
    public const string ShowHiddenRemote = "drives.showHidden";
    public const string FirewallAsked = "net.firewallAsked";
    public const string NotifyPairing = "notify.pairing", NotifyRequests = "notify.requests", NotifyProblems = "notify.problems", NotifyTransfers = "notify.transfers", ShowAsDrive = "cs.showAsDrive";
}

/// <summary>The addresses at which each paired device was last reached (so a phone can be found without mDNS, e.g. on a network that blocks multicast).</summary>
public sealed class EndpointBook
{
    private readonly AppDatabase _db; private readonly int _perDevice;
    public EndpointBook(AppDatabase db, int perDevice = 6) { _db = db; _perDevice = perDevice; }

    public void Remember(string deviceId, Endpoint endpoint, long now)
    {
        if (endpoint.Port is <= 0 or > 65535) return;
        _db.Transaction((c, tx) =>
        {
            AppDatabase.Cmd(c, @"INSERT INTO endpoints(device_id,host,port,seen_at) VALUES($d,$h,$p,$t)
                ON CONFLICT(device_id,host,port) DO UPDATE SET seen_at=$t", tx, ("$d", deviceId), ("$h", endpoint.Host), ("$p", endpoint.Port), ("$t", now)).ExecuteNonQuery();
            AppDatabase.Cmd(c, @"DELETE FROM endpoints WHERE device_id=$d AND rowid NOT IN
                (SELECT rowid FROM endpoints WHERE device_id=$d ORDER BY seen_at DESC LIMIT $n)", tx, ("$d", deviceId), ("$n", _perDevice)).ExecuteNonQuery();
        });
    }

    public IReadOnlyList<Endpoint> For(string deviceId) => _db.Use(c =>
    {
        var l = new List<Endpoint>();
        using var cmd = AppDatabase.Cmd(c, "SELECT host, port FROM endpoints WHERE device_id=$d ORDER BY seen_at DESC", null, ("$d", deviceId));
        using var r = cmd.ExecuteReader();
        while (r.Read()) l.Add(new Endpoint((string)r["host"], (int)(long)r["port"]));
        return l;
    });

    public void Forget(string deviceId) => _db.Use(c => AppDatabase.Cmd(c, "DELETE FROM endpoints WHERE device_id=$d", null, ("$d", deviceId)).ExecuteNonQuery());
}
