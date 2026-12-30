using System.Security.Cryptography;

namespace PersonalServer.Protocol;

/// <summary>Signs with the device's long-term identity key. Public key = X.509 SubjectPublicKeyInfo of a P-256 key; signatures are ASN.1 DER ECDSA over SHA-256.</summary>
public interface ISigner
{
    byte[] PublicKey { get; }
    byte[] Sign(byte[] data);
}

/// <summary>Helpers shared by every ECDSA signer so the DER signature format (the Android one) is chosen in exactly one place.</summary>
public static class SignatureFormat
{
    /// <summary>The format Android's <c>SHA256withECDSA</c> produces and expects. .NET defaults to IEEE P1363 (r||s), which would never verify.</summary>
    public const DSASignatureFormat Der = DSASignatureFormat.Rfc3279DerSequence;

    public static byte[] Sign(ECDsa key, byte[] data) => key.SignData(data, HashAlgorithmName.SHA256, Der);

    public static bool Verify(byte[] publicKeySpki, byte[] data, byte[] signature)
    {
        try
        {
            using var ec = ECDsa.Create();
            ec.ImportSubjectPublicKeyInfo(publicKeySpki, out _);
            if (!KeyCheck.IsP256(ec)) return false;
            return ec.VerifyData(data, signature, HashAlgorithmName.SHA256, Der);
        }
        catch (Exception e) when (e is CryptographicException or ArgumentException or FormatException) { return false; }
    }
}

public static class KeyCheck
{
    /// <summary>True for a 256-bit prime-field curve, the only kind Android devices use (Java checks <c>fieldSize == 256</c>).</summary>
    public static bool IsP256(ECDsa key) => Check(key.ExportParameters(false));
    public static bool IsP256(ECDiffieHellman key) => Check(key.ExportParameters(false));

    private static bool Check(ECParameters p) =>
        p.Q.X is { Length: 32 } && p.Q.Y is { Length: 32 } &&
        (p.Curve.Oid?.Value == "1.2.840.10045.3.1.7" || p.Curve.Oid?.FriendlyName is "nistP256" or "secp256r1" or "ECDSA_P256");
}

/// <summary>A key held in memory (tests, tools, the Linux build). The Windows app uses the CNG-backed signer in PersonalServer.Windows.</summary>
public sealed class SoftwareSigner : ISigner, IDisposable
{
    private readonly ECDsa _key;
    public byte[] PublicKey { get; }

    public SoftwareSigner(ECDsa key)
    {
        _key = key;
        PublicKey = key.ExportSubjectPublicKeyInfo();
    }

    public static SoftwareSigner Generate() => new(ECDsa.Create(ECCurve.NamedCurves.nistP256));

    public static SoftwareSigner FromPkcs8(byte[] pkcs8)
    {
        var k = ECDsa.Create();
        k.ImportPkcs8PrivateKey(pkcs8, out _);
        return new SoftwareSigner(k);
    }

    public byte[] ExportPkcs8() => _key.ExportPkcs8PrivateKey();

    public byte[] Sign(byte[] data) => SignatureFormat.Sign(_key, data);

    public void Dispose() => _key.Dispose();
}

public sealed class PeerIdentity
{
    public byte[] PublicKey { get; }
    public string DeviceId { get; }
    public PeerIdentity(byte[] publicKey) { PublicKey = publicKey; DeviceId = Crypto.DeviceId(publicKey); }
}
