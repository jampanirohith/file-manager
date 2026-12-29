# File Manager

A privacy-focused Android file manager and file viewer for managing files across device storage, removable drives, paired devices, and Google Drive. It also includes gallery, music, app management, offline access, secure private storage, and built-in viewers for many file types.

**Desktop support is planned for the future.** This repository currently contains the Android application.

## Features

### Home and navigation

- A simple Home screen with **Gallery**, **Music**, and **Apps**.
- Quick access to internal storage, SD cards, USB drives, Common Storage, paired devices, Google Drive accounts, and the Private vault.
- Storage cards show available space and usage.
- **Recently deleted** and **Storage analyzer** are accessible from Home. Documents and Downloads remain available as ordinary folders in Browse.
- Adaptive layouts for phones, tablets, landscape, split-screen, and resizable windows.
- Bottom navigation on phone layouts and a side rail on wider windows.

### File management

- Browse files and folders in list or grid view, with folders grouped first.
- Search within the current folder or across available storage locations.
- Sort files, show or hide hidden items, view file details, and select multiple items.
- Copy, move, rename, share, and delete files; create folders; view file information; and open items with File Manager or another app.
- Copy or move between supported storage locations, including local storage, removable storage, paired devices, Common Storage, Google Drive, and the Private vault.
- Background transfers show progress and support cancellation and retry.
- Interrupted transfers from Google Drive and paired devices can resume from the point where the connection was lost, subject to source availability and integrity checks.
- Deleted files are kept in **Recently deleted** for 30 days before permanent removal.

### Gallery

- Photos and videos are together in one Gallery.
- **All** displays media by date; **Albums** groups media by folder, with Camera and Screenshots shown first.
- Filter to photos and videos together, photos only, or videos only; sort and switch between grid and list layouts.
- Full-screen image viewing with pinch-to-zoom, double-tap zoom, panning, folder navigation, and two-finger rotation in quarter-turn steps. Swipe through the other images in the same folder, including folders on paired devices.
- Set an image as the home-screen wallpaper, lock-screen wallpaper, or both, with Android's wallpaper preview and crop controls.
- Scan QR codes and barcodes from an image. Results are processed on the device, and links or other actions require your confirmation.

### Music and playlists

- Music is organised by folders, showing the number of songs in each folder.
- Play or shuffle an individual folder, shuffle all music, or start playback from a selected song within its folder.
- Background audio playback with a queue, playback-speed controls, and a sleep timer.
- Create playlists from folders, selected files, or files picked through Android; create playlists that follow a folder; reorder, rename, remove, shuffle, and save the current queue as a playlist.
- Audio artwork and playback controls adapt to wider layouts.
- Playlists are available from the music player and video playback settings.

### Apps and storage analysis

- Browse APK files and inspect package information before installation, including whether an APK is a new install, update, same version, or downgrade, and whether the device meets its Android requirement.
- APK installation is handed to Android's package installer. Android always displays its own confirmation; File Manager does not install apps silently.
- Storage analysis shows used and total space by category for phone storage and supported removable storage, including images, videos, audio, documents, archives, APKs, apps, other files, and system storage where available.
- Inspect the largest files and browse folders sorted by size.
- View installed apps, search and sort the app list, optionally show system apps, and open Android's app settings to clear cache or data. Uninstall actions are handed to Android for confirmation. App storage sizes require Android's Usage access.

### Storage, devices, and sync

**Local and removable storage**

- Browse internal storage, SD cards, and USB drives.
- Manage files and folders across available writable locations.
- Full file management requires Android's **All files access** permission. Without it, access is limited to the media and files Android makes available.

**Paired devices**

- Pair your own Android devices using a QR code or a one-time code on the same Wi-Fi network.
- Browse shared storage on paired devices, search, open files, and copy or move files between devices and other storage locations.
- When the owner enables **Allow changes** for a paired device, that device can create folders, rename, move, delete, and send files to the owner's shared storage.
- The owner can revoke this permission at any time. Remote deletions go to the owner's Recently deleted area.
- Previously opened folder views can remain available on your device when the paired device is offline.

**Common Storage**

- Keep a shared folder synchronised between your paired devices.
- Files are available locally on each participating device.
- Conflicts preserve both copies rather than silently overwriting one; deletions are retained in Recently deleted for 30 days.
- Sync runs when devices are reachable and through Android background work.

