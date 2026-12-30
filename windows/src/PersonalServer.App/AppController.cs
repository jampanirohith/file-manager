using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using Microsoft.Win32;
using PersonalServer.App.Services;
using PersonalServer.App.Views;
using PersonalServer.Core.Data;
using PersonalServer.Windows.Session;

namespace PersonalServer.App;

/// <summary>
/// Owns the windows and the icon, and nothing else: starts the engine, shows the right window when asked, passes changes to whatever is open and
/// shuts everything down in order. Closing a window never stops anything; Exit does.
/// </summary>
public sealed class AppController
{
    private readonly AppPaths _paths; private readonly SingleInstance _single; private readonly bool _minimized;
    private Application _app = null!; private AppHost? _host; private TrayIcon? _tray; private FlyoutWindow? _flyout; private MainWindow? _main;
    private UiPump? _pump; private Notifier? _notifier; private bool _exiting;
    private readonly bool _hardwareGraphics; private long _flyoutClosedAt;

    public AppController(AppPaths paths, SingleInstance single, bool minimized, bool hardwareGraphics = false) { _paths = paths; _single = single; _minimized = minimized; _hardwareGraphics = hardwareGraphics; }

    public int Run()
    {
        // Draw with the processor unless the owner asked otherwise: no Direct3D device is made, so the NVIDIA chip on a two-chip laptop is never woken by this program.
        // This has to be set before the first window exists.
        RenderOptions.ProcessRenderMode = _hardwareGraphics ? RenderMode.Default : RenderMode.SoftwareOnly;
        if (!_hardwareGraphics && !GraphicsPreference.EnsurePowerSaving(Environment.ProcessPath ?? "")) Log.Warn("Couldn't ask Windows to keep Personal Server on the power-saving graphics chip.");
        Log.Info(_hardwareGraphics ? "Drawing with the graphics card (asked for)." : "Drawing with the processor; kept off the discrete graphics card.");
        _app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        _app.DispatcherUnhandledException += (_, e) => { Log.Error("The screen hit an error", e.Exception); e.Handled = true; };
        _app.SessionEnding += (_, _) => Shutdown();
        Theme.LoadStyles(); Theme.Apply("light");

        try { _host = new AppHost(_paths); }
        catch (Exception e)
        {
            Log.Error("Personal Server couldn't start", e);
            MessageBox.Show($"Personal Server couldn't start.\n\n{e.Message}\n\nDetails are in the log folder:\n{_paths.Logs}", "Personal Server", MessageBoxButton.OK, MessageBoxImage.Error);
            return 1;
        }
        try { return RunUi(); }
        catch (Exception e)
        {
            Log.Error("The screens couldn't be set up", e);
            try { MessageBox.Show($"Personal Server couldn't open its window.\n\n{e.Message}\n\nDetails are in the log folder:\n{_paths.Logs}", "Personal Server", MessageBoxButton.OK, MessageBoxImage.Error); } catch (Exception) { }
            Shutdown();
            return 1;
        }
    }

    private int RunUi()
    {
        Theme.Apply(_host!.State().Host.ThemeMode);
        SystemEvents.UserPreferenceChanged += OnSystemPreference;

        _tray = new TrayIcon { IsPaused = () => _host.State().Host.SyncPaused };
        _notifier = new Notifier(_host, _tray.Balloon);
        _tray.Clicked += () => Ui(ToggleFlyout);
        _tray.BalloonClicked += () => Ui(OpenFlyout);
        _tray.OpenRequested += () => Ui(() => ShowMain(Section.Devices));
        _tray.AddDeviceRequested += () => Ui(() => ShowMain(Section.AddDevice));
        _tray.SyncRequested += () => _host.SyncAllNow();
        _tray.PauseToggleRequested += () => Ui(TogglePause);
        _tray.ExitRequested += () => Ui(Exit);

        _pump = new UiPump(_app.Dispatcher, OnChanged);
        _host.Changed += _pump.Poke;
        _host.Paired += d => Ui(() => { _notifier?.Paired(d); ShowMain(Section.Devices); });
        _single.ShowRequested += () => Ui(() => ShowMain(Section.Devices));
        _single.ExitRequested += () => Ui(Shutdown);                    // the installer is updating or removing the program

        bool firstRun = !_host.Hub.Settings.GetBool(Keys.HideTrayHint, false);
        if (firstRun)
        {
            _host.Hub.Settings.SetBool(Keys.HideTrayHint, true);
            _app.Dispatcher.BeginInvoke(new Action(() =>
            {
                _tray.Balloon("Personal Server is running", "It lives in the notification area, near the clock. Click its icon to open it.");
                ShowMain(Section.Devices);
            }));
        }
        else if (!_minimized) _app.Dispatcher.BeginInvoke(new Action(() => ShowMain(Section.Devices)));
        if (_host.Hub.RecoveredFromDamage)
            _app.Dispatcher.BeginInvoke(new Action(() => _tray.Balloon("Settings were damaged", "Personal Server started with fresh settings. Your devices need to be added again. Your files are untouched.")));

        OnChanged();
        _app.Run();
        Shutdown();
        return 0;
    }

