using System.Security.Cryptography;
using PersonalServer.Protocol;

namespace PersonalServer.Windows.Identity;

/// <summary>
/// This PC's identity: an ECDSA P-256 key that lives in Windows' key storage (CNG, Microsoft Software Key Storage Provider) under the signed-in user, marked
/// non-exportable, so copying the app's folder or database never copies the key. The same <see cref="SoftwareSigner"/> code that is tested against Android signs with it;
/// it simply holds a CNG key instead of a memory key. If the key can't be used the app says so and offers to create a new identity (which means pairing again).
/// </summary>
public static class DeviceKey
{
    public const string KeyName = "PersonalServer.DeviceIdentity.v1";

    public static bool Exists() => CngKey.Exists(KeyName, CngProvider.MicrosoftSoftwareKeyStorageProvider);

    /// <summary>Opens the stored key, creating it on first use.</summary>
    public static ISigner OpenOrCreate()
    {
        CngKey key;
        if (Exists()) key = CngKey.Open(KeyName, CngProvider.MicrosoftSoftwareKeyStorageProvider);
        else
        {
            var p = new CngKeyCreationParameters
            {
                Provider = CngProvider.MicrosoftSoftwareKeyStorageProvider,
                KeyUsage = CngKeyUsages.Signing,
                ExportPolicy = CngExportPolicies.None,
                KeyCreationOptions = CngKeyCreationOptions.None,         // the current user's store (not the machine's)
            };
            key = CngKey.Create(CngAlgorithm.ECDsaP256, KeyName, p);
        }
        return new SoftwareSigner(new ECDsaCng(key));
    }

    /// <summary>Removes the identity (used only when the owner asks for a new one).</summary>
    public static void Delete()
    {
        if (!Exists()) return;
        using var k = CngKey.Open(KeyName, CngProvider.MicrosoftSoftwareKeyStorageProvider);
        k.Delete();
    }
}
