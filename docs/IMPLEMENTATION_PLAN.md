# File Manager — implementation plan and what was built (build 3.3)

This file started as the plan I worked from to turn the v2.0 viewer into the file manager described in `UNIVERSAL_FILES_MASTER_PROJECT_PLAN.md`.
It now records what was built, the choices made where the master plan left a question open, the permissions each feature needs, the theme,
and, for every part, how it was checked and what could not be. Where the build differs from the master plan, it says so.

## 1. Coverage of the master plan

| Master plan area | State in 3.0 | Notes |
|---|---|---|
| Launchable app: Home + Browse, Open-with / Share receiver unchanged | **Built** | `FileManagerActivity` is the launcher; `MainActivity` stays the exported VIEW / SEND / SEND_MULTIPLE router. No Recent, no Favourites (as decided). |
| Home: storage cards, 8 categories, Recently deleted | **Built** | Cards: Internal storage, SD / USB (when mounted), Common Storage, Google Drive, each paired device, Add device. |
| Browse: breadcrumb, list + grid, folders first, sort, hidden files, multi-select (Copy, Move, Share, Delete, More: Rename, Details, Open with, Add to Common Storage, Keep offline), search in the current place or everywhere, refresh, empty / loading / denied / offline states | **Built** | Copy / Move work across any two writable locations. Transfers run in a foreground service with a Cancel action. |
| Local storage provider, all-files access flow with explanation, limited mode | **Built** | All-files is asked on a Settings page after an explanation. Declining leaves photos / videos / audio (categories) and everything other apps send. A Storage-Access-Framework provider for "limited mode" folders was **not** built. |
| SD card / USB | **Built (untested on hardware)** | Volumes are read from `StorageManager`; each is a local location with its own recycle bin. |
| Recycle bin (30 days) | **Built** | One `TrashStore` per volume; Common Storage deletions use it too. |
| Common Storage | **Built; protocol tested by simulation, not on real phones** | Version vectors, tombstones, hash-verified atomic installs, conflict copies, rename without re-sending, low-space pause, three-phone convergence — see section 6. |
| Paired devices: QR + typed code, trusted identity, remote browsing, copy out, search | **Built; tested over loopback, not on real phones** | Same Wi-Fi (or one phone's hotspot). Remote devices are **read-only**: the protocol has no write message. |
| Nearby Connections / Bluetooth / Wi-Fi Direct transport | **Not built** | Needs the Nearby library, several permissions, and two physical phones to get right. The protocol is transport-neutral, so it can be added behind the existing `Duplex` interface. |
| Different-network access | **Excluded**, as decided | |
| Remote video streaming with seeking | **Partly** | Remote files are read in ranges, but opening a remote file in a viewer first copies it to a temporary file (`OpenCache`), so a large remote video must finish copying before it plays. A seekable proxy file descriptor was designed and not built (it can only be checked on a phone). |
| Google Drive: accounts, browse, search, quota, Workspace export, upload (resumable), rename, move, trash, keep offline | **Built; tested against a fake Drive server** | Real sign-in needs an OAuth client the app's owner creates (see README). Not testable here. |
| Viewer fixes (PDF, Office, image, video, text) | **Done in 1.7–2.0, kept** | One more change in 3.0: the Office "Reading / Page layout" menu row is gone (the layout is chosen automatically from the screen width), and the image viewer's bottom pill is just Share and File information. |
| Theme | **Changed to match your reference** | See section 5. In 3.1 the viewers' last grey surfaces (PDF backdrop, code gutter, bar / stage fallbacks) became true black too. |
| App name and icon | **Done in 3.1** | The app is "File Manager" everywhere the user sees a name; the package id and the wire / discovery identifiers are unchanged on purpose (section 7). New folder icon (section 7). |

## 2. Decisions taken for the master plan's open questions

The master plan proposed a default for each open item; I adopted them so the build is complete. Each is a setting or one constant.

| Open item | Decision in 3.0 |
|---|---|
| Access across different networks | **Not in this build.** Same Wi-Fi only. |
| A new device joins Common Storage | Asked once after pairing, **on by default** (answer applies to that device only; changeable in Settings). |
| Deleting from Common Storage | Deleted everywhere, **kept 30 days in each device's Recently deleted**. A tombstone is kept 30 days. |
| Where Common Storage lives | `<internal storage>/.UniversalFiles/CommonStorage` (hidden, survives clearing the app's data). Needs all-files access. |
| Mobile data | Phone-to-phone sync only works on a shared Wi-Fi anyway. The Settings switch applies to **Google Drive** transfers and is **off by default**. |
| Removed device | It keeps its own copy and stops syncing. "Remove Common Storage from this phone" deletes the local copy on purpose, without telling anyone else. |
| Drive accounts | Several; one Home card each. |
| Conflicts | Both versions kept; the loser becomes `Name (conflict from Device).ext`, with a name derived from the content so both phones make the same copy. An edit beats a delete. |
| Search scope | The place you are in; Settings can widen it to every location. |
| Background availability | A device is reachable while File Manager is open, or while **Make this device available** is on (an ongoing notification with Turn off). Nothing starts after a restart until the app is opened. A half-hourly background job syncs Common Storage with whichever paired devices are reachable at that moment (Wi-Fi only). |

## 3. Architecture

```
FileManagerActivity (launcher: Home | Browse)        MainActivity (Open-with / Share router, unchanged)
   │  HomeScreen · BrowseScreen · SettingsActivity · TrashActivity · PairActivity · DriveSignInActivity
   │
 AppServices ── StorageRegistry ── LocalStorageProvider │ CommonStorageProvider │ DriveProvider │ RemoteDeviceProvider
   │                  │
   │           TransferManager + TransferService      ViewerOpenCoordinator ──► existing viewers
   │
 hub/DeviceHub      pairing, trust, hosting on demand, link state, Common Storage sync, provider registration (no Android types)
 hub/ (Android)     KeystoreSigner · NsdDirectory (mDNS) · HostService · SyncWorker · GoogleDrive (auth + accounts) · FilePinStore
 device/            Wire codec · Crypto · SecureChannel · Pairing · Trust · Rpc (host + client) · Lan · RemoteDeviceProvider
 commonstorage/     CommonEngine (scan, install, conflicts, tombstones) · CsSync (planner, handler, sync) · stores
 drive/             Json · DriveApi (REST v3, retries, resumable upload) · DriveProvider (cache, export, keep offline)
```

Kept from the plan: a path is never a universal identity outside the local provider; the browser is capability-driven (an action shows only
if the provider says it works); viewers never learn where a file came from.

**Deviations, on purpose**
- **No Room.** The Kotlin toolchain here is AGP 9's built-in Kotlin with no annotation-processing plugin. The Common Storage table and the paired-device list are small text files behind interfaces, with in-memory versions for tests. Room can replace them later without touching callers.
- **The secure channel is a purpose-built protocol, not TLS.** Each connection: fresh P-256 keys, ECDH, HKDF-SHA-256, then AES-256-GCM with a counter nonce per direction. Inside the encrypted stream the responder, then the initiator, proves its long-term ECDSA identity key (kept in the Android Keystore) over the handshake transcript. A paired device is a public key; the device id is the SHA-256 of it. Pairing adds a one-time code (HMAC over the handshake and both keys) and the QR code carries the host's fingerprint, so the scanner knows it reached the phone in front of it. Chosen because Android has no simple way to do mutual TLS between two phones that have no certificate authority and no names. It has unit tests (tampering at many offsets, wrong key, replay of a code, refused device) but **has not had an outside security review**.
- **No Nearby transport** (section 1).
- **No `WebView` or LibVLC changes.** LibVLC stays the video engine.

## 4. Permissions (what, when, why)

| Permission | Asked when | Reason |
|---|---|---|
| `MANAGE_EXTERNAL_STORAGE` | after an explanation on first launch (or from Settings), user goes to the system page | core file-manager access. Google Play needs a declaration for it; a store build that cannot make one should drop it and use the limited mode. It never opens other apps' private folders. |
| `READ_MEDIA_IMAGES / VIDEO / AUDIO` (API 33+), `READ_EXTERNAL_STORAGE` (≤ 32), `WRITE_EXTERNAL_STORAGE` (≤ 28) | only if the user chooses "Photos, videos & audio only", or on Android 9 | categories without all-files |
| `ACCESS_LOCAL_NETWORK` | Android 17+ runtime permission: asked, with an explanation, the first time a paired-device feature is used | the app talks to your own devices on the Wi-Fi and listens for them (target SDK 37). Older Android has no such permission. |
| `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_NETWORK_STATE` | install-time (normal) | mDNS discovery of paired devices; is the connection metered |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | with "Make this device available" | Android requires the type permission plus one prerequisite (`CHANGE_WIFI_MULTICAST_STATE`) |
| `FOREGROUND_SERVICE_DATA_SYNC` | a copy / move / delete in progress | `dataSync` type |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS` | music; the notifications above (asked when "Make this device available" is turned on) | |
| `INTERNET` | Google Drive; the HTML viewer's opt-in "Allow online resources" | |
| `CAMERA` | **not requested**: the QR code is read by Google's code scanner (Play services), which has its own camera access. Typing the code works without it. | |
| Bluetooth, location, `NEARBY_WIFI_DEVICES`, `WRITE_SETTINGS`, battery-optimisation exemption, contacts, microphone | **never** (plan section 18) | `ManifestPermissionsTest` fails if any is added |

The merged manifest also gets `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED` from WorkManager (to keep the half-hourly sync job after a restart). The app has no boot receiver of its own and starts nothing at boot.

## 5. Theme

Your reference ("My Files") decided it: **true black `#000000`, cards in `#1A1A1A` glass, thin green capacity bars, one green accent `#0DDC96`, light grey text on black, coloured category tiles (Photos `#307FF5`, Videos `#6153E6`, Audio `#EB8226`, Documents `#01A1FF`, APKs `#49BC55`, Archives `#9B7A5B`), bottom bar `#1F1F1F`.** The viewers use the same palette, so opening a file does not change the colours. The old violet accent is gone everywhere. All colours come from `res/values/colors.xml` / `category_colors.xml` through `UvPalette`; `ThemeContrastTest` checks that text and icons stay readable on every surface.

In 3.1 the viewers were checked surface by surface against this palette: `uv_surface`, `uv_pdf_backdrop`, `uv_code_gutter` and the fallback palette are `#000000`; the PDF view's default backdrop, indicator and scroll handle now use black / `#1A1A1A` / green instead of the old violet; Markdown code blocks use the `#1A1A1A` card colour so they stay visible on black; the Office renderer's dark theme was already black; paper-coloured pages (PDF pages, Office pages) keep the document's own colours on purpose.

One deliberate difference from the reference: the breadcrumb ("All files ▸ Download") uses the green accent instead of the reference's blue, so the app keeps one accent.

## 6. How each part was verified

| Part | Verified by | Not verified here |
|---|---|---|
| Local provider, file operations, sort / filter, paths, conflicts, capacity maths, categories, access policy | JVM unit tests on real temp folders | real volumes, SD / USB, MediaStore |
| Wire codec, secure channel, pairing, host / client protocol | JVM tests over real loopback sockets: tampering at nine offsets, wrong key, refused device, code reuse / expiry / wrong code / wrong host, path traversal, read-only, concurrent reads, host gone | Android Keystore, mDNS, two real phones |
| `DeviceHub` | 15 tests: hosting only when needed, pairing by QR and typed code, wrong / expired / reused code, browsing only while the other phone is available, removal ends access, rename, Common Storage sync through the hub, a device that declined, a phone that went away, two syncs at once | Android lifecycle |
| Common Storage engine and sync | 30 tests (23 scripted multi-phone scenarios over loopback sockets, 7 engine tests): offline catch-up, edits both sides, conflicts, delete with bin, edit beats delete, rename without re-sending, low space, three phones converge, crash safety | real replication over Wi-Fi, large datasets |
| Google Drive client and provider | 24 tests against an in-process fake Drive server: paging, ranges, export names, resumable upload with a lost answer, quota full, 429 / 5xx retry, expired token, offline listing, keep offline | Google sign-in, real accounts, OAuth verification |
| Manifest | `ManifestPermissionsTest`: exact permission list, none of the banned ones, one launcher, private services, exported list | |
| UI | compiled; arithmetic where layout is arithmetic (contrast, sizes) | **how any screen looks or feels** (no device or emulator in the build environment), TalkBack, rotation |

Two real bugs were found by the tests while building this: renaming and trashing a Drive file used an HTTP method Android's `HttpURLConnection` cannot send (now sent as a POST with the override header), and a zero-byte upload could loop forever. Lint also caught two calls that do not exist before Android 13 / 11 (both fixed).

Everything that needs a phone is in the README checklist.

## 7. Build 3.1: launch crash, rename, icons

**The launch crash (a mistake in 3.0).** 3.0 was never run on a phone. `FileManagerActivity.onCreate` built the Browse screen before it built the bottom bar; the Browse screen's first render asked the activity to show or hide that bar (`setNavVisible`), and the bar was still an uninitialised `lateinit` property, so the app died at launch (`UninitializedPropertyAccessException: lateinit property nav has not been initialized`, from the user's logcat). The bar is now built first and `applyNav()` ignores calls that arrive earlier.

**Found by a wider audit, same release**
- `DriveSignInActivity` is an `AppCompatActivity` but was declared with a platform translucent theme; AppCompat throws on start with such a theme, so *Add Google account* would have crashed. It now uses the AppCompat-based `Theme.UniversalViewer.Launch` (translucent).
- A background thread that throws kills an Android process. Every executor the file manager creates (browse, thumbnails, trash, settings, home, transfers, sync timer, hub, cleanup) now uses `SafeThreads.factory`, which logs the exception instead of dying; the LAN and host loops use `Daemons`. Delete, details, paste, search, the Home counts and the foreground-service start gained broader catches, so one unexpected error becomes a message or an empty result, not a crash.

**Tests added (`LaunchSafetyTest`, 5 tests).** They are source and manifest checks, because Robolectric cannot be downloaded in the build environment (so an Activity cannot be started on the JVM): the bottom bar is assigned before Home / Browse are built; `BrowseScreen` / `HomeScreen` declare no property after their `init` block; every `AppCompatActivity` in the manifest has an AppCompat / Material theme (checked by following `themes.xml` parents; also checked to fail with the old Drive theme); `app_name` is "File Manager" and no source string still says "Universal Files".

**Rename.** The launcher label, notification text and channels, dialogs, Settings → About, pairing texts and in-app notices say "File Manager". Not renamed on purpose: the application id `com.example.universalviewer` (changing it makes Android treat the app as a different app, loses installed data and breaks the Google OAuth client registered for this package), the mDNS service type `_universalfiles._tcp.`, protocol labels, and the hidden folder `.UniversalFiles/CommonStorage` (existing Common Storage copies would be orphaned). The Home heading stays "My Files" as in the reference.

**Icons.** An adaptive launcher icon: a green folder (tab, a paper sheet, a lighter front lip) on a black background, plus a single-colour monochrome layer for Android 13+ themed icons, a 24 dp status-bar glyph (`ic_stat_files`, used by the copy / move / delete notification; the "available" notification keeps its devices glyph), legacy PNGs for every density in square and round shapes (Android 8 and older), and a 512 px store icon with the SVG source in `tools/icon/`. The vector paths were rendered to pictures in a browser at launcher, small, and monochrome sizes and looked at; how a launcher masks and themes them was not seen on a phone.

## 8. Build 3.2: Drive and devices, Home, Android folder

**Why Drive and devices failed on the first real tablet (found by reading the code; no crash was in the log).** (1) `DriveSignIn` took the account's address from Google's authorization result, which by Google's documentation holds no account information, so every sign-in ended with "Google did not say which account was chosen". The address is now read with Drive's `about` call and the access token Google returned (`GoogleDrive.kt`, `DriveSignIn.identify`). (2) Adding a Drive account, restoring saved accounts, the pairing code and the device list all ran through `AppServices.ensureHub()` inside `inBackground { }`, which swallowed every exception: if opening the identity key or starting the hub failed, nothing happened and nothing was said. Drive is now restored in `AppServices`' own `init` and added directly; `inBackground` records the exception in `Diag`; pairing shows the error.

**Diagnostics.** `hub/Diag` is an in-memory notebook (250 lines, no file names or contents, class and message of an error only). `fm/DiagReport` adds Android / device / screen, the network (Wi-Fi or mobile, validated, metered), Wi-Fi addresses, Play services state, the local-network permission, the package name and SHA-1 of the signing key, Drive account count, paired devices and their link state. Settings → About → Diagnostics shows it with Copy and Share. Failures of NSD (error codes), the host socket, pairing (every address tried and the short reason) and Drive (Play services status code) are written to it.

**Drive set-up help.** `fm/DriveHelp` computes the SHA-1 of the install's signing certificate (`PackageManager.GET_SIGNING_CERTIFICATES`) and prints it with the package name and the Google Cloud steps. Google status 10 now says "Drive isn't set up for this build" and offers that dialog.

**Home.** `HomeScreen` builds the first row from `HomeStorageLayout.topRow` (device, first removable volume or nothing), everything else from `below` + `ExtraCards` two to a row, then one "Add storage" button (`AddStorageDialog`). `ExtraCards` no longer has "Add" cards. Capacity numbers are one auto-sizing text, so the same card fits 150 dp and 340 dp.

**Tablets.** `WidthCap` adds equal side padding when the window is wider than 720 dp (Home, Settings, pairing page; Browse list and grid and Recently deleted pad their lists the same way). The bottom bar and Browse's header row are still full width.

**Android/data and Android/obb.** `storage/AndroidFolderRule` recognises them on Android 11+ (except the app's own folder); Browse shows an explanation with *Open in system Files* (`SystemFolders`, an `ACTION_VIEW` of the `com.android.externalstorage.documents` document) instead of a list. The earlier "Allow access to your files" message is only shown when access really is missing. Not built, with reasons: a Storage Access Framework grant (works only on Android 11–12, and needs a SAF-based provider), Shizuku (new dependency from Maven Central, which is rate-limiting this build environment; needs a separate app the user starts over wireless debugging; cannot be tried without a phone) and root.

## 9. Build 3.3: leftovers, sharing, Drive code 8, Home grid

- **Leftover resources.** The always-night app resolves `res/values-night` first. The original project had `values-night/colors.xml` (accent `#BB86FC`) and `themes.xml`; later zips removed them, but a zip unpacked over an old folder cannot delete. The measured accent in the user's screenshot, `#BB86FC` on `#1F0A3D`, matches that file exactly. `app/build.gradle.kts` now has `removeObsoleteFiles` (before `preBuild`, `merge*Resources` and `lintAnalyze*`), deleting `values-night/colors.xml`, `values-night/themes.xml` and `ViewerDock.kt` and printing each removal. `UvTheme.looksStale` compares the resolved accent, on-accent, surface and raised surface with the shipped palette; it is logged at start and shown in Diagnostics. `FmDialogs.tint` colours dialog buttons from the palette.
- **Sharing.** A session is accepted when `available` or Common Storage is shared; only `available` adds `FileRequestHandler`. Without it the host now installs `SharingOffHandler` (answers PING, answers every file request with DENIED `not-sharing`). `RemoteDeviceProvider.rpc` passes errors through `RemoteErrors.explain`, which also treats an older host's UNSUPPORTED "Unknown request" the same way. `SharingSetup.ask` runs after `CommonSetup.askToShare` on both phones.
- **Drive.** `DriveAccounts.isUnregistered` covers code 10, DEVELOPER_ERROR and UNREGISTERED_ON_API_CONSOLE (code 8); `needsSetup` decides whether the dialog offers Drive sign-in help.
- **Home.** One grid (`GUTTER 16`, `GAP 10`, `SECTION 18`, `RADIUS 20`, `CARD_HEIGHT 112`, `TILE_HEIGHT 92`, `ROW_HEIGHT 52`, `HOME_MAX_DP 600`). A lone first-row card or last card takes the full row. Browse's bars use `WidthCap.install` like its list.
- **Tests.** `FileManager33Test` (source and pure checks) and `SharingOffTest` (real loopback host and guest: not sharing, older host, other errors pass through, sharing host unchanged).

## 10. Build 3.4: storages, copying, other devices, streaming, flat black

- **Categories (Home).** `CategoryRepository.list` queries plain columns only (`Categories.QUERY_ORDER = "date_modified DESC"`, extension match `_data LIKE ?`): Android 11 and newer refuse functions such as `lower()` in a media selection or sort, which the 3.3 code turned into an empty list. A failed query is retried without ordering, then reported as `StorageException` (DENIED / IO) and logged to `Diag`. Images and Videos use `VIEW_MEDIA` (square tiles); other categories are rows with the parent folder as subtitle; Downloads opens the Download folder. Sorting is in memory, newest first by default.
- **Browse.** `openStorages()` lists every provider of the registry (phone, removable, Common, devices, Drive) with free space; `openFolder(storage, item)` opens a place; `updateNav()` shows the bottom bar only on the storage list (`inStorages() && !selecting && pending == null && !searching`) and runs when the place changes. Copy/Move set `pending` and open the storage list as a destination picker; non-writable storages are shown disabled with the reason. `FileOps.copy` reads each destination folder once per copy (`existingIn` cache kept current as items are added or removed).
- **Other devices.** `device/HostVolumes.kt`: `VolumesHostFiles(mounts)` is the host root when the phone has more than one storage; paths start with the storage key (`HostMount.keyFor(id)`); each mount answers for its own paths only (`..` and unknown keys are refused); the mount list is read on every request, so an SD card can come and go. An old host still answers a flat root; the client treats it as before. New requests `THUMB`/`THUMB_R` (42/43): the host makes a JPEG with a `ThumbMaker` (`fm/ThumbDecoder.kt`: image with EXIF rotation, video frame, album art); an old host answers UNSUPPORTED and the client stops asking for 10 minutes.
- **Saved folders and previews.** `storage/ListingCache` (one file per folder, atomic write, 600 folders, 20 000 items each, forgotten when a device or account is removed) and `storage/ThumbDiskCache` (JPEG buckets 160/320/480, 96 MB). `BrowseScreen.listLive` saves every live listing of a DEVICE/DRIVE, `savedView` shows it when the location is OFFLINE/IO (or DENIED for a device), with a banner and Retry; `prefetchFolders` reads up to 24 sub-folders of a device folder in the background. `fm/ThumbLoader` has a local pool (3) and a remote pool (2), writes remote previews to the disk cache and rests 30 s per storage after a failure. `OpenCache` keeps opened files 14 days (2 GB cap) so a saved view can open them offline.
- **Streaming.** `io/StreamServer` (127.0.0.1, 16 random bytes per file in the path, GET/HEAD, one byte range, 200/206/416/404/405/502, a Range it cannot honour is ignored) and `fm/StreamOpen` (video/audio on DEVICE/DRIVE with a known size). `RemoteDeviceProvider.RangeStream` reads ahead on a shared daemon pool and cancels on seek or close. `res/xml/network_security_config.xml` permits cleartext to 127.0.0.1 and localhost only. Other files: `OpenCache.materialize` with progress and Cancel.
- **Look.** `uv_glass_panel` and `uv_menu_surface` are opaque `#1A1A1A`, the sheen tokens fully transparent, `ViewerUi.glass` draws fill + hairline only, `uv_dialog_bg` is flat, the nav bar `#0B0B0B`; `showMoreMenu` is text only (48 dp rows, 236 dp). Settings groups rows into one card per section (`addRow`). Home: 4 columns, `GAP 8`, `RADIUS 16`, `CARD_HEIGHT 100`, `TILE_HEIGHT 84`, `ROW_HEIGHT 48`. Image viewer: no bottom bar, `screenDecodeLimit()` (2 x screen, 2048..4096) when the region decoder can restore detail, a two-thread decode pool.
- **Tests.** `FileManager34Test` (source decisions), `device/OtherStoragesTest` (two storages over a real `LanHost`, previews, hot-plug, escape attempts), `io/StreamServerTest` (real sockets), `storage/Storage34Test` (listing cache, preview cache, category SQL, copy between storages). 832 run, 0 failed, 2 skipped.
- **Not verified:** anything on a screen or a device, Drive, two real phones.

## 11. Build 3.5: reaching the phone, new package, category screens, always-on sync, storage loading

- **Connection (tablet to phone).** `DeviceHub.wantsHost() = available || pairing != null || (networkAllowed && keepsSyncing) || (appVisible && trust.all().isNotEmpty())`: a phone with a screen open and a paired device listens. The `LanHost` accepts sessions from trusted devices whenever it runs (`sharing = { true }`), and `HostLoop.serve(session) { handlers() }` asks for the handlers on every request, so turning sharing on works inside a session that is already open (handlers that keep state, such as `CsHandler`, must be the same object each call: `CommonStorageSimTest` builds them once). `SharingOffHandler(onAsked)` reports every file request except PING and SPACE to `DeviceHub.shareAsked`, which records a pending request (throttled by `ShareRequestTiming.ASK_AGAIN_MS` = 5 min, expiring after `EXPIRES_MS` = 10 min) and notifies listeners; `FileManagerActivity` shows `SharingSetup.askToBrowse` (Allow = `available = true` and the service). `Pairing.scan(..., myPort)` sends the scanner's listening port in the frame, `Pairing.accept(..., peerHost, onEndpoint)` reports the address seen on the socket with that port, and `DeviceHub` stores it in the endpoint directory, so the QR-showing phone can find the scanner later. `DeviceHub.problems` / `lastProblem` keep the last reason per device for Diagnostics and the card text.
- **Stalled video.** `StreamServer(firstByteTimeoutMs = 20 s)` reads the first chunk through a pool future before sending headers (504 on timeout, 502 on an open or read failure or an empty source). `io/StreamProbe.check` reads the first bytes before a player starts (used by `fm/StreamOpen`). `VlcEngine.fail()` and a 30 s watchdog in `VideoViewerActivity.tick()` end an open that never delivered a frame. The `frame.addOnLayoutChangeListener` posts `chrome.arrange` only when the size changed.
- **Package.** `applicationId` / `namespace` `com.filemanager.app`; sources moved from `com/example/universalviewer`; `removeObsoleteFiles` also deletes the old source directories; themes `Theme.FileManager*`; `rootProject.name = "FileManager"`. Kept: `.UniversalFiles`, `_universalfiles._tcp.`, resource names `uv_*`.
- **Home.** `HomeStorageLayout.rows(cards)` is one card per row (`wideCard`); `COLUMNS = 3`; categories come from `HomeCategories.ALL` (Images, Videos, Audio, Documents, Downloads, APKs). `refresh()` draws what is known (`sizes`, `counts`, `trashItems`), then reads sizes (`SpaceReader`) and counts on two worker threads; counts are skipped unless `AppServices.mediaChangedAt` (a `ContentObserver` on the media index) is newer or 2 minutes passed; `renderCards()` rebuilds views only when the cards' text, bar or status changed (`cardsKey`).
- **Category screens.** `storage/CategoryViews.kt`: `DurationText`, `SizeGroups`, `DocTab`, `Album` / `Albums.group` (Camera, Screenshots, then newest cover). `StorageItem.durationMs` comes from the media index (`duration` column, API 29+). `BrowseAdapter` has `VIEW_ALBUM` (rounded cover, name, count), a duration badge on the video grid and `GroupHeaders` (an item decoration that draws size headings). `BrowseScreen` keeps `albumFolder`, `categoryAsList`, `docTab`; `viewButton` toggles grid / list (category grid vs rows, or the stored view mode); `onWindowResized()` and `layoutKey()` rebuild columns only when the layout really changed. Audio artwork: `ThumbDecoder.songArt` (embedded picture, else `folderCover`), `ThumbLoader.wantsThumb` true for AUDIO, disk key `art|path|modified|size|bucket`, `ThumbEncoder` for paired devices.
- **Always sync.** `AppServices.syncTimer` calls `autoSync()` every 45 s (`hub.keepsSyncing && LocalNetwork.granted`), `syncSoon()` 5 s after a change, `applyVisibility()` keeps discovery while `keepsSyncing`, the hub listener keeps `HostService` running for `hub.backgroundWanted`, `SyncScheduler` is 15 min. `HostService.refresh()` chooses the notification (available / sync) or ends the service.
- **Fonts.** `FontScale.capped` (0.85 to 1.2) applied in `UvTheme.install`'s lifecycle callbacks (`onActivityPreCreated`, `onActivityCreated`, `onActivityResumed`) and in `FileManagerActivity.onConfigurationChanged`.
- **Storage loading and speed.** `storage/SpaceCache` (sizes with their age, saved in a preference, `retain` for mounted volumes only) and `fm/SpaceReader` (parallel reads, 4 s limit, one in flight per storage, listeners for late answers). `AppServices.refreshLocations(force)` is synchronized, trusts the last list for 60 s unless `volumesDirty` (set by `ACTION_MEDIA_*` broadcasts, debounced 700 ms), compares a signature and leaves the registry alone when nothing changed; `refreshLocationsAsync` and the volume listeners tell the screens. `VolumeCatalog` finds USB drives on API 28 / 29 by `/storage/<uuid>`, measures non-primary volumes with `StatFs`. `ExtraCards` has its own `probeIo` thread, Drive freshness 5 min (kept in `SpaceCache`), Common Storage size freshness 30 s. `LocalStorageProvider.listChildren` uses one `Files.readAttributes` per entry and the folder's own write permission; `BrowseScreen` counts the first 40 folders before showing and the next 400 afterwards (`countFolders`); `BrowseAdapter.submit` skips `notifyDataSetChanged` when nothing changed. `UvApp.watchMainThread` enables StrictMode logging in debuggable builds.
- **Tests.** `FileManager35Test` (source decisions plus pure pieces), `fm/SpaceReaderTest`, `storage/SpaceCacheTest`, `io/StreamStall35Test`, new cases in `hub/HubTest` (share request, throttle, pairing endpoint, listening while syncing, no listening without network permission). 878 run, 0 failed, 2 skipped; lint 0 errors, 243 warnings.
- **Not verified:** anything on a screen or a device, two real devices, SD card or USB hot-plug, battery behaviour of the always-on service, Drive. **Not done:** fast-scroll handle, OFD tab, Android/data access, R8 for release builds.
