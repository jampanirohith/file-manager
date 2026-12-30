using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Windows.Forms;
using PersonalServer.App.Services;
using PersonalServer.Core.Hub;

namespace PersonalServer.App.Views;

/// <summary>The notification-area icon: one dot in its corner says how things are (grey idle, green fine, blue working, amber needs you).</summary>
public sealed class TrayIcon : IDisposable
{
    private readonly NotifyIcon _icon = new();
    private readonly Dictionary<StatusLevel, Icon> _icons = new();
    private readonly ContextMenuStrip _menu = new();
    private readonly ToolStripMenuItem _open = new("Open Personal Server"), _add = new("Add a device"), _sync = new("Sync now"), _pause = new("Pause syncing"), _exit = new("Exit");
    private StatusLevel _level = StatusLevel.Idle;

    public event Action? Clicked, OpenRequested, AddDeviceRequested, SyncRequested, PauseToggleRequested, ExitRequested, BalloonClicked;
    /// <summary>Asked when the menu opens, so "Pause" / "Resume" is right.</summary>
    public Func<bool>? IsPaused { get; set; }

    public TrayIcon()
    {
        using var stream = typeof(TrayIcon).Assembly.GetManifestResourceStream("app.ico");
        using var baseIcon = stream is not null ? new Icon(stream) : (Icon)SystemIcons.Application.Clone();
        int size = Math.Max(16, SystemInformation.SmallIconSize.Width);
        foreach (var (level, color) in new[] { (StatusLevel.Idle, (Color?)Color.FromArgb(0x7A, 0x7A, 0x7A)), (StatusLevel.Ok, Color.FromArgb(0x0D, 0xDC, 0x96)), (StatusLevel.Busy, Color.FromArgb(0x3F, 0xA7, 0xFF)), (StatusLevel.Attention, Color.FromArgb(0xFF, 0xC8, 0x57)) })
            _icons[level] = WithDot(baseIcon, size, color);

        _open.Font = new Font(_open.Font, FontStyle.Bold);
        _open.Click += (_, _) => OpenRequested?.Invoke();
        _add.Click += (_, _) => AddDeviceRequested?.Invoke();
        _sync.Click += (_, _) => SyncRequested?.Invoke();
        _pause.Click += (_, _) => PauseToggleRequested?.Invoke();
        _exit.Click += (_, _) => ExitRequested?.Invoke();
        _menu.Items.AddRange(new ToolStripItem[] { _open, _add, new ToolStripSeparator(), _sync, _pause, new ToolStripSeparator(), _exit });
        _menu.Opening += (_, _) => _pause.Text = IsPaused?.Invoke() == true ? "Resume syncing" : "Pause syncing";
        Restyle();

        _icon.ContextMenuStrip = _menu;
        _icon.Icon = _icons[StatusLevel.Idle];
        _icon.Text = "Personal Server";
        _icon.MouseUp += (_, e) => { if (e.Button == MouseButtons.Left) Clicked?.Invoke(); };
        _icon.BalloonTipClicked += (_, _) => BalloonClicked?.Invoke();
        _icon.Visible = true;
        Theme.Changed += Restyle;
    }

    private static Icon WithDot(Icon baseIcon, int size, Color? dot)
    {
        using var bmp = new Bitmap(size, size, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias; g.InterpolationMode = InterpolationMode.HighQualityBicubic; g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            using var src = new Icon(baseIcon, new Size(size, size));
            g.DrawIcon(src, new Rectangle(0, 0, size, size));
            if (dot is { } c)
            {
                int d = (int)Math.Round(size * 0.46); var r = new Rectangle(size - d, size - d, d - 1, d - 1);
                using var ring = new SolidBrush(Color.FromArgb(235, 0, 0, 0)); g.FillEllipse(ring, Rectangle.Inflate(r, 1, 1));
                using var fill = new SolidBrush(c); g.FillEllipse(fill, r);
            }
        }
        IntPtr h = bmp.GetHicon();
        try { using var tmp = Icon.FromHandle(h); return (Icon)tmp.Clone(); }
        finally { NativeUi.Destroy(h); }
    }

    public void Update(StatusLine status)
    {
        if (status.Level != _level) { _level = status.Level; _icon.Icon = _icons[_level]; }
        var text = "Personal Server – " + status.Headline;
        _icon.Text = text.Length <= 120 ? text : text[..119] + "…";       // Windows allows 127 characters
    }

    public void Balloon(string title, string text)
    {
        try { _icon.ShowBalloonTip(6000, title, text, ToolTipIcon.Info); } catch (Exception e) { Log.Warn("Couldn't show a notification: " + e.Message); }
    }

    private void Restyle()
    {
        bool dark = Theme.IsDark;
        _menu.Renderer = new ToolStripProfessionalRenderer(new MenuColors(dark)) { RoundedEdges = false };
        _menu.BackColor = dark ? Color.FromArgb(0x1A, 0x1A, 0x1A) : Color.FromArgb(0xF1, 0xF3, 0xF4);
        _menu.ForeColor = dark ? Color.FromArgb(0xED, 0xED, 0xED) : Color.FromArgb(0x1A, 0x1C, 0x1B);
        _menu.ShowImageMargin = false;
        foreach (ToolStripItem i in _menu.Items) i.ForeColor = _menu.ForeColor;
    }

    private sealed class MenuColors : ProfessionalColorTable
    {
        private readonly Color _bg, _hover, _line;
        public MenuColors(bool dark)
        {
            _bg = dark ? Color.FromArgb(0x1A, 0x1A, 0x1A) : Color.FromArgb(0xF1, 0xF3, 0xF4);
            _hover = dark ? Color.FromArgb(0x33, 0x33, 0x33) : Color.FromArgb(0xDD, 0xE1, 0xE3);
            _line = dark ? Color.FromArgb(0x3A, 0x3A, 0x3A) : Color.FromArgb(0xC8, 0xCC, 0xCE);
        }
        public override Color ToolStripDropDownBackground => _bg;
        public override Color ImageMarginGradientBegin => _bg;
        public override Color ImageMarginGradientMiddle => _bg;
        public override Color ImageMarginGradientEnd => _bg;
        public override Color MenuBorder => _line;
        public override Color MenuItemBorder => _hover;
        public override Color MenuItemSelected => _hover;
        public override Color MenuItemSelectedGradientBegin => _hover;
        public override Color MenuItemSelectedGradientEnd => _hover;
        public override Color MenuItemPressedGradientBegin => _hover;
        public override Color MenuItemPressedGradientEnd => _hover;
        public override Color SeparatorDark => _line;
        public override Color SeparatorLight => _bg;
    }

    public void Dispose()
    {
        Theme.Changed -= Restyle;
        _icon.Visible = false; _icon.Dispose(); _menu.Dispose();
        foreach (var i in _icons.Values) i.Dispose();
    }
}
