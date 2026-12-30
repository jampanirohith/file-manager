using System.Windows;
using System.Windows.Controls;
using PersonalServer.App.Services;
using PersonalServer.Core.Platform;
using PersonalServer.Windows.Volumes;

namespace PersonalServer.App.Views.Pages;

/// <summary>One folder kept identical on this PC and the devices you choose.</summary>
public sealed class CommonStoragePage : Page
{
    private bool _checking;
    public CommonStoragePage(PageContext ctx) : base(ctx) { }
    public override string Title => "Common Storage";
    public override double MaxWidth => 780;

    public override UIElement Build(AppState s)
    {
        var h = s.Host; var page = new StackPanel();
        void Add(UIElement? e, double gap = 20) { if (e is null) return; if (page.Children.Count > 0 && e is FrameworkElement fe) fe.Margin = new Thickness(0, gap, 0, 0); page.Children.Add(e); }

        // The folder.
        string line = !h.CommonEnabled ? "Off" : h.CommonProblem is { Length: > 0 } pr ? pr
            : $"{Fmt.Count(h.CommonFiles, "file", "files")} · {Fmt.Size(h.CommonBytes)} · checked {(h.CommonScanAt > 0 ? Fmt.Ago(h.CommonScanAt) : "just now")}";
        var icon = new Border { Width = 56, Height = 56, CornerRadius = new CornerRadius(28), Child = Icons.Make("folder_shared", 28, "KindPhoneFg"), VerticalAlignment = VerticalAlignment.Center };
        icon.SetResourceReference(Border.BackgroundProperty, "KindPhoneBg");
        FrameworkElement head1 = h.CommonEnabled ? Icons.Badged(icon, 56, "check", "Kept on this PC, so it is here even when your other devices are away") : icon;
        var texts = Ui.VStack(3, Ui.Text(h.CommonFolder, Tx.Strong, wrap: false), h.CommonProblem is { Length: > 0 } ? Ui.Colored(line, "WarnBrush") : Ui.Text(line, Tx.Secondary, wrap: false));
        texts.VerticalAlignment = VerticalAlignment.Center;
        var head = new Grid();
        head.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(72) });
        head.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        head.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(texts, 1);
        var sw = Ui.Switch(h.CommonEnabled, on => Enable(on, h), "Use Common Storage"); Grid.SetColumn(sw, 2);
        head.Children.Add(head1); head.Children.Add(texts); head.Children.Add(sw);
        var body = new StackPanel(); body.Children.Add(head);
        var buttons = Ui.HStack(8, Ui.Button("Open folder", () => Open(h.CommonFolder), Btn.Tonal), Ui.Button("Change folder…", () => ChangeFolder(h), Btn.Normal));
        buttons.Margin = new Thickness(72, 16, 0, 0); body.Children.Add(buttons);
        Add(Ui.Card(body, 20), 0);

        if (h.CommonEnabled)
            Add(Cards.Group(null, Ui.Row("Show as a drive",
                h.CommonLetter is { } l ? $"Also appears as drive {l}: in File Explorer." : (h.ShowAsDrive ? (h.CommonDriveProblem ?? "Not shown yet.") : "Off. The folder is only reachable by its path."),
                Ui.Switch(h.ShowAsDrive, on => Host.SetShowAsDrive(on), "Show Common Storage as a drive"))));

        // Which devices share it.
        var rows = new List<UIElement?>();
        foreach (var p in s.Peers.OrderByDescending(p => p.Online).ThenBy(p => p.Device.Name, StringComparer.OrdinalIgnoreCase))
        {
            var d = p.Device;
            var badge = Icons.Kind(p.Kind, 36); badge.Margin = new Thickness(0, 0, 14, 0);
            var t = Ui.VStack(1, Ui.Text(d.Name, Tx.Body, wrap: false), Ui.Text(d.CommonStorage ? Cards.PeerLine(p, null) : "Not shared with this device", Tx.Secondary, wrap: false));
            var left = Ui.HStack(0, badge, t);
            var row = Ui.Line(left, Ui.Switch(d.CommonStorage, on => Host.SetPermissions(d.DeviceId, commonStorage: on), $"Common Storage with {d.Name}"));
            row.Margin = new Thickness(0, 10, 0, 10);
            rows.Add(row);
        }
        if (rows.Count == 0) rows.Add(Cards.Note("No devices yet. Add one with the Add device button."));
        Add(Cards.Group("Shared with", rows.ToArray()));

        if (h.CommonEnabled && s.Peers.Count > 0)
        {
            var paused = h.SyncPaused;
            Add(Ui.HStack(8, Ui.IconTextButton(paused ? "play" : "pause", paused ? "Resume syncing" : "Pause syncing", () => Host.SetSyncPaused(!paused), Btn.Normal),
                              Ui.IconTextButton("sync", "Sync now", () => Host.SyncAllNow(), Btn.Tonal)), 16);
        }

        // What needs the owner.
        if (h.CommonEnabled && h.Blocked.Count > 0)
        {
            var items = new List<UIElement>();
            foreach (var b in h.Blocked.Take(25)) items.Add(Pad(Ui.VStack(2, Ui.Text(b.Path, Tx.Body, wrap: false), Ui.Text(b.Reason, Tx.Secondary))));
            if (h.Blocked.Count > 25) items.Add(Cards.Note($"…and {h.Blocked.Count - 25} more."));
            Add(Cards.Group($"Needs your attention ({h.Blocked.Count})", items.ToArray()), 28);
        }

        // Deleting from the drive in Explorer.
        if (h.CommonEnabled && h.CommonLetter is { } letter)
        {
            var check = h.CommonCheck;
            var run = Ui.Button(_checking ? "Checking…" : "Check", () =>
            {
                _checking = true; Refresh();
                var d = Application.Current.Dispatcher;
                Task.Run(() => Host.RunRecycleCheck()).ContinueWith(_ => d.BeginInvoke(new Action(() => { _checking = false; Host.Poke(); Refresh(); })));
            }, Btn.Normal);
            run.IsEnabled = !_checking;
            var rows2 = new List<UIElement?> { Ui.Row($"Recycle Bin on drive {letter}:", check.Result == RecycleCheckResult.NotRun ? "Check that deleting in File Explorer on this drive uses the Recycle Bin." : check.Message, run) };
            if (check.Result == RecycleCheckResult.PermanentOnDrive) rows2.Add(Cards.Note("Tip: delete files from the folder itself, or turn off “Show as a drive”.", warn: true));
            Add(Cards.Group(null, rows2.ToArray()), 28);
        }
        return page;
    }

    private static UIElement Pad(UIElement e) { if (e is FrameworkElement fe) fe.Margin = new Thickness(0, 10, 0, 10); return e; }

    private void Enable(bool on, HostFacts h)
    {
        if (on)
        {
            var folder = h.CommonFolder;
            try { Directory.CreateDirectory(folder); } catch (Exception e) { Ui.Message(Ctx.Owner, "Common Storage", $"The folder couldn't be created: {e.Message}"); Refresh(); return; }
            bool hasFiles; try { hasFiles = Directory.EnumerateFileSystemEntries(folder).Any(); } catch (Exception) { hasFiles = false; }
            if (hasFiles && !Ui.Confirm(Ctx.Owner, "Use this folder?", $"The folder already has files:\n\n{folder}\n\nEverything in it will be shared with the devices you add to Common Storage. Continue?", "Use folder")) { Refresh(); return; }
        }
        Host.SetCommonStorage(on);
    }

    private void ChangeFolder(HostFacts h)
    {
        var picked = Ui.PickFolder(h.CommonFolder, "Choose the Common Storage folder");
        if (picked is null) return;
        if (picked.Length <= 3) { Ui.Message(Ctx.Owner, "Common Storage", "Pick a folder, not a whole drive."); return; }
        if (Exclusions.IsInside(picked, new[] { Host.Paths.Data }) || Exclusions.IsInside(Host.Paths.Data, new[] { picked }))
        { Ui.Message(Ctx.Owner, "Common Storage", "That folder overlaps with Personal Server's own data. Choose another."); return; }
        bool hasFiles; try { hasFiles = Directory.EnumerateFileSystemEntries(picked).Any(); } catch (Exception) { hasFiles = false; }
        if (hasFiles && h.CommonEnabled && !Ui.Confirm(Ctx.Owner, "Use this folder?", $"This folder already has files:\n\n{picked}\n\nEverything in it will be shared with your Common Storage devices. Continue?", "Use folder")) return;
        Host.SetCommonStorage(h.CommonEnabled, picked);
    }

    private static void Open(string folder) { try { Directory.CreateDirectory(folder); } catch (Exception) { } Ui.Open(folder); }
}
