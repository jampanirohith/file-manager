# Personal Server

Personal Server is a file manager for Android with a Windows companion. It lets you work with local and removable storage, pair devices on your local network, and keep a shared folder in sync between them.

## Features

- Browse, search, copy, move, rename, share, and delete files across supported storage locations.
- Pair Android devices over the local network and transfer files between them.
- Sync a Common Storage folder across participating devices, with offline access and conflict copies.
- Connect Google Drive for browsing, transfers, and offline files.
- View images, video, audio, PDFs, Office documents, text, archives, and 3D models in the app.
- Store selected files in an encrypted, device-local vault.
- Use the Windows companion to share PC folders and access paired devices from File Explorer.

## Requirements

### Android

- Android 9 or later.
- Android Studio and a compatible JDK.
- Google Play services and your own Google OAuth client for Google Drive sign-in.

### Windows

- Windows 10 (22H2) or Windows 11, 64-bit.
- .NET 10 SDK.
- WinFsp for mounting paired devices in File Explorer.
- Inno Setup to create the installer.

## Build

Build the Android app from `android`:

```bash
./gradlew :app:assembleDebug
```

Build the Windows solution from `windows`:

```powershell
dotnet build PersonalServer.sln -c Release
```

To publish a self-contained Windows build or create an installer, use `windows/scripts/publish.ps1` and `windows/scripts/make-installer.ps1`.

Google Drive needs a Google Cloud project with the Drive API enabled and an OAuth client for `com.personalserver.app`. The release Android build currently uses the debug signing key; configure your own signing key before distributing a release.

## Project layout

- `android/` — Android app and viewer assets
- `windows/` — Windows companion, shared protocol and build scripts
- `files/` — Android and Windows release packages, tracked with Git LFS

## Notes

Install Git LFS before cloning if you need the release packages in `files/`.

The Windows companion is still under development. Its Windows-specific features, including File Explorer drives, firewall integration, key storage, and installer behavior, need validation on a Windows PC.

Device pairing is currently limited to the local network. The custom device protocol has not had an independent security review. Google Drive access depends on your OAuth configuration and Google's requirements for the Drive scope.
