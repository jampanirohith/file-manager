using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;

namespace PersonalServer.App.Views;

/// <summary>Small window-chrome calls. All are best-effort: a failure leaves the default look, never an error.</summary>
internal static class NativeUi
{
    [DllImport("dwmapi.dll")] private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);
    [DllImport("user32.dll")] private static extern bool DestroyIcon(IntPtr handle);

    private const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20, DWMWA_WINDOW_CORNER_PREFERENCE = 33, DWMWCP_ROUND = 2, DWMWA_BORDER_COLOR = 34, DWMWA_CAPTION_COLOR = 35, DWMWA_TEXT_COLOR = 36;

    /// <summary>Dark or light title bar (Windows 10 1809+). On Windows 11 the bar and the frame also take the given colours, so the title bar blends into the window.</summary>
    public static void TitleBar(Window w, bool dark, System.Windows.Media.Color? caption = null, System.Windows.Media.Color? text = null)
    {
        try
        {
            var h = new WindowInteropHelper(w).Handle; if (h == IntPtr.Zero) return;
            int v = dark ? 1 : 0; DwmSetWindowAttribute(h, DWMWA_USE_IMMERSIVE_DARK_MODE, ref v, 4);
            if (caption is { } c) { int bg = c.R | (c.G << 8) | (c.B << 16); DwmSetWindowAttribute(h, DWMWA_CAPTION_COLOR, ref bg, 4); DwmSetWindowAttribute(h, DWMWA_BORDER_COLOR, ref bg, 4); }
            if (text is { } t) { int fg = t.R | (t.G << 8) | (t.B << 16); DwmSetWindowAttribute(h, DWMWA_TEXT_COLOR, ref fg, 4); }
        }
        catch (Exception) { }
    }

    /// <summary>The colours the theme gives the title bar.</summary>
    public static void Themed(Window w) =>
        TitleBar(w, Theme.IsDark, Theme.ColorOf("BgBrush"), Theme.ColorOf("TextBrush"));

    /// <summary>Rounded corners on Windows 11 (ignored elsewhere).</summary>
    public static void Round(Window w)
    {
        try { var h = new WindowInteropHelper(w).Handle; if (h == IntPtr.Zero) return; int v = DWMWCP_ROUND; DwmSetWindowAttribute(h, DWMWA_WINDOW_CORNER_PREFERENCE, ref v, 4); } catch (Exception) { }
    }

    public static void Destroy(IntPtr icon) { try { if (icon != IntPtr.Zero) DestroyIcon(icon); } catch (Exception) { } }
}