    private void Ui(Action a) { try { _app.Dispatcher.BeginInvoke(new Action(() => { try { a(); } catch (Exception e) { Log.Error("An action failed", e); } })); } catch (Exception) { } }

    private void OnSystemPreference(object sender, UserPreferenceChangedEventArgs e)
    {
        if (e.Category is UserPreferenceCategory.General or UserPreferenceCategory.Color) Ui(() => { if (Theme.Mode == "system") Theme.Apply("system"); });
    }

    private void OnChanged()
    {
        if (_host is null || _exiting) return;
        var s = _host.State();
        _tray?.Update(s.Status);
        if (_flyout is { IsVisible: true }) _flyout.Refresh(s);
        _main?.Refresh(s);
        _notifier?.Observe(s);
    }

    /// <summary>A click on the icon opens the panel, or closes it when it is open. The panel is a new window each time and is destroyed when it closes: no hidden window is kept alive.</summary>
    private void ToggleFlyout()
    {
        if (_flyout is { IsVisible: true } open) { open.Dismiss(); return; }
        if (Environment.TickCount64 - _flyoutClosedAt < 300) return;        // the same click that took focus away and closed it
        OpenFlyout();
    }

    private void OpenFlyout()
    {
        if (_host is null || _exiting) return;
        if (_flyout is { IsVisible: true } open) { open.Open(); return; }
        var f = new FlyoutWindow(_host, new FlyoutActions(
            OpenMain: () => ShowMain(Section.Devices), AddDevice: () => ShowMain(Section.AddDevice), Go: s => ShowMain(s), Exit: Exit, TogglePause: TogglePause));
        f.Closed += (_, _) => { if (ReferenceEquals(_flyout, f)) _flyout = null; _flyoutClosedAt = Environment.TickCount64; };
        _flyout = f;
        f.Open();
    }

    private void ShowMain(Section section)
    {
        if (_host is null || _exiting) return;
        if (_main is null)
        {
            _main = new MainWindow(_host);
            _main.Closed += (_, _) => _main = null;
            _main.Show();
        }
        else { if (_main.WindowState == WindowState.Minimized) _main.WindowState = WindowState.Normal; _main.Show(); }
        _main.Go(section);
        _main.Activate();
        _main.Topmost = true; _main.Topmost = false;          // come to the front even when started from another program
    }

    private void TogglePause()
    {
        if (_host is null) return;
        _host.SetSyncPaused(!_host.State().Host.SyncPaused);
    }

    private void Exit()
    {
        if (_host is null || _exiting) return;
        var s = _host.State();
        bool inUse = s.Peers.Any(p => p.Connected) || s.Drives.Any(d => d.Mounted);
        if (inUse && MessageBox.Show("Exit Personal Server?\n\nYour devices will lose access to this PC, and their drives disappear from File Explorer until Personal Server runs again.",
                "Exit Personal Server", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return;
        Shutdown();
    }

    private void Shutdown()
    {
        if (_exiting) return; _exiting = true;
        try { SystemEvents.UserPreferenceChanged -= OnSystemPreference; } catch (Exception) { }
        try { _flyout?.Close(); } catch (Exception) { }
        try { _main?.Close(); } catch (Exception) { }
        try { _tray?.Dispose(); } catch (Exception) { }
        try { _host?.Dispose(); } catch (Exception e) { Log.Error("Shutting down", e); }
        try { _app.Shutdown(); } catch (Exception) { }
    }
}
