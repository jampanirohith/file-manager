# Personal Server

Personal Server is a privacy-focused file management and peer-to-peer storage system for Android devices, with a Windows companion in development. Browse and manage local files, connect your own devices, sync a shared storage space, work with Google Drive, keep selected files offline, and open many file formats in built-in viewers.

The Android application is the current mobile client. The Windows companion is being developed to connect to the same device network and make shared storage available through Windows File Explorer.

## Platform support

| Platform | Status |
|---|---|
| Android | Main application |
| Windows | Companion application in development |
| Other desktop platforms | Not currently supported |

The Windows companion's protocol and core logic have automated interoperability coverage against the Android implementation. Windows-specific components—including the WPF interface, tray integration, File Explorer drives, Windows key storage, firewall integration, and installer—have been compiled but not yet run on a Windows device. Treat the Windows integration as a development build until it has been verified on Windows.

## Android features

### Home and navigation

- A simple Home screen with **Gallery**, **Music**, and **Apps**.
- Storage cards for internal storage, SD cards, USB drives, Common Storage, paired devices, Google Drive accounts, and the Private vault.
- Storage cards show available and used space.
- **Recently deleted** and **Storage analyzer** are accessible from Home.
- Adaptive layouts for phones, tablets, portrait and landscape orientations, split-screen, and resizable windows.
- Bottom navigation on phone layouts and a side rail on wider windows.
- Adjustable display size and Dark, Light, or Follow system themes.

### File management

- Browse folders in list or grid view, with folders grouped first.
- Search within the current folder or across available storage locations.
- Sort files, show or hide hidden items, view file details, and select multiple items.
- Create folders; copy, move, rename, share, and delete files; and open items in Personal Server or another app.
- Copy and move between supported locations, including internal storage, removable storage, paired devices, Common Storage, Google Drive, and the Private vault.
- Background transfers show progress and support cancellation and retry.
- Transfers from Google Drive and paired devices can wait for connectivity to return and resume from the point where the connection was interrupted, subject to source availability and integrity checks.
- Interrupted offline saves keep their partial data and can continue when the connection returns.
- Deleted files are kept in **Recently deleted** for 30 days before permanent removal.

### Gallery

- Photos and videos are together in one Gallery.
- **All** displays media by date, with day headings; **Albums** groups media by folder, with Camera and Screenshots shown first.
- Filter to photos and videos together, photos only, or videos only; sort and switch between grid and list layouts.
- Full-screen image viewing with pinch-to-zoom, double-tap zoom, panning, folder navigation, and two-finger rotation in quarter-turn steps.
- Swipe through other images in the same folder, including folders on paired devices.
- Set an image as the home-screen wallpaper, lock-screen wallpaper, or both, with Android's wallpaper preview and crop controls.
- Read QR codes and barcodes from an image. Scanning is performed on the device; detected links and actions require confirmation.

### Music and playlists

- Music is organised by folders, with the number of songs shown for each folder.
- Play or shuffle an individual folder, shuffle all music, or start playback from a selected song within its folder.
- Background audio playback with a queue, playback speed, and a sleep timer.
- Create playlists from folders, selected files, or files chosen through Android's file picker.
- Create playlists that follow a folder, reorder and rename playlists, remove items, shuffle, and save the current queue as a playlist.
- Audio artwork and playback controls adapt to wider layouts.
- Playlists are accessible from the music player and video playback settings.

### Apps and storage analysis

- Browse APK files and inspect package information before installation, including whether an APK is a new install, update, or downgrade, and whether the device meets its Android requirement.
- APK installation is handed to Android's package installer. Android always displays its own confirmation; Personal Server does not install apps silently.
- Storage analysis shows used and total space by category for phone storage and supported removable storage, including images, videos, audio, documents, archives, APKs, apps, other files, and system storage where available.
- Inspect the largest files and browse folders sorted by size.
- View installed apps, search and sort the app list, and optionally include system apps.
- Open Android's app settings to clear cache or data, or hand an uninstall request to Android for confirmation. Installed-app sizes require Android's Usage access.

### Storage, devices, and sync

**Local and removable storage**

- Browse internal storage, SD cards, and USB drives.
- Manage files and folders across available writable locations.
- Full file management requires Android's **All files access** permission. Without it, access is limited to the media and files Android makes available.

