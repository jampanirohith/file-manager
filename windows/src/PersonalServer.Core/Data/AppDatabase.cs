using System.Globalization;
using Microsoft.Data.Sqlite;

namespace PersonalServer.Core.Data;

/// <summary>The database was written by a newer version of this app. It is never opened (and never "downgraded"), so nothing is lost.</summary>
public sealed class DatabaseTooNewException : Exception
{
    public DatabaseTooNewException(int found, int supported) : base($"The data was written by a newer version of Personal Server (schema {found}, this version understands {supported}). Update the app instead of reinstalling an older one.") { }
}

/// <summary>
/// The one SQLite file that holds paired devices, settings, Common Storage history and drive letters (plan §10). One connection, guarded by a lock:
/// the app's traffic is small and this keeps every write ordered. WAL journal so a crash or power loss leaves the last committed state.
/// A file that fails its integrity check is moved aside (never deleted) and a fresh one is started, and <see cref="RecoveredFromDamage"/> tells the UI.
/// </summary>
public sealed class AppDatabase : IDisposable
{
    public const int SchemaVersion = 1;
    private readonly SqliteConnection _c;
    private readonly object _lock = new();
    private bool _disposed;

    public string Path { get; }
    public bool RecoveredFromDamage { get; private set; }
    public string? DamagedCopy { get; private set; }

    private AppDatabase(string path, SqliteConnection c) { Path = path; _c = c; }

    public static AppDatabase Open(string path)
    {
        bool memory = path == ":memory:";
        string? damaged = null;
        if (!memory)
        {
            Directory.CreateDirectory(System.IO.Path.GetDirectoryName(System.IO.Path.GetFullPath(path))!);
            if (File.Exists(path) && !LooksHealthy(path)) damaged = MoveAside(path);
        }
        var c = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Mode = SqliteOpenMode.ReadWriteCreate, Pooling = false, ForeignKeys = true }.ToString());
        c.Open();
        var db = new AppDatabase(path, c) { DamagedCopy = damaged, RecoveredFromDamage = damaged is not null };
        try
        {
            db.Exec("PRAGMA busy_timeout = 5000");
            if (!memory) db.Exec("PRAGMA journal_mode = WAL");
            db.Exec("PRAGMA synchronous = NORMAL");
            db.Migrate();
        }
        catch (Exception) { db.Dispose(); throw; }
        return db;
    }

    private static bool LooksHealthy(string path)
    {
        try
        {
            using var c = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Mode = SqliteOpenMode.ReadWrite, Pooling = false }.ToString());
            c.Open();
            using var cmd = c.CreateCommand(); cmd.CommandText = "PRAGMA quick_check";
            var r = cmd.ExecuteScalar() as string;
            if (r != "ok") return false;
            cmd.CommandText = "PRAGMA user_version";
            return true;
        }
        catch (SqliteException) { return false; }
    }

    private static string MoveAside(string path)
    {
        var stamp = DateTime.UtcNow.ToString("yyyyMMdd-HHmmss", CultureInfo.InvariantCulture);
        var target = path + ".damaged-" + stamp;
        int n = 1; while (File.Exists(target)) target = path + ".damaged-" + stamp + "-" + n++;
        File.Move(path, target);
        foreach (var ext in new[] { "-wal", "-shm" }) if (File.Exists(path + ext)) { try { File.Move(path + ext, target + ext); } catch (IOException) { } }
        return target;
    }

    private void Migrate()
    {
        int version = Convert.ToInt32(Scalar("PRAGMA user_version"), CultureInfo.InvariantCulture);
        if (version > SchemaVersion) throw new DatabaseTooNewException(version, SchemaVersion);
        if (version < 1)
        {
            using var tx = _c.BeginTransaction();
            foreach (var sql in V1) Exec(sql, tx);
            Exec("PRAGMA user_version = 1", tx);
            tx.Commit();
        }
    }

    private static readonly string[] V1 =
    {
        "CREATE TABLE settings(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
        @"CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, public_key BLOB NOT NULL, paired_at INTEGER NOT NULL,
            common_storage INTEGER NOT NULL DEFAULT 0, may_change INTEGER NOT NULL DEFAULT 0, may_browse INTEGER NOT NULL DEFAULT 1, last_seen INTEGER NOT NULL DEFAULT 0)",
        @"CREATE TABLE endpoints(
            device_id TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, seen_at INTEGER NOT NULL,
            PRIMARY KEY(device_id, host, port))",
        @"CREATE TABLE cs_entries(
            path TEXT PRIMARY KEY NOT NULL, is_dir INTEGER NOT NULL, deleted INTEGER NOT NULL, size INTEGER NOT NULL, mtime INTEGER NOT NULL,
            hash TEXT NOT NULL, vv TEXT NOT NULL, author TEXT NOT NULL, deleted_at INTEGER NOT NULL, synced_with TEXT NOT NULL)",
        "CREATE TABLE drive_letters(key TEXT PRIMARY KEY NOT NULL, letter TEXT NOT NULL UNIQUE)",
    };

    // ---- Helpers (all take the lock) -----------------------------------------------------------------------------

    private void Exec(string sql, SqliteTransaction? tx = null)
    {
        using var cmd = _c.CreateCommand(); cmd.CommandText = sql; cmd.Transaction = tx; cmd.ExecuteNonQuery();
    }

    private object? Scalar(string sql)
    {
        using var cmd = _c.CreateCommand(); cmd.CommandText = sql; return cmd.ExecuteScalar();
    }

    /// <summary>Runs <paramref name="work"/> with the connection while no other thread uses it.</summary>
    public T Use<T>(Func<SqliteConnection, T> work)
    {
        lock (_lock)
        {
            if (_disposed) throw new ObjectDisposedException(nameof(AppDatabase));
            return work(_c);
        }
    }

    public void Use(Action<SqliteConnection> work) => Use<object?>(c => { work(c); return null; });

    /// <summary>All-or-nothing: if <paramref name="work"/> throws, none of its changes are kept.</summary>
    public void Transaction(Action<SqliteConnection, SqliteTransaction> work) => Use(c =>
    {
        using var tx = c.BeginTransaction();
        work(c, tx);
        tx.Commit();
    });

    public static SqliteCommand Cmd(SqliteConnection c, string sql, SqliteTransaction? tx, params (string, object?)[] args)
    {
        var cmd = c.CreateCommand(); cmd.CommandText = sql; cmd.Transaction = tx;
        foreach (var (n, v) in args) cmd.Parameters.AddWithValue(n, v ?? DBNull.Value);
        return cmd;
    }

    public void Dispose()
    {
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            try { using var cmd = _c.CreateCommand(); cmd.CommandText = "PRAGMA wal_checkpoint(TRUNCATE)"; cmd.ExecuteNonQuery(); } catch (Exception) { }
            _c.Dispose();
        }
    }
}
