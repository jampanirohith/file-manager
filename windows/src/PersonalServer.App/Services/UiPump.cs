using System.Windows.Threading;

namespace PersonalServer.App.Services;

/// <summary>Turns a burst of "something changed" signals from any thread into one call on the UI thread, at most every 200 ms.</summary>
public sealed class UiPump
{
    private readonly Dispatcher _dispatcher; private readonly Action _action; private readonly int _delayMs; private int _pending;

    public UiPump(Dispatcher dispatcher, Action action, int delayMs = 200) { _dispatcher = dispatcher; _action = action; _delayMs = delayMs; }

    public void Poke()
    {
        if (Interlocked.Exchange(ref _pending, 1) == 1) return;
        Task.Delay(_delayMs).ContinueWith(_ =>
        {
            try
            {
                _dispatcher.BeginInvoke(new Action(() =>
                {
                    Interlocked.Exchange(ref _pending, 0);
                    try { _action(); } catch (Exception e) { Log.Error("Refreshing the screen failed", e); }
                }));
            }
            catch (Exception) { Interlocked.Exchange(ref _pending, 0); }       // the app is shutting down
        }, TaskScheduler.Default);
    }
}
