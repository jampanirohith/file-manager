# File Manager

A powerful file manager and file viewer for managing files across your Android device, removable storage, paired devices, and Google Drive. Browse, organize, transfer, protect, sync, and view a wide range of file types from one place.

**Platform:** Android is currently supported. PC and desktop support are planned for the future and are not yet available.

## Features

### Home and navigation

- A unified home screen for internal storage, SD cards, USB drives, Common Storage, paired devices, Google Drive accounts, and the Private vault.
- Storage cards show available and used space; Google Drive cards are labelled with the associated account email.
- Quick category access for Images, Videos, Audio, Documents, Downloads, and APKs. These categories show files on the current device across its local volumes. Images are grouped into albums; videos show thumbnail grids and durations; audio listings use available track artwork; document categories include filters for common file types.
- Cached category listings and thumbnails for faster repeat access.
- Add files, folders, and storage locations to the device's home screen or the **Quick access** widget. Pins can refer to local files, Drive files, and files on paired devices; the widget supports up to 24 entries.
- Adaptive layouts for phones, tablets, landscape, split-screen, and resizable or floating windows. Navigation moves between a bottom bar and a side rail according to the available window size.

### File browsing and management

- Browse internal storage, removable SD cards and USB drives, Google Drive, Common Storage, paired devices, and the Private vault.
- Switch between list and grid layouts; sort files; show or hide hidden items; navigate with folder breadcrumbs; and refresh listings.
- Search within the current folder or across available storage locations.
- Select multiple files and folders to copy, move, share, or delete them. Additional actions include rename, file information, Open with, Save to Downloads, Save offline, Add to Common Storage, Move to private vault, add to a playlist, and Show in folder where applicable.
- Copy and move files between supported storage locations, with background progress, cancellation, retry, and conflict handling. Transfers can continue while the screen is locked, with Android notifications showing their status.
- Network transfers can resume after temporary connection loss. Resumed transfers check that the source has not changed; available Drive checksums are used to verify completed copies.
- **Recently deleted** keeps removed items for 30 days before permanent deletion.
- Tabs keep Home and Browse navigation accessible without taking space away from an open folder.

### Storage and device sharing

- Pair your own phones and tablets using a QR code or a one-time code over the same Wi-Fi network.
- Browse the other device's shared storage, including its internal storage and removable volumes, and search or copy files between devices.
- A paired device can create folders, rename, move, delete, and send files to another device only after the owner explicitly allows changes for that device. This permission can be revoked at any time.
- Remote deletions go to the owning device's Recently deleted area.
- Previously opened remote folder listings are cached on your device, so saved folder views remain browsable when the other device is temporarily unavailable.
- Audio and video from supported remote locations, including paired devices and Drive, can play while data is being fetched when streaming is available. Other remote files are downloaded with progress and cancellation.
- Device availability and transfers use an encrypted, mutually authenticated connection over the local network.

### Common Storage

- Keep a shared folder synchronised between your paired devices.
- Common Storage is available locally on each participating device and can be used offline.
- Synchronisation runs when paired devices are reachable, with background sync support.
- Conflicting edits are preserved as separate copies instead of silently overwriting one another.
- Deleted items are retained for 30 days through the Recently deleted system.

### Google Drive

- Add and manage multiple Google accounts, with a separate storage entry for each account.
- Browse folders, search, view storage quota, download, upload, rename, move, and trash files.
- Open Google Docs, Sheets, and Slides through export to supported Office formats.
- Save Drive files and folders for offline access.
- Interrupted downloads and copies can resume from the point where the connection failed rather than restarting from the beginning.
- Choose whether Drive transfers may use mobile data.
- Google handles sign-in; File Manager does not see or store your Google password.

### Offline access

- Save files and folders from Google Drive and paired devices for offline use.
- Browse saved folder structures and open saved files without a connection to the original account or device.
- Update an offline copy to retrieve only changed content, or remove it to free local space.
- Interrupted offline downloads can continue when connectivity returns.
- Manage saved content from **Settings → Saved offline**.

### Private vault

- A separate storage area protected by the device's screen lock, using fingerprint or face authentication where supported, or the phone's PIN, pattern, or password. It has no separate vault password.
- Encrypts file contents and names on the device using authenticated encryption; encryption keys are protected by the Android Keystore.
- Move files into the vault from supported storage locations, and browse, search, rename, move, copy, or delete them after unlocking.
- Lock manually, automatically when leaving the app, or after a configurable delay.
- A one-time recovery code can restore access if Android invalidates the device-protected key. Keep this code somewhere safe; without it, vault data may be permanently unrecoverable if that key is invalidated.

### Storage analyzer

