using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media;

namespace PersonalServer.App.Views;

public enum Tx { Title, Heading, Body, Strong, Secondary, Caption, Mono }
public enum Btn { Normal, Primary, Tonal, Quiet, Danger }

/// <summary>Small builders so every screen is made the same way (and restyles itself when the theme changes). No XAML files.</summary>
public static class Ui
{
    public static readonly FontFamily Mono = new("Cascadia Mono, Consolas, Courier New");

    public static void Bind(FrameworkElement e, DependencyProperty p, string key) => e.SetResourceReference(p, key);

    public static TextBlock Text(string s, Tx role = Tx.Body, bool wrap = true)
    {
        var t = new TextBlock { Text = s, TextWrapping = wrap ? TextWrapping.Wrap : TextWrapping.NoWrap, TextTrimming = wrap ? TextTrimming.None : TextTrimming.CharacterEllipsis };
        string brush = "TextBrush";
        switch (role)
        {
            case Tx.Title: t.FontSize = 22; t.FontFamily = Theme.DisplayFont; break;
            case Tx.Heading: t.FontSize = 16; t.FontWeight = FontWeights.Medium; break;
            case Tx.Strong: t.FontSize = 14; t.FontWeight = FontWeights.Medium; break;
            case Tx.Secondary: t.FontSize = 13; brush = "Text2Brush"; break;
            case Tx.Caption: t.FontSize = 12; brush = "Text3Brush"; break;
            case Tx.Mono: t.FontSize = 12.5; t.FontFamily = Mono; brush = "Text2Brush"; break;
            default: t.FontSize = 14; break;
        }
        Bind(t, TextBlock.ForegroundProperty, brush);
        return t;
    }

    public static TextBlock Colored(string s, string brushKey, Tx role = Tx.Secondary) { var t = Text(s, role); Bind(t, TextBlock.ForegroundProperty, brushKey); return t; }

    /// <summary>A rounded panel on the work area (Drive's light-grey cards).</summary>
    public static Border Card(UIElement child, double pad = 16, string brush = "RaisedBrush")
    {
        var b = new Border { CornerRadius = new CornerRadius(16), Padding = new Thickness(pad), Child = child };
        Bind(b, Border.BackgroundProperty, brush);
        return b;
    }

    /// <summary>
    /// A control kept between redraws of a page (so the text you typed isn't lost) can only belong to one parent. This lets go of the old one first,
    /// otherwise WPF refuses to add it to the freshly built page.
    /// </summary>
    public static T Reuse<T>(T element) where T : FrameworkElement
    {
        switch (element.Parent)
        {
            case Panel p: p.Children.Remove(element); break;
            case Decorator d: d.Child = null; break;
            case ContentControl c: c.Content = null; break;
            case ContentPresenter cp: cp.Content = null; break;
        }
        return element;
    }

    public static Border Divider(double top = 0, double bottom = 0)
    {
        var b = new Border { Height = 1, Margin = new Thickness(0, top, 0, bottom) };
        Bind(b, Border.BackgroundProperty, "HairlineBrush"); return b;
    }

    /// <summary>A vertical list with even spacing.</summary>
    public static StackPanel VStack(double gap, params UIElement?[] items)
    {
        var p = new StackPanel { Orientation = Orientation.Vertical };
        bool first = true;
        foreach (var i in items)
        {
            if (i is null) continue;
            if (!first && i is FrameworkElement fe && fe.Margin == default) fe.Margin = new Thickness(0, gap, 0, 0);
            p.Children.Add(i); first = false;
        }
        return p;
    }

    public static StackPanel HStack(double gap, params UIElement?[] items)
    {
        var p = new StackPanel { Orientation = Orientation.Horizontal };
        bool first = true;
        foreach (var i in items)
        {
            if (i is null) continue;
            if (!first && i is FrameworkElement fe && fe.Margin == default) fe.Margin = new Thickness(gap, 0, 0, 0);
            if (i is FrameworkElement f2 && f2.VerticalAlignment == VerticalAlignment.Stretch) f2.VerticalAlignment = VerticalAlignment.Center;
            p.Children.Add(i); first = false;
        }
        return p;
    }

