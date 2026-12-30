using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using PersonalServer.App.Services;
using PersonalServer.Core.Hub;
using PersonalServer.Core.Qr;
using PersonalServer.Protocol;

namespace PersonalServer.App.Views.Pages;

/// <summary>
/// Add a device. Opening the page makes a code at once (on a background thread) and leaving it withdraws the code, so a code is only ever on screen while you are looking at it.
/// Either show the code and scan or type it on the other device, or type the code the other device shows.
/// </summary>
public sealed class PairPage : Page
{
    private readonly DispatcherTimer _clock = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly TextBox _code = Ui.Input("", 430, 700, "Code from the other device"), _address = Ui.Input("", 220, 80, "Address of the other device");
    private TextBlock? _left; private PairingInvite? _shown; private BitmapSource? _qr; private string? _qrFor; private string? _qrProblem;
    private int _tab; private bool _starting, _busy, _showAddress; private long _createdAt;
    private string? _error, _startError; private TrustedDevice? _done;

    public PairPage(PageContext ctx) : base(ctx)
    {
        _code.Width = double.NaN; _code.HorizontalAlignment = HorizontalAlignment.Stretch;
        _address.Width = double.NaN; _address.HorizontalAlignment = HorizontalAlignment.Stretch;
        _clock.Tick += (_, _) => Tick(); _clock.Start();
        StartCode();
    }

    public override string Title => "Add device";
    public override double MaxWidth => 640;

    public override void Dispose()
    {
        _clock.Stop();
        Host.CancelPairing();                                           // a code is only valid while this page is open
    }

    private void StartCode()
    {
        if (_starting) return;
        _starting = true; _startError = null;
        Host.BeginPairing(error =>
        {
            _starting = false; _startError = error?.Message; _createdAt = Environment.TickCount64;
            Refresh();
        });
    }

    private bool Preparing => _starting || Environment.TickCount64 - _createdAt < 2500;

    private void Tick()
    {
        var invite = Host.State().Host.Invite;
        if (_shown is not null && invite is null) { _shown = null; Refresh(); return; }               // the code expired or was used
        if (_shown is null && invite is not null && _tab == 0) { Refresh(); return; }                // the code arrived
        if (_left is not null && invite is not null) _left.Text = "Valid for " + Fmt.Countdown(invite.Offer.ExpiresAt - Pairing.NowMs());
    }

    public override UIElement Build(AppState s)
    {
        var tabs = Ui.Segments("pair-tab", new[] { "Show code", "Enter code" }, _tab, i => { _tab = i; Refresh(); });
        tabs.HorizontalAlignment = HorizontalAlignment.Center;
        var inner = Ui.VStack(24, tabs, _tab == 0 ? ShowCode(s) : EnterCode(s));
        return Ui.Card(inner, 32);
    }

    private UIElement ShowCode(AppState s)
    {
        var invite = s.Host.Invite; _shown = invite; _left = null;
        if (invite is null)
        {
            if (_startError is not null)
                return Center(Ui.Colored(_startError, "ErrorBrush", Tx.Body), Ui.Button("Try again", StartCode, Btn.Primary));
            if (Preparing) return Center(Ui.Text("Getting a code ready…", Tx.Secondary));
            return Center(Ui.Text("The code expired.", Tx.Body), Ui.Button("Show a new code", StartCode, Btn.Primary));
        }

        if (_qr is null || _qrFor != invite.QrText) MakeQr(invite);
        UIElement qrView;
        if (_qr is not null)
        {
            var img = new Image { Source = _qr, Width = 232, Height = 232, Stretch = Stretch.Uniform, SnapsToDevicePixels = true };
            RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.NearestNeighbor);
            System.Windows.Automation.AutomationProperties.SetName(img, "Pairing code as a QR picture");
            qrView = new Border { Background = Brushes.White, CornerRadius = new CornerRadius(16), Padding = new Thickness(10), Child = img, HorizontalAlignment = HorizontalAlignment.Center };
        }
        else qrView = Ui.Text(_qrProblem ?? "The QR picture couldn't be made. Use the typed code instead.", Tx.Secondary);

