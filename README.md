# File Manager

A modern file manager for browsing, organizing, transferring, syncing, and viewing files across local storage, connected Android devices, and cloud storage.

**Android is the current platform.** Windows, macOS, and Linux support are planned for the future; desktop applications are not available yet.

File Manager brings internal storage, removable drives, paired devices, Common Storage, and multiple Google Drive accounts into one place. It includes built-in viewers for documents, media, archives, text, and 3D models, along with offline access for files and folders you choose to keep.

## Features

### Storage and file management

- Browse internal storage, supported SD cards and USB drives, paired Android devices, Common Storage, and multiple Google Drive accounts.
- View Images, Videos, Audio, Documents, Downloads, and APKs in dedicated categories.
- Navigate with breadcrumbs and switch between list and grid layouts.
- Sort files, show or hide hidden items, refresh folders, and search within the current location or across storage locations.
- Select individual or multiple items to copy, move, share, rename, inspect, open, or delete.
- Transfer files between supported storage locations with background progress, cancellation, and retry.
- Recover deleted items from Recently deleted for up to 30 days.

### Home screen and quick access

- View storage cards with location and capacity information.
- Pin storage locations, folders, and files to the Android home screen.
- Add up to 24 pinned items to the Quick access widget.
- Open pinned items directly in File Manager and manage widget entries in Settings.
- Receive a clear message when a pinned file, folder, or storage location is unavailable.

### Connect and manage other devices

- Pair File Manager installations using a QR code or one-time code over the same Wi-Fi network or a shared phone hotspot.
- Browse shared storage on paired Android devices, search files, preview content, and copy files between devices.
- Stream supported remote audio and video; other files are transferred or cached with progress and cancellation controls.
- Reopen saved folder views when a paired device is temporarily unavailable.
- Allow a trusted paired device to create folders, rename, move, delete, and send files only after the device owner explicitly grants permission. The owner can revoke this access at any time.
- Remote deletions are placed in the owner's Recently deleted area.

### Common Storage and sync

Common Storage is a shared folder synchronised between participating devices and available locally for offline use.

- Synchronise when paired devices are reachable, with background sync when enabled.
- Transfer only content that has changed.
- Preserve conflicting edits as separate copies.
- Keep deleted items in Recently deleted for 30 days.
- Manage whether each paired device participates in Common Storage.

### Offline access

- Save individual files or entire folders from paired devices and Google Drive for offline access.
- Browse saved folder structures and open saved files without a connection to the source.
- Update offline copies to download changes, or remove them to free storage.
- View and manage saved content in **Settings → Saved offline**.

### Google Drive

Connect multiple Google accounts, each shown as a separate storage location identified by its email address.

- Browse and search files and folders.
- Download and open files.
- Upload files with resumable transfers.
- Rename, move, and move items to Trash.
- View storage quota.
- Open Google Docs, Sheets, and Slides through compatible Office exports.
- Save files and folders for offline access.

Sign-in uses Google's account flow. File Manager does not ask for or store your Google password. Google Drive requires an OAuth client configured by the app developer; see [Google Drive setup](#google-drive-setup).

### Built-in file viewers

| File type | Features |
|---|---|
| **Images and SVG** | Full-screen viewing, pinch and double-tap zoom, pan, rotate, swipe through neighbouring images, drag down to close, and set an image as the home-screen or lock-screen wallpaper. |
| **Video** | LibVLC playback, playback speed, subtitles, audio-track selection, picture-in-picture, fit/fill, orientation control, repeat modes, and control locking. |
| **Audio** | Background playback, queue controls, sleep timer, and album artwork. |
| **PDF** | Page rendering, fit-to-width, zoom, text search and selection, links, printing, and password-protected PDFs using supported RC4, AES-128, and AES-256 security methods. |
| **Office documents** | In-app viewing for DOCX, XLSX, PPTX, and OpenDocument formats. Documents support paged and Reading views; spreadsheets preserve column widths and frozen rows or columns; presentations retain slide layouts. |
| **3D models** | GLB, glTF, OBJ, STL, PLY, DAE/Collada, 3MF, and FBX. Rotate, pan, zoom, auto-rotate, wireframe, floor grid, background and axis options, model information, and embedded animations where available. |
| **Text and code** | Searchable text, syntax highlighting, and Markdown, JSON, and CSV viewing. Large files use a paged reader. |
| **HTML** | In-app HTML viewing. Online resources are disabled by default and can be allowed for an individual document. |
| **Archives and comics** | Browse and preview ZIP, 7z, and CBZ files; extract with path and size safeguards; read CBZ comics; and open password-protected ZIP and 7z archives using supported encryption methods. |
| **Other files** | File information, text or hexadecimal fallback where appropriate, and the option to open with another application. |

File Manager can receive files from other Android apps through Android's **Open with** and **Share** actions. Choose whether files open through Android's app chooser or File Manager's own viewers in **Settings → Files → Open files with**.

### Interface

The interface uses a true-black background, dark surfaces, a green accent, and the Plus Jakarta Sans typeface. Layouts adapt to phones, tablets, landscape, split-screen, and floating windows. Compact portrait windows use bottom navigation; wider or shorter windows use a side rail.

## Platform and technology

