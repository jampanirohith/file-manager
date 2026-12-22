# File Manager

A modern file manager and file viewer for managing, transferring, syncing, and opening files across your devices and cloud storage.

The current application is built for **Android**. **PC and desktop support are planned**, but a desktop client is not included yet.

File Manager brings local storage, removable drives, paired Android devices, Common Storage, and multiple Google Drive accounts into one interface. It also includes built-in viewers for documents, media, archives, text, and 3D models, with optional offline access for files and folders you choose to keep.

## Features

### Home and quick access

- **Storage overview:** view internal storage, available SD cards and USB drives, Common Storage, each paired device, and each connected Google Drive account. Storage cards show their identity, availability, and capacity information.
- **File categories:** browse this device's Images, Videos, Audio, Documents, Downloads, and APKs. Photo albums, video durations, audio artwork, document-type tabs, and file details make large collections easier to navigate. Category indexes and thumbnails are cached locally so repeat visits can load quickly.
- **Recently deleted:** recover deleted items during the 30-day retention period.
- **Home-screen shortcuts:** pin a storage, folder, or individual file to the Android launcher.
- **Quick access widget:** add multiple locations, folders, and files to a scrolling widget with support for up to 24 entries. Manage or remove pinned entries in Settings. Unavailable or deleted targets show a message instead of opening a blank screen.
- **Responsive layout:** Home, Browse, viewers, and settings adapt to the available window size, including phones, tablets, landscape, split-screen, and floating windows.

### Browse and file management

- Navigate folders with breadcrumbs and switch between list and grid layouts.
- Sort files and folders, show or hide hidden items, refresh locations, and search the current location or broaden the search to other storage locations.
- Select one or many items to copy, move, share, delete, rename, inspect, or open with another application.
- Copy and move files between supported writable locations, including internal storage, removable storage, Common Storage, paired devices, and Google Drive.
- Transfers run as background jobs with progress, cancellation, and retry support.
- Deleted local files are placed in Recently deleted for 30 days. Deletions made remotely are sent to the owner's Recently deleted area.

### Removable and local storage

Browse files on the device's internal storage and supported SD cards or USB storage. Each mounted volume is treated as a separate location. Storage access is requested through Android's permission flow; the app explains why broad file access is needed before directing you to the system settings page.

### Pair and manage other devices

- Pair File Manager installations using a QR code or a typed one-time code while both devices are on the **same Wi-Fi network**. A phone hotspot can also be used.
- Browse the available storage locations and folders on a paired Android device, search its files, view previews, and copy items between devices.
- Open remote audio and video while the data is being received when the source supports streaming. Other file types are downloaded or cached with progress and cancellation controls.
- Previously opened folder listings can remain browsable from their saved view when the other device is temporarily unavailable. Previously opened files may remain cached for a limited period.
- By default, a paired device cannot change the owner's files. The owner can explicitly enable **Allow changes** for an individual paired device. Once allowed, that device can create folders, rename, move within a storage, delete, and send files to the owner's device. The owner can revoke this permission at any time.
- The owner controls which devices are paired, which devices are allowed to make changes, and whether the device is available to other paired devices.

### Common Storage and synchronisation

Common Storage is a shared, hidden folder synchronised between your paired devices. It is available locally on each participating device and can be used while offline.

- Synchronisation runs when participating devices are reachable and can also run in the background when enabled.
- Changes are checked and transferred between devices; unchanged files do not need to be retransmitted.
- Conflicting edits are preserved as separate copies rather than silently discarding one version.
- Deletions are retained in Recently deleted for 30 days.
- Synchronisation requires the devices to be on the same local network and the relevant sharing and permissions to be enabled.

### Save files and folders offline

Save selected files or entire folders from paired devices and Google Drive for access without a connection to the source.

- Folder downloads are planned before transfer and include the folder structure needed to browse them offline.
- Downloads show progress and support cancellation and retry.
- Update an offline copy to fetch changed content, or remove it to free local storage.
- Manage saved items and their storage usage in **Settings → Saved offline**.
- Offline copies remain until you remove them. Clearing temporary files does not remove saved offline content.

### Google Drive

Connect multiple Google accounts, with a separate storage entry for each account. The account email is shown to distinguish them.

Supported operations include:

- Browse and search Drive files and folders.
- Download and open files; upload files with resumable transfer support.
- Rename, move, and move items to Trash.
- View storage quota and export Google Docs, Sheets, and Slides into compatible Office formats for viewing.
- Save files and folders offline.

