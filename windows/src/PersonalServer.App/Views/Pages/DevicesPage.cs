using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using PersonalServer.App.Services;
using PersonalServer.Core.Drives;
using PersonalServer.Core.Hub;
using PersonalServer.Filesystem;

namespace PersonalServer.App.Views.Pages;

/// <summary>Your devices as a list, the way Drive lists files: an icon for what each one is, its name and state, what it may do, its drive, and a menu.</summary>
public sealed class DevicesPage : Page
{
    private bool _asked;                 // the question about the firewall is on screen (Windows is showing its permission prompt)

    public DevicesPage(PageContext ctx) : base(ctx) { }
    public override string Title => "Devices";

    public override UIElement Build(AppState s)
    {
        var page = new StackPanel();
        Grid.SetIsSharedSizeScope(page, true);
        void Add(UIElement? e, double gap = 12) { if (e is null) return; if (page.Children.Count > 0 && e is FrameworkElement fe) fe.Margin = new Thickness(0, gap, 0, 0); page.Children.Add(e); }

        // Things that need the owner come first.
        foreach (var r in s.Requests) Add(Cards.Request(Host, r));
        if (s.Peers.Count > 0 && s.Host.RemoteDrives && s.Host.WinFspMissing is { } missing)
            Add(Cards.Banner("warning", "WarnBrush", "Install WinFsp to see your devices as drives", "It is free and takes a minute. " + missing,
                Ui.Button("Get WinFsp", () => Ui.Open(WinFspMounter.DownloadPage), Btn.Primary), Ui.Button("I installed it", () => Host.RetryDrives(), Btn.Quiet)));
        if (s.Peers.Count > 0 && s.Host.FirewallOpen == false)
            Add(Cards.Banner("warning", "WarnBrush", "Windows Firewall is blocking other devices", "One permission prompt adds a rule for private networks only.",
                Ui.Button(_asked ? "Waiting…" : "Allow", AllowFirewall, Btn.Primary)));

        if (s.Peers.Count == 0) { Add(Empty(), page.Children.Count > 0 ? 24 : 0); return page; }

        var list = new StackPanel(); list.Children.Add(HeaderRow());
        list.Children.Add(Ui.Divider());
        foreach (var p in s.Peers.OrderByDescending(p => p.Online).ThenBy(p => p.Device.Name, StringComparer.OrdinalIgnoreCase))
        {
            list.Children.Add(DeviceRow(p, s.DriveOf(p.Device.DeviceId), s));
            list.Children.Add(Ui.Divider());
        }
        Add(list, page.Children.Count > 0 ? 20 : 0);
        if (s.Drives.Any(x => x.Mounted)) Add(Ui.Text("A cloud on a device means its files stay on the device and open from it when you use them. Common Storage is kept on this PC.", Tx.Caption), 12);

        if (s.Host.Uploads.Count > 0) Add(Uploads(s), 28);
        return page;
    }

    private void AllowFirewall()
    {
        _asked = true; Refresh();
        var d = Application.Current.Dispatcher;
        Task.Run(() => Host.AllowFirewall()).ContinueWith(t => d.BeginInvoke(new Action(() =>
        {
            _asked = false;
            if (!t.Result) Ui.Message(Ctx.Owner, "Windows Firewall", "The rule wasn't added. Windows asks for permission once; choose Yes to allow it.");
            Refresh();
        })));
    }

    private UIElement Empty()
    {
        var icons = Ui.HStack(18, Icons.Kind("phone", 72), Icons.Kind("tablet", 72), Icons.Kind("laptop", 72));
        icons.HorizontalAlignment = HorizontalAlignment.Center;
        var title = Ui.Text("Add your first device", Tx.Heading); title.HorizontalAlignment = HorizontalAlignment.Center; title.FontSize = 20;
        var sub = Ui.Text("See a phone, tablet or PC as a drive in File Explorer.", Tx.Secondary); sub.TextAlignment = TextAlignment.Center; sub.HorizontalAlignment = HorizontalAlignment.Center;
        var add = Ui.IconTextButton("add", "Add device", () => Ctx.Go(Section.AddDevice), Btn.Primary); add.HorizontalAlignment = HorizontalAlignment.Center;
        var box = Ui.VStack(14, icons, title, sub, add);
        box.Margin = new Thickness(0, 64, 0, 0);
        return box;
    }