**Paired devices**

- Pair your own Android devices using a QR code or one-time code on the same Wi-Fi network.
- Browse shared storage on paired devices, search, open files, and copy or move files between devices and other storage locations.
- A paired device can create folders, rename, move, delete, and send files to another device only after that device's owner enables **Allow changes** for the peer.
- The owner can revoke this permission at any time. Remote deletions go to the owner's Recently deleted area.
- Previously opened folder views can remain available when the paired device is offline.
- Open remote pictures and browse other pictures in the same folder. Remote files can be read or downloaded without blocking the main interface.

**Common Storage**

- Keep a shared folder synchronised across participating devices.
- Common Storage is replicated locally and remains available offline on each participating device.
- Changes are announced to participating devices; a device that was offline can catch up when it becomes reachable.
- Conflicts preserve both copies rather than silently overwriting one.
- Deletions are retained for 30 days before their records expire.
- Choose whether devices keep one another in sync in the background or sync when opened.

**Google Drive**

- Connect multiple Google accounts, each shown as a separate storage location.
- Browse, search, download, upload, rename, move, and trash Drive files; view storage quota.
- Open Google Docs, Sheets, and Slides through Office-compatible exports.
- Save Drive files and folders for offline access and open saved items without a connection.
- Saved offline copies can be refreshed when their source changes and the source is reachable.
- Large transfers can wait for connectivity to return and resume from the last received position. Interrupted offline saves can continue later.
- Google sign-in is handled by Google. Personal Server does not receive or store your Google password.

**Offline access**

- Save files and folders from Google Drive or paired devices for offline use.
- Open saved files and browse saved folders without a connection.
- Update an offline copy to retrieve changes, or remove it to free storage.
- Manage saved items from Settings. Offline copies remain until you remove them or remove their associated account or paired device.

### Shortcuts and Quick access widget

- Add files, folders, and storage locations to the Android home screen or the **Quick access** widget.
- Supports local items, Google Drive items, and files on paired devices.
- The widget displays up to 24 saved locations. Select an entry to open it in Personal Server.
- A shortcut to an unavailable or removed item displays a message instead of opening an unrelated location.

### Private vault

- A separate storage area protected by the device's screen lock, using fingerprint or face authentication where supported, or the device PIN, pattern, or password.
- Encrypts file contents and names on the device using AES-256-GCM. The encryption key is protected by Android Keystore.
- Move or copy files into the vault from local storage, removable drives, Common Storage, paired devices, or Google Drive.
- Browse, search, create folders, rename, move, copy, and delete items while the vault is unlocked.
- The vault locks when you leave it and can be configured to lock when you leave Personal Server.
- A recovery code is provided during setup to recover access if Android removes the Keystore key. Keep this code somewhere safe.

### Built-in viewers

| File type | Features |
|---|---|
| **Images and SVG** | Full-screen viewing, zoom, pan, folder navigation, quarter-turn rotation, wallpaper setting, and QR/barcode scanning. |
| **Video** | Full-screen playback, playback speed, repeat modes, A–B repeat, fit/fill, orientation controls, screen lock, picture-in-picture, subtitles, and audio-track selection. Long-press playback temporarily runs at 2× speed; swipe gestures control brightness and volume, with volume amplification up to 200%. |
| **Audio** | Background playback, queue, playlists, shuffle, playback speed, sleep timer, and embedded or folder artwork. |
| **PDF** | Page rendering, fit-to-width, pinch zoom, text search and selection, printing, searchable document contents, expandable chapter navigation, links to exact destinations, and personal bookmarks that can be added, renamed, or removed. Password-protected PDFs are supported. |
| **Office documents** | Word formats (DOCX, DOCM, DOTX, DOTM), Excel formats (XLSX, XLSM, XLTX, XLTM), PowerPoint formats (PPTX, PPTM, PPSX, PPSM, POTX, POTM), and OpenDocument formats (ODT, OTT, ODM, ODS, OTS, ODP, OTP). Documents support page view and reflowing reading view; spreadsheets retain column widths and frozen panes; presentations retain slide layouts. |
| **3D models** | GLB, glTF, OBJ, STL, PLY, DAE, 3MF, and FBX, with rotation, automatic rotation, zoom, pan, reset view, wireframe, floor grid, background selection, Z-up orientation, and supported model animations. Companion textures and material files can be loaded from the model folder. |
| **Text and data** | Text, source code, Markdown, JSON, and CSV with search and syntax highlighting; large files use a paged reader. |
| **HTML** | View local HTML documents. External resources are disabled unless explicitly allowed for the document. |
| **Archives and comics** | Browse and preview ZIP, 7z, and CBZ files; extract archives with path and size safeguards; read CBZ comics. Password-protected ZIP and 7z archives are supported. |
| **Other files** | File information, text fallback, hexadecimal viewer, or Android's Open with option. |

