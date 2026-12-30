using System.Collections.Concurrent;
using System.Globalization;
using System.Text;

namespace PersonalServer.Protocol;

/// <summary>
/// A phone, tablet or PC this device has been paired with. <see cref="CommonStorage"/> is whether it takes part in Common Storage sync,
/// <see cref="MayChange"/> whether it may change files on THIS device. Unlike Android (which creates peers with CommonStorage = true) this
/// port creates them with <c>false</c>: the owner must say yes first (plan §0.1 A4).
/// </summary>
public sealed record TrustedDevice(
    string DeviceId, string Name, byte[] PublicKey, long PairedAt,
    bool CommonStorage = false, bool MayChange = false, bool MayBrowse = true)
{
    public bool Equals(TrustedDevice? other) =>
        other is not null && DeviceId == other.DeviceId && Name == other.Name && PublicKey.AsSpan().SequenceEqual(other.PublicKey) &&
        PairedAt == other.PairedAt && CommonStorage == other.CommonStorage && MayChange == other.MayChange && MayBrowse == other.MayBrowse;

    public override int GetHashCode() => DeviceId.GetHashCode();
}

/// <summary>The paired devices. Only these may open a session; removing one ends its access at once (its next connection is refused).</summary>
public interface ITrustStore
{
    IReadOnlyList<TrustedDevice> All();
    TrustedDevice? Get(string deviceId);
    void Put(TrustedDevice device);
    void Remove(string deviceId);
}

public sealed class MemoryTrustStore : ITrustStore
{
    private readonly ConcurrentDictionary<string, TrustedDevice> _map = new();
    public IReadOnlyList<TrustedDevice> All() => _map.Values.OrderBy(d => d.PairedAt).ToList();
    public TrustedDevice? Get(string deviceId) => _map.TryGetValue(deviceId, out var d) ? d : null;
    public void Put(TrustedDevice device) => _map[device.DeviceId] = device;
    public void Remove(string deviceId) => _map.TryRemove(deviceId, out _);
}

/// <summary>The Android tab-separated text form (one device per line). Used by tests and for interop checks; the Windows app stores devices in SQLite.</summary>
public static class TrustCodec
{
    public static string Encode(IEnumerable<TrustedDevice> devices) => string.Join("\n", devices.Select(d => string.Join("\t",
        d.DeviceId, Crypto.B64(Encoding.UTF8.GetBytes(d.Name)), Crypto.B64(d.PublicKey), d.PairedAt.ToString(CultureInfo.InvariantCulture),
        d.CommonStorage ? "1" : "0", d.MayChange ? "1" : "0")));

    /// <summary>Never throws: a damaged line is skipped, and a device is accepted only if its id really is the hash of its key.</summary>
    public static List<TrustedDevice> Decode(string? text)
    {
        var result = new List<TrustedDevice>();
        if (string.IsNullOrWhiteSpace(text)) return result;
        foreach (var raw in text.Split('\n'))
        {
            try
            {
                var line = raw.TrimEnd('\r');
                var p = line.Split('\t');
                if (p.Length < 5) continue;
                var key = Crypto.UnB64(p[2]);
                if (Crypto.DeviceId(key) != p[0]) continue;
                result.Add(new TrustedDevice(p[0], Encoding.UTF8.GetString(Crypto.UnB64(p[1])), key,
                    long.Parse(p[3], CultureInfo.InvariantCulture), p[4] == "1", p.Length > 5 && p[5] == "1"));
            }
            catch (Exception) { /* skipped */ }
        }
        return result;
    }
}