Google's own account chooser and sign-in flow are used. File Manager does not ask for or store your Google password. Drive access requires Google Play services and an OAuth client configured by the person building or publishing the app. See [Google Drive setup](#google-drive-setup).

### Built-in viewers

| File type | Capabilities |
|---|---|
| **Images and SVG** | Full-screen viewing, pinch and double-tap zoom, panning, rotation, swipe navigation through neighbouring pictures, and drag-down to close. Set a picture as the home-screen wallpaper, lock-screen wallpaper, or both, with Android's crop and preview flow. |
| **Video** | LibVLC playback, playback speed, subtitles, audio-track selection, picture-in-picture, fit/fill, orientation controls, repeat modes, and control locking. Videos opened as a collection can play in sequence. |
| **Audio** | Media3 background playback, queue controls, sleep timer, and album artwork. The player rearranges artwork and controls for wider windows. |
| **PDF** | Progressive page rendering, fit-to-width layout, pinch zoom, text search and selection, links, outlines, page thumbnails, printing, and password-protected PDFs using the standard RC4, AES-128, and AES-256 security methods. |
| **Office documents** | In-app viewing for modern Word, Excel, PowerPoint, and OpenDocument formats. Documents support page view with page dimensions, margins, headers, footers, and page numbers, plus a continuous Reading view. Spreadsheets preserve column sizing and frozen rows or columns; presentations retain their slide layout. |
| **3D models** | GLB, glTF, OBJ, STL, PLY, DAE/Collada, 3MF, and FBX. Rotate, pan, zoom, reset or auto-rotate the view, show wireframe or a floor grid, adjust the background and axis orientation, inspect model statistics, and play embedded animations when available. |
| **Text and code** | Searchable text, syntax highlighting, and support for Markdown, JSON, and CSV. Very large files use a paged reader. |
| **HTML** | In-app HTML viewing with online resources disabled by default. External resources can be allowed explicitly for an individual document. |
| **Archives and comics** | Browse and preview ZIP, 7z, and CBZ archives; extract files with path and size safeguards; and read CBZ comics. Password prompts support ZipCrypto and WinZip AES-protected ZIP entries, as well as password-protected 7z archives. |
| **Other files** | File information, text or hexadecimal fallback where appropriate, and the option to open the file with another application. |

The app can also receive files from other Android apps through Android's `VIEW`, `SEND`, and `SEND_MULTIPLE` actions. In **Settings → Files → Open files with**, choose Android's system app chooser or File Manager's own viewers as the default opening behaviour.

### Interface and design

The interface uses a true-black canvas (`#000000`), dark surfaces (`#1A1A1A`), a green accent (`#0DDC96`), and the Plus Jakarta Sans typeface. Navigation uses a bottom bar on compact portrait windows and a side rail on wider or shorter windows. Menus and panels reposition to remain usable in small windows, landscape layouts, and tablet layouts. There is currently no light theme.

## Platform and technology

- **Current platform:** Android 9 (API 28) and newer.
- **Application ID:** `com.filemanager.app`.
- **Language:** Kotlin.
- **UI:** Android Views, primarily created programmatically; Jetpack Compose is not used.
- **Storage design:** provider-based storage layer for local, removable, paired-device, Common Storage, and Drive locations.
- **Media:** LibVLC for video and AndroidX Media3 for audio.
- **3D and Office rendering:** bundled local viewer assets in a restricted WebView. The 3D viewer uses three.js and Draco support.

Desktop/PC support is a planned direction for the project. The current application, storage integrations, and user interface are Android-specific; no Windows, macOS, or Linux client is available yet.

## Build from source

### Requirements

- Android Studio (current stable release)
- JDK 17 or newer
- Android SDK Platform 37
- Network access for the initial Gradle dependency download

### Build and test

Run these commands from the repository root:

```bash
# Build the debug APK
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest

# Run Android lint
./gradlew :app:lintDebug
```

Keep the executable permission on `gradlew` when cloning, packaging, or transferring the repository. If it is missing, restore it with:

```bash
chmod +x gradlew
```

## Google Drive setup

Google Drive requires an OAuth client created by the app developer. The credentials are not embedded in the source tree.