- View storage usage by category, including images, videos, audio, documents, archives, APKs, other files, apps, and system or other data.
- Explore a folder treemap to identify which directories and files use the most space.
- Find and open or delete large files; review the Downloads folder total.
- Browse installed apps by size, search and sort the list, optionally include system apps, and open Android's app settings to manage an app or uninstall it.
- Open Android's storage tools and request clearing shared app caches where the operating system supports it.

## Built-in file viewers and tools

| File type | Features |
|---|---|
| **Images and SVG** | Full-screen viewing, folder and album navigation, swipe between images, pinch and double-tap zoom, pan, drag-to-close, rotation by menu or two-finger gesture, and set as home or lock-screen wallpaper. |
| **QR codes and barcodes in images** | On-device scanning of QR, Aztec, Data Matrix, PDF417, EAN, UPC, Code 128/39/93, ITF, and Codabar formats, including multiple codes in one image. Recognised links, phone numbers, email addresses, messages, locations, contacts, and Wi-Fi details can be copied or shared, or used for a matching action after confirmation. Links are never opened automatically. |
| **Video** | Full-screen playback powered by LibVLC; seek, playback speed, hold for temporary 2× speed, brightness and volume gestures, volume boost up to 200%, fit or fill, orientation controls, repeat modes (off, all videos, or the current video), A–B segment repeat, subtitles, audio-track selection, picture-in-picture, and control lock. |
| **Audio** | Background playback powered by Media3, playback queue, sleep timer, album artwork, playback speed, and audio playlists. |
| **Playlists** | Create audio or video playlists from folders, selected files, or files chosen through Android's picker. Playlists can follow a folder, be shuffled and reordered, and be renamed, edited, or deleted. Play from any item and save the current player queue as a playlist. |
| **PDF** | Progressive page rendering, page-size-aware layout, fit-to-width, pinch zoom, text search and selection, searchable document contents, chapter navigation, links to exact page locations, personal bookmarks, page navigation, and printing. Password-protected PDFs using RC4, AES-128, or AES-256 can be opened with a password. |
| **Office documents** | In-app viewing for DOCX/DOCM/DOTX/DOTM, XLSX/XLSM/XLTX/XLTM, PPTX/PPTM/PPSX/PPSM/POTX/POTM, and supported OpenDocument formats (ODT/OTT/ODM, ODS/OTS, ODP/OTP). Documents support paginated and reflowing reading views; spreadsheets preserve column widths and frozen panes; presentations retain slide layouts. |
| **3D models** | GLB, glTF, OBJ, STL, PLY, DAE, 3MF, and FBX. Rotate, pan, and zoom models; auto-rotate; view wireframes and floor grids; adjust the background and up-axis; play embedded animations where available; and inspect format, triangle, vertex, and mesh information. The viewer works offline. |
| **Text and code** | Searchable viewers for plain text, source code, Markdown, JSON, and CSV, with syntax highlighting and a paged reader for very large files. |
| **HTML** | View HTML documents locally. External resources are blocked by default and can be allowed for an individual document when needed. |
| **ZIP, 7z, and CBZ** | Browse archive contents, preview files, safely extract supported archives, and read comic-book archives. Password-protected ZIP files using ZipCrypto or WinZip AES, and password-protected 7z archives, can be opened. |
| **APK** | Inspect package information and hand an APK to Android's installer. Android displays its own installation confirmation; File Manager never installs an app silently. |
| **Other files** | File information, text fallback, hex viewing, and the option to open a file with another installed app. |

File Manager can also receive files from other Android apps through **Open with** and **Share**. Choose whether files should open through Android's app chooser or directly in File Manager's own viewers.

## Design

- Dark theme by default, with Light and Follow system options.
- Consistent green accent, Plus Jakarta Sans typography, and layouts that adapt to the available window size.
- Menus, viewer controls, and settings are organised to keep file actions accessible without covering important content.

## Privacy and security

- File Manager has no advertising, analytics, crash-reporting service, or third-party tracking.
- The developer does not operate a file server and does not receive your files. Data stays on your device unless you choose to use Google Drive, communicate with a device you paired, share a file with another app, or allow online resources for an HTML document.
- Google sign-in is handled by Google. Drive content is used only for the actions you request in the app and is not sent to the developer.
- Passwords entered for protected PDFs and archives are held in memory while the relevant viewer is open; they are not saved to preferences or files.
- Device-to-device traffic is encrypted and mutually authenticated. The protocol is purpose-built rather than TLS and has not undergone an independent security audit.
- The Private vault encrypts stored files and names on the device. Files opened from the vault are temporarily decrypted in the app's private cache while the vault is unlocked; the vault is not backed up by Android.
- The app does not request location, contacts, microphone, or camera access. QR pairing uses Google's code scanner; scanning a QR code or barcode from an image is performed on the device.
- A local diagnostics log helps explain sign-in and pairing failures. It stays on the device unless you choose to share it.

