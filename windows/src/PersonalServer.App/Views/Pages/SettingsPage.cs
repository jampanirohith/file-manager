using System.Windows;
using System.Windows.Controls;
using PersonalServer.App.Services;
using PersonalServer.Core.Data;
using PersonalServer.Filesystem;

namespace PersonalServer.App.Views.Pages;

public sealed class SettingsPage : Page
{
    private readonly TextBox _name;
    private IReadOnlyList<SelfTestItem>? _tests; private bool _running, _advanced, _firewallBusy;

    public SettingsPage(PageContext ctx) : base(ctx) { _name = Ui.Input(ctx.Host.State().Host.DeviceName, 260, 40, "This PC's name"); }
    public override string Title => "Settings";
    public override double MaxWidth => 780;

    public override UIElement Build(AppState s)
    {
        var h = s.Host; var page = new StackPanel();
        void Add(UIElement e) { if (page.Children.Count > 0 && e is FrameworkElement fe) fe.Margin = new Thickness(0, 24, 0, 0); page.Children.Add(e); }

        var save = Ui.Button("Save", () =>
        {
            var n = _name.Text.Trim();
            if (n.Length == 0) { Ui.Message(Ctx.Owner, "Name", "Give this PC a name your devices will show."); return; }
            Host.SetDeviceName(n);
        }, Btn.Tonal);
        Add(Cards.Group("This PC",
            Ui.Row("Name", "What your other devices call this PC.", Ui.HStack(8, Ui.Reuse(_name), save)),
            Ui.Row("Start with Windows", "Starts quietly in the notification area.",
                Ui.Switch(h.Autostart, on => Host.SetAutostart(on), "Start with Windows"))));

        Add(Cards.Group("Appearance",
            Ui.Row("Theme", null,
                Ui.Segments("theme", new[] { "Light", "Dark", "Windows" }, h.ThemeMode switch { "dark" => 1, "system" => 2, _ => 0 }, i =>
                {
                    var m = i switch { 1 => "dark", 2 => "system", _ => "light" };
                    Theme.Apply(m); Host.SetThemeMode(m);
                }))));

        Add(Cards.Group("Notifications",
            Toggle("A device was added", Keys.NotifyPairing, h.NotifyPairing), Toggle("A device is asking for something", Keys.NotifyRequests, h.NotifyRequests),
            Toggle("Something needs your attention", Keys.NotifyProblems, h.NotifyProblems)));

        // Devices as drives in File Explorer.
        var drives = new List<UIElement?>
        {
            Ui.Row("Show my devices as drives", "Each device's files appear in File Explorer while Personal Server runs.", Ui.Switch(h.RemoteDrives, on => Host.SetRemoteDrives(on), "Show my devices as drives")),
            Ui.Row("Drive type", h.DriveStyle == "network" ? "Looks like a network drive. Explorer stays quick, and previews are skipped." : "Looks like a local disk. Explorer shows previews, and may feel slower on a slow connection.",
                Ui.Segments("drive-style", new[] { "Network drive", "Local disk" }, h.DriveStyle == "disk" ? 1 : 0, i => Host.SetDriveStyle(i == 1 ? "disk" : "network"))),
        };
        if (h.WinFspMissing is { } missing)
            drives.Add(Ui.Row("WinFsp is needed", missing, Ui.HStack(8, Ui.Button("Get WinFsp", () => Ui.Open(WinFspMounter.DownloadPage), Btn.Primary), Ui.Button("I installed it", () => Host.RetryDrives(), Btn.Quiet))));

        string fw = h.FirewallOpen switch { true => "Allowed on private networks, for this program only.", false => "Blocked. Your devices can't reach this PC until you allow it.", _ => "Couldn't be read." };
        UIElement? fwAction = h.FirewallOpen == true ? Icons.Make("check_circle", 22, "OkBrush")
            : Ui.Button(_firewallBusy ? "Waiting…" : "Allow", AllowFirewall, Btn.Primary);
        if (fwAction is Button fb) fb.IsEnabled = !_firewallBusy;
        drives.Add(Ui.Row("Windows Firewall", fw, fwAction));
        Add(Cards.Group("Drives in File Explorer", drives.ToArray()));

        // Help.
        var run = Ui.Button(_running ? "Checking…" : (_tests is null ? "Run check" : "Run again"), RunTests, Btn.Normal); run.IsEnabled = !_running;
        var help = new List<UIElement?> { Ui.Row("Self-check", "Looks at the key, the network, the firewall, WinFsp and the Recycle Bin.", run) };
        if (_tests is not null)
            foreach (var t in _tests)
            {
                var line = Ui.Line(Ui.VStack(1, Ui.Text(t.Name, Tx.Body), Ui.Text(t.Detail, Tx.Secondary)), Icons.Make(t.Ok ? "check_circle" : "error", 22, t.Ok ? "OkBrush" : "ErrorBrush"));
                line.Margin = new Thickness(0, 10, 0, 10); help.Add(line);
            }
        help.Add(Ui.Row("Copy details", "Puts a summary on the clipboard to paste into a message. It has no file names, keys or passwords.", Ui.Button("Copy", CopyDetails, Btn.Normal)));
        help.Add(Ui.Row("Log files", Host.Paths.Logs, Ui.Button("Open", () => { Directory.CreateDirectory(Host.Paths.Logs); Ui.Open(Host.Paths.Logs); }, Btn.Normal)));
        Add(Cards.Group("Help", help.ToArray()));

        // Network details, for when a device can't be found.
        var adv = Ui.Button(_advanced ? "Hide network details" : "Show network details", () => { _advanced = !_advanced; Refresh(); }, Btn.Quiet);
        adv.HorizontalAlignment = HorizontalAlignment.Left; adv.Margin = new Thickness(0, 12, 0, 0);
        page.Children.Add(adv);
        if (_advanced)
        {
            var net = new List<UIElement?>
            {
                Ui.Row(h.DiscoveryRunning ? "Devices are found automatically" : "Automatic finding is off",
                    h.DiscoveryRunning ? "Paired devices on the same Wi-Fi or network are found within seconds." : (h.DiscoveryProblem.Length > 0 ? h.DiscoveryProblem : "Add devices by entering their address."),
                    Ui.Button("Look again", () => Host.RescanNetwork(), Btn.Normal)),
                Ui.Row("Listening on port", h.Port > 0 ? h.Port.ToString() : "not listening", null),
            };
            foreach (var a in h.Addresses) net.Add(Ui.Row(a.Adapter, a.Address, null));
            if (h.Addresses.Count == 0) net.Add(Cards.Note("This PC isn't connected to a network."));
            var group = Cards.Group("Network", net.ToArray()); ((FrameworkElement)group).Margin = new Thickness(0, 12, 0, 0);
            page.Children.Add(group);
        }

        var foot = Ui.Text("Personal Server · uses WinFsp (winfsp.dev) and SQLite, both free software", Tx.Caption); foot.Margin = new Thickness(4, 24, 0, 0);
        page.Children.Add(foot);
        return page;
    }

