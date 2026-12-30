using System.Collections.Concurrent;
using System.Diagnostics;
using System.Text;
using PersonalServer.Protocol;

namespace PersonalServer.Tests.Support;

/// <summary>
/// Marks a test that needs the real Android protocol classes (see tests/AndroidInterop/README.md). It is skipped, not failed, when they are not
/// available, so the rest of the suite runs anywhere. Set PS_ANDROID_CLASSES, PS_KOTLIN_STDLIB (and build the harness with build.sh) to enable it.
/// </summary>
public sealed class AndroidFactAttribute : FactAttribute
{
    public AndroidFactAttribute()
    {
        if (!AndroidPeerProcess.Available(out var why)) Skip = "Android interop not available: " + why;
    }
}

/// <summary>Runs the Java harness (real Android classes) as a child process and talks to it line by line.</summary>
public sealed class AndroidPeerProcess : IDisposable
{
    private readonly Process _p;
    private readonly BlockingCollection<string> _lines = new();
    public ConcurrentQueue<string> Events { get; } = new();
    public string PublicKeyB64 { get; private set; } = "";
    public string DeviceId { get; private set; } = "";
    public byte[] PublicKey => Crypto.UnB64(PublicKeyB64);
    public int HostPort { get; private set; }

    private static string? Env(string n) => Environment.GetEnvironmentVariable(n);

    public static string HarnessDir()
    {
        var d = Env("PS_HARNESS_DIR");
        if (!string.IsNullOrEmpty(d)) return d;
        var dir = new DirectoryInfo(AppContext.BaseDirectory);
        while (dir is not null && !Directory.Exists(Path.Combine(dir.FullName, "tests", "AndroidInterop"))) dir = dir.Parent;
        return dir is null ? "" : Path.Combine(dir.FullName, "tests", "AndroidInterop", "build");
    }

    public static bool Available(out string why)
    {
        if (string.IsNullOrEmpty(Env("PS_ANDROID_CLASSES"))) { why = "PS_ANDROID_CLASSES is not set"; return false; }
        if (string.IsNullOrEmpty(Env("PS_KOTLIN_STDLIB"))) { why = "PS_KOTLIN_STDLIB is not set"; return false; }
        if (!File.Exists(Path.Combine(HarnessDir(), "AndroidPeer.class"))) { why = "the harness is not built (tests/AndroidInterop/build.sh)"; return false; }
        why = ""; return true;
    }

    public AndroidPeerProcess()
    {
        var cp = string.Join(Path.PathSeparator, HarnessDir(), Env("PS_ANDROID_CLASSES"), Env("PS_KOTLIN_STDLIB"));
        var psi = new ProcessStartInfo("java")
        {
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true, UseShellExecute = false,
            StandardOutputEncoding = new UTF8Encoding(false), StandardInputEncoding = new UTF8Encoding(false),
        };
        psi.ArgumentList.Add("-cp"); psi.ArgumentList.Add(cp); psi.ArgumentList.Add("AndroidPeer");
        psi.Environment["LC_ALL"] = "C.UTF-8";
        psi.Environment["JAVA_TOOL_OPTIONS"] = "";
        _p = Process.Start(psi) ?? throw new InvalidOperationException("java did not start");
        new Thread(() => { try { string? l; while ((l = _p.StandardOutput.ReadLine()) is not null) Route(l); } catch { } _lines.CompleteAdding(); }) { IsBackground = true }.Start();
        new Thread(() => { try { while (_p.StandardError.ReadLine() is { } l) _ = l; } catch { } }) { IsBackground = true }.Start();
        var id = Command("identity")[0].Split(' ');
        PublicKeyB64 = id[1]; DeviceId = id[2];
    }

    private void Route(string line)
    {
        if (line.StartsWith("PAIRED_EVENT") || line.StartsWith("ENDPOINT_EVENT") || line.StartsWith("CHANGE_ASKED") || line.StartsWith("SHARING_ASKED") || line.StartsWith("NOTICE_EVENT")) Events.Enqueue(line);
        else _lines.Add(line);
    }

    /// <summary>Sends one command and returns its response lines (through the terminal line).</summary>
    public List<string> Command(string line)
    {
        _p.StandardInput.WriteLine(line); _p.StandardInput.Flush();
        var cmd = line.Split(' ')[0];
        var result = new List<string>();
        while (true)
        {
            if (!_lines.TryTake(out var l, 60_000)) throw new TimeoutException("No answer from the Android harness to: " + line);
            result.Add(l);
            if (l.StartsWith("ERROR ")) throw new InvalidOperationException("Harness error: " + Uri.UnescapeDataString(l[6..].Replace('+', ' ')));
            bool last = cmd switch
            {
                "rpc" => l.StartsWith("RESULT ") || l.StartsWith("RPC_ERROR "),
                "trusted" or "cs-tree" or "cs-entries" => l == "END",
                _ => true,
            };
            if (last) return result;
        }
    }

    public int StartHost()
    {
        var r = Command("host-start")[0].Split(' ');
        HostPort = int.Parse(r[1]); return HostPort;
    }

    // ---- Common Storage (the real Android CommonEngine / CsHandler / CommonSync) ----------------------------------

