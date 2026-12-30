using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using PersonalServer.App.Services;
using PersonalServer.App.Views.Pages;
using PersonalServer.Core.Hub;

namespace PersonalServer.App.Views;

public enum Section { Devices, AddDevice, CommonStorage, ThisPc, Settings }

/// <summary>What a page may do besides reading the state: ask for a redraw, go to another page, and use the host's actions.</summary>
public sealed record PageContext(AppHost Host, Window Owner, Action Refresh, Action<Section> Go);

public abstract class Page : IDisposable
{
    protected PageContext Ctx { get; }
    protected AppHost Host => Ctx.Host;
    protected Page(PageContext ctx) { Ctx = ctx; }
    public abstract string Title { get; }
    /// <summary>The widest the page gets, in pixels; 0 means it uses all the room.</summary>
    public virtual double MaxWidth => 0;
    /// <summary>What sits at the right end of the title line.</summary>
    public virtual UIElement? Actions(AppState s) => null;
    public abstract UIElement Build(AppState s);
    public virtual void Dispose() { }
    protected void Refresh() => Ctx.Refresh();
}

/// <summary>
/// The window, laid out like Google Drive: a top bar with the logo and how things are, a left rail with the big "Add device" button and the pages, and a rounded white work area.
/// It is built from code, redraws a page only when something it shows changed, and leaves a page alone while you are typing in it or a menu is open.
/// It never reads the database or the network: everything comes from the finished snapshot the host keeps.
/// </summary>
public sealed class MainWindow : Window
{
    private readonly AppHost _host; private readonly PageContext _ctx;
    private readonly ScrollViewer _scroll = new(); private readonly Border _pill = new(); private readonly ContentControl _avatar = new();
    private readonly Dictionary<Section, RadioButton> _navButtons = new();
    private Page? _page; private Section _section = Section.Devices; private string? _chromeKey;

    public Section Current => _section;

