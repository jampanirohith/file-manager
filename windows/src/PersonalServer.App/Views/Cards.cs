using System.Windows;
using System.Windows.Controls;
using PersonalServer.App.Services;
using PersonalServer.Core.Drives;
using PersonalServer.Core.Hub;

namespace PersonalServer.App.Views;

/// <summary>Pieces used by more than one screen (the tray panel and the pages).</summary>
public static class Cards
{
    /// <summary>A titled card whose rows are separated by thin lines.</summary>
    public static UIElement Group(string? title, params UIElement?[] rows)
    {
        var inner = new StackPanel(); bool first = true;
        foreach (var r in rows) { if (r is null) continue; if (!first) inner.Children.Add(Ui.Divider()); inner.Children.Add(r); first = false; }
        var card = Ui.Card(inner, 0); card.Padding = new Thickness(20, 4, 20, 4);
        if (title is null) return card;
        var h = Ui.Text(title, Tx.Heading); h.Margin = new Thickness(4, 0, 0, 10);
        return Ui.VStack(0, h, card);
    }

    /// <summary>A single sentence in a quiet colour (or an amber one for something that needs the owner).</summary>
    public static TextBlock Note(string text, bool warn = false)
    {
        var t = warn ? Ui.Colored(text, "WarnBrush") : Ui.Text(text, Tx.Secondary);
        t.Margin = new Thickness(0, 12, 0, 12); return t;
    }

    /// <summary>A message across the top of a page with an icon, a title, a sentence and up to two buttons.</summary>
    public static UIElement Banner(string icon, string iconBrush, string title, string? detail, params UIElement?[] actions)
    {
        var ic = Icons.Make(icon, 24, iconBrush); ic.VerticalAlignment = VerticalAlignment.Top; ic.Margin = new Thickness(0, 2, 16, 0);
        var texts = Ui.VStack(2, Ui.Text(title, Tx.Strong), string.IsNullOrEmpty(detail) ? null : Ui.Text(detail, Tx.Secondary));
        var left = new Grid();
        left.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        left.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        Grid.SetColumn(texts, 1); left.Children.Add(ic); left.Children.Add(texts);
        var body = new StackPanel(); body.Children.Add(left);
        var btns = actions.Where(a => a is not null).ToArray();
        if (btns.Length > 0)
        {
            var row = Ui.HStack(8, btns); row.Margin = new Thickness(40, 12, 0, 0); body.Children.Add(row);
        }
        return Ui.Card(body, 18, "RaisedBrush");
    }

    /// <summary>A question from a device. Nothing happens until one of the two buttons is pressed.</summary>
    public static UIElement Request(AppHost host, PermissionRequest r) =>
        Banner("info", "AccentBrush", r.Title, r.Detail,
            Ui.Button(r.AllowLabel, () => host.Resolve(r.Id, true), Btn.Primary),
            Ui.Button(r.DenyLabel, () => host.Resolve(r.Id, false), Btn.Quiet));

    /// <summary>"Connected", "On this network", "Last seen 5 minutes ago", plus what is syncing.</summary>
    public static string PeerLine(PeerInfo p, DriveRow? drive)
    {
        string where = p.Connected ? "Connected" : p.Online ? "On this network" : p.LastSeen > 0 ? "Last seen " + Fmt.Ago(p.LastSeen) : "Not seen yet";
        if (p.Sync.Running)
            where += p.Sync.Progress is { Total: > 0 } pr ? $" · syncing {pr.Done} of {pr.Total}" : " · syncing";
        else if (p.Device.CommonStorage && p.Sync.Problem is { Length: > 0 } && p.Online) where += " · sync problem";
        if (drive is { Mounted: true, Letter: { } l }) where += $" · drive {l}:";
        return where;
    }

    public static string DotFor(PeerInfo p) => p.Connected ? "OkBrush" : p.Online ? "AccentBrush" : "Text3Brush";

    /// <summary>What a device may do on this PC, as small labels.</summary>
    public static IEnumerable<UIElement> AccessChips(Protocol.TrustedDevice d)
    {
        if (d.MayBrowse) yield return Ui.Chip("Browse");
        if (d.MayChange) yield return Ui.Chip("Edit");
        if (d.CommonStorage) yield return Ui.Chip("Common Storage");
    }

    /// <summary>The words for a menu's top line.</summary>
    public static string KindName(string kind) => kind switch { "tablet" => "Tablet", "laptop" => "Laptop", "desktop" => "Computer", _ => "Phone" };
}
