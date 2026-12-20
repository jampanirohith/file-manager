# File Manager — Version 2.0

A dark, fast Android file manager and file viewer for local storage, removable drives, paired Android devices and multiple Google Drive accounts. Browse, search, copy, move, share, delete and preview files; save remote files and folders for offline use; and keep a private Common Storage folder synchronised between your own devices.

> **Version naming:** This README presents the consolidated project plan as **Version 2.0**, as requested. The supplied source documentation and build report identify the existing Android build as **3.6 (versionCode 18)**. Renaming this README does not change the APK's Gradle version metadata; update `app/build.gradle.kts` separately if the installed application's version must also become 2.0.
>
> **Verification status:** The reported build and JVM tests succeeded, but the author has not run the app on a physical phone, tablet or emulator. Treat device-dependent behaviour as awaiting hands-on verification. See [Testing and release checklist](#testing-and-release-checklist).

| Property | Value |
|---|---|
| Application name | File Manager |
| Application ID | `com.filemanager.app` |
| Plan / README version | 2.0 |
| Source build reported by supplied files | 3.6 (`versionCode` 18) |
| Minimum Android | Android 9 (API 28) |
| Compile / target SDK | API 37 |
| Language | Kotlin |
| UI | Android Views built programmatically; no Jetpack Compose or layout XML for the main UI |
| Typeface | Plus Jakarta Sans; SIL Open Font License 1.1 |

## Contents

- [Features](#features)
- [Design and navigation](#design-and-navigation)
- [Architecture](#architecture)
- [Build and run](#build-and-run)
- [Google Drive configuration](#google-drive-configuration)
- [Permissions](#permissions)
- [Privacy and security](#privacy-and-security)
- [Known limitations and exclusions](#known-limitations-and-exclusions)
- [Testing and release checklist](#testing-and-release-checklist)
- [Reported verification](#reported-verification)
- [Project structure](#project-structure)
- [Release history](#release-history)
- [Third-party software](#third-party-software)
- [Legal documents and licence](#legal-documents-and-licence)

## Features

### Home and storage overview

- Storage cards for Internal storage, SD card or USB volume, Common Storage, each paired device and each Google Drive account.
- Internal storage and the first removable volume occupy the first row when available. Additional storages appear below. Google Drive cards use the account's email address as the storage name, with “Google Drive” as the subtitle.
- Cards show storage status, total/free space and a usage indicator where the provider exposes that information.
- Six on-device categories: Images, Videos, Audio, Documents, Downloads and APKs. Category views show files on the current device, not remote-device or Drive files.
- Category structure is cached locally for fast repeat visits. A background refresh updates the visible list only when its contents have changed. Thumbnail caching and background warm-up reduce repeated loading.

### Browse and file operations

- Browse local storage, SD/USB volumes, Common Storage, paired devices and Google Drive.
- Folder breadcrumbs; list and grid layouts; folders-first ordering; sorting; hidden-file visibility; refresh; and search within the current location or across locations.
- Multi-select actions: Copy, Move, Share, Delete and More. Additional actions include Rename, Details, Open with, Save offline, Add to Common Storage and Show in folder where supported by the provider.
- Copy and Move can transfer between supported writable storage providers. Transfers run as queued background jobs and expose progress, Cancel and Retry where applicable.
- Recently deleted retains supported deleted items for 30 days. This is a convenience, not a backup guarantee; behaviour depends on the storage provider.
- Provider capabilities determine which operations are offered. Remote paired-device storage is read-only.

### Paired Android devices

- Pair two devices on the same Wi-Fi network using a QR code or a typed one-time code.
- Browse the storages exposed by the paired device and copy files from it. The remote provider is read-only: the protocol does not provide remote write or delete operations.
- Previously opened remote folder listings are saved on the local phone and can be revisited when the other device is unavailable.
- Remote file opening is performed away from the folder-listing path so a slow transfer should not freeze browsing. Non-streamed files display progress and support cancellation; image collections can be passed to the viewer so the user can swipe through pictures in the same folder.
- Sharing availability is controlled on the host device. Removing a paired device revokes its future access.
- The custom encrypted channel uses P-256 key agreement, HKDF-SHA-256 and AES-256-GCM; long-term ECDSA identity keys are held in Android Keystore. Pairing binds the peer identity to the one-time code and QR fingerprint.
- **Security qualification:** this is a purpose-built protocol, not TLS, and it has not received an independent security audit. See [Privacy and security](#privacy-and-security).

### Save offline

- Save selected files using **More → Save offline**, or save a folder using its top-right menu.
- Supported for paired-device and Google Drive content.
- Folder saving plans the directory tree, saves folder listings, checks available space and then downloads as a background job with progress, notification, Cancel and Retry support.
- Files are installed atomically from temporary `.part` files after a completed transfer.
- Saved files open without a connection to the source. Saved folders can be browsed from their root and are marked “Available offline”.
- Update offline copy fetches changed content; Remove offline copy frees local space. Settings → Saved offline lists saved items and their storage use.
- Offline copies are explicit and are not automatically evicted. Clear temporary files does not remove them. Removing the associated device or Drive account removes its offline copies.

### Common Storage

- A hidden folder shared between the user's own participating devices and available locally on each device.
- Uses version information, content hashes and atomic installation to coordinate updates.
- Conflicts retain both versions rather than silently discarding one. Conflict copies are named to identify their originating device.
- Deletions are represented by tombstones and retained in Recently deleted for 30 days where supported.
- Sync runs when devices are reachable, with an ongoing notification while the service is active and periodic background work. The exact availability of background execution is subject to Android lifecycle and power-management rules.
- Common Storage is stored under `<internal storage>/.UniversalFiles/CommonStorage` and requires all-files access.

### Google Drive

- Add multiple Google accounts. The Google account chooser is presented when adding an account; duplicate accounts are detected.
- Each account appears as its own storage card labelled with its email address.
- Browse, search, download, upload, rename, move, trash and view quota information.
- Google Docs, Sheets and Slides are exported to compatible Office formats when opened.
- Resumable uploads, paging, retry handling and offline listings are implemented in the Drive client.
- Save Drive files and folders offline using the offline workflow above.
- Real sign-in requires an OAuth Android client created by the project owner. See [Google Drive configuration](#google-drive-configuration).

### Built-in viewers

| Content | Viewer capabilities and notes |
|---|---|
| Images and SVG | Full-screen image viewer; starts fitted to the screen; pinch and double-tap zoom; neighbour preloading; finger-tracked horizontal paging; resistance at collection ends; drag down to close; rotation support. SVG input is bounded to 4 MB. |
| Video | LibVLC-based player; playback controls, seeking, speed, subtitles, audio track, aspect ratio, rotation, picture-in-picture and screen lock where supported. |
| Audio | Media3 background playback, queue, speed and sleep timer; artwork and controls arranged side by side in landscape. |
| PDF | Platform `PdfRenderer`-based viewer; fit-width layout, pinch zoom, search, text selection, links, outline/thumbnails and print where supported. |
| Office and OpenDocument | In-app layout-aware rendering in a restricted WebView. Supported modern formats include DOCX/DOCM/DOTX/DOTM, XLSX/XLSM/XLTX/XLTM, PPTX/PPTM/PPSX/PPSM/POTX/POTM, ODT/OTT/ODM, ODS/OTS, ODP/OTP. Rendering is an approximation, not a replacement for the original office application. |
| Text and developer files | Text, code, Markdown, JSON and CSV; searchable and syntax-aware, with a paged reader for very large files. |
| ZIP, 7z and CBZ | Archive browsing, previews, bounded/safe extraction and comic reading. CBZ supports continuous reading. |
| Other formats | File details, text fallback or hex viewer where appropriate; Open with another app remains available. |

The app accepts Android `VIEW`, `SEND` and `SEND_MULTIPLE` intents so files can be opened from or shared by other apps.

## Design and navigation

- Consistent dark appearance: true-black canvas, flat `#1A1A1A` cards and a green accent.
- Plus Jakarta Sans is bundled and used across screens, dialogs, menus and viewers, with a system-font fallback if it cannot load.
- No light theme or appearance switch is provided; this is a deliberate design choice.
- Text sizing is controlled to reduce layout changes when the system font is set to Large.
- On a phone in portrait, Home and Browse use a bottom navigation bar. On tablets and wide, landscape or short windows, navigation moves to a left-side rail.
- Home and Browse layouts respond to the available app window, not just the physical screen. Wider windows can use additional columns or a two-pane Home layout.
- Menus are positioned relative to their toolbar or action bar and should avoid covering controls or the system gesture area.

## Architecture

The application is Kotlin-based and separates UI, storage providers, device communication, synchronisation and viewer engines.

```text
FileManagerActivity (launcher: Home / Browse)
MainActivity (VIEW / SEND / SEND_MULTIPLE intent router)
        |
        +-- HomeScreen / BrowseScreen / Settings / Recently deleted / Pairing
        |
        +-- AppServices
              |
              +-- StorageRegistry
              |     +-- LocalStorageProvider
              |     +-- CommonStorageProvider
              |     +-- DriveProvider
              |     +-- RemoteDeviceProvider
              |
              +-- TransferManager / TransferService
              +-- ViewerOpenCoordinator
              +-- DeviceHub / pairing / trust / discovery / host
              +-- Common Storage engine and synchronisation
              +-- Google Drive REST client and account integration
              +-- Viewer engines (PDF / Office / image / text / archive / video / audio)
```

### Main code areas

| Area | Responsibility |
|---|---|
| `fm/` | Home, Browse, Settings, Recently deleted, pairing screens, dialogs and transfer UI |
| `storage/` | Storage providers, file operations, categories, category index, listing cache, transfer manager, offline store and trash |
| `device/` | Wire codec, cryptography, secure channel, pairing, trust, RPC and LAN transport |
| `hub/` | Device lifecycle, hosting, discovery integration, provider registration and synchronisation coordination |
| `commonstorage/` | Common Storage scan, merge, conflict handling, tombstones and sync planning |
| `drive/` | Google Drive REST API client, account handling and Drive provider |
| `pdf/`, `office/`, `md/`, `archive/`, `zip/`, `text/`, `html/`, `video/` | Viewer implementations and format-specific engines |
| `app/src/main/res/` | Resources, colours, strings, fonts, icons and notices |
| `app/src/test/` | JVM unit tests and generated fixtures |
| `tools/` | Fixture generators and icon source assets |

The browser uses provider capabilities rather than assuming every storage supports every operation. File identity and paths are provider-specific; viewers are not coupled to the origin storage provider.

### Deliberate implementation choices

- The main UI uses programmatic Android Views, not Compose.
- Room is not used. Small Common Storage and paired-device data stores are abstracted behind interfaces and have in-memory test implementations.
- The custom device channel is not mutual TLS. Its design and limitations are documented above; an independent security review remains outstanding.
- Nearby Connections, Bluetooth and Wi-Fi Direct transports were not implemented. The transport abstraction could support a future transport without replacing the application-level protocol.

## Build and run

### Requirements

- Android Studio (current stable release)
- JDK 17 or newer (the reported verification used JDK 21)
- Android SDK Platform 37
- Network access for the first dependency resolution and build

### Build commands

```bash
# Build the debug APK
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest

# Run Android lint
./gradlew :app:lintDebug

# Run the reported combined verification task
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug

# Print signing information for OAuth configuration
./gradlew :app:signingReport
```

Gradle and Android Gradle Plugin versions are pinned in `gradle/wrapper/gradle-wrapper.properties` and `gradle/libs.versions.toml`. The supplied README reports Gradle 9.6.0 and Android Gradle Plugin 9.4.1. Keep the Gradle wrapper executable (`chmod +x gradlew`). When archiving the source tree, use an archive format/tool that preserves Unix executable permissions.

The reported debug APK is approximately 190 MB because LibVLC includes native binaries for multiple CPU architectures. Consider ABI splits or an Android App Bundle for distribution, and verify release signing and shrinking separately.

## Google Drive configuration

Google Drive cannot be fully exercised until the app owner creates and registers an OAuth Android client. Do not commit client secrets or signing credentials to source control.

1. Create a project in [Google Cloud Console](https://console.cloud.google.com/).
2. Enable the **Google Drive API**.
3. Configure the OAuth consent screen as External (as applicable), and provide the app name, support email and developer contact.
4. Publish the completed Privacy Policy and Terms of Service at public URLs and add those URLs to the consent-screen configuration.
5. Add the scope `https://www.googleapis.com/auth/drive`. Add the relevant Google accounts as test users while testing.
6. Create an **Android OAuth client ID** using package name `com.filemanager.app` and the SHA-1 fingerprint for the key that signs the installed build.
7. Obtain the fingerprint using `./gradlew :app:signingReport` or copy the package name and SHA-1 shown in **Settings → About → Diagnostics** for the installed build.
8. Install the build and choose **Add storage → Google Drive**. Google may take a short time to recognise a newly created client.

If the package name or SHA-1 does not match, Google sign-in may return error code 10. A missing or unregistered OAuth client is explained in the app with the relevant error information.

The app uses the broad `drive` scope because a file manager must be able to list files it did not create. This is a restricted scope: distribution beyond configured test users may require Google verification and a security assessment. Review Google's current requirements before publishing. A narrower `drive.file` scope does not provide equivalent whole-drive file-manager access.

## Permissions

Permissions are requested for specific app functions. The all-files permission is explained to the user before the app opens the Android settings page; refusing it leaves limited functionality.

| Permission | Purpose |
|---|---|
| `MANAGE_EXTERNAL_STORAGE` | Core file-manager access to browse and manage files across shared storage, and support Common Storage. Google Play restricts this permission and requires an appropriate declaration. Without it, the app operates in limited mode. |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (API 33+) | Media categories in limited mode. |
| `READ_EXTERNAL_STORAGE` (Android 12L and earlier) | Legacy shared-storage/media access. |
| `WRITE_EXTERNAL_STORAGE` (Android 9 / API 28) | Legacy write access on supported older Android versions. |
| `ACCESS_LOCAL_NETWORK` (Android 17 / API 37+) | Communicate with the user's paired devices on the local network. |
| `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_NETWORK_STATE` | Local network discovery and connection-state / metered-network checks. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Keep the device-sharing service available when the user enables it. |
| `FOREGROUND_SERVICE_DATA_SYNC` | Support active file transfers and synchronisation. |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | Background audio playback. |
| `POST_NOTIFICATIONS` | Transfer progress and ongoing availability/synchronisation notifications. |
| `INTERNET` | Google Drive access and the HTML viewer's opt-in online resources feature. |

The app does not directly request camera, Bluetooth, location, contacts, microphone or battery-optimisation exemption permissions. QR scanning is provided by Google's code scanner in Play services; users can also type a pairing code. `ManifestPermissionsTest` checks the declared permission set against the reviewed list. Reassess the manifest and Google Play policy before each release.

## Privacy and security

The supplied Privacy Policy states that the app has no advertising, analytics, crash-reporting service or third-party trackers, and that the developer operates no server that receives user files. Network communication is limited to Google for Drive/sign-in, devices the user has paired, and web resources only when the user explicitly enables them for an HTML document.

- Local file names, metadata and contents are processed on the device. Files leave the device only through an action the user initiates, such as Share/Open with, Drive operations or transfer to a paired device.
- Google sign-in uses Google's own interface. The app does not receive or store the user's Google password. The email address, cached listings and explicitly saved/opened content may be retained locally to support Drive functionality.
- Paired-device listings and file transfers travel directly between the paired devices over the local network. The remote side is read-only.
- App-private thumbnails, previews, cached folder views, category indexes, temporary remote-file copies, settings, pairing records, account addresses, offline copies and local diagnostics are stored on the device. The supplied policy says temporary remote-file copies are cleaned up after approximately two weeks; offline copies remain until removed by the user or the associated account/device is removed.
- Recently deleted content is retained for up to 30 days where supported.
- Diagnostics are local, redact secrets and are shared only when the user chooses Copy or Share from Settings → About → Diagnostics.
- The Drive integration is subject to Google's API Services User Data Policy, including Limited Use requirements.

### Security limitations

- Device-to-device traffic uses P-256 key agreement, HKDF-SHA-256 and AES-256-GCM; the identity key is held in Android Keystore.
- The channel is custom-built, **not TLS**, and has **not been independently audited**. Unit tests cover protocol cases such as tampering, wrong keys, replayed/expired pairing codes, refused peers and read-only enforcement, but tests are not a substitute for a professional security assessment.
- Google network traffic uses HTTPS.
- No software can guarantee perfect security. Keep Android and Google Play services updated, secure the device and pair only devices you own or are authorised to access.

See `PRIVACY_POLICY.md` for the full policy and `TERMS_OF_SERVICE.md` for user responsibilities and disclaimers. Both files contain publication placeholders and must be completed before release.

## Known limitations and exclusions

- Paired-device operation is designed for devices on the same Wi-Fi network (including one phone's hotspot). Cross-network access, a desktop client, SMB/NAS and Bluetooth/Wi-Fi Direct/Nearby transport are not implemented.
- Paired devices are read-only. The app copies files from them; it does not modify or delete their source files.
- Remote video is not a fully seekable live stream in the documented implementation: remote content may be copied to a temporary local file before the viewer can play it.
- Android 11 and newer restrict access to `Android/data` and `Android/obb`; the app explains that these folders must be opened using the system Files app.
- A Storage Access Framework provider for general limited-mode folder browsing was not implemented. Limited mode supports media categories and files received from other apps.
- Older binary Office formats such as DOC, XLS and PPT are recognised but not rendered in-app. EPUB and archive formats other than ZIP, 7z and CBZ are not supported by the listed built-in archive viewers.
- Office rendering approximates the original application's layout and should not be treated as pixel-perfect or authoritative for complex documents.
- Common Storage requires all-files access and another reachable participating device to synchronise.
- Offline copies are user-initiated; they are not automatically created.
- Google Drive requires Google Play services and an OAuth client configured by the app owner. Broader public distribution may require Google verification and security assessment.
- `MANAGE_EXTERNAL_STORAGE` is restricted by Google Play. A Play release must meet the applicable policy and declaration requirements or ship without that permission and accept reduced functionality.
- There is no light theme.

## Testing and release checklist

The following checklist is intended to be completed on real hardware before relying on or publishing a build. Test a phone in portrait and landscape, a tablet in portrait and landscape, and a floating or split-screen window where available. Record failures with **Settings → About → Diagnostics**.

### Launch and visual system

- [ ] App opens to Home without closing; launcher name is File Manager and icon is the green folder.
- [ ] Plus Jakarta Sans appears throughout screens, menus and dialogs.
- [ ] Large system font does not cause unexpected scaling, clipping or overlap.

### Home and storage routing

- [ ] Internal storage and SD/USB appear in the expected first row; other storages are arranged below.
- [ ] Six category tiles appear in the expected grid and show files from this device only.
- [ ] Each Drive account card shows its own email address and Google Drive label.
- [ ] Landscape and floating-window resizing rearrange cards and categories without clipping, overlap or unexplained gaps.
- [ ] Selecting a storage card opens that exact storage; a removed volume reports that it is unavailable rather than opening another storage.
- [ ] Returning to a category shows its cached content immediately and refreshes correctly.

### Navigation and Browse

- [ ] Phone portrait uses the bottom Home/Browse bar; landscape, tablet and wide/short windows use the side rail.
- [ ] Navigation remains correctly positioned inside folders and storage views; system bars, cut-outs and gesture areas do not cover content.
- [ ] List, grid, album and video-grid layouts are readable and correctly sized.
- [ ] Long-press selection exposes Copy, Move, Share, Delete and More. The More menu is fully visible above the action bar and scrolls in short windows.
- [ ] Folder overflow menus open below the toolbar without covering toolbar actions.
- [ ] Copy and Move work across internal storage, removable storage, Common Storage, paired devices and Drive where the destination supports writing; progress, Cancel and Retry behave correctly.

### Paired devices

- [ ] Pair two physical devices using both QR and typed-code flows.
- [ ] Each device lists the other's permitted storages.
- [ ] A previously opened remote folder remains available as a saved view after sharing is disabled or the peer becomes unreachable.
- [ ] Opening a remote file does not freeze browsing; progress, Cancel and Back work during transfer.
- [ ] Remote images opened from a folder can be swiped through as a collection.

### Offline storage and Common Storage

- [ ] Save selected remote files and folders offline from both paired devices and Drive.
- [ ] Progress notifications, cancellation and retry work.
- [ ] With Wi-Fi and mobile data disabled, saved files open and saved folders browse from their root with an Available offline indication.
- [ ] Update offline copy fetches changed items; Remove offline copy frees space; Settings → Saved offline lists the saved items.
- [ ] Removing a paired device or Drive account removes its associated offline copies.
- [ ] Clearing temporary files or saved folder views does not delete offline copies.
- [ ] Common Storage synchronises between participating devices and handles conflicts, deletes and offline catch-up as intended.
- [ ] Ongoing “keeping your devices in sync” notification appears and can be stopped appropriately.

### Google Drive

- [ ] After OAuth configuration, add multiple Google accounts and confirm each card shows the correct email.
- [ ] Adding the same account twice produces a clear duplicate-account message.
- [ ] Browse, search, open/export a Google document, upload, rename, move and trash files.
- [ ] Missing or mismatched OAuth configuration gives a plain-language explanation and useful error code; obsolete Drive setup help is absent.

### Viewers

- [ ] Image opens fitted; paging follows the finger without a blank/fade frame; fast swipes, end resistance, pinch/double-tap zoom and drag-to-close work.
- [ ] When zoomed, horizontal gestures pan the image rather than changing pages.
- [ ] Rotation and floating-window resizing keep image content centred and banners within bounds.
- [ ] PDF, supported Office/OpenDocument, text, ZIP, 7z, CBZ, video and audio files open and render correctly.
- [ ] CBZ continuous mode recalculates after rotation.
- [ ] Audio artwork and playback controls sit side by side in landscape.
- [ ] Viewer overflow menus open below the toolbar without obscuring icons.

### Window sizes, accessibility and housekeeping

- [ ] Portrait, landscape, split-screen, floating-window resize and tablet layouts show no clipped, overlapping, stretched or misplaced elements.
- [ ] Settings, Recently deleted and pairing screens remain centred and readable at wide sizes.
- [ ] TalkBack, keyboard navigation and accessibility actions are checked.
- [ ] Settings → About → Open-source licences lists dependencies and the font licence.
- [ ] Clear temporary files does not delete offline copies; Clear saved folder views does not delete offline copies.

## Reported verification

The supplied final build report records the following command as successful:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

| Check | Reported result |
|---|---|
| JVM unit tests | 926 run, 0 failed, 2 skipped |
| Debug APK build | Successful |
| Android lint | 0 errors, 252 warnings |
| APK package | `com.filemanager.app` |
| APK label | File Manager |
| APK version | 3.6 (`versionCode` 18) |
| Reported environment | Gradle 9.6.0, AGP 9.4.1, JDK 21, Android SDK 37 |

The test suite includes local file-operation tests, protocol and loopback-socket tests, simulated multi-device Common Storage scenarios, Drive client tests against a fake server, manifest-permission checks and generated Office/archive fixtures.

**Not verified on real hardware:** app launch and visual appearance; touch gestures and animation feel; phone/tablet/floating/split-screen layouts; Android Keystore and mDNS behaviour; pairing and synchronisation between physical devices over Wi-Fi; real SD/USB volumes; real Google sign-in and Drive accounts; notifications and foreground-service behaviour; limited mode; TalkBack; release/R8 builds; and actual WebView, `PdfRenderer`, LibVLC and Media3 output. The device checklist above is therefore a required release gate, not a claim that these checks have passed.

## Project structure

```text
app/
  src/main/java/com/filemanager/app/
    fm/                 UI screens and dialogs
    storage/            storage providers and file operations
    device/             pairing, cryptography, protocol and LAN
    hub/                device hub and service coordination
    commonstorage/      synchronisation and conflict handling
    drive/              Google Drive integration
    pdf/ office/ md/    document and PDF viewers
    archive/ zip/       archive and comic viewers
    text/ html/         text and HTML viewers
    video/              video playback
  src/main/res/         icons, colours, strings, fonts and notices
  src/test/              JVM tests and fixtures
tools/                   fixture generators and icon sources
gradle/                  version catalog and wrapper configuration
README.md                consolidated project documentation
PRIVACY_POLICY.md        privacy policy (complete placeholders before publication)
TERMS_OF_SERVICE.md      terms (complete placeholders before publication)
```

The earlier source documentation also refers to `docs/IMPLEMENTATION_PLAN.md`, `docs/DEVICE_CHECKLIST.md`, `CHANGES.md` and `Change report.md`. Keep those files in the repository if maintaining the detailed engineering record; this README is the consolidated entry point.

## Release history

This README consolidates the supplied change log and implementation plan. The following is a summary of the progression; consult the historical change report for file-by-file details.

| Release / stage | Main changes recorded in the supplied history |
|---|---|
| 1.8 | Viewer reliability and UI pass: Back/close/task behaviour, Office format handling and failure messages, PDF controls, video/audio controls, shared viewer UI and safer input handling. |
| 1.9 | Unified glass-black visual system, fluid image zoom and improved Office fit/layout. |
| 2.0 | Office loading fix, PDF page-size handling, corrected menu placement, VLC-style video controls and improved photo viewer. |
| 3.0 | Transition from a file viewer to a full file manager: Home and Browse, storage providers, file operations, device pairing foundations, Common Storage, Drive integration and expanded viewers. |
| 3.1 | Fixed launch and Drive sign-in theme crashes; renamed user-facing app to File Manager; updated launcher/status icons and viewer surfaces. |
| 3.2 | Drive account identification and device initialisation fixes, improved Home/tablet width handling, and clear handling of Android/data and Android/obb restrictions. |
| 3.3 | Theme resource cleanup, pairing/sharing error handling, Drive setup error handling and Home layout refinements. |
| 3.4 | Storage browsing and cross-storage copying improvements, remote storage and saved-folder handling, previews/streaming refinements and flat-black menus. |
| 3.5 | Fixed device discovery/reachability issues, adopted package `com.filemanager.app`, improved on-device category screens, background sync and storage loading. |
| 3.6 | Final reported build: Plus Jakarta Sans, redesigned Home, window-aware navigation/layouts, category indexing and thumbnail performance, remote-open responsiveness, image paging, offline files/folders, multiple Drive accounts and final documentation. |

The change report records earlier viewer-only reliability work before the file-manager transition, including generated Office fixtures, archive support, PDF layout work, safer Back handling, bounded SVG reads, and permission-manifest tests. The supplied final verification figures apply to build 3.6, not automatically to future builds or this README's documentation edition.

## Third-party software

The supplied dependency inventory lists the following components and licences. Confirm exact resolved versions and notices against the current Gradle dependency graph before distribution.

| Component | Reported version / licence |
|---|---|
| AndroidX (AppCompat, Core-KTX, RecyclerView, DocumentFile, WorkManager) and Material Components | Apache-2.0 |
| AndroidX Media3 | 1.7.1; Apache-2.0 |
| LibVLC for Android (`libvlc-all`) | 3.7.6; LGPL-2.1-or-later |
| Apache Commons Compress and Commons IO / Lang / Codec | Commons Compress 1.28.0; Apache-2.0 |
| XZ for Java | 1.12; 0BSD / public domain |
| ZXing core | 3.5.4; Apache-2.0 |
| Google Play services Code Scanner / Auth | 16.1.0 / 22.0.0; Google APIs terms |
| Plus Jakarta Sans | SIL Open Font License 1.1 |
| Kotlin standard library | Apache-2.0 |

LibVLC is developed by VideoLAN. This app is not affiliated with or endorsed by VideoLAN. The supplied project places full notices in `app/src/main/res/raw/notices.txt` and exposes them in Settings → About → Open-source licences. Preserve applicable notices and LGPL compliance obligations when distributing builds.

## Legal documents and licence

- `PRIVACY_POLICY.md` describes local data handling, Google Drive data use, paired-device transfers, storage, diagnostics, security and user choices.
- `TERMS_OF_SERVICE.md` describes permitted use, user responsibilities, third-party services, availability, warranty disclaimers and liability limitations.
- Both supplied legal documents contain placeholders for the developer/company name, contact email, date, jurisdiction/courts and public policy URLs. **Complete and review every placeholder before publishing the app or submitting OAuth consent-screen links.** These drafts are not legal advice.
- The supplied repository documentation does not include a licence for the project's own code. Choose an appropriate licence and add a root-level `LICENSE` file before open-source distribution. Third-party components remain governed by their respective licences.

---

**Release readiness:** Do not describe the app as device-verified or production-ready until the physical-device checklist, real Google OAuth/Drive checks, real multi-device checks, policy review and release-build checks have been completed.