    public MainWindow(AppHost host)
    {
        _host = host;
        _ctx = new PageContext(host, this, () => Rebuild(resetScroll: false), s => Go(s));
        Title = "Personal Server"; Width = 1100; Height = 720; MinWidth = 820; MinHeight = 560;
        WindowStartupLocation = WindowStartupLocation.CenterScreen;
        FontFamily = Theme.TextFont; UseLayoutRounding = true; TextOptions.SetTextFormattingMode(this, TextFormattingMode.Display);
        SetResourceReference(BackgroundProperty, "BgBrush"); SetResourceReference(ForegroundProperty, "TextBrush");
        try { using var s = typeof(MainWindow).Assembly.GetManifestResourceStream("app.ico"); if (s is not null) Icon = BitmapFrame.Create(s, BitmapCreateOptions.None, BitmapCacheOption.OnLoad); } catch (Exception) { }

        var root = new Grid();
        root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(64) });
        root.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        // Top bar: logo and name, how things are, and the two round buttons.
        var bar = new Grid();
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(248) });
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var brand = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(20, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center };
        if (Logo() is { } logo) brand.Children.Add(new Image { Source = logo, Width = 32, Height = 32, Margin = new Thickness(0, 0, 12, 0), SnapsToDevicePixels = true });
        var name = Ui.Text("Personal Server", Tx.Title, wrap: false); name.FontSize = 20; name.VerticalAlignment = VerticalAlignment.Center; brand.Children.Add(name);
        bar.Children.Add(brand);
        _pill.CornerRadius = new CornerRadius(24); _pill.Height = 48; _pill.Padding = new Thickness(18, 0, 18, 0); _pill.HorizontalAlignment = HorizontalAlignment.Left; _pill.MaxWidth = 760; _pill.Margin = new Thickness(0, 0, 16, 0);
        Ui.Bind(_pill, Border.BackgroundProperty, "HighBrush");
        Grid.SetColumn(_pill, 1); bar.Children.Add(_pill);
        var tools = Ui.HStack(4, Ui.IconButton("settings", () => Go(Section.Settings), "Settings"), _avatar);
        tools.Margin = new Thickness(0, 0, 16, 0); tools.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(tools, 2); bar.Children.Add(tools);
        root.Children.Add(bar);

        // Left rail.
        var body = new Grid();
        body.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(248) });
        body.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        var rail = new StackPanel { Margin = new Thickness(12, 4, 12, 0) };
        var add = new Button { Content = Ui.HStack(12, Icons.Make("add", 24, "AccentBrush"), Ui.Text("Add device", Tx.Strong, wrap: false)), HorizontalAlignment = HorizontalAlignment.Left, MinWidth = 148, Margin = new Thickness(0, 4, 0, 18) };
        add.SetResourceReference(StyleProperty, "PsFab");
        add.Click += (_, _) => Go(Section.AddDevice);
        System.Windows.Automation.AutomationProperties.SetName(add, "Add device");
        rail.Children.Add(add);
        foreach (var (sec, icon, label) in new[] { (Section.Devices, "devices", "Devices"), (Section.CommonStorage, "folder_shared", "Common Storage"), (Section.ThisPc, "desktop", "This PC") })
        {
            var section = sec;
            var r = new RadioButton { Content = Ui.HStack(16, Icons.Make(icon, 20, null), new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center }), GroupName = "nav" };
            r.SetResourceReference(StyleProperty, "PsNav");
            r.Click += (_, _) => Go(section);
            System.Windows.Automation.AutomationProperties.SetName(r, label);
            _navButtons[sec] = r; rail.Children.Add(r);
        }
        body.Children.Add(rail);

        // The work area.
        _scroll.VerticalScrollBarVisibility = ScrollBarVisibility.Auto; _scroll.HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled; _scroll.Focusable = false;
        var work = new Border { CornerRadius = new CornerRadius(16), Margin = new Thickness(0, 0, 12, 12), Child = _scroll, ClipToBounds = true };
        Ui.Bind(work, Border.BackgroundProperty, "SurfaceBrush");
        Grid.SetColumn(work, 1); body.Children.Add(work);
        Grid.SetRow(body, 1); root.Children.Add(body);
        Content = root;

        SourceInitialized += (_, _) => NativeUi.Themed(this);
        PreviewMouseLeftButtonUp += (_, _) => { if (_pendingRefresh) Dispatcher.BeginInvoke(new Action(() => { if (_pendingRefresh) Refresh(); }), System.Windows.Threading.DispatcherPriority.Background); };
        Theme.Changed += OnTheme;
        Closed += (_, _) => { Theme.Changed -= OnTheme; _page?.Dispose(); _page = null; };
        KeyDown += (_, e) => { if (e.Key == Key.Escape && Keyboard.FocusedElement is not TextBox) Close(); };
        UpdateChrome(host.State());
        Go(Section.Devices);
    }

    private static BitmapSource? _logo;

    /// <summary>The program's own icon at its largest size.</summary>
    private static BitmapSource? Logo()
    {
        if (_logo is not null) return _logo;
        try
        {
            using var s = typeof(MainWindow).Assembly.GetManifestResourceStream("app.ico"); if (s is null) return null;
            var dec = BitmapDecoder.Create(s, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
            var best = dec.Frames.OrderByDescending(f => f.PixelWidth).First(); best.Freeze();
            return _logo = best;
        }
        catch (Exception) { return null; }
    }

    private void OnTheme() { NativeUi.Themed(this); }

    /// <summary>The top bar: how things are, and which kind of device this PC is. Small, so it is refreshed whenever the state is.</summary>
    private void UpdateChrome(AppState s)
    {
        string key = s.Status.Level + "|" + s.Status.Headline + "|" + s.Status.Detail + "|" + s.Host.Kind + "|" + s.Host.DeviceName;
        if (key == _chromeKey) return; _chromeKey = key;
        var (icon, brush) = s.Status.Level switch { StatusLevel.Ok => ("check_circle", "OkBrush"), StatusLevel.Busy => ("sync", "AccentBrush"), StatusLevel.Attention => ("warning", "WarnBrush"), _ => ("info", "Text3Brush") };
        var ic = Icons.Make(icon, 20, brush); ic.Margin = new Thickness(0, 0, 12, 0);
        var head = Ui.Text(s.Status.Headline, Tx.Strong, wrap: false); head.VerticalAlignment = VerticalAlignment.Center;
        var line = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
        line.Children.Add(ic); line.Children.Add(head);
        if (s.Status.Detail.Length > 0) { var d = Ui.Text("·  " + s.Status.Detail, Tx.Secondary, wrap: false); d.Margin = new Thickness(8, 0, 0, 0); d.VerticalAlignment = VerticalAlignment.Center; line.Children.Add(d); }
        _pill.Child = line;
        var me = new Button { Content = Icons.Kind(s.Host.Kind, 36), Width = 44, Height = 44, ToolTip = $"This PC: {s.Host.DeviceName}" };
        me.SetResourceReference(StyleProperty, "PsIconButton");
        me.Click += (_, _) => Go(Section.ThisPc);
        System.Windows.Automation.AutomationProperties.SetName(me, "This PC");
        _avatar.Content = me;
    }

    public void Go(Section section)
    {
        _section = section; _page?.Dispose();
        _page = Make(section);
        foreach (var (k, b) in _navButtons) b.IsChecked = k == section;
        Rebuild(resetScroll: true);
    }

    private Page Make(Section s) => s switch
    {
        Section.AddDevice => new PairPage(_ctx),
        Section.CommonStorage => new CommonStoragePage(_ctx),
        Section.ThisPc => new SharingPage(_ctx),
        Section.Settings => new SettingsPage(_ctx),
        _ => new DevicesPage(_ctx),
    };

    private bool _pendingRefresh; private string? _fingerprint; private long _builtAt;

    /// <summary>
    /// Called when something may have changed. The page is left alone while you are typing in it, holding the mouse button down or have a menu open, and it is only
    /// redrawn when something it shows changed (or every ten seconds, so "5 minutes ago" stays right).
    /// </summary>
    public void Refresh(AppState? state = null)
    {
        var s = state ?? _host.State();
        UpdateChrome(s);
        if (_page is null) return;
        if (Ui.MenuIsOpen) { _pendingRefresh = true; return; }
        if (Keyboard.FocusedElement is TextBox tb && _scroll.Content is DependencyObject root && IsInside(tb, root)) return;
        if (Mouse.LeftButton == MouseButtonState.Pressed) { _pendingRefresh = true; return; }
        if (s.Fingerprint == _fingerprint && Environment.TickCount64 - _builtAt < 10_000) return;
        Rebuild(resetScroll: false, s);
    }

    private void Rebuild(bool resetScroll, AppState? state = null)
    {
        if (_page is null) return;
        double offset = resetScroll ? 0 : _scroll.VerticalOffset;
        (Type Type, string Name)? focus = null;
        if (!resetScroll && Keyboard.FocusedElement is FrameworkElement fe && _scroll.Content is DependencyObject oldRoot && IsInside(fe, oldRoot))
        {
            var n = System.Windows.Automation.AutomationProperties.GetName(fe);
            if (n.Length > 0) focus = (fe.GetType(), n);
        }
        var s = state ?? _host.State();
        UIElement body; UIElement? actions = null;
        try { body = _page.Build(s); actions = _page.Actions(s); }
        catch (Exception e)
        {
            Log.Error("Building " + _page.Title + " failed", e);
            body = Ui.VStack(8, Ui.Text("This page couldn't be shown", Tx.Heading), Ui.Text("It has been written to the log. Try another page, or close and reopen this window.", Tx.Secondary));
        }
        _fingerprint = s.Fingerprint; _builtAt = Environment.TickCount64; _pendingRefresh = false;
        var column = new StackPanel { Margin = new Thickness(32, 24, 32, 32) };
        var title = Ui.Line(Ui.Text(_page.Title, Tx.Title), actions); title.Margin = new Thickness(0, 0, 0, 20);
        column.Children.Add(title);
        column.Children.Add(body);
        // One star column with a maximum keeps every page the same width and left-aligned; a plain MaxWidth would centre it.
        var holder = new Grid();
        holder.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star), MaxWidth = _page.MaxWidth > 0 ? _page.MaxWidth : double.PositiveInfinity });
        holder.Children.Add(column);
        _scroll.Content = holder;
        if (!resetScroll) { _scroll.UpdateLayout(); _scroll.ScrollToVerticalOffset(offset); }
        else _scroll.ScrollToTop();
        if (focus is { } f)           // a redraw makes new controls; give the keyboard back to the one that had it
            Dispatcher.BeginInvoke(new Action(() => FindByName(holder, f.Type, f.Name)?.Focus()), System.Windows.Threading.DispatcherPriority.Loaded);
    }

    private static FrameworkElement? FindByName(DependencyObject parent, Type type, string name)
    {
        int count = VisualTreeHelper.GetChildrenCount(parent);
        for (int i = 0; i < count; i++)
        {
            var child = VisualTreeHelper.GetChild(parent, i);
            if (child is FrameworkElement fe && fe.GetType() == type && System.Windows.Automation.AutomationProperties.GetName(fe) == name && fe.Focusable) return fe;
            var deeper = FindByName(child, type, name);
            if (deeper is not null) return deeper;
        }
        return null;
    }

    private static bool IsInside(DependencyObject child, DependencyObject root)
    {
        for (DependencyObject? d = child; d is not null; d = d is Visual or System.Windows.Media.Media3D.Visual3D ? VisualTreeHelper.GetParent(d) : LogicalTreeHelper.GetParent(d))
            if (ReferenceEquals(d, root)) return true;
        return false;
    }
}
