using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Interop;
using System.Windows.Media;
using PersonalServer.App.Services;
using PersonalServer.Core.Hub;

namespace PersonalServer.App.Views;

public sealed record FlyoutActions(Action OpenMain, Action AddDevice, Action<Section> Go, Action Exit, Action TogglePause);

/// <summary>
/// The panel that opens from the notification-area icon: how things are, questions waiting for the owner, the devices, and the few things done most.
/// It closes by itself when it loses focus, and a closed panel is gone for good (the next click makes a new one): keeping a hidden window alive is what makes
/// some graphics drivers think a program is still drawing. Closing it never stops anything; only Exit does.
/// </summary>
public sealed class FlyoutWindow : Window
{
    private readonly AppHost _host; private readonly FlyoutActions _actions; private readonly ContentControl _holder = new();
    private bool _closing;

    [DllImport("user32.dll", SetLastError = true)] private static extern bool GetWindowRect(IntPtr hwnd, out NativeRect r);
    [DllImport("user32.dll", SetLastError = true)] private static extern bool SetWindowPos(IntPtr hwnd, IntPtr after, int x, int y, int cx, int cy, uint flags);
    [StructLayout(LayoutKind.Sequential)] private struct NativeRect { public int Left, Top, Right, Bottom; }
    private static readonly IntPtr HwndTopmost = new(-1);
    private const uint SwpNoSize = 0x1, SwpNoActivate = 0x10;

    public FlyoutWindow(AppHost host, FlyoutActions actions)
    {
        _host = host; _actions = actions;
        WindowStyle = WindowStyle.None; ResizeMode = ResizeMode.NoResize; ShowInTaskbar = false; Topmost = true; ShowActivated = true;
        SizeToContent = SizeToContent.Height; Width = 380; MaxHeight = 640; Title = "Personal Server";
        WindowStartupLocation = WindowStartupLocation.Manual; Left = -10000; Top = -10000;
        FontFamily = Theme.TextFont; UseLayoutRounding = true; SnapsToDevicePixels = true;
        SetResourceReference(BackgroundProperty, "SurfaceBrush"); SetResourceReference(ForegroundProperty, "TextBrush");
        var frame = new Border { BorderThickness = new Thickness(1), Child = _holder };
        Ui.Bind(frame, Border.BorderBrushProperty, "HairlineBrush");
        Content = frame;
        Deactivated += (_, _) => Dismiss();
        KeyDown += (_, e) => { if (e.Key == System.Windows.Input.Key.Escape) Dismiss(); };
        SizeChanged += (_, _) => Reposition();
        DpiChanged += (_, _) => Reposition();
        SourceInitialized += (_, _) => NativeUi.Round(this);
    }

    /// <summary>Closes the panel (and with it the window).</summary>
    public void Dismiss() { if (_closing) return; _closing = true; try { Close(); } catch (InvalidOperationException) { } }

    public void Open()
    {
        if (_closing) return;
        Refresh(_host.State(), force: true);
        if (!IsVisible) { Left = -10000; Top = -10000; Show(); }
        Reposition();
        Activate();
    }

    private string? _fingerprint;

    /// <summary>Redraws the panel. When it is already showing, nothing is redrawn unless something changed and no mouse button is held (so a click is never lost to a redraw).</summary>
    public void Refresh(AppState s, bool force = false)
    {
        if (!force && IsVisible && (s.Fingerprint == _fingerprint || System.Windows.Input.Mouse.LeftButton == System.Windows.Input.MouseButtonState.Pressed)) return;
        _fingerprint = s.Fingerprint;
        _holder.Content = Build(s);
    }

