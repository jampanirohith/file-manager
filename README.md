# File Manager

A dark, fast file manager and file viewer for Android. Browse this phone, an SD card, your other phones and tablets over Wi-Fi, and any number of Google Drive accounts from one place; keep what you need available offline; open almost any file without leaving the app.

> **Status:** version 3.6 (build 18). Built and unit-tested on a build server; **not yet run on a physical device by the author** (see [Verification](#verification)). Treat it as a release candidate until you have gone through [`docs/DEVICE_CHECKLIST.md`](docs/DEVICE_CHECKLIST.md).

| | |
|---|---|
| Application ID | `com.filemanager.app` |
| Version | 3.6 (`versionCode` 18) |
| Android | 9 (API 28) and newer; compiled and targeted against API 37 |
| Language / UI | Kotlin, classic Views built in code (no Compose, no layout XML) |
| Typeface | Plus Jakarta Sans (bundled, SIL Open Font License 1.1) |

## Contents

- [Features](#features)
- [Build](#build)
- [Google Drive set-up](#google-drive-set-up)
- [Permissions](#permissions)
- [Privacy and terms](#privacy-and-terms)
- [Project layout](#project-layout)
- [Verification](#verification)
- [Known limitations](#known-limitations)
- [Third-party software](#third-party-software)
- [Licence](#licence)

## Features

### Home

- **Storage cards.** The first row holds *Internal storage* and the *SD card / USB drive* (Internal storage fills the row when nothing is inserted). Below it, each of your other storages gets one card: Common Storage, every Google account (shown by its **email address**) and every paired phone or tablet, with free space and a usage bar.
- **Categories.** Images, Videos, Audio, Documents, Downloads and APKs, each showing the files of **this device** only. Images opens albums, Videos a grid with durations, Audio rows with album artwork, Documents has *All / DOC / XLS / PPT / PDF / TXT* tabs with size headings.
- **Instant.** The structure of every category is kept on the phone and shown at once; the real list is read again in the background and replaces it only if something changed. Thumbnails are cached on disk and decoded newest-first.
- **Adapts to the window.** One column on a phone; two columns of cards on a larger window; a two-pane layout on a wide tablet window. Layout follows the *window* (not the screen), so split-screen and floating windows rearrange themselves.

### Browse

- Storage list, breadcrumb, list and grid views, folders first, every sort, hidden files, search (this folder or everywhere), multi-select with Copy, Move, Share, Delete and *More* (Rename, Details, Open with, Save offline, Add to Common Storage, Show in folder).
- **Copy and Move between any two storages**, including other devices and Drive, as queued background jobs with progress, Cancel and Retry.
- **Recently deleted** keeps deleted files for 30 days.
- **Tabs.** A bottom bar on a phone in portrait; a **side rail** on tablets and in any wide or short window (landscape, floating). The open tab sits in a soft pill.

### Other phones and tablets

Pair with a QR code (or by typing the code) on the same Wi-Fi, then browse every storage of the other device and copy files out. Read-only: nothing here can change the other device.

- Folders you have opened are **saved on this phone** and can be browsed again when the other device is out of reach.
- Opening a file never blocks the app: pictures and videos start streaming straight away, other files download with a progress bar and Cancel, on their own threads.
- Opening a picture inside a folder lets you **swipe to the other pictures** in that folder, also on another device.
- The channel is encrypted and mutually authenticated with a purpose-built protocol ([details](docs/IMPLEMENTATION_PLAN.md)); it is **not TLS and has not been independently reviewed**.

### Save offline

Three-dot menu on a selection (*More → Save offline*) or on a folder (top-right menu → *Save this folder offline*), for **other devices and Google Drive**. Saved files and folders open and browse with no connection to that device and no internet. *Save again* fetches only what changed; *Remove offline copy* frees the space; *Settings → Saved offline* lists everything and what it uses. Copies stay until you remove them.

### Common Storage

One hidden folder copied between your own devices and available offline on each. Conflicts keep both versions; deletes keep a copy for 30 days on every device. Syncs while devices are reachable (keeps a notification on screen, which is how Android allows it) and every 15 minutes in the background.

### Google Drive (several accounts)

Add as many Google accounts as you like: *Add storage → Google Drive* shows Google's account chooser each time, so the second and third account can be added. Each account appears with its own address. Browse, search, download, upload, rename, move, trash, quota, Google Docs/Sheets/Slides exported to Office files when opened, and *Save offline*. Sign-in is Google's own screen; the app never sees a password and stores no token. See [Google Drive set-up](#google-drive-set-up).

### Viewers

| Type | Viewer |
|---|---|
| Images, SVG | Full-screen, always starts whole; pinch / double-tap zoom with detail decoded on demand; the next picture slides in beside your finger (neighbours are decoded ahead); drag down to close; rotate |
| Video | LibVLC; full-screen, VLC-style gestures and controls, speed, subtitles, audio track, aspect, picture-in-picture |
| Audio | Media3 background playback, queue, sleep timer; artwork and controls sit side by side in landscape |
| PDF | Own renderer on the platform `PdfRenderer`: first page at once, fit-width, smooth pinch 0.5×–8×, search, selection, links, print |
| Office (DOCX, XLSX, PPTX, ODF …) | In-app layout-aware rendering in a locked-down WebView (no JavaScript, no network) |
| Text, code, Markdown, JSON, CSV | Searchable, syntax-highlighted; very large files in a paged reader |
| ZIP, 7z, CBZ | Browse, preview, safe extraction with size/path limits; comic reader |
| Anything else | File information, text fallback or hex viewer; *Open with another app* always available |

The app also accepts `VIEW`, `SEND` and `SEND_MULTIPLE`, so it opens files from other apps (*Open with*, *Share*).

### Design

One constant look: true black canvas, flat `#1A1A1A` cards, one green accent, Plus Jakarta Sans throughout, no light theme and no appearance setting. Text size is capped so the layout stays the same with a large system font. Menus open next to what you pressed and never over a bar or the gesture area.

## Build

Requirements: **Android Studio** (current stable), **JDK 17 or newer**, Android SDK Platform 37. Network access is needed for the first build.

```bash
./gradlew :app:assembleDebug        # build the debug APK
./gradlew :app:testDebugUnitTest    # JVM unit tests
./gradlew :app:lintDebug            # Android lint
```

Versions are pinned in `gradle/libs.versions.toml` (Android Gradle Plugin 9.4.1) and `gradle/wrapper/gradle-wrapper.properties` (Gradle 9.6.0). `gradlew` must keep its executable bit (`chmod +x gradlew`) – use `zip` or `tar`, not a tool that drops Unix modes, when you archive the project. The debug APK is large (about 190 MB) because LibVLC ships every CPU architecture; use ABI splits or an app bundle for release.

## Google Drive set-up

Drive needs an OAuth client that **only you, the person building the app, can create**. Nothing goes in the source code.

1. In [Google Cloud Console](https://console.cloud.google.com/) create a project and enable the **Google Drive API**.
2. **APIs & Services → OAuth consent screen:** choose *External*, fill in the app name, support email and developer contact. Add the links to your published [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) and [`TERMS_OF_SERVICE.md`](TERMS_OF_SERVICE.md) (publish them at public URLs, for example with GitHub Pages) after you have filled in their placeholders. Add the scope `https://www.googleapis.com/auth/drive` and, while testing, add your Google accounts as **test users**.
3. **Credentials → Create credentials → OAuth client ID → Android:** package name `com.filemanager.app` and the **SHA-1 of the key that signs your build** (`./gradlew :app:signingReport`; debug builds use the debug key). *Settings → About → Diagnostics* in the app lists the package name and SHA-1 of the installed build, ready to copy.
4. Install the app and use *Add storage → Google Drive*. Google can take a few minutes to notice a new client.

If the client is missing, adding an account says so in plain words; Google's error code 10 means the package name or SHA-1 does not match the build. The `drive` scope is a **restricted scope**: for anyone beyond your test users Google requires app verification and a security assessment, and a published app must use the policies above. A narrower scope (`drive.file`) would not let a file manager see files it did not create, so it is not used.

## Permissions

| Permission | Why |
|---|---|
| `MANAGE_EXTERNAL_STORAGE` ("All files access") | The core of a file manager: browse, copy, move, rename and delete in any folder; where Common Storage keeps its hidden copy. Asked on a Settings page after an explanation, never by surprise. **Google Play restricts it** and asks for a declaration. Without it the app works in a limited mode (media categories and files other apps send). |
| `READ_MEDIA_IMAGES` / `VIDEO` / `AUDIO` (API 33+), `READ_EXTERNAL_STORAGE` (≤ 32), `WRITE_EXTERNAL_STORAGE` (≤ 28) | Limited mode and Android 9 |
| `ACCESS_LOCAL_NETWORK` | Android 17+: talking to your own devices on the Wi-Fi |
| `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_NETWORK_STATE` | Finding paired devices; whether the connection is metered |
| `FOREGROUND_SERVICE` + `_CONNECTED_DEVICE`, `_DATA_SYNC`, `_MEDIA_PLAYBACK`; `POST_NOTIFICATIONS` | Being reachable and syncing, transfers and saving offline that keep going with the screen off, background music |
| `INTERNET` | Google Drive; the HTML viewer's opt-in *Allow online resources* (off by default) |

Never requested: camera (the pairing QR code is read by Google's code scanner in Play services), Bluetooth, location, contacts, microphone, battery-optimisation exemption. `ManifestPermissionsTest` fails when a permission is added without updating the reviewed list.

## Privacy and terms

- [`PRIVACY_POLICY.md`](PRIVACY_POLICY.md) – what is stored where, what leaves the phone (only to Google Drive and to devices you paired), and the Google API Services *Limited Use* statement.
- [`TERMS_OF_SERVICE.md`](TERMS_OF_SERVICE.md) – the terms for using the app.

Both contain clearly marked placeholders (`[ … ]`) for the developer's name, contact address, jurisdiction and public URLs. **Fill them in before you publish them or give the links to Google.** They are drafts for a small independent app and are not legal advice.

## Project layout

| Path | Contents |
|---|---|
| `app/src/main/java/com/filemanager/app/fm/` | The screens: Home, Browse, Settings, Recently deleted, pairing, dialogs, transfers UI (built in code) |
| `…/storage/` | File-manager core with no UI: storage providers, sorting, categories and the saved category index, copy/move/delete (`TransferManager`), `OfflineStore`, trash, listing cache |
| `…/device/`, `…/hub/` | Pairing, the secure channel, the request/reply protocol, the LAN client and host, discovery, services |
| `…/commonstorage/` | Common Storage model, merge engine, sync |
| `…/drive/` | Google Drive REST client and provider |
| `…/pdf/`, `…/office/`, `…/md/`, `…/archive/`, `…/zip/`, `…/text/`, `…/html/`, `…/video/` | Viewer engines |
| `app/src/main/res/` | Colours, strings, fonts (`res/font`), icons, in-app notices |
| `app/src/test/` | JVM unit tests (including generated Office, 7z and Drive fixtures) |
| `docs/IMPLEMENTATION_PLAN.md` | Design decisions, what was built and what was left out |
| `docs/DEVICE_CHECKLIST.md` | What to check by hand on a real device before releasing |
| `CHANGES.md`, `Change report.md` | History of every version and the latest report |
| `tools/` | Fixture generators and the icon sources |

## Verification

This describes only what was actually run for the source in this repository.

**Run** (Gradle 9.6.0, AGP 9.4.1, JDK 21, Android SDK 37): `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` – **926 JVM unit tests ran, 0 failed, 2 skipped; lint 0 errors, 252 warnings**; the built APK's manifest reports package `com.filemanager.app`, label *File Manager*, version 3.6 (18).

**Not run:** the app has not been started on a phone, tablet or emulator by the author (none was available). Every screen, animation, layout (side rail, two-pane Home, landscape, floating and split-screen windows), the image pager, menus and fonts are checked by compiling, unit tests and reading the code – **not by looking at them**. Also unverified: a real Google sign-in and Drive account, two real devices pairing and syncing, SD card and USB volumes, limited mode, the foreground notifications, TalkBack, a release build with R8, and the real WebView, `PdfRenderer`, LibVLC and Media3 output.

Please run [`docs/DEVICE_CHECKLIST.md`](docs/DEVICE_CHECKLIST.md) and open an issue for anything that looks or behaves wrongly.

## Known limitations

- Devices work on the **same Wi-Fi** (one phone's hotspot works); there is no cross-network access, Bluetooth transport, SMB/NAS or desktop client. Paired devices are read-only.
- The secure channel is **not TLS and not independently reviewed.** The identity key lives in the Android Keystore; clearing app data or moving to a new phone means pairing again.
- Common Storage needs all-files access and another reachable device to sync with.
- Offline copies are explicit (*Save offline*), never automatic. Drive needs Google Play services and your own OAuth client; verification is required for anyone beyond test users.
- `Android/data` and `Android/obb` can only be opened by the system's own Files app (Android 11+); Browse explains this.
- Older binary Office formats (DOC, XLS, PPT), EPUB and archives other than ZIP / CBZ / 7z are not rendered in-app. Office layout is an approximation of the original application.
- Google Play restricts `MANAGE_EXTERNAL_STORAGE`; a Play release needs the all-files-access declaration (or a limited-mode-only build).
- There is no light theme; that was a deliberate product decision.

## Third-party software

| Library | Licence |
|---|---|
| AndroidX (AppCompat, Core-KTX, RecyclerView, DocumentFile, WorkManager), Material Components | Apache-2.0 |
| AndroidX Media3 1.7.1 | Apache-2.0 |
| LibVLC for Android (`libvlc-all` 3.7.6) | LGPL-2.1-or-later – loaded as separate native libraries; keep it replaceable |
| Apache Commons Compress 1.28.0 (+ Commons IO, Lang, Codec) | Apache-2.0 |
| XZ for Java 1.12 | 0BSD / public domain |
| ZXing core 3.5.4 | Apache-2.0 |
| Google Play services (Code Scanner 16.1.0, Auth 22.0.0) | Google APIs terms |
| Plus Jakarta Sans (font) | SIL Open Font License 1.1 |
| Kotlin standard library | Apache-2.0 |

LibVLC is developed by VideoLAN; this app is not affiliated with or endorsed by VideoLAN. The full text of the notices is in `app/src/main/res/raw/notices.txt` and is shown inside the app.

## Licence

**[PLACEHOLDER – choose a licence for this project's own code and add a `LICENSE` file; none is included in this repository.]**