    public static WrapPanel Wrap(double gap, params UIElement?[] items)
    {
        var p = new WrapPanel { Orientation = Orientation.Horizontal };
        foreach (var i in items) { if (i is null) continue; if (i is FrameworkElement fe) fe.Margin = new Thickness(0, 0, gap, gap); p.Children.Add(i); }
        return p;
    }

    /// <summary>Puts items in a row: the first takes the width that is left, the rest are as wide as they need to be.</summary>
    public static Grid Line(UIElement first, params UIElement?[] rest)
    {
        var g = new Grid();
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.Children.Add(first);
        int col = 1;
        foreach (var r in rest)
        {
            if (r is null) continue;
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            if (r is FrameworkElement fe) fe.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumn(r, col++); g.Children.Add(r);
        }
        return g;
    }

    /// <summary>A setting line: title and a sentence on the left, the control on the right.</summary>
    public static Grid Row(string title, string? detail, UIElement? right)
    {
        var left = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        left.Children.Add(Text(title, Tx.Body));
        if (!string.IsNullOrEmpty(detail)) { var d = Text(detail, Tx.Secondary); d.Margin = new Thickness(0, 2, 0, 0); left.Children.Add(d); }
        if (right is FrameworkElement fe) fe.Margin = new Thickness(16, 0, 0, 0);
        var g = Line(left, right);
        g.Margin = new Thickness(0, 12, 0, 12);
        return g;
    }

    public static Button Button(string text, Action click, Btn kind = Btn.Normal, string? automationName = null)
    {
        var b = new Button { Content = text };
        b.SetResourceReference(FrameworkElement.StyleProperty, kind switch { Btn.Primary => "PsPrimary", Btn.Tonal => "PsTonal", Btn.Quiet => "PsQuiet", Btn.Danger => "PsDanger", _ => "PsButton" });
        Wire(b, click);
        AutomationProperties.SetName(b, automationName ?? text);
        return b;
    }

    /// <summary>A button with an icon in front of its words.</summary>
    public static Button IconTextButton(string icon, string text, Action click, Btn kind = Btn.Normal, string? automationName = null)
    {
        var b = Button("", click, kind, automationName ?? text);
        var label = new TextBlock { Text = text, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(8, 0, 0, 0) };
        var row = new StackPanel { Orientation = Orientation.Horizontal };
        row.Children.Add(Icons.Make(icon, 18, null)); row.Children.Add(label);
        b.Content = row; b.Padding = new Thickness(16, 0, 20, 0);
        return b;
    }

    public static Button IconButton(string icon, Action click, string name, double size = 24)
    {
        var b = new Button { Content = Icons.Make(icon, size, null), ToolTip = name };
        b.SetResourceReference(FrameworkElement.StyleProperty, "PsIconButton");
        Wire(b, click);
        AutomationProperties.SetName(b, name);
        return b;
    }

    private static void Wire(Button b, Action click) =>
        b.Click += (_, _) => { try { click(); } catch (Exception e) { Services.Log.Error("A button handler failed", e); Message(null, "Something went wrong", e.Message); } };

    public static ToggleButton Switch(bool on, Action<bool> changed, string automationName)
    {
        var t = new ToggleButton { IsChecked = on };
        t.SetResourceReference(FrameworkElement.StyleProperty, "PsSwitch");
        t.Click += (_, _) => { try { changed(t.IsChecked == true); } catch (Exception e) { Services.Log.Error("A switch handler failed", e); t.IsChecked = !t.IsChecked; Message(null, "Something went wrong", e.Message); } };
        AutomationProperties.SetName(t, automationName);
        return t;
    }

    public static TextBox Input(string text = "", double width = 220, int maxLength = 0, string? name = null)
    {
        var t = new TextBox { Text = text, Width = width, VerticalContentAlignment = VerticalAlignment.Center };
        if (name is not null) AutomationProperties.SetName(t, name);
        if (maxLength > 0) t.MaxLength = maxLength;
        t.SetResourceReference(FrameworkElement.StyleProperty, "PsTextBox");
        return t;
    }