    private UIElement Toggle(string label, string key, bool on) => Ui.Row(label, null, Ui.Switch(on, v => Host.SetNotify(key, v), label));

    private void AllowFirewall()
    {
        _firewallBusy = true; Refresh();
        var d = Application.Current.Dispatcher;
        Task.Run(() => Host.AllowFirewall()).ContinueWith(t => d.BeginInvoke(new Action(() =>
        {
            _firewallBusy = false;
            if (!t.Result) Ui.Message(Ctx.Owner, "Windows Firewall", "The rule wasn't added. Windows asks for permission once; choose Yes to allow it.");
            Refresh();
        })));
    }

    private void CopyDetails()
    {
        var d = Application.Current.Dispatcher; var owner = Ctx.Owner;
        Task.Run(() => Host.DiagnosticsText()).ContinueWith(t => d.BeginInvoke(new Action(() =>
        {
            try { Clipboard.SetText(t.IsFaulted ? "Couldn't collect the details: " + t.Exception?.GetBaseException().Message : t.Result); }
            catch (Exception e) { Ui.Message(owner, "Copy", "The clipboard is busy: " + e.Message); }
        })));
    }

    private void RunTests()
    {
        _running = true; Refresh();
        var d = Application.Current.Dispatcher;
        Task.Run(() => Host.SelfTest()).ContinueWith(t => d.BeginInvoke(new Action(() =>
        {
            _running = false;
            if (t.IsFaulted) { Log.Error("Self-check failed", t.Exception?.GetBaseException()); _tests = new[] { new SelfTestItem("Self-check", false, t.Exception?.GetBaseException().Message ?? "failed") }; }
            else _tests = t.Result;
            Refresh();
        })));
    }
}