        var typed = Ui.Text(invite.TypedCode, Tx.Mono); typed.FontSize = 16; typed.FontWeight = FontWeights.SemiBold; typed.TextWrapping = TextWrapping.Wrap; typed.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
        typed.VerticalAlignment = VerticalAlignment.Center;
        var copy = Ui.IconButton("copy", () => { try { Clipboard.SetText(invite.TypedCode); } catch (Exception e) { Ui.Message(Ctx.Owner, "Copy", "The clipboard is busy: " + e.Message); } }, "Copy the code", 20);
        var typedRow = Ui.Line(typed, copy); typedRow.HorizontalAlignment = HorizontalAlignment.Center;
        _left = Ui.Colored("Valid for " + Fmt.Countdown(invite.Offer.ExpiresAt - Pairing.NowMs()), "AccentBrush"); _left.HorizontalAlignment = HorizontalAlignment.Center;
        var how = Ui.Text("On the other device: Personal Server, Devices, Add a device. Scan this, or type the code.", Tx.Secondary); how.TextAlignment = TextAlignment.Center;
        return Ui.VStack(16, qrView, typedRow, _left, how);
    }

    private static UIElement Center(params UIElement[] items)
    {
        var box = Ui.VStack(14, items); box.Margin = new Thickness(0, 32, 0, 32);
        foreach (var i in items) if (i is FrameworkElement fe) fe.HorizontalAlignment = HorizontalAlignment.Center;
        return box;
    }

    private void MakeQr(PairingInvite invite)
    {
        try
        {
            var code = QrEncoder.Encode(Encoding.UTF8.GetBytes(invite.QrText));
            int quiet = 4, total = code.Size + quiet * 2, scale = Math.Max(2, 600 / total);
            int px = total * scale; var data = new byte[px * px];
            Array.Fill(data, (byte)255);
            for (int y = 0; y < code.Size; y++)
                for (int x = 0; x < code.Size; x++)
                {
                    if (!code[x, y]) continue;
                    for (int dy = 0; dy < scale; dy++)
                    {
                        int row = ((y + quiet) * scale + dy) * px + (x + quiet) * scale;
                        for (int dx = 0; dx < scale; dx++) data[row + dx] = 0;
                    }
                }
            var bmp = BitmapSource.Create(px, px, 96, 96, PixelFormats.Gray8, null, data, px); bmp.Freeze();
            _qr = bmp; _qrFor = invite.QrText; _qrProblem = null;
        }
        catch (Exception e) { _qr = null; _qrFor = null; _qrProblem = "The QR picture couldn't be made (" + e.Message + "). Use the typed code instead."; Log.Warn("QR failed: " + e.Message); }
    }

    private UIElement EnterCode(AppState s)
    {
        var pair = Ui.Button(_busy ? "Pairing…" : "Pair", PairNow, Btn.Primary); pair.IsEnabled = !_busy;
        var items = new List<UIElement?>
        {
            Ui.Text("Type the code the other device shows, or paste its link.", Tx.Secondary),
            Ui.Reuse(_code),
            _showAddress
                ? Ui.VStack(6, Ui.Text("Address of the other device", Tx.Caption), Ui.Reuse(_address))
                : Ui.Button("Can't connect? Enter an address", () => { _showAddress = true; Refresh(); }, Btn.Quiet),
            Ui.HStack(12, pair, _busy ? Ui.Text("Connecting…", Tx.Secondary) : null),
        };
        if (_error is not null) items.Add(Ui.Colored(_error, "ErrorBrush", Tx.Body));
        if (_done is not null)
            items.Add(Cards.Banner("check_circle", "OkBrush", $"Paired with {_done.Name}", "It may ask what you'd like to share.", Ui.Button("Done", () => Ctx.Go(Section.Devices), Btn.Primary)));
        if (s.Host.Nearby.Count > 0)
            items.Add(Ui.VStack(4, Ui.Text("Found on this network, not paired yet", Tx.Caption), Ui.Text(string.Join(", ", s.Host.Nearby), Tx.Secondary)));
        else if (!s.Host.DiscoveryRunning)
            items.Add(Ui.Colored("Finding devices automatically isn't available right now" + (s.Host.DiscoveryProblem.Length > 0 ? ": " + s.Host.DiscoveryProblem : ".") + " Enter the address shown on the other device.", "WarnBrush"));
        return Ui.VStack(14, items.ToArray());
    }

    private void PairNow()
    {
        var text = _code.Text.Trim(); if (text.Length == 0) { _error = "Type or paste the code first."; Refresh(); return; }
        IReadOnlyList<Endpoint>? manual = null;
        var addr = _showAddress ? _address.Text.Trim() : "";
        if (addr.Length > 0)
        {
            var ep = Endpoint.Parse(addr);
            if (ep is null) { _error = "The address should look like 192.168.1.20:41234."; Refresh(); return; }
            manual = new[] { ep };
        }
        _busy = true; _error = null; _done = null; Refresh();
        var dispatcher = Application.Current.Dispatcher; var hub = Host.Hub;
        Task.Run(() =>
        {
            try
            {
                var qr = PairingLink.ParseQr(text);
                var dev = qr is not null ? hub.PairWith(qr, manual) : hub.PairWithTypedCode(text, manual);
                return (Dev: (TrustedDevice?)dev, Error: (string?)null);
            }
            catch (ChannelException e) { return (Dev: (TrustedDevice?)null, Error: (string?)e.Message); }
            catch (Exception e) { Log.Error("Pairing failed", e); return (Dev: (TrustedDevice?)null, Error: (string?)("Pairing didn't work: " + e.Message)); }
        }).ContinueWith(t => dispatcher.BeginInvoke(new Action(() =>
        {
            _busy = false;
            var (dev, error) = t.Result;
            if (dev is not null) { _done = dev; _error = null; _code.Text = ""; _address.Text = ""; }
            else _error = error ?? "Pairing didn't work.";
            Refresh();
        })));
    }
}