See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for further details.

## Requirements and permissions

- Android 9 or newer.
- Android Studio, a JDK, and the Android SDK to build the project.
- Full file management requires Android's **All files access** permission. If it is not granted, Android limits access to supported media and files shared with the app.
- Device pairing and local-network transfers require the relevant local-network permission on Android releases that provide it.
- Long-running transfers, device availability, and background playback use Android foreground services and notifications where required.
- The storage analyzer can request Usage access to show installed-app data and cache sizes.
- APK installation requires the user to allow installation from this source in Android settings; Android always presents its installer confirmation.

Android restricts **All files access**, installed-app visibility, and APK installation permissions for apps distributed through Google Play. A Play release must meet the applicable policy and declaration requirements.

## Build

Open the project in Android Studio, allow Gradle to sync, and build the app. From the project root, the following commands are available:

```bash
# Build a debug APK
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest

# Run Android lint checks
./gradlew :app:lintDebug
```

Use a JDK supported by the project's Gradle and Android Gradle Plugin configuration. Network access is required for the initial dependency download.

## Google Drive configuration

Google Drive requires an OAuth client created by the app developer:

1. Create a project in [Google Cloud Console](https://console.cloud.google.com/) and enable the Google Drive API.
2. Configure the OAuth consent screen with the app name and developer contact details. Publish a completed privacy policy and add its public URL. Add test accounts while developing.
3. Create an **Android OAuth client** using the application ID `com.filemanager.app` and the SHA-1 certificate fingerprint of the key used to sign the app. Run `./gradlew :app:signingReport` to view signing fingerprints.
4. Install the app and add Google Drive from **Add storage → Google Drive**.

The app uses the Drive scope needed for a file manager to list and manage files that it did not create. Sign-in and token handling are provided through Google Play services; the app does not store Google passwords or access tokens. Google requires additional verification and a security assessment for distribution beyond test users. A missing or mismatched OAuth client prevents Google sign-in until the developer configures it correctly.

## Known limitations

- **Desktop support:** PC and desktop applications are planned but are not implemented. The current app is Android-only.
- **Device connectivity:** paired devices must be reachable on the same Wi-Fi network (a phone hotspot can be used). Cross-network access, Bluetooth transport, SMB/NAS connections, and a desktop client are not available.
- **Device availability:** a paired device must have File Manager open or its device-availability service enabled to be reached.
- **Android protected folders:** Android 11 and newer restrict access to `Android/data` and `Android/obb`, including for apps with All files access. Use the system Files app where Android permits it.
- **Google Drive:** Drive requires Google Play services and the developer's OAuth configuration. Google may require verification before the app can be used by people outside the configured test users.
- **Office files:** password-encrypted Microsoft Office documents are not supported. Older binary DOC, XLS, and PPT files, RTF, XLSB, EPUB, and some legacy formats are not rendered in-app. Office rendering is a viewer, not a full editing suite; page breaks can differ from desktop Office, and formulas without stored results may appear blank.
- **Archives:** password-protected ZIP and 7z files are supported, but not every compression method or multi-part archive is supported. Other archive formats may need another app.
- **3D models:** models larger than 120 MB are not opened in the built-in viewer. Rendering also depends on WebGL support on the device.
- **Playlists:** playlists contain files on the current device or files selected through Android's picker; files on Drive and paired devices are not included.
- **Private vault:** vault content is not backed up to another device. Keep the recovery code safe; if Android invalidates the protected key and the recovery code is lost, the vault cannot be recovered. Viewing a vault file requires a temporary decrypted cache copy while the vault is unlocked. Vault files do not currently provide thumbnails, folder-to-folder image swiping, streaming, or Open with another app.
- **Storage analyzer:** Android does not allow an app to clear another app's private cache or data directly. Per-app cleanup opens that app's Android settings page.
- **Split APK packages:** `.apks`, `.xapk`, and `.apkm` packages are not installed by the system installer flow.

## Third-party components

Automated JVM tests, a debug build, and Android lint have been run successfully. The app has not yet been validated on a physical Android device; device-specific UI, hardware, permissions, accessibility, Google sign-in, and real Wi-Fi pairing flows still need hands-on testing.

The app uses open-source and platform components, including AndroidX, Material Components, Media3, LibVLC, Apache Commons Compress, XZ for Java, ZXing, three.js, Draco, and Plus Jakarta Sans. Their licences include Apache License 2.0, LGPL, MIT, 0BSD, and SIL Open Font License 1.1. Google Play services are subject to Google's terms. Full notices are available in the app under **Settings → About → Open-source licences** and in the project's bundled notices.