    private UIElement Build(AppState s)
    {
        var h = s.Host;
        var list = new StackPanel { Margin = new Thickness(20, 18, 20, 16) };

        // How things are.
        var (icon, brush) = s.Status.Level switch { StatusLevel.Ok => ("check_circle", "OkBrush"), StatusLevel.Busy => ("sync", "AccentBrush"), StatusLevel.Attention => ("warning", "WarnBrush"), _ => ("info", "Text3Brush") };
        var head = new Grid();
        head.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        head.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        var ic = Icons.Make(icon, 24, brush); ic.VerticalAlignment = VerticalAlignment.Top; ic.Margin = new Thickness(0, 1, 14, 0);
        var texts = Ui.VStack(2, Ui.Text(s.Status.Headline, Tx.Heading), Ui.Text(s.Status.Detail, Tx.Secondary));
        Grid.SetColumn(texts, 1); head.Children.Add(ic); head.Children.Add(texts);
        list.Children.Add(head);

        // Questions.
        foreach (var r in s.Requests) { var c = Cards.Request(_host, r); ((FrameworkElement)c).Margin = new Thickness(0, 14, 0, 0); list.Children.Add(c); }

        // Devices.
        if (s.Peers.Count > 0)
        {
            var caption = Ui.Text("Devices", Tx.Caption); caption.Margin = new Thickness(4, 20, 0, 6); caption.FontWeight = FontWeights.Medium; list.Children.Add(caption);
            foreach (var p in s.Peers.OrderByDescending(p => p.Online).ThenBy(p => p.Device.Name, StringComparer.OrdinalIgnoreCase))
            {
                var drive = s.DriveOf(p.Device.DeviceId);
                var row = new Grid { Margin = new Thickness(0, 4, 0, 4) };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(52) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var badge = Icons.Kind(p.Kind, 38); badge.HorizontalAlignment = HorizontalAlignment.Left;
                var t = Ui.VStack(1, Ui.Text(p.Device.Name, Tx.Strong, wrap: false), Ui.Text(Cards.PeerLine(p, drive), Tx.Secondary, wrap: false));
                t.VerticalAlignment = VerticalAlignment.Center;
                Grid.SetColumn(t, 1); row.Children.Add(badge); row.Children.Add(t);
                if (drive is { Mounted: true, Letter: { } l })
                {
                    var open = Ui.IconButton("folder_open", () => { Dismiss(); Ui.Open(l + ":\\"); }, $"Open drive {l} for {p.Device.Name}", 22);
                    Grid.SetColumn(open, 2); row.Children.Add(open);
                }
                list.Children.Add(row);
            }
        }

        // Common Storage.
        if (h.CommonEnabled && h.CommonFolder.Length > 0)
        {
            var folder = h.CommonFolder;
            var cs = Ui.Row("Common Storage", Fmt.Count(h.CommonFiles, "file", "files") + " · " + Fmt.Size(h.CommonBytes), Ui.Button("Open", () => { Dismiss(); Ui.Open(folder); }, Btn.Quiet));
            cs.Margin = new Thickness(4, 12, 0, 0); list.Children.Add(cs);
        }

        // What is done most.
        list.Children.Add(Ui.Divider(14, 14));
        var first = Ui.HStack(8, Ui.IconTextButton("add", "Add device", () => { Dismiss(); _actions.AddDevice(); }, Btn.Tonal), Ui.Button("Open", () => { Dismiss(); _actions.OpenMain(); }, Btn.Quiet, "Open Personal Server"));
        var second = Ui.HStack(0,
            Ui.Button("Sync now", () => { _host.SyncAllNow(); Dismiss(); }, Btn.Quiet),
            Ui.Button(h.SyncPaused ? "Resume syncing" : "Pause syncing", () => { _actions.TogglePause(); }, Btn.Quiet),
            Ui.Button("Exit", () => { Dismiss(); _actions.Exit(); }, Btn.Danger));
        second.Margin = new Thickness(-14, 6, 0, 0);
        list.Children.Add(first); list.Children.Add(second);

        return new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled, Content = list };
    }

    /// <summary>Puts the panel in the corner next to the taskbar, on the screen the pointer is on (that is where the icon was clicked).</summary>
    private void Reposition()
    {
        try
        {
            var hwnd = new WindowInteropHelper(this).Handle; if (hwnd == IntPtr.Zero || !IsVisible) return;
            if (!GetWindowRect(hwnd, out var r)) return;
            int w = r.Right - r.Left, h = r.Bottom - r.Top;
            var screen = System.Windows.Forms.Screen.FromPoint(System.Windows.Forms.Cursor.Position);
            var wa = screen.WorkingArea; var b = screen.Bounds;
            int margin = (int)Math.Round(12 * VisualTreeHelper.GetDpi(this).DpiScaleX);
            int x, y;
            if (wa.Left > b.Left) { x = wa.Left + margin; y = wa.Bottom - h - margin; }          // taskbar on the left
            else if (wa.Top > b.Top) { x = wa.Right - w - margin; y = wa.Top + margin; }          // taskbar on top
            else { x = wa.Right - w - margin; y = wa.Bottom - h - margin; }                       // bottom or right (or hidden)
            x = Math.Max(wa.Left, x); y = Math.Max(wa.Top, y);
            if (x != r.Left || y != r.Top) SetWindowPos(hwnd, HwndTopmost, x, y, 0, 0, SwpNoSize | SwpNoActivate);
        }
        catch (Exception e) { Log.Warn("Couldn't position the panel: " + e.Message); }
    }
}
