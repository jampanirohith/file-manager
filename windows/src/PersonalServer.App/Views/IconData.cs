using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Text.RegularExpressions;

namespace PersonalServer.App.Views;

/// <summary>
/// The shapes of the app's icons (24 × 24 outlines in the Material style) as vector path text, and the plain text handling that goes with them. Nothing here touches the
/// screen toolkit, so a test can check every shape: a mistyped number would otherwise only show up as an error when a page is built on a real PC.
/// </summary>
public static class IconData
{
    public const string Phone = "phone", Tablet = "tablet", Laptop = "laptop", Desktop = "desktop";

    public static readonly IReadOnlyDictionary<string, string> Paths = new Dictionary<string, string>
    {
        ["phone"] = "M17 1.01L7 1c-1.1 0-2 .9-2 2v18c0 1.1.9 2 2 2h10c1.1 0 2-.9 2-2V3c0-1.1-.9-1.99-2-1.99zM17 19H7V5h10v14z",
        ["tablet"] = "M3.5 4H20.5C21.88 4 23 5.12 23 6.5V17.5C23 18.88 21.88 20 20.5 20H3.5C2.12 20 1 18.88 1 17.5V6.5C1 5.12 2.12 4 3.5 4ZM5 6.5V17.5H21V6.5ZM3 11.1C2.5 11.1 2.1 11.5 2.1 12C2.1 12.5 2.5 12.9 3 12.9C3.5 12.9 3.9 12.5 3.9 12C3.9 11.5 3.5 11.1 3 11.1Z",
        ["laptop"] = "M20 18c1.1 0 1.99-.9 1.99-2L22 6c0-1.1-.9-2-2-2H4c-1.1 0-2 .9-2 2v10c0 1.1.9 2 2 2H0v2h24v-2h-4zM4 6h16v10H4V6z",
        ["desktop"] = "M21 2H3c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h7v2H8v2h8v-2h-2v-2h7c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H3V4h18v12z",
        ["devices"] = "M4 6h18V4H4c-1.1 0-2 .9-2 2v11H0v3h14v-3H4V6zm19 2h-6c-.55 0-1 .45-1 1v10c0 .55.45 1 1 1h6c.55 0 1-.45 1-1V9c0-.55-.45-1-1-1zm-1 9h-4v-7h4v7z",
        ["add"] = "M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z",
        ["more"] = "M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z",
        ["settings"] = "M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z",
        ["folder"] = "M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z",
        ["folder_shared"] = "M20 6h-8l-2-2H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2zm-5 3c1.1 0 2 .9 2 2s-.9 2-2 2-2-.9-2-2 .9-2 2-2zm4 8h-8v-1c0-1.33 2.67-2 4-2s4 .67 4 2v1z",
        ["folder_open"] = "M20 6h-8l-2-2H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2zm0 12H4V8h16v10z",
        ["sync"] = "M12 4V1L8 5l4 4V6c3.31 0 6 2.69 6 6 0 1.01-.25 1.97-.7 2.8l1.46 1.46C19.54 15.03 20 13.57 20 12c0-4.42-3.58-8-8-8zm0 14c-3.31 0-6-2.69-6-6 0-1.01.25-1.97.7-2.8L5.24 7.74C4.46 8.97 4 10.43 4 12c0 4.42 3.58 8 8 8v3l4-4-4-4v3z",
        ["check_circle"] = "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm-2 15l-5-5 1.41-1.41L10 14.17l7.59-7.59L19 8l-9 9z",
        ["error"] = "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-2h2v2zm0-4h-2V7h2v6z",
        ["warning"] = "M1 21h22L12 2 1 21zm12-3h-2v-2h2v2zm0-4h-2v-4h2v4z",
        ["info"] = "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z",
        ["close"] = "M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z",
        ["check"] = "M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z",
        ["copy"] = "M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z",
        ["pause"] = "M6 19h4V5H6v14zm8-14v14h4V5h-4z",
        ["play"] = "M8 5v14l11-7z",
        ["delete"] = "M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z",
        ["edit"] = "M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z",
        ["exit"] = "M10.09 15.59L11.5 17l5-5-5-5-1.41 1.41L12.67 11H3v2h9.67l-2.58 2.59zM19 3H5c-1.11 0-2 .9-2 2v4h2V5h14v14H5v-4H3v4c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2z",
        ["expand_more"] = "M16.59 8.59L12 13.17 7.41 8.59 6 10l6 6 6-6z",
        ["expand_less"] = "M12 8l-6 6 1.41 1.41L12 10.83l4.59 4.58L18 14z",
        ["open"] = "M19 19H5V5h7V3H5c-1.11 0-2 .9-2 2v14c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2v-7h-2v7zM14 3v2h3.59l-9.83 9.83 1.41 1.41L19 6.41V10h2V3h-7z",
        ["cloud"] = "M19.35 10.04C18.67 6.59 15.64 4 12 4 9.11 4 6.6 5.64 5.35 8.04 2.34 8.36 0 10.91 0 14c0 3.31 2.69 6 6 6h13c2.76 0 5-2.24 5-5 0-2.64-2.05-4.78-4.65-4.96z",
        ["offline_pin"] = "M12 2C6.5 2 2 6.5 2 12s4.5 10 10 10 10-4.5 10-10S17.5 2 12 2zm5 16H7v-2h10v2zm-6.7-4L7 10.7l1.4-1.4 1.9 1.9 5.3-5.3 1.4 1.4-6.7 6.7z",
        ["refresh"] = "M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-7.99 8s3.57 8 7.99 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z",
    };