    /// <summary>A row of exclusive choices (Light | Dark | Windows).</summary>
    public static Border Segments(string group, IReadOnlyList<string> labels, int selected, Action<int> chosen, bool enabled = true)
    {
        var panel = new StackPanel { Orientation = Orientation.Horizontal };
        for (int i = 0; i < labels.Count; i++)
        {
            int index = i;
            var r = new RadioButton { Content = labels[i], GroupName = group, IsChecked = i == selected, IsEnabled = enabled };
            r.SetResourceReference(FrameworkElement.StyleProperty, "PsSegment");
            r.Click += (_, _) => { try { chosen(index); } catch (Exception e) { Services.Log.Error("A choice handler failed", e); } };
            AutomationProperties.SetName(r, labels[i]);
            panel.Children.Add(r);
        }
        var b = new Border { CornerRadius = new CornerRadius(19), BorderThickness = new Thickness(1), Child = panel, HorizontalAlignment = HorizontalAlignment.Left };
        Bind(b, Border.BorderBrushProperty, "OutlineBrush");
        return b;
    }

    public static System.Windows.Shapes.Ellipse Dot(string brushKey, double size = 10)
    {
        var e = new System.Windows.Shapes.Ellipse { Width = size, Height = size, VerticalAlignment = VerticalAlignment.Center };
        e.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, brushKey); return e;
    }

    public static string DotFor(Core.Hub.StatusLevel level) => level switch
    {
        Core.Hub.StatusLevel.Ok => "OkBrush", Core.Hub.StatusLevel.Busy => "AccentBrush", Core.Hub.StatusLevel.Attention => "WarnBrush", _ => "Text3Brush",
    };

    /// <summary>A small outlined label ("Can edit", "Common Storage").</summary>
    public static Border Chip(string text, string? icon = null, string tone = "Text2Brush")
    {
        var row = new StackPanel { Orientation = Orientation.Horizontal };
        if (icon is not null) { var i = Icons.Make(icon, 14, tone); i.Margin = new Thickness(0, 0, 5, 0); row.Children.Add(i); }
        row.Children.Add(Colored(text, tone, Tx.Caption));
        var b = new Border { CornerRadius = new CornerRadius(8), BorderThickness = new Thickness(1), Padding = new Thickness(8, 3, 8, 3), Child = row, VerticalAlignment = VerticalAlignment.Center };
        Bind(b, Border.BorderBrushProperty, "HairlineBrush");
        return b;
    }

    /// <summary>A thin bar showing how far something is (0 to 1).</summary>
    public static FrameworkElement Progress(double fraction, double width = 0)
    {
        fraction = double.IsNaN(fraction) ? 0 : Math.Clamp(fraction, 0, 1);
        var g = new Grid { Height = 4 };
        var track = new Border { CornerRadius = new CornerRadius(2) }; Bind(track, Border.BackgroundProperty, "HighBrush");
        g.Children.Add(track);
        var inner = new Grid();
        inner.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(fraction, 0.0001), GridUnitType.Star) });
        inner.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(1 - fraction, 0.0001), GridUnitType.Star) });
        var fill = new Border { CornerRadius = new CornerRadius(2) }; Bind(fill, Border.BackgroundProperty, "AccentBrush");
        inner.Children.Add(fill); g.Children.Add(inner);
        if (width > 0) g.Width = width;
        return g;
    }

    // ---- Pop-up menus -----------------------------------------------------------------------------------------------------

    private static int _openPopups;

    /// <summary>True while a pop-up menu is open, so the page behind it isn't redrawn under it.</summary>
    public static bool MenuIsOpen => Volatile.Read(ref _openPopups) > 0;

    /// <summary>Opens a menu under <paramref name="anchor"/>, lined up with its right edge. <paramref name="build"/> receives the function that closes the menu.</summary>
    public static void ShowMenu(FrameworkElement anchor, Func<Action, IReadOnlyList<UIElement>> build)
    {
        var popup = new Popup { PlacementTarget = anchor, Placement = PlacementMode.Custom, StaysOpen = false, AllowsTransparency = true, PopupAnimation = PopupAnimation.None };
        void Close() => popup.IsOpen = false;
        var stack = new StackPanel { Margin = new Thickness(0, 8, 0, 8) };
        foreach (var e in build(Close)) stack.Children.Add(e);
        var card = new Border
        {
            CornerRadius = new CornerRadius(12), MinWidth = 256, Child = stack, BorderThickness = new Thickness(1), Margin = new Thickness(0, 2, 0, 2),
        };
        Bind(card, Border.BackgroundProperty, "MenuBrush"); Bind(card, Border.BorderBrushProperty, "HairlineBrush");
        System.Windows.Documents.TextElement.SetFontFamily(card, Theme.TextFont);
        popup.Child = card;
        popup.CustomPopupPlacementCallback = (popupSize, targetSize, _) =>
            new[] { new CustomPopupPlacement(new Point(targetSize.Width - popupSize.Width, targetSize.Height), PopupPrimaryAxis.None) };
        popup.Opened += (_, _) => Interlocked.Increment(ref _openPopups);
        popup.Closed += (_, _) => Interlocked.Decrement(ref _openPopups);
        popup.IsOpen = true;
    }

    /// <summary>One entry of a menu. A check mark on the right shows a switch that is on; <paramref name="check"/> null means it isn't a switch.</summary>
    public static Button MenuItem(string? icon, string text, Action click, Action close, bool? check = null, bool danger = false)
    {
        var g = new Grid();
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(36) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        if (icon is not null) { var i = Icons.Make(icon, 20, danger ? "ErrorBrush" : "Text2Brush"); i.HorizontalAlignment = HorizontalAlignment.Left; g.Children.Add(i); }
        var t = Colored(text, danger ? "ErrorBrush" : "TextBrush", Tx.Body); t.VerticalAlignment = VerticalAlignment.Center; Grid.SetColumn(t, 1); g.Children.Add(t);
        if (check == true) { var c = Icons.Make("check", 20, "AccentBrush"); Grid.SetColumn(c, 2); g.Children.Add(c); }
        var b = new Button { Content = g };
        b.SetResourceReference(FrameworkElement.StyleProperty, "PsMenuItem");
        b.Click += (_, _) =>
        {
            close();
            b.Dispatcher.BeginInvoke(new Action(() => { try { click(); } catch (Exception e) { Services.Log.Error("A menu handler failed", e); Message(null, "Something went wrong", e.Message); } }));
        };
        AutomationProperties.SetName(b, check is null ? text : text + (check == true ? ", on" : ", off"));
        return b;
    }

    public static UIElement MenuLabel(string text)
    {
        var t = Text(text, Tx.Caption); t.Margin = new Thickness(16, 6, 16, 4); return t;
    }

    public static UIElement MenuLine()
    {
        var d = Divider(6, 6); return d;
    }

    /// <summary>Four device icons in a row; the one that is chosen has a highlight.</summary>
    public static UIElement MenuKinds(string current, Action<string> choose, Action close)
    {
        var row = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(16, 4, 16, 6) };
        foreach (var (kind, label) in new[] { ("phone", "Phone"), ("tablet", "Tablet"), ("laptop", "Laptop"), ("desktop", "Computer") })
        {
            var k = kind;
            var ring = new Border { CornerRadius = new CornerRadius(26), Padding = new Thickness(3), Margin = new Thickness(0, 0, 6, 0), Child = Icons.Kind(kind, 40), ToolTip = label };
            if (current == kind) Bind(ring, Border.BackgroundProperty, "PillBrush");
            var b = new Button { Content = ring, Width = 52, Height = 52 };
            b.SetResourceReference(FrameworkElement.StyleProperty, "PsIconButton");
            b.Click += (_, _) => { close(); b.Dispatcher.BeginInvoke(new Action(() => choose(k))); };
            AutomationProperties.SetName(b, label);
            row.Children.Add(b);
        }
        return row;
    }

    // ---- Dialogs ----------------------------------------------------------------------------------------------------------------

    /// <summary>Shows a small themed window and returns the number of the button that was pressed (-1 when it was closed). <paramref name="accept"/> may refuse a button.</summary>
    private static int Ask(Window? owner, string title, UIElement body, IReadOnlyList<(string Text, Btn Kind)> buttons, int enter, int cancel, Func<int, bool>? accept = null, Action<Window>? loaded = null)
    {
        var win = new Window
        {
            Title = title, SizeToContent = SizeToContent.WidthAndHeight, ResizeMode = ResizeMode.NoResize, ShowInTaskbar = false, MinWidth = 380, MaxWidth = 560,
            WindowStartupLocation = owner is { IsVisible: true } ? WindowStartupLocation.CenterOwner : WindowStartupLocation.CenterScreen, FontFamily = Theme.TextFont, UseLayoutRounding = true,
        };
        if (owner is { IsVisible: true }) win.Owner = owner;
        win.SetResourceReference(Window.BackgroundProperty, "SurfaceBrush"); win.SetResourceReference(Window.ForegroundProperty, "TextBrush");
        int result = -1;
        var row = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 24, 0, 0) };
        for (int i = 0; i < buttons.Count; i++)
        {
            int n = i;
            var b = Button(buttons[i].Text, () => { if (accept?.Invoke(n) ?? true) { result = n; win.Close(); } }, buttons[i].Kind);
            b.IsDefault = i == enter; b.IsCancel = i == cancel; b.Margin = new Thickness(i == 0 ? 0 : 8, 0, 0, 0);
            row.Children.Add(b);
        }
        var stack = new StackPanel { Margin = new Thickness(24, 22, 24, 20) };
        stack.Children.Add(body); stack.Children.Add(row);
        win.Content = stack;
        win.SourceInitialized += (_, _) => NativeUi.TitleBar(win, Theme.IsDark, Theme.ColorOf("SurfaceBrush"), Theme.ColorOf("TextBrush"));
        win.Loaded += (_, _) => loaded?.Invoke(win);
        win.ShowDialog();
        return result;
    }

    /// <summary>A short answer to the owner (never a stack trace).</summary>
    public static void Message(Window? owner, string title, string text) =>
        Ask(owner, title, Text(text, Tx.Body), new[] { ("OK", Btn.Primary) }, 0, 0);

    /// <summary>A question with two buttons; the safe one (cancel) is the one Enter and Escape press.</summary>
    public static bool Confirm(Window? owner, string title, string text, string yes = "Yes", bool danger = false) =>
        Ask(owner, title, Text(text, Tx.Body), new[] { ("Cancel", Btn.Quiet), (yes, danger ? Btn.Danger : Btn.Primary) }, 0, 0) == 1;

    /// <summary>Asks for one line of text. Returns null when cancelled.</summary>
    public static string? Prompt(Window? owner, string title, string label, string initial, string ok = "Save", int maxLength = 40)
    {
        var box = Input(initial, 340, maxLength, label);
        var stack = VStack(10, Text(label, Tx.Secondary), box);
        var r = Ask(owner, title, stack, new[] { ("Cancel", Btn.Quiet), (ok, Btn.Primary) }, 1, 0, accept: n => n == 0 || box.Text.Trim().Length > 0, loaded: _ => { box.Focus(); box.SelectAll(); });
        return r == 1 ? box.Text.Trim() : null;
    }

    /// <summary>Opens a folder or file in Explorer without ever throwing.</summary>
    public static void Open(string path)
    {
        try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(path) { UseShellExecute = true }); }
        catch (Exception e) { Services.Log.Warn("Couldn't open " + e.GetType().Name); Message(null, "Couldn't open it", e.Message); }
    }

    public static string? PickFolder(string? start, string description)
    {
        using var d = new System.Windows.Forms.FolderBrowserDialog { Description = description, UseDescriptionForTitle = true, ShowNewFolderButton = true };
        if (!string.IsNullOrEmpty(start) && Directory.Exists(start)) d.SelectedPath = start;
        return d.ShowDialog() == System.Windows.Forms.DialogResult.OK ? d.SelectedPath : null;
    }
}