1. Create a project in the [Google Cloud Console](https://console.cloud.google.com/) and enable the Google Drive API.
2. Configure the OAuth consent screen with the app name, support email, developer contact, and public Privacy Policy and Terms of Service URLs. Add the Drive scope `https://www.googleapis.com/auth/drive` and add test accounts while developing.
3. Create an **Android OAuth client ID** using the application ID `com.filemanager.app` and the SHA-1 fingerprint of the key used to sign the installed build. Run `./gradlew :app:signingReport` to view signing fingerprints. The app also exposes the installed package name and signing fingerprint in **Settings → About → Diagnostics**.
4. Install the app and choose **Add storage → Google Drive**. Complete Google's account and consent flow.

The app uses the broad Drive scope so it can manage files that it did not create. Google classifies this as a restricted scope; distribution beyond configured test users can require Google's app verification and security assessment. Google Play services are required for sign-in.

## Permissions

Permissions are requested or used for the following purposes:

| Access | Purpose |
|---|---|
| **All files access** (`MANAGE_EXTERNAL_STORAGE`) | Full file-management access across shared storage. The app explains the need and sends the user to Android's settings page to grant it. |
| **Media permissions** (`READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, or legacy storage permissions on older Android versions) | Display media categories and support limited access when full file access is not granted. |
| **Local network access** | Discover and communicate with paired devices on the local Wi-Fi network on Android versions that require this permission. |
| **Network access** | Google Drive connectivity and the optional ability for an individual HTML document to load online resources when explicitly allowed. |
| **Foreground services and notifications** | Keep user-visible transfers, device availability, synchronisation, and background audio playback running according to Android's service rules. |
| **Set wallpaper** (`SET_WALLPAPER`) | Apply a picture selected in the image viewer as device wallpaper. This is a normal Android permission. |

Without All files access, general folder management is limited; media categories and files received from other apps remain available where Android permits them. Google Play restricts `MANAGE_EXTERNAL_STORAGE` and requires an approved use case and declaration for Play distribution.

The app itself does not request camera, location, contacts, or microphone permissions. QR pairing uses Google's Code Scanner through Google Play services; entering the pairing code manually is also supported.

## Privacy and security

- File Manager has **no advertising, analytics, crash-reporting service, or third-party tracking SDKs**.
- The developer does not operate a server for storing or relaying your files. Local files remain on your device unless you explicitly share them with another app, send them to a paired device, or use Google Drive.
- Network communication is used for Google sign-in and Drive, paired devices on your local network, and external resources only when you explicitly allow them for an HTML document.
- Google sign-in is handled by Google Play services. The app does not receive or store your Google password or persist Drive access tokens itself.
- Passwords entered for protected PDFs, ZIP files, or 7z archives are held in memory while needed and are not saved to preferences or files. Opening a protected PDF creates an unprotected temporary copy in the app's private cache; it is removed when the PDF viewer closes. The original file is not modified.
- The Office and 3D viewers run locally and do not have general network access. The HTML viewer keeps online resources disabled unless the user opts in for that document.
- Data exchanged between paired devices is encrypted and the devices authenticate each other's identities. The implementation uses a purpose-built protocol rather than TLS and **has not been independently security-audited**. Do not treat it as independently certified security software.
- Diagnostics are stored locally. They are not automatically uploaded; the user chooses whether to copy or share a diagnostic report.

For full details, see [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md).

## Known limitations

- **Desktop support:** PC/desktop support is planned, but only the Android application is implemented at present.
- **Device networking:** paired devices must be on the same Wi-Fi network or a shared phone hotspot. Cross-network access, Bluetooth, Wi-Fi Direct, Nearby Connections, SMB/NAS access, and a desktop client are not implemented.
- **Device availability:** another device must be reachable while File Manager is open or while its availability/synchronisation service is enabled. Android battery-management settings may interrupt background work. After a device restarts, open the app again to resume availability and synchronisation.
- **Security review:** the paired-device protocol is custom-built and has not received an independent audit.
- **Android protected folders:** Android 11 and newer restrict access to other apps' `Android/data` and `Android/obb` directories, even with All files access. File Manager cannot bypass these system restrictions; it can direct the user to Android's Files app where supported.
- **Office files:** older binary formats such as DOC, XLS, and PPT are not rendered in-app. Password-protected Microsoft Office files (DOCX/XLSX/PPTX encrypted with an Office password) are not supported. Spreadsheet formulas are not recalculated; a formula without a stored result may appear blank. Page breaks depend on the fonts and rendering environment on the device and may differ from Microsoft Office. Multi-column document sections are simplified, and very long documents may fall back to continuous reading layout if pagination exceeds its time budget.
- **Archives:** ZIP, 7z, and CBZ are supported. Some 7z compression methods and multi-part archives are unsupported by the bundled archive library.
- **3D models:** files larger than 120 MB are not opened by the in-app 3D viewer. WebGL support and performance depend on the Android WebView and device GPU; another application can be used when the viewer cannot open a model.
- **Storage access:** Google Play restricts All files access. A Play Store release must meet Google's policy requirements or provide a limited-access build.
- **Appearance:** only the dark theme is currently available.

## Repository structure

| Path | Purpose |
|---|---|
| `app/src/main/java/com/filemanager/app/fm/` | Home, Browse, Settings, Recently deleted, pairing, dialogs, shortcuts, widget, and transfer UI |
| `app/src/main/java/com/filemanager/app/storage/` | Storage providers, file operations, categories, offline copies, listing and thumbnail caches |
| `app/src/main/java/com/filemanager/app/device/` and `hub/` | Pairing, device trust, encrypted communication, LAN discovery, device hosting, and sync services |
| `app/src/main/java/com/filemanager/app/commonstorage/` | Common Storage data model, conflict handling, and synchronisation engine |
| `app/src/main/java/com/filemanager/app/drive/` | Google Drive API client, account integration, and storage provider |
| `app/src/main/java/com/filemanager/app/pdf/`, `office/`, `archive/`, `zip/`, `text/`, `md/`, `html/`, `video/` | File viewer and format-specific rendering logic |
| `app/src/main/assets/viewer3d/` and `tools/viewer3d/` | Bundled 3D viewer and its build sources |
| `app/src/main/res/` | Android resources, theme, strings, icons, fonts, and in-app licence notices |
| `app/src/test/` | JVM unit tests and test fixtures |
| `docs/IMPLEMENTATION_PLAN.md` | Architecture, implementation decisions, and documented trade-offs |
| `docs/DEVICE_CHECKLIST.md` | Manual device, layout, integration, and viewer test checklist |
| `tools/` | Viewer, icon, and test-fixture build tools |

## Verification status

The documented build and test run completed successfully:

- Debug APK build succeeded.
- **1,053 JVM unit tests ran: 0 failures and 2 skipped.**
- Android lint reported **0 errors** and 261 warnings.
- PDF and ZIP password handling was tested using files generated by external tools. Office layouts and the 3D viewer were also checked in desktop Chromium.

**Real-device verification is still required.** The app has not been run by the author on a physical Android phone or tablet, or in an Android emulator. The widget, launcher shortcuts, Android WebView rendering, WebGL on device GPUs, real Google sign-in, physical-device pairing and remote file changes, SD/USB hardware, playback controls, Android's Open with chooser, wallpaper flow, TalkBack, and release-build shrinking have not been verified on actual Android hardware. Run [`docs/DEVICE_CHECKLIST.md`](docs/DEVICE_CHECKLIST.md) before relying on or publishing a build.

## Legal documents and third-party notices

- [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) explains local storage, Drive access, paired-device communication, and privacy choices.
- [`TERMS_OF_SERVICE.md`](TERMS_OF_SERVICE.md) describes the terms for using the application.
- Open-source attributions and licence notices are available in the app at **Settings → About → Open-source licences** and in `app/src/main/res/raw/notices.txt`.

The Privacy Policy and Terms of Service contain placeholders for the developer's name, contact details, effective date, jurisdiction, and public URLs. Complete these details and publish the documents before public distribution or Google OAuth verification.

### Third-party software

The application includes or relies on the following third-party software. Consult the bundled notices for the complete licence texts and attribution requirements.

| Component | Licence |
|---|---|
| AndroidX and Material Components | Apache-2.0 |
| AndroidX Media3 | Apache-2.0 |
| LibVLC for Android | LGPL-2.1-or-later |
| Apache Commons Compress and related Commons libraries | Apache-2.0 |
| XZ for Java | 0BSD / public domain |
| ZXing | Apache-2.0 |
| Google Play services | Google APIs terms |
| Plus Jakarta Sans | SIL Open Font License 1.1 |
| three.js, meshoptimizer decoder, and fflate | MIT |
| Draco decoder | Apache-2.0 |
| Kotlin standard library | Apache-2.0 |

LibVLC is developed by VideoLAN. File Manager is not affiliated with or endorsed by VideoLAN, Google, or other third-party providers.

## Project licence

No project-level `LICENSE` file is currently included. Choose and add a licence for the project's own source code before allowing others to reuse or redistribute it. Third-party components remain subject to their respective licences.