Password-protected PDF, ZIP, and 7z files prompt for a password when needed. Passwords are kept in memory while the relevant viewer is open and are not saved as preferences or files.

### Android sharing and Open with

- Open files through Android's app chooser or use Personal Server's own viewers, depending on the setting.
- Personal Server appears in the Android share sheet as **View in Personal Server** and **Save to Personal Server**.
- View opens shared files in the relevant viewer. Save lets you choose a destination storage and folder, including the Private vault.
- Shared text and links can be saved as text files.

## Windows companion

The Windows companion is designed to connect Windows PCs with paired Android devices over the local network.

- Runs in the notification area with a status panel and a main window for devices, pairing, Common Storage, PC sharing, and settings.
- Pair devices by displaying a QR code or entering a one-time code.
- Show paired phones and tablets as drives in Windows File Explorer, with a separate drive for each device. WinFsp is required for these remote drives.
- Browse, open, and copy files on paired devices through File Explorer. Where the Android device owner has allowed changes, the PC can also create folders, upload, rename, move, and delete files.
- Make selected PC folders and local drives available to paired devices. The signed-in user's folder is offered first in view-only mode; the Windows system drive is not shared, sensitive profile locations are excluded, and other drives remain disabled until explicitly enabled.
- Set PC sharing and file-change permissions per device. Devices cannot change PC files unless the owner allows it.
- Keep a Common Storage folder synchronised between the PC and participating devices. The folder is stored locally, remains available when other devices are offline, and can be accessed through File Explorer.
- Use Windows' Recycle Bin for deletions received from paired devices.
- Manage device drive letters, connection state, sync, notifications, firewall access, theme, and launch-at-sign-in settings.
- Device-specific icons distinguish phones, tablets, laptops, desktops, and Common Storage in the app and File Explorer.

The Windows companion is intended to run as the signed-in user, without running the application as administrator. Windows system permissions still apply. Sharing is off until enabled, sensitive profile locations are excluded, and pairing is limited to trusted devices on the local network.

## Appearance and usability

- Dark, Light, and Follow system themes on Android.
- Adjustable display size across the Android app.
- Plus Jakarta Sans typography and a consistent interface.
- Layouts adapt to phone, tablet, portrait, landscape, split-screen, and resizable windows.
- Menus and panels adapt to the available window and avoid system gesture areas.

## Privacy and security

- No advertising, analytics, crash-reporting service, or third-party tracking is included.
- The developer does not operate a cloud server that stores or receives your files.
- Android does not request direct access to your location, contacts, microphone, or camera. QR pairing uses Google's code-scanning component.
- Android files remain on the device unless you choose to use Google Drive, pair with another device, share a file with another app, or allow online resources for an HTML document.
- Google Drive traffic uses HTTPS. Google sign-in is handled by Google; Personal Server does not see your password.
- Paired-device traffic is encrypted and mutually authenticated using a purpose-built protocol. The protocol is not TLS and has not been independently security-audited.
- The Android Private vault encrypts file contents and names on the device. Its key is protected by Android Keystore and is not backed up by Android.
- Passwords for protected files are used in memory only. Temporary decrypted copies are created where required to display protected content and are removed when the relevant viewer closes or the vault locks.
- QR and barcode scanning is performed on the device. A detected link is not opened without confirmation.
- The Windows companion communicates with paired devices over the local network; it does not use an internet relay.

## Requirements

### Android

- Android 9 or later.
- Android Studio and a compatible JDK to build the application.
- Google Play services and a configured Google OAuth client for Google Drive sign-in.
- WinFsp is not required on Android.