- **Current platform:** Android 9 (API 28) and newer.
- **Application ID:** `com.filemanager.app`.
- **Language:** Kotlin.
- **Interface:** Android Views, primarily created programmatically.
- **Storage architecture:** provider-based support for local, removable, paired-device, Common Storage, and Google Drive locations.
- **Media playback:** LibVLC for video and AndroidX Media3 for audio.
- **3D rendering:** three.js with Draco support, bundled for local offline viewing.
- **Office rendering:** bundled viewer assets running in a restricted WebView.

The project is intended to expand beyond Android. Windows, macOS, and Linux support is planned, but the current source code and integrations are Android-specific.

## Build from source

### Requirements

- Android Studio (current stable release)
- JDK 17 or newer
- Android SDK Platform 37
- Network access for the initial Gradle dependency download

### Build, test, and lint

Run these commands from the repository root:

```bash
# Build the debug APK
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest

# Run Android lint
./gradlew :app:lintDebug
```

Ensure that `gradlew` retains its executable permission. Restore it when needed with:

```bash
chmod +x gradlew
```

## Google Drive setup

Google Drive requires an Android OAuth client configured by the app developer. OAuth credentials are not included in the source tree.

1. Create a project in the [Google Cloud Console](https://console.cloud.google.com/) and enable the Google Drive API.
2. Configure the OAuth consent screen with the application details, support contact, and public Privacy Policy and Terms of Service URLs. Add the Drive scope `https://www.googleapis.com/auth/drive` and add test accounts during development.
3. Create an **Android OAuth client ID** using the application ID `com.filemanager.app` and the SHA-1 fingerprint of the signing key. Obtain signing fingerprints with:

   ```bash
   ./gradlew :app:signingReport
   ```

4. Install the app and select **Add storage → Google Drive** to complete Google's sign-in and consent flow.

The app uses the broad Drive scope so it can manage files it did not create. Google classifies this as a restricted scope; public distribution may require Google's app verification and security assessment. Google Play services are required for sign-in.

## Permissions

File Manager uses Android permissions for shared file access, media categories, local-network communication, network connectivity, foreground transfers and playback, notifications, and setting a selected image as wallpaper. Permissions are requested when the related feature needs them.

Full file management uses Android's **All files access** permission. Without it, access to general folders is limited by Android, while supported media categories and files received from other apps remain available. Google Play restricts this permission and requires an eligible use case and declaration for Play distribution.

The app does not request camera, location, contacts, or microphone permissions. QR pairing uses Google's Code Scanner through Google Play services; manual code entry is also supported.

## Privacy and security

- No advertising, analytics, crash-reporting service, or third-party tracking SDKs are included.
- The developer does not operate a server that stores or relays user files. Files remain on the device unless the user shares them with another app, transfers them to a paired device, or uses Google Drive.
- Network connections are used for Google sign-in and Drive, paired devices on the local network, and online HTML resources only when explicitly enabled for a document.
- Google sign-in is handled by Google Play services. The app does not receive or store the user's Google password or persist Drive access tokens itself.
- Passwords entered for protected PDFs and archives are held in memory while needed and are not saved to preferences or files. Opening a protected PDF creates a temporary unprotected copy in the app's private cache; the original is not modified.
- The Office and 3D viewers run locally and do not have general network access. The HTML viewer keeps online resources disabled unless the user opts in for that document.
- Paired devices authenticate each other and exchange data over an encrypted connection. The communication protocol is purpose-built rather than TLS and has not been independently security-audited.
- Diagnostic information is stored locally and is not automatically uploaded.

See [Privacy Policy](PRIVACY_POLICY.md) for more information. The [Terms of Service](TERMS_OF_SERVICE.md) are also included in the repository.

## Known limitations

- **Desktop applications:** Windows, macOS, and Linux support is planned but not yet implemented.
- **Device connectivity:** paired devices must share a local Wi-Fi network or phone hotspot. Cross-network access, Bluetooth, Wi-Fi Direct, Nearby Connections, and SMB/NAS access are not implemented.
- **Device availability:** a paired device must be reachable while File Manager is open or its availability service is enabled. Android battery-management settings may affect background activity; reopen the app after a device restart.
- **Android system restrictions:** Android restricts access to other apps' `Android/data` and `Android/obb` folders. File Manager cannot bypass these restrictions.
- **Office files:** legacy DOC, XLS, and PPT formats are not rendered in-app. Password-protected Microsoft Office files are not supported. Spreadsheet formulas are not recalculated; a formula without a stored result may appear blank. Document pagination can vary with available fonts and device rendering performance.
- **Archives:** some 7z compression methods and multi-part archives are unsupported.
- **3D models:** the in-app viewer does not open files larger than 120 MB. WebGL availability and performance depend on the Android WebView and device GPU.
- **Appearance:** the current interface provides a dark theme only.

## Third-party software

The application uses open-source libraries and platform services, including AndroidX, Material Components, AndroidX Media3, LibVLC, Apache Commons libraries, ZXing, three.js, Draco, and Plus Jakarta Sans. Full attributions and licence texts are available in the app under **Settings → About → Open-source licences** and in `app/src/main/res/raw/notices.txt`.

LibVLC is developed by VideoLAN. File Manager is not affiliated with or endorsed by VideoLAN, Google, or other third-party providers.