    public sealed record AndroidSyncResult(int Pulled, int Pushed, int Conflicts, int Deletions, int Unchanged, int Paused, long Bytes, bool Cancelled, List<string> Failed, string? ErrorKind, string? ErrorMessage)
    {
        public bool DidAnything => Pulled + Pushed + Conflicts + Deletions > 0;
    }

    public sealed record AndroidEntry(string Path, bool IsDir, bool Deleted, long Size, long Mtime, string Hash, string Vv, string Author);

    public string CsStart(string name) => Dec(Command("cs-start " + Enc(name))[0].Split(' ')[1]);
    public void TrustCs(byte[] publicKey, string name, bool mayChange = true) => Assert.Equal("OK", Command($"trust {Enc(name)} {Crypto.B64(publicKey)} {(mayChange ? 1 : 0)} 1")[0]);
    public void CsWrite(string rel, int size, int seed, long mtimeMs) => Command($"cs-write {Enc(rel)} {size} {seed} {mtimeMs}");
    public void CsText(string rel, string text, long mtimeMs) => Command($"cs-text {Enc(rel)} {Enc(text)} {mtimeMs}");
    public void CsMkdir(string rel) => Command($"cs-mkdir {Enc(rel)}");
    public void CsRemove(string rel) => Command($"cs-remove {Enc(rel)}");
    public void CsMany(string prefix, int count, long mtimeMs) => Command($"cs-many {Enc(prefix)} {count} {mtimeMs}");
    public void CsFree(long bytes) => Command($"cs-free {bytes}");
    public string CsScan() => Command("cs-scan")[0];

    /// <summary>What is on the phone's disk, in the same form as <see cref="Replica.Listing"/>: "dir/" or "file|size|sha".</summary>
    public List<string> CsListing()
    {
        var list = new List<string>();
        foreach (var l in Command("cs-tree"))
        {
            var t = l.Split(' ');
            if (t[0] == "CSDIR") list.Add(Dec(t[1]) + "/");
            else if (t[0] == "CSFILE") list.Add($"{Dec(t[1])}|{t[2]}|{t[3]}");
        }
        list.Sort(StringComparer.Ordinal); return list;
    }

    public List<AndroidEntry> CsEntries()
    {
        var list = new List<AndroidEntry>();
        foreach (var l in Command("cs-entries"))
        {
            var t = l.Split(' ');
            if (t[0] != "CSENTRY") continue;
            list.Add(new AndroidEntry(Dec(t[1]), t[2] == "1", t[3] == "1", long.Parse(t[4]), long.Parse(t[5]), t[6] == "-" ? "" : t[6], t[7] == "-" ? "" : Dec(t[7]), Dec(t[8])));
        }
        return list;
    }

    public AndroidSyncResult CsSync(string peerId)
    {
        var t = Command("cs-sync " + peerId)[0].Split(' ');
        if (t[0] == "SYNC_ERROR") return new AndroidSyncResult(0, 0, 0, 0, 0, 0, 0, false, new(), t[1], Dec(t[2]));
        var failed = t[9] == "-" ? new List<string>() : t[9].Split(',').Select(Dec).ToList();
        return new AndroidSyncResult(int.Parse(t[1]), int.Parse(t[2]), int.Parse(t[3]), int.Parse(t[4]), int.Parse(t[5]), int.Parse(t[6]), long.Parse(t[7]), t[8] == "1", failed, null, null);
    }

    public static string Enc(string s) => Uri.EscapeDataString(s).Replace("%20", "+");
    public static string Dec(string s) => Uri.UnescapeDataString(s.Replace("+", " "));

    public sealed record RpcResult(int Type, Dictionary<string, string> Fields, int BodyLength, string BodySha, List<RemoteEntry> Entries, string? ErrorKind, string? ErrorMessage)
    {
        public bool IsError => ErrorKind is not null;
    }

    public RpcResult Rpc(int type, Dictionary<string, string>? fields = null, byte[]? body = null)
    {
        var f = fields is null || fields.Count == 0 ? "-" : string.Join("&", fields.Select(kv => Enc(kv.Key) + "=" + Enc(kv.Value)));
        var lines = Command($"rpc {type} {f} {(body is null || body.Length == 0 ? "-" : Convert.ToHexString(body))}");
        var entries = new List<RemoteEntry>();
        foreach (var l in lines)
        {
            var t = l.Split(' ');
            if (t[0] == "ENTRY") entries.Add(new RemoteEntry(Dec(t[1]), t[2] == "1", long.Parse(t[3]), long.Parse(t[4]), t[5] == "1", Dec(t[6])));
            else if (t[0] == "RPC_ERROR") return new RpcResult(0, new(), 0, "", entries, t[1], Dec(t[2]));
            else if (t[0] == "RESULT")
            {
                var fd = new Dictionary<string, string>();
                if (t[2] != "-") foreach (var kv in t[2].Split('&')) { var i = kv.IndexOf('='); fd[Dec(kv[..i])] = Dec(kv[(i + 1)..]); }
                return new RpcResult(int.Parse(t[1]), fd, int.Parse(t[3]), t[4], entries, null, null);
            }
        }
        throw new InvalidOperationException("no result");
    }

    public void Dispose()
    {
        try { if (!_p.HasExited) { _p.StandardInput.WriteLine("quit"); _p.StandardInput.Flush(); if (!_p.WaitForExit(5000)) _p.Kill(true); } } catch { }
        _p.Dispose();
    }
}
