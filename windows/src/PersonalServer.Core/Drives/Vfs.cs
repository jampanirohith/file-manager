using PersonalServer.Protocol;

namespace PersonalServer.Core.Drives;

public enum VfsError { NotFound, Exists, AccessDenied, NotEmpty, IsDirectory, NotDirectory, Offline, DiskFull, Io, Invalid, NotSameDevice, Unsupported, TooLarge, Busy }

/// <summary>What went wrong on a remote drive, in terms the Windows adapter turns into a status code and the UI into a sentence.</summary>
public sealed class VfsException : Exception
{
    public VfsError Error { get; }
    public VfsException(VfsError error, string message, Exception? inner = null) : base(message, inner) { Error = error; }

    public static VfsException From(StorageException e) => new(e.Kind switch
    {
        StorageKind.NotFound => VfsError.NotFound,
        StorageKind.Denied => VfsError.AccessDenied,
        StorageKind.Exists => VfsError.Exists,
        StorageKind.Offline => VfsError.Offline,
        StorageKind.Unsupported when e.Message == "Between storages" => VfsError.NotSameDevice,
        StorageKind.Unsupported => VfsError.AccessDenied,
        StorageKind.NoSpace => VfsError.DiskFull,
        StorageKind.Invalid => VfsError.Invalid,
        _ => VfsError.Io,
    }, e.Message, e);
}

/// <summary>One file or folder as Windows sees it. Times are Unix milliseconds. <see cref="Pending"/> items are being sent to the device and already show up here.</summary>
public sealed record VfsNode(string Path, string Name, bool IsDirectory, long Size, long ModifiedMs, bool Hidden, bool Pending, string RemotePath);

public sealed record VolumeSpace(long Total, long Free);

/// <summary>A file opened on a remote drive. Reads of an existing file go to the device; anything written goes to a local staging file first.</summary>
public interface IVfsHandle : IDisposable
{
    VfsNode Node { get; }
    bool CanWrite { get; }
    /// <summary>Reads up to <c>dst.Length</c> bytes; returns 0 at the end of the file. Never returns a short count unless it is the end.</summary>
    int Read(long offset, Span<byte> dst);
    /// <summary>Writes at <paramref name="offset"/>; returns the number of bytes written.</summary>
    int Write(long offset, ReadOnlySpan<byte> src);
    void SetLength(long length);
    long Length { get; }
    /// <summary>Sets the modified time the file will have on the device (Explorer sets it right after a copy). Ignored for files that are only being read.</summary>
    void SetModified(long unixMs);
}

/// <summary>Windows status codes (NTSTATUS) for what can go wrong on a remote drive. Kept here, as plain numbers, so the table can be tested anywhere.</summary>
public static class VfsStatus
{
    public const int Success = 0;
    public const int EndOfFile = unchecked((int)0xC0000011), AccessDenied = unchecked((int)0xC0000022), ObjectNameNotFound = unchecked((int)0xC0000034),
        ObjectNameCollision = unchecked((int)0xC0000035), ObjectNameInvalid = unchecked((int)0xC0000033), ObjectPathNotFound = unchecked((int)0xC000003A),
        SharingViolation = unchecked((int)0xC0000043), DiskFull = unchecked((int)0xC000007F), DirectoryNotEmpty = unchecked((int)0xC0000101),
        FileIsADirectory = unchecked((int)0xC00000BA), NotADirectory = unchecked((int)0xC0000103), NotSameDevice = unchecked((int)0xC00000D4),
        DeviceNotConnected = unchecked((int)0xC000009D), UnexpectedIoError = unchecked((int)0xC00000E9), InvalidParameter = unchecked((int)0xC000000D),
        NotSupported = unchecked((int)0xC00000BB), FileTooLarge = unchecked((int)0xC0000904), MediaWriteProtected = unchecked((int)0xC00000A2);

    public static int Of(VfsError e) => e switch
    {
        VfsError.NotFound => ObjectNameNotFound,
        VfsError.Exists => ObjectNameCollision,
        VfsError.AccessDenied => AccessDenied,
        VfsError.NotEmpty => DirectoryNotEmpty,
        VfsError.IsDirectory => FileIsADirectory,
        VfsError.NotDirectory => NotADirectory,
        VfsError.Offline => DeviceNotConnected,          // "The device is not connected." in Explorer
        VfsError.DiskFull => DiskFull,
        VfsError.Io => UnexpectedIoError,
        VfsError.Invalid => ObjectNameInvalid,
        VfsError.NotSameDevice => NotSameDevice,          // Explorer then copies and deletes by itself
        VfsError.Unsupported => NotSupported,
        VfsError.TooLarge => FileTooLarge,
        VfsError.Busy => SharingViolation,
        _ => UnexpectedIoError,
    };
}