    /// <summary>The icon for a kind of device (<c>phone</c>, <c>tablet</c>, <c>laptop</c>, <c>desktop</c>); anything else is a phone.</summary>
    public static string ForKind(string? kind) => kind switch { Tablet => Tablet, Laptop => Laptop, Desktop => Desktop, _ => Phone };

    private static readonly Regex Token = new(@"[A-Za-z]|-?(?:\d+\.?\d*|\.\d+)", RegexOptions.CultureInvariant);

    /// <summary>
    /// Puts every command and number in the path text on its own, separated by spaces ("c1.1.9 2 2 2" becomes "c 1.1 0.9 2 2 2"; "1.99-.9" becomes "1.99 -0.9").
    /// The compact form is allowed by the path format, but spelling it out leaves nothing for a parser to guess.
    /// </summary>
    public static string Normalize(string d) =>
        string.Join(' ', Token.Matches(d).Select(m => char.IsLetter(m.Value[0]) ? m.Value : double.Parse(m.Value, CultureInfo.InvariantCulture).ToString("R", CultureInfo.InvariantCulture)));

    private static readonly Dictionary<char, int> Arity = new()
    {
        ['M'] = 2, ['L'] = 2, ['H'] = 1, ['V'] = 1, ['C'] = 6, ['S'] = 4, ['Q'] = 4, ['T'] = 2, ['Z'] = 0,
    };

    /// <summary>Null when the text is a well-formed path made only of the commands the app uses; otherwise what is wrong with it.</summary>
    public static string? Check(string d)
    {
        var tokens = Normalize(d).Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (tokens.Length == 0) return "empty";
        if (d.Any(c => !(char.IsLetterOrDigit(c) || c is '.' or '-' or ' ' or ','))) return "unexpected character";
        if (char.ToUpperInvariant(tokens[0][0]) != 'M' || !char.IsLetter(tokens[0][0])) return "must start with M";
        char cmd = ' '; int args = 0, need = 0; bool any = false;
        foreach (var t in tokens)
        {
            if (char.IsLetter(t[0]))
            {
                if (cmd != ' ' && need > 0 && args % need != 0) return $"command {cmd} has {args} numbers";
                if (cmd != ' ' && need > 0 && args == 0) return $"command {cmd} has no numbers";
                cmd = t[0]; char u = char.ToUpperInvariant(cmd);
                if (!Arity.TryGetValue(u, out need)) return $"unsupported command {cmd}";
                args = 0; any = true;
            }
            else
            {
                if (cmd == ' ') return "number before any command";
                if (need == 0) return $"command {cmd} takes no numbers";
                args++;
            }
        }
        if (need > 0 && (args == 0 || args % need != 0)) return $"command {cmd} has {args} numbers";
        return any ? null : "no commands";
    }
}
