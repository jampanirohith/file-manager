using System.Text;

namespace PersonalServer.App.Services;

/// <summary>A small rolling log in <c>logs\</c> (7 days). It records what the app did and what failed, never file names or contents.</summary>
public static class Log
{
    private static string? _dir; private static readonly object Gate = new(); private static readonly Queue<string> Tail = new();

    public static void Init(string dir)
    {
        _dir = dir; Directory.CreateDirectory(dir);
        try { foreach (var f in Directory.GetFiles(dir, "app-*.log")) if (File.GetLastWriteTimeUtc(f) < DateTime.UtcNow.AddDays(-7)) File.Delete(f); } catch (Exception) { }
    }

    public static void Info(string message) => Write("INFO ", message);
    public static void Warn(string message) => Write("WARN ", message);
    public static void Error(string message, Exception? e = null) => Write("ERROR", e is null ? message : $"{message}: {e.GetType().Name}: {e.Message}");

    private static void Write(string level, string message)
    {
        var line = $"{DateTime.Now:yyyy-MM-dd HH:mm:ss} {level} {message}";
        lock (Gate)
        {
            Tail.Enqueue(line); while (Tail.Count > 300) Tail.Dequeue();
            if (_dir is null) return;
            try { File.AppendAllText(Path.Combine(_dir, $"app-{DateTime.Now:yyyyMMdd}.log"), line + Environment.NewLine, Encoding.UTF8); } catch (Exception) { }
        }
    }

    public static IReadOnlyList<string> Recent(int count = 100) { lock (Gate) return Tail.Skip(Math.Max(0, Tail.Count - count)).ToList(); }
}
