using System.Text.RegularExpressions;

namespace PersonalServer.Protocol;

/// <summary>
/// What kind of device a paired device is, so it can be shown with the right picture (phone, tablet, laptop or desktop PC). The pairing exchange carries only a name,
/// so the kind is worked out from the name ("moto pad 60 pro" is a tablet, "LAPTOP-7K2" a laptop) and the owner can always correct it.
/// </summary>
public static class DeviceKinds
{
    public const string Phone = "phone", Tablet = "tablet", Laptop = "laptop", Desktop = "desktop";
    public static readonly IReadOnlyList<string> All = new[] { Phone, Tablet, Laptop, Desktop };

    public static string Label(string kind) => kind switch { Tablet => "Tablet", Laptop => "Laptop", Desktop => "Desktop PC", _ => "Phone" };

    /// <summary>One of the four kinds, or an empty string when <paramref name="raw"/> isn't one.</summary>
    public static string Normalize(string? raw) => (raw ?? "").Trim().ToLowerInvariant() switch
    {
        "phone" => Phone, "tablet" => Tablet, "laptop" => Laptop, "desktop" => Desktop, _ => "",
    };

    private static readonly Regex LaptopWords = new(
        @"(laptop|notebook|\w*book\d*\b|thinkpad|ideapad|\byoga\b|victus|\bomen\b|pavilion|spectre|elitebook|probook|inspiron|latitude|\bxps\b|alienware|\blegion\b|\bloq\b|\bnitro\b|\bpredator\b|\baspire\b|\bswift\b|\bgram\b|\bnb[-_ ]|[-_ ]nb\b)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant | RegexOptions.Compiled);
    private static readonly Regex DesktopWords = new(
        @"(desktop|workstation|\bimac\b|mac ?mini|mac ?studio|\bpc\b|[-_ ]pc\b|\btower\b|all-in-one|\bnuc\b)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant | RegexOptions.Compiled);
    private static readonly Regex TabletWords = new(
        @"(\btablet\b|\btab\b|\bpad\b|ipad|matepad|mediapad|\btab[ -]?[a-z]?\d|\bsm-[xt]\d|\btb[-_ ]?[a-z]?\d|fire ?hd|\bslate\b)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant | RegexOptions.Compiled);

    /// <summary>The most likely kind for a device with this name. Phones are the default.</summary>
    public static string Guess(string? name)
    {
        var n = name ?? "";
        if (LaptopWords.IsMatch(n)) return Laptop;
        if (DesktopWords.IsMatch(n)) return Desktop;
        if (TabletWords.IsMatch(n)) return Tablet;
        return Phone;
    }
}