    private static Grid RowGrid()
    {
        var g = new Grid();
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(60) });                                               // icon
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star), MinWidth = 120 });             // name and state
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto, SharedSizeGroup = "access" });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto, SharedSizeGroup = "drive" });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(48) });                                               // menu
        return g;
    }

    private static UIElement HeaderRow()
    {
        var g = RowGrid(); g.Margin = new Thickness(0, 0, 0, 8);
        void Head(string text, int col) { var t = Ui.Text(text, Tx.Caption, wrap: false); t.FontWeight = FontWeights.Medium; Grid.SetColumn(t, col); g.Children.Add(t); }
        Head("Name", 1); Head("Access", 2); Head("Drive", 3);
        if (g.Children[1] is FrameworkElement access) access.Margin = new Thickness(0, 0, 24, 0);
        return g;
    }

    private UIElement DeviceRow(PeerInfo p, DriveRow? drive, AppState s)
    {
        var d = p.Device;
        var g = RowGrid();
        FrameworkElement badge = Icons.Kind(p.Kind, 44);
        if (drive is { Mounted: true }) badge = Icons.Badged(badge, 44, "cloud", "Its files stay on the device and open from it when you use them");
        Grid.SetColumn(badge, 0); badge.HorizontalAlignment = HorizontalAlignment.Left; g.Children.Add(badge);

        var dot = Ui.Dot(Cards.DotFor(p), 8); dot.Margin = new Thickness(0, 0, 8, 0);
        var state = Ui.Text(Cards.PeerLine(p, drive), Tx.Secondary, wrap: false);
        var names = Ui.VStack(3, Ui.Text(d.Name, Tx.Strong, wrap: false), Ui.HStack(0, dot, state));
        names.VerticalAlignment = VerticalAlignment.Center; Grid.SetColumn(names, 1); g.Children.Add(names);

        var chips = Ui.HStack(6, Cards.AccessChips(d).ToArray());
        UIElement access = chips.Children.Count > 0 ? chips : Ui.Text("No access yet", Tx.Caption, wrap: false);
        ((FrameworkElement)access).VerticalAlignment = VerticalAlignment.Center; ((FrameworkElement)access).Margin = new Thickness(0, 0, 24, 0);
        Grid.SetColumn(access, 2); g.Children.Add(access);

        if (drive is { Mounted: true, Letter: { } l })
        {
            var open = Ui.IconTextButton("folder_open", $"Open {l}:", () => Ui.Open(l + ":\\"), Btn.Tonal, $"Open drive {l} for {d.Name}");
            open.VerticalAlignment = VerticalAlignment.Center; open.Margin = new Thickness(0, 0, 8, 0); Grid.SetColumn(open, 3); g.Children.Add(open);
        }

        var more = Ui.IconButton("more", () => { }, $"More for {d.Name}");
        more.Click += (_, _) => Ui.ShowMenu(more, close => MenuFor(p, drive, s, close));
        more.VerticalAlignment = VerticalAlignment.Center; Grid.SetColumn(more, 4); g.Children.Add(more);

        UIElement body = g;
        if (p.Sync.Running && p.Sync.Progress is { Total: > 0 } pr)
        {
            var bar = Ui.Progress((double)pr.Done / pr.Total); bar.Margin = new Thickness(60, 8, 48, 0);
            body = Ui.VStack(0, g, bar);
        }
        var row = new Border { Padding = new Thickness(8, 10, 0, 10), CornerRadius = new CornerRadius(12), Child = body };
        row.SetResourceReference(FrameworkElement.StyleProperty, "PsListRow");
        row.MouseLeftButtonDown += (_, e) => { if (e.ClickCount == 2 && drive is { Mounted: true, Letter: { } letter }) Ui.Open(letter + ":\\"); };
        return row;
    }

    /// <summary>Everything that can be done to one device, in a menu.</summary>
    private IReadOnlyList<UIElement> MenuFor(PeerInfo p, DriveRow? drive, AppState s, Action close)
    {
        var d = p.Device; string id = d.DeviceId; var items = new List<UIElement>();
        if (drive is { Mounted: true, Letter: { } l }) items.Add(Ui.MenuItem("folder_open", $"Open drive {l}:", () => Ui.Open(l + ":\\"), close));
        if (d.CommonStorage) items.Add(Ui.MenuItem("sync", "Sync now", () => Host.SyncNow(id), close));
        if (items.Count > 0) items.Add(Ui.MenuLine());
        items.Add(Ui.MenuLabel("This device may"));
        items.Add(Ui.MenuItem(null, "Browse this PC", () => Host.SetPermissions(id, mayBrowse: !Now(d).MayBrowse), close, check: d.MayBrowse));
        items.Add(Ui.MenuItem(null, "Change files on this PC", () => Host.SetPermissions(id, mayChange: !Now(d).MayChange), close, check: d.MayChange));
        items.Add(Ui.MenuItem(null, "Keep Common Storage in sync", () => Host.SetPermissions(id, commonStorage: !Now(d).CommonStorage), close, check: d.CommonStorage));
        items.Add(Ui.MenuLine());
        items.Add(Ui.MenuLabel("Icon"));
        items.Add(Ui.MenuKinds(p.Kind, k => Host.SetKind(id, k), close));
        items.Add(Ui.MenuItem("edit", "Rename…", () => Rename(d), close));
        if (drive is { Mounted: true, Letter: { } letter }) items.Add(Ui.MenuItem("folder", "Drive letter…", () => ChangeLetter(d, letter), close));
        items.Add(Ui.MenuLine());
        items.Add(Ui.MenuItem("delete", "Remove device…", () => Remove(d), close, danger: true));
        return items;
    }

    /// <summary>The device as it is now (the menu may have been open while something changed).</summary>
    private Protocol.TrustedDevice Now(Protocol.TrustedDevice d) => Host.State().Peers.FirstOrDefault(x => x.Device.DeviceId == d.DeviceId)?.Device ?? d;

    private void Rename(Protocol.TrustedDevice d)
    {
        var name = Ui.Prompt(Ctx.Owner, "Rename device", "Name", d.Name, "Save");
        if (name is not null && name != d.Name) Host.RenameDevice(d.DeviceId, name);
    }

    private void ChangeLetter(Protocol.TrustedDevice d, char current)
    {
        var t = Ui.Prompt(Ctx.Owner, "Drive letter", "Letter, D to Z", current.ToString(), "Change", 1);
        if (t is null) return;
        if (t.Length != 1 || !char.IsLetter(t[0])) { Ui.Message(Ctx.Owner, "Drive letter", "Type one letter, D to Z."); return; }
        var letter = char.ToUpperInvariant(t[0]);
        if (letter == current) return;
        var owner = Ctx.Owner;
        Host.ChangeLetter(d.DeviceId, letter, why => { if (why is not null) Ui.Message(owner, "Drive letter", why); });
    }

    private void Remove(Protocol.TrustedDevice d)
    {
        if (Ui.Confirm(Ctx.Owner, "Remove this device?", $"{d.Name} will no longer be able to reach this PC, and its drive disappears from File Explorer. Files on both devices stay where they are.", "Remove", danger: true))
            Host.RemoveDevice(d.DeviceId);
    }

    private UIElement Uploads(AppState s)
    {
        var head = Ui.Text($"Waiting to be sent ({s.Host.Uploads.Count})", Tx.Heading); head.Margin = new Thickness(4, 0, 0, 8);
        var list = new StackPanel(); list.Children.Add(head);
        foreach (var j in s.Host.Uploads)
        {
            string state = j.State switch { JobState.NeedsAttention => "Couldn't be sent: " + (j.Error ?? "unknown problem"), JobState.Uploading => "Sending…", _ => "Waiting" };
            var job = j;
            UIElement? actions = j.State == JobState.NeedsAttention
                ? Ui.HStack(4, Ui.Button("Try again", () => Host.RetryUploads(job.DeviceId), Btn.Quiet), Ui.Button("Discard", () =>
                {
                    if (Ui.Confirm(Ctx.Owner, "Discard this file?", $"“{job.Name}” was never delivered to {job.DeviceName}. Discarding deletes the copy kept on this PC.", "Discard", danger: true)) Host.DiscardUpload(job.DeviceId, job.JobId);
                }, Btn.Danger)) : null;
            var texts = Ui.VStack(2, Ui.Text(j.Name, Tx.Body, wrap: false), Ui.Text($"to {j.DeviceName} · {Fmt.Size(j.Size)} · {state}", Tx.Secondary, wrap: false));
            var row = Ui.Line(texts, actions); row.Margin = new Thickness(8, 10, 0, 10);
            list.Children.Add(row); list.Children.Add(Ui.Divider());
        }
        return list;
    }
}