**Google Drive**

- Connect multiple Google accounts, each shown as a separate storage location.
- Browse, search, download, upload, rename, move, and trash Drive files; view storage quota and open Google Docs, Sheets, and Slides through Office-compatible exports.
- Save Drive files and folders for offline access and open saved items without a connection.
- Large transfers can wait for connectivity to return and resume from the last received position. Interrupted offline saves can also continue later.
- Google sign-in is handled by Google. File Manager does not receive your Google password.

**Offline access**

- Save files and folders from Google Drive or paired devices for offline use.
- Update an offline copy to retrieve changes, or remove it to free storage.
- Manage saved items from Settings. Offline copies remain until you remove them or remove their associated account or paired device.

### Shortcuts and Quick access widget

- Add files, folders, and storage locations to the Android home screen or the **Quick access** widget.
- Supports local items, Google Drive items, and files on paired devices.
- The widget displays up to 24 saved locations. Select an entry to open it in File Manager.
- A shortcut to an unavailable or removed item displays an explanatory message instead of opening an unrelated location.

### Private vault

- A separate storage area protected by the device's screen lock, using fingerprint or face authentication where supported, or the device PIN, pattern, or password.
- Encrypts file contents and names on the device using AES-256-GCM. The encryption key is protected by Android Keystore.
- Move files into the vault from local storage, removable drives, Common Storage, paired devices, or Google Drive; copy and move operations are supported.
- Browse, search, create folders, rename, move, copy, and delete items while the vault is unlocked.
- The vault locks when you leave it and can be configured to lock when you leave File Manager.
- A recovery code is provided during setup to recover access if Android removes the Keystore key. Keep this code somewhere safe.

### Built-in viewers

| File type | Features |
|---|---|
| **Images and SVG** | Full-screen viewing, zoom, pan, rotation, folder navigation, wallpaper setting, and QR/barcode scanning. |
| **Video** | Full-screen playback, playback speed, repeat modes (off, current video, or queue), A–B repeat, fit/fill, orientation controls, screen lock, picture-in-picture, subtitles, and audio-track selection. Long-press playback temporarily runs at 2× speed; swipe gestures control brightness and volume, with volume amplification up to 200%. |
| **Audio** | Background playback, queue, playlists, shuffle, playback speed, sleep timer, and embedded or folder artwork. |
| **PDF** | Page rendering, fit-to-width, pinch zoom, text search and selection, printing, searchable document contents, expandable chapter navigation, links to exact destinations, and personal bookmarks that can be renamed or removed. Password-protected PDFs are supported. |
| **Office documents** | Word formats (DOCX, DOCM, DOTX, DOTM), Excel formats (XLSX, XLSM, XLTX, XLTM), PowerPoint formats (PPTX, PPTM, PPSX, PPSM, POTX, POTM), and OpenDocument formats (ODT, OTT, ODM, ODS, OTS, ODP, OTP). Documents have page view and reflowing reading view, with page sizes, margins, headers, and footers represented where supported; spreadsheets retain column widths and frozen panes; presentations retain slide layouts. |
| **3D models** | GLB, glTF, OBJ, STL, PLY, DAE, 3MF, and FBX, with rotation, automatic rotation, zoom, pan, reset view, wireframe, floor grid, background selection, Z-up orientation, and supported model animations. Companion textures and material files can be loaded from the model folder. File information includes model geometry details. |
| **Text and data** | Text, source code, Markdown, JSON, and CSV with search and syntax highlighting; large files use a paged reader. |
| **HTML** | View local HTML documents. External resources are disabled unless explicitly allowed for the document. |
| **Archives and comics** | Browse and preview ZIP, 7z, and CBZ files; extract archives with path and size safeguards; read CBZ comics. Password-protected ZIP and 7z archives are supported. |
| **Other files** | File information, text fallback, hexadecimal viewer, or Android's Open with option. |

Password-protected PDF, ZIP, and 7z files prompt for a password when needed. Passwords are kept in memory while the relevant viewer is open and are not saved as preferences or files.

### Android sharing and Open with

- Open files through Android's app chooser or use File Manager's own viewers, depending on the setting.
- File Manager appears in the Android share sheet as **View in File Manager** and **Save to File Manager**.
- View opens shared files in the relevant viewer. Save lets you choose a destination storage and folder, including the Private vault.
- Shared text or links can be saved as text files.

