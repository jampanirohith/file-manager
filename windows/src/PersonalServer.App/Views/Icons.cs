using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Media;
using System.Windows.Shapes;

namespace PersonalServer.App.Views;

/// <summary>Draws the icons whose shapes are in <see cref="IconData"/>. A shape that can't be read is left out rather than stopping the page it is on.</summary>
public static class Icons
{
    private static readonly Dictionary<string, Geometry> Cache = new();

    private static Geometry Outline(string name)
    {
        lock (Cache)
        {
            if (Cache.TryGetValue(name, out var cached)) return cached;
            Geometry g;
            try
            {
                var text = IconData.Paths.TryGetValue(name, out var d) ? d : IconData.Paths["info"];
                g = Geometry.Parse(IconData.Normalize(text)); g.Freeze();
            }
            catch (Exception e) { Services.Log.Warn($"The icon {name} couldn't be read: {e.Message}"); g = Geometry.Empty; }
            Cache[name] = g; return g;
        }
    }

    /// <summary>An icon of the given size. With a colour name it follows the theme; with null it takes the colour of the button it is in (so it changes with hover and selection).</summary>
    public static FrameworkElement Make(string name, double size = 24, string? brushKey = "Text2Brush")
    {
        var path = new System.Windows.Shapes.Path { Data = Outline(name), Stretch = Stretch.None };
        if (brushKey is null)
            path.SetBinding(System.Windows.Shapes.Shape.FillProperty, new Binding("Foreground") { RelativeSource = new RelativeSource(RelativeSourceMode.FindAncestor, typeof(Control), 1) });
        else path.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, brushKey);
        var canvas = new Canvas { Width = 24, Height = 24 };
        canvas.Children.Add(path);
        return new Viewbox { Width = size, Height = size, Child = canvas, IsHitTestVisible = false, VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Center };
    }

    /// <summary>
    /// An icon with a small status badge in its lower right corner, the way Google Drive for desktop marks files: <c>check</c> (green) = kept on this PC and
    /// available without the other device; <c>cloud</c> = stays on the device and is fetched when opened. Drawn inside the app only, nothing is added to Explorer.
    /// </summary>
    public static FrameworkElement Badged(FrameworkElement icon, double size, string badge, string tip)
    {
        double d = Math.Round(size * 0.42);
        var disc = new Border { Width = d, Height = d, CornerRadius = new CornerRadius(d / 2), BorderThickness = new Thickness(2), HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Bottom, Margin = new Thickness(0, 0, -2, -2) };
        disc.SetResourceReference(Border.BorderBrushProperty, "SurfaceBrush");
        if (badge == "check") { disc.SetResourceReference(Border.BackgroundProperty, "OfflineBrush"); disc.Child = Make("check", d * 0.78, "OnOfflineBrush"); }
        else { disc.SetResourceReference(Border.BackgroundProperty, "RaisedBrush"); disc.Child = Make("cloud", d * 0.74, "AccentBrush"); }
        var g = new Grid { Width = size, Height = size, ToolTip = tip, VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Left };
        g.Children.Add(icon); g.Children.Add(disc);
        System.Windows.Automation.AutomationProperties.SetHelpText(g, tip);
        return g;
    }

    private static string Cap(string kind) => kind switch { "tablet" => "Tablet", "laptop" => "Laptop", "desktop" => "Desktop", _ => "Phone" };

    /// <summary>A device's icon in a tinted circle: blue phone, green tablet, amber laptop, purple PC.</summary>
    public static FrameworkElement Kind(string kind, double size = 44)
    {
        var k = Cap(kind);
        var b = new Border { Width = size, Height = size, CornerRadius = new CornerRadius(size / 2), Child = Make(IconData.ForKind(kind), size * 0.52, "Kind" + k + "Fg"), VerticalAlignment = VerticalAlignment.Center };
        b.SetResourceReference(Border.BackgroundProperty, "Kind" + k + "Bg");
        return b;
    }
}