### Windows companion

- Windows 10 (22H2) or Windows 11, 64-bit.
- .NET 10 SDK.
- WinFsp to mount paired devices as File Explorer drives.
- Inno Setup to build the Windows installer.

## Build

### Android

Run these commands from the Android project directory:

```bash
# Build the debug APK
./gradlew :app:assembleDebug

# Run unit tests
./gradlew :app:testDebugUnitTest

# Run Android lint
./gradlew :app:lintDebug

# Build the release APK
./gradlew :app:assembleRelease
```

The supplied release signing configuration is intended for development. Configure your own release signing key before distributing the application.

### Windows companion

Run these commands from the Windows solution directory:

```powershell
# Restore, build, and run the automated tests
.\scripts\build.ps1

# Run the application without installing it
dotnet run --project src\PersonalServer.App -c Release

# Publish a self-contained build
.\scripts\build.ps1 -Publish

# Build the installer (requires Inno Setup)
.\scripts\make-installer.ps1
```

The Windows-specific application and system integrations have not yet been run on a Windows device. Confirm Windows behavior on a real PC before relying on the companion.

## Google Drive configuration

Google Drive requires a Google Cloud project with the Google Drive API enabled and an Android OAuth client configured for the application's package name (`com.personalserver.app`) and signing certificate. Configure the OAuth consent screen and the required Drive scope.

Google's broad Drive scope is restricted. Google may require app verification and a security assessment before the application can be made available beyond test users.

## Current limitations

### Android

- Paired devices must be on the same Wi-Fi network. Cross-network access, Bluetooth transport, SMB/NAS access, and other desktop clients are not currently available.
- Android restricts access to `Android/data` and `Android/obb`; those locations may need to be opened using Android's system Files app.
- Google Drive requires Google Play services and the developer's OAuth configuration.
- Google Play restricts **All files access** and may require a declaration or a limited-access distribution model.
- Password-protected Microsoft Office files are not supported. Older binary Office formats such as DOC, XLS, and PPT are not rendered in-app.
- Office rendering is an approximation of the original application. Page breaks can differ because they depend on device fonts; multi-column document sections are displayed as a single column; spreadsheet formulas are shown only when the file contains stored results.
- EPUB and archive formats other than ZIP, 7z, and CBZ are not rendered in-app.
- Split Android app packages such as APKS, XAPK, and APKM are not installed by the built-in APK hand-off.
- 3D models larger than 120 MB are not opened by the built-in viewer.
- Playlists use files on the current device or files selected through Android's file picker. Files stored only on Google Drive or another paired device are not added directly to playlists. A folder-based playback queue is limited to 300 songs at a time.
- The Private vault is local to the device and is not backed up by Android. If the Keystore key is removed, the recovery code is required. Opening a vault file creates a temporary decrypted cache copy; the vault does not provide thumbnails, streaming, next-image swiping, or external-app opening.
- The Storage analyzer hands cache clearing, data clearing, and uninstall actions to Android's own settings and confirmation screens.

### Windows companion

- Windows-specific UI, File Explorer drive mounting, firewall behavior, Windows key storage, Recycle Bin integration, and installer behavior still require validation on a Windows PC.
- WinFsp is required for paired-device drives in File Explorer. Pairing, Common Storage, and PC hosting can work without those mapped drives.
- Ordinary remote-device drives are not offline replicas. They may show a cached listing marked as stale while a device is unavailable; Common Storage is the fully replicated offline storage.
- Remote file editing uses staged writes. Some in-place edits of existing large remote files are not supported; copying and replacing the file is the fallback.
- Windows-invalid names and certain path conflicts are reported rather than silently renamed or overwritten.
- File permissions and attributes other than modified time are not copied between Windows and Android.
- The custom device channel has not had an independent security review. Use it only on networks you trust.

## Third-party software

The Android application uses AndroidX, Material Components, Media3, LibVLC, Apache Commons Compress, XZ for Java, ZXing, Google Play services, Plus Jakarta Sans, three.js, Draco, and other supporting libraries. Their licence notices are available in the application's **About → Open-source licences** screen.

The Windows companion uses .NET, WPF, SQLite, WinFsp, and supporting components. Refer to the notices and licence information distributed with the Windows project.
