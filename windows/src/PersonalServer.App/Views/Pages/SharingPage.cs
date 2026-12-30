using System.Windows;
using System.Windows.Controls;
using PersonalServer.App.Services;
using PersonalServer.Core.Hub;

namespace PersonalServer.App.Views.Pages;

/// <summary>This PC, as your devices see it: the master switch, and which places (your user folder first, then other drives) they may open.</summary>
public sealed class SharingPage : Page
{
    public SharingPage(PageContext ctx) : base(ctx) { }
    public override string Title => "This PC";
    public override double MaxWidth => 780;

    public override UIElement Build(AppState s)
    {
        var h = s.Host; var page = new StackPanel();
        void Add(UIElement? e, double gap = 20) { if (e is null) return; if (page.Children.Count > 0 && e is FrameworkElement fe) fe.Margin = new Thickness(0, gap, 0, 0); page.Children.Add(e); }

        var badge = Icons.Kind(h.Kind, 56);
        var texts = Ui.VStack(3, Ui.Text(h.DeviceName, Tx.Strong, wrap: false),
            Ui.Text(h.SharingEnabled ? "Your devices can open the places you choose below." : "Not available to any device.", Tx.Secondary, wrap: false));
        texts.VerticalAlignment = VerticalAlignment.Center;
        var left = new Grid();
        left.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(72) });
        left.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        Grid.SetColumn(texts, 1); left.Children.Add(badge); left.Children.Add(texts);
        var head = Ui.Line(left, Ui.Switch(h.SharingEnabled, on => Host.SetSharing(on), "Make this PC available to my devices"));
        Add(Ui.Card(head, 20), 0);

        var rows = new List<UIElement?>();
        foreach (var v in h.Volumes)
        {
            var vol = v;
            var icon = new Border { Width = 36, Height = 36, CornerRadius = new CornerRadius(18), Child = Icons.Make(vol.Key.StartsWith('u') ? "folder_shared" : "folder", 20, "Text2Brush"), Margin = new Thickness(0, 0, 14, 0) };
            icon.SetResourceReference(Border.BackgroundProperty, "HighBrush");
            var t = Ui.VStack(1, Ui.Text(vol.Label, Tx.Body, wrap: false), Ui.Text(vol.Root, Tx.Secondary, wrap: false));
            var seg = Ui.Segments("vol-" + vol.Key, new[] { "Off", "View only", "View and edit" }, (int)vol.Mode, i => Host.SetVolumeMode(vol.Key, (VolumeMode)i), enabled: h.SharingEnabled);
            var row = Ui.Line(Ui.HStack(0, icon, t), seg); row.Margin = new Thickness(0, 10, 0, 10);
            rows.Add(row);
        }
        if (rows.Count == 0) rows.Add(Cards.Note("Nothing to offer right now."));
        Add(Cards.Group("Places your devices may open", rows.ToArray()));
        Add(Ui.Text("Windows itself, program settings (AppData) and sign-in keys are never shared. “View and edit” also needs the device to be allowed to change files (the ⋮ menu on Devices); deleted files go to the Recycle Bin.", Tx.Caption), 12);
        return page;
    }
}
