using System.Globalization;

namespace PersonalServer.App.Views;

/// <summary>Plain wording for sizes and times. Nothing here knows about the UI toolkit.</summary>
public static class Fmt
{
    public static string Size(long bytes)
    {
        if (bytes < 0) bytes = 0;
        string[] unit = { "bytes", "KB", "MB", "GB", "TB" };
        double v = bytes; int i = 0;
        while (v >= 1024 && i < unit.Length - 1) { v /= 1024; i++; }
        return i == 0 ? $"{bytes} bytes" : string.Format(CultureInfo.CurrentCulture, v >= 100 ? "{0:0} {1}" : "{0:0.#} {1}", v, unit[i]);
    }

    public static string Count(int n, string one, string many) => n == 1 ? $"1 {one}" : $"{n.ToString("N0", CultureInfo.CurrentCulture)} {many}";

    /// <summary>"just now", "5 minutes ago", "yesterday", or the date. <paramref name="unixMs"/> of 0 means never.</summary>
    public static string Ago(long unixMs, long? nowMs = null)
    {
        if (unixMs <= 0) return "never";
        var now = nowMs ?? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var s = (now - unixMs) / 1000;
        if (s < 45) return "just now";
        if (s < 90) return "a minute ago";
        if (s < 45 * 60) return $"{(s + 30) / 60} minutes ago";
        if (s < 90 * 60) return "an hour ago";
        if (s < 22 * 3600) return $"{(s + 1800) / 3600} hours ago";
        if (s < 36 * 3600) return "yesterday";
        if (s < 7 * 86400) return $"{(s + 43200) / 86400} days ago";
        return DateTimeOffset.FromUnixTimeMilliseconds(unixMs).ToLocalTime().ToString("d MMM yyyy", CultureInfo.CurrentCulture);
    }

    public static string Countdown(long msLeft)
    {
        if (msLeft < 0) msLeft = 0;
        var s = (msLeft + 999) / 1000;
        return $"{s / 60}:{s % 60:00}";
    }

    /// <summary>A device ID is long; this shows the first part in groups so it can be compared by eye.</summary>
    public static string ShortId(string id) => id.Length <= 16 ? id : string.Join(" ", Enumerable.Range(0, 4).Select(i => id.Substring(i * 4, 4)));
}