### Appearance and usability

- Dark theme, light theme, and follow-system theme options.
- Adjustable display size across the app.
- Plus Jakarta Sans typography and a consistent interface.
- Menus and panels adapt to the available window size and avoid system gesture areas.

## Privacy and security

- No advertising, analytics, crash-reporting service, or third-party tracking is included.
- File contents and local browsing data remain on the device unless you choose to use Google Drive, pair with another device, share a file with another app, or enable online resources for an HTML document.
- File Manager does not operate a server that receives your files.
- Google Drive traffic uses HTTPS. Paired-device traffic is encrypted and mutually authenticated using a purpose-built protocol. PDF decryption creates a temporary app-private copy that is removed when the viewer closes; passwords are kept in memory only.
- The paired-device protocol is **not TLS and has not been independently security-audited**.
- Private vault contents and names are encrypted on the device. Android does not back up the vault's encryption key.
- QR and barcode scanning is performed on the device. A detected link is not opened without confirmation.
- Files opened or shared with another app are subject to that app's own privacy practices. The app does not request location, contacts, microphone, or direct camera access. QR pairing uses Google's code-scanning component.

## Build

### Requirements

- Android Studio
- Android SDK and the build tools required by the project
- A compatible JDK for the Gradle wrapper

### Build commands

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

The release build includes a baseline profile to help Android optimise app code after installation. The supplied signing configuration is for development; set up your own release signing key before distributing the application.

## Google Drive configuration

Google Drive requires a Google Cloud project with the Google Drive API enabled and an Android OAuth client configured for the application's package name (`com.filemanager.app`) and signing certificate. The OAuth consent screen and required Drive scope must also be configured. Google may require app verification and a security assessment before the app can be made available beyond test users.

## Known limitations

- The application currently runs on Android. A PC/desktop edition is planned but is not included in this repository.
- Paired devices must be on the same Wi-Fi network. Cross-network access, Bluetooth transport, SMB/NAS access, and a desktop client are not currently available.
- A paired device must be reachable: File Manager must be open, device availability must be enabled, or Common Storage must be keeping the device available.
- The device-to-device security protocol is custom-built, is not TLS, and has not had an independent security review.
- Android restricts access to `Android/data` and `Android/obb`; those locations may need to be opened using Android's system Files app.
- Google Drive requires Google Play services and the developer's OAuth configuration. Google restricts the broad Drive scope and may require verification for public distribution. Google Play may also require declarations for broad file access, APK installation, and installed-app visibility.
- Password-protected Microsoft Office files are not supported. Older binary Office formats such as DOC, XLS, and PPT are not rendered in-app.
- Office rendering is an approximation of the original application. Page breaks can differ because they depend on the device's fonts; multi-column document sections are displayed as a single column; spreadsheet formulas are shown only when the file contains stored results.
- EPUB and archive formats other than ZIP, 7z, and CBZ are not rendered in-app. Split Android app packages such as APKS, XAPK, and APKM are not installed by the built-in APK hand-off.
- 3D models larger than 120 MB are not opened by the built-in viewer.
- Playlists use files on the current device or files selected through Android's file picker; files stored only on Google Drive or another paired device are not added directly to playlists. A folder-based playback queue is limited to 300 songs at a time, and folder-generated playlists have an item limit.
- The Private vault is local to the device and is not backed up by Android. If the Keystore key is removed, the recovery code is required. Opening a vault file creates a temporary decrypted cache copy; the vault does not provide thumbnails, streaming, next-image swiping, or external-app opening.
- The Storage analyzer can show installed-app sizes when Android's Usage access is enabled. Clearing an app's cache or data and uninstalling are handed to Android's own settings and confirmation screens.
- Device-specific behavior such as pairing, removable drives, biometrics, media playback, WebView rendering, widgets, and split-screen layouts should be tested on the target Android devices.

## Third-party notices

The application uses AndroidX, Material Components, Media3, LibVLC, Apache Commons Compress, XZ for Java, ZXing, Google Play services, Plus Jakarta Sans, three.js, Draco, meshoptimizer, and other supporting libraries. Their licence notices are available in the application's **About → Open-source licences** screen.
