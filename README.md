# File Manager

An Android file manager and viewer. It opens as an ordinary app (Home and Browse), and it still opens any file other apps hand it through Android's **Open with** and **Share** (that part has no launcher entry and is unchanged).

- **Application ID:** `com.filemanager.app` (3.5; earlier versions used `com.example.universalviewer`, see "Upgrading to 3.5" below)
- **Version:** 3.5 (`versionCode` 17)
- **Minimum Android:** API 28
- **Compile/target SDK:** API 37
- **Language:** Kotlin, View-based UI (no Compose)

## What is in it

- **Home** ("My Files"): a first row with only Internal storage and the SD card / USB drive (Internal storage alone fills the row when none is inserted); under "Other storage and devices" Common Storage, Google Drive accounts and paired devices; one "Add storage" button; the six categories (Images, Videos, Audio, Documents, Downloads, APKs) in two rows of three; "Recently deleted". Other storage and devices are one full-width card per row. Archives and Other are no longer on Home. Every category shows the files of **this device** only, from every storage of this device (phone, SD card, USB), never another device's. **Images** opens albums (Camera and Screenshots first, rounded covers with the name and the number of pictures) and an album opens its pictures; **Videos** is a four-column grid with the length on each video; **Audio** rows show the song's artwork (picture inside the file, else a cover picture in its folder, else a music icon); **Documents** has All / DOC / XLS / PPT / PDF / TXT tabs and, sorted by size, size headings ("1 MB–10 MB"); a list / grid button in the top bar of every file view; Downloads opens the Download folder. The three-dot menu holds Refresh and Settings.
- **Browse**: the Browse tab opens the **list of storages** (the Home / Browse bar is shown there only and disappears inside a storage); breadcrumb, list and grid, folders first, sort, hidden files, multi-select (Copy, Move, Share, Delete, More: Rename, Details, Open with, Add to Common Storage, Show in folder). **Copy** and **Move** open the storage list as the destination ("Copy to" / "Move to"): internal storage, SD card, Common Storage, Drive.
- **Paired devices**: pair another phone or tablet with a QR code (or by typing the code), then browse it and copy files out of it over the same Wi-Fi. Read-only: nothing here can change the other phone. Every storage of the other phone shows (internal storage, SD card); folders you have opened are saved on this phone and can still be browsed when it is out of reach; pictures and videos show previews (saved on disk); videos and music play while they arrive (a loopback address, byte ranges), other files download first with progress and Cancel.
- **Common Storage**: one hidden folder copied between your own devices and available offline on each. Conflicts keep both versions; deleting keeps a copy 30 days in Recently deleted on every device.
- **Google Drive**: your accounts as locations: browse, search, quota, download, upload, rename, move, trash, Google Docs / Sheets / Slides exported to Office files when opened, and Keep offline.
- **Viewers** for every common file type (below), unchanged in behaviour from 2.0 apart from the trims listed in `CHANGES.md`.

Not included: access across different networks, a Bluetooth / Nearby transport, and a Storage-Access-Framework provider for folders in limited mode. See `docs/IMPLEMENTATION_PLAN.md` for the full coverage table and the reasons.

## Upgrading to 3.5

3.5 changes the application ID from `com.example.universalviewer` to `com.filemanager.app` (the old one is what Android showed as "universal ..." in app info). Android treats it as a **different app**, so:

- It installs **next to** the old one. Uninstall the old app yourself once you have checked the new one.
- Paired devices, the identity key, saved Google accounts, settings and saved folder views are **not carried over** (they live in the old app's private storage). Pair devices again and sign in to Drive again.
- The Drive OAuth client must be registered for `com.filemanager.app` with your signing key's SHA-1 (Settings, Diagnostics, Drive sign-in help shows both).
- Common Storage keeps its folder name (`.UniversalFiles/CommonStorage`) on purpose, so files already in it are found by the new app; the local-network service name (`_universalfiles._tcp.`) is also unchanged.
- Unzip into a new, empty folder: the build deletes the old source directory (`app/src/*/java/com/example/universalviewer`) if it finds one, but a clean folder is safer.

## Build

1. Open this repository's root folder in Android Studio.
2. Install Android SDK Platform 37 and JDK 17 or newer, then allow Gradle sync to finish.
3. Build with **Build → Make Project**, or run `./gradlew :app:assembleDebug` (`gradlew.bat` on Windows).
4. Run JVM unit tests with `./gradlew :app:testDebugUnitTest`.
5. Run lint with `./gradlew :app:lintDebug`.

Versions are declared in `gradle/libs.versions.toml` (Android Gradle Plugin **9.4.1**) and `gradle/wrapper/gradle-wrapper.properties` (Gradle **9.6.0**). Dependencies come from Google Maven and Maven Central, so the first build needs network access.

`gradlew` must keep its executable bit (`chmod +x gradlew`). When you archive the project, use a tool that preserves Unix file modes (`zip` and `tar` do; some Windows tools do not).

## What it opens

| File type | Viewer |
|---|---|
| Images (incl. SVG, up to 4 MB) | Full-screen picture that always starts whole on screen, with a round back button and a round menu button (Share, Save, Open with, File information, Rotate and Browse folder are in the menu; there is no bottom bar) that fades away when you tap the picture; pinch and double-tap zoom (animated, with a soft rubber band at the limits); swipe sideways and the picture follows your finger to the next one in the folder (no arrows on screen; no wrap-around); drag down to close; rotate; *Browse folder* for a lone picture |
| Video | LibVLC; full screen from the first frame (system bars stay hidden, controls are a separate fading layer, picture may extend behind a camera cut-out); controls are laid out like VLC (a fade from black at the top with back / name / subtitles / menu, and at the bottom the seek bar between the times and one row of flat icons: lock, previous, back 10 s, play, forward 10 s, next, settings); VLC-style gestures; one settings sheet (speed, subtitles, audio track when there is a choice, aspect Fit/Fill, rotation, picture-in-picture, lock) |
| Audio | Media3 playback service (keeps playing in the background), queue, sleep timer |
| PDF | Platform `PdfRenderer` drawn by a custom view: first page shows immediately (sizes and text layer load in the background), fit-width by default (one scale for the whole document: pages of other sizes keep their size relative to the usual page, they are not all stretched to the same width); pinch zooms smoothly from 0.5× (pages shrink and centre, like Google's viewer) to 8× with a soft rubber band at both ends, pinching also pans, double-tap toggles fit / 2.5×, sharp tiles are drawn only once the fingers settle; right-edge scroll handle with a page indicator, search, text selection, links, print |
| HTML | WebView, static by default; interactive mode and online resources are opt-in; source view |
| Text, code, Markdown, JSON, CSV/TSV | Searchable text views with format-specific modes; pinch to resize the text (75 %–300 %); very large files open in a paged reader that pinches too |
| ZIP / 7z / CBZ | Archive browsing, preview and safe extraction with path, size and expansion limits (ZIP and 7z share one browser); 7z asks for a password only when needed; comic reader for CBZ |
| Office: DOCX, DOCM, DOTX, DOTM; XLSX, XLSM, XLTX, XLTM; PPTX, PPTM, PPSX, PPSM, POTX, POTM; ODT, OTT, ODM; ODS, OTS; ODP, OTP | In-app layout-aware rendering (see below) |
| Older Office formats (DOC, XLS, PPT, RTF, XLSB …), other archives (RAR, TAR, GZ …) and unknown files | File information, text fallback, or paged hex viewer; "Open with another app" always available |

The app accepts `VIEW`, `SEND` and `SEND_MULTIPLE` intents. Per-document viewing state (reading position, zoom, speed …) is stored privately and pruned over time.

### Interface rules

**One theme, everywhere: flat black, matched to the "My Files" reference (3.4).** A true-black (`#000000`) canvas (viewer surfaces, PDF backdrop and code gutter included) with flat `#1A1A1A` cards, menus, dialogs and sheets (a hairline edge, no gradient, no sheen), one green accent (`#0DDC96`), no light variant and no appearance chooser. Overflow menus are text only (48 dp rows). Over pictures and video, controls are translucent dark panes.

All document viewers share one structure (pictures and video float their controls over the content instead): a 56 dp top bar (back, title, at most one or two icons, a shared overflow menu), content that fills the screen, and no persistent bottom toolbars. Overflow menus list only actions that apply to the file in front of you; nothing is shown that cannot work. Size and zoom are gestures (pinch, double-tap), never menu rows. Touch targets are at least 44–48 dp. Controls over media fade in and out without moving the content.

Back is handled in one place (`BackPolicy`). Priority: dialog → sheet → search → selection → in-viewer navigation (archive folder, PDF link history, web history) → close the viewer and return to the app that opened it.

### Office rendering

Routing reads each file **once**: a seekable provider is answered from the ZIP directory; a provider that only offers a pipe is *streamed* through a bounded sniffer (`io/ZipSniffer`, no copy written to disk), so an Office file from a cloud or messaging app is recognised without being staged twice. Layouts are fixed per kind (documents: pages or a *Reading layout*; slides: one at a time with swipe / edge taps and a Notes button only when the slide has notes; workbooks: the grid at its real column widths with sheet tabs). Opening is staged and cancellable (source, ZIP directory, model, HTML, WebView) and each stage's time and the failing stage are logged (`OfficeDiagnostics`; never names or content).

**Fitting the screen (v1.9).** The viewer used to hand the WebView a fixed-width page and let Android shrink it to ~43 % on a phone, and its "reflow" layout broke text mid-word. Now the real screen size is passed to the renderer (`office/Html.Fit`) and the page is scaled with a CSS `zoom` wrapper to exactly the screen width (a single slide is fitted both ways, so a landscape phone shows the whole slide). Documents open in **Reading layout** on phones (< 600 dp wide: a full-width, readable column) and as **Page layout** on tablets, chosen automatically (3.0 removed the menu row that switched it). Rotation and split-screen re-fit the page and keep the reading position. The first WebView is created in a try/catch and a second one is pre-built after the first frame, so a missing or broken WebView shows a plain-language message instead of a blank screen, and the next document opens without a main-thread hitch.

What a file's package actually contains decides its family; the file name only chooses between variants of that family (`.docm` stays `.docm`), and the MIME type is the fallback when the name is missing or unrelated. So a `.docx` that is really an `.xlsx` opens correctly. Documents are turned into HTML by project code (`office/`) and shown in a locked-down WebView (JavaScript off, network blocked, strict content security policy). Pages keep the paper colours of the document; only the chrome around them is black. If rendering fails, the viewer shows a plain-language reason and only offers what can work: *Open text view* (only when text can really be extracted), *Open with another app*, *Retry* (only for transient read problems) and *Details* (redacted, no stack traces). Resource budgets bound part sizes, image sizes and nesting.

## Permissions

| Permission | Why | Notes |
|---|---|---|
| `MANAGE_EXTERNAL_STORAGE` | "All files access": the core of a file manager (browse, copy, move, rename, delete in any folder); also where Common Storage keeps its hidden copy | Asked on a Settings page, after an explanation, never by surprise. Without it: photos, videos and audio by category, and every file other apps send. **Google Play restricts this permission to apps whose core purpose needs it and asks for a declaration**; a store build that cannot make one should drop it and live with the limited mode. It never opens other apps' private folders (Android does not allow it). |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO` (API 33+), `READ_EXTERNAL_STORAGE` (≤ 32), `WRITE_EXTERNAL_STORAGE` (≤ 28) | Limited mode: the categories without all-files access; Android 9 | Capped with `maxSdkVersion`. |
| `ACCESS_LOCAL_NETWORK` | **Android 17+**: talking to your own phones on the Wi-Fi and listening for them | A runtime permission, asked with an explanation the first time you use a paired-device feature. Older Android has none. |
| `CHANGE_WIFI_MULTICAST_STATE`, `ACCESS_NETWORK_STATE` | mDNS discovery of paired devices; whether the connection is metered | Normal permissions. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | **Make this device available**: an ongoing notification with *Turn off* | Android requires the type permission plus `CHANGE_WIFI_MULTICAST_STATE`. Nothing starts at boot. |
| `FOREGROUND_SERVICE_DATA_SYNC` | A copy, move or delete that keeps going in the background (notification with Cancel) | |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS` | Background music; all the notifications above | |
| `INTERNET` | Google Drive; the HTML viewer's opt-in **Allow online resources** (off, not remembered, asks each time) | Every other viewer renders offline; the Office and SVG web views block network loads. |

**Never requested:** camera (the QR code is read by Google's code scanner in Play services, which has its own camera access; typing the code works without it), Bluetooth, location, Nearby Wi-Fi devices, `WRITE_SETTINGS`, battery-optimisation exemption, contacts, microphone. `ManifestPermissionsTest` fails if a permission is added without updating the reviewed list, or if any of those is declared.

The merged manifest also contains `WAKE_LOCK` and `RECEIVE_BOOT_COMPLETED` (from WorkManager, which keeps the half-hourly Common Storage sync job across restarts; the app has no boot receiver of its own). Check the merged manifest after dependency upgrades with `./gradlew :app:processDebugMainManifest` and look at `app/build/intermediates/merged_manifest/debug/`.

## Paired devices and Common Storage

**Pairing.** On one phone: *Add device → Show code*. On the other: *Add device → Scan or type*. The code works once, for two minutes, and only for the phone that scans it; the QR code also carries the first phone's fingerprint, so the scanner knows it reached the phone in front of it and not someone else on the Wi-Fi. Both phones need the same Wi-Fi (one phone's hotspot works). Afterwards each phone asks once whether to share Common Storage with the other.

**Being reachable.** A paired device can reach this one while File Manager is open on it (it listens then), while **Settings → Devices → Make this device available** is on, or all the time while Common Storage is on and has a device to sync with. The last two show a notification and keep listening; none starts after a restart of the phone, opening the app brings it back. If a paired device tries to browse this one while it is not sharing, File Manager asks its owner "Allow <device> to browse this phone?" (Allow turns sharing on, Not now asks again in five minutes); if the app is closed there is nobody to ask, and the other device says to open File Manager. Pairing teaches **both** phones where the other is, whichever one showed the code. Android 17 asks for the local-network permission first.

**What a paired phone may do.** Browse, search, read and copy files out. It cannot write, rename or delete anything (the protocol has no such message). Remove a device in Settings and it is refused from its next connection; its open sessions end at once. The channel is encrypted and mutually authenticated with a purpose-built protocol (see `docs/IMPLEMENTATION_PLAN.md`), **not TLS, and not independently reviewed**.

**Common Storage** lives in `<internal storage>/.UniversalFiles/CommonStorage` and needs all-files access. *Add to Common Storage* in a selection's More menu copies (the original stays). Devices exchange changes **all the time** while both are reachable: every 45 seconds while Common Storage is on and has a device to sync with, 5 seconds after any change, when you open the app, by long-pressing the card or in Settings (*Sync now*), and every 15 minutes in the background over Wi-Fi (Android's minimum) when the app is not running. This keeps a notification ("Keeping your devices in sync") on screen, because Android only lets an app keep listening in the background that way. If two devices change the same file, both versions are kept (`Name (conflict from Device).ext`). Deleting removes it everywhere; each device keeps it 30 days in Recently deleted. A device low on space pauses instead of filling up. *Remove Common Storage from this phone* deletes only this phone's copy.

## Google Drive

Sign-in uses Google's own consent screen (Identity `AuthorizationClient`); the app never sees a password and stores no token. It needs Google Play services on the phone, and **an OAuth client that only you, the person building the app, can create**:

1. In Google Cloud Console create a project and **enable the Google Drive API**.
2. Under *APIs & Services → OAuth consent screen* set the app up (External, Testing is fine) and **add your Google account as a test user**. The `drive` scope is a restricted scope: for anyone beyond test users, Google requires verification (and a security assessment) before it will allow it.
3. Under *Credentials* create an **OAuth client ID of type Android** with package name `com.filemanager.app` and the **SHA-1 of the key that signs your build** (`./gradlew :app:signingReport`; debug builds use the debug key).
4. Build, install, then *Add storage → Google Drive* (or *Settings → Google Drive → Add Google account*). Nothing goes in the code. **Add storage → Drive sign-in help** (also in Settings) shows this install's package name and SHA-1 ready to copy, and Google can take a few minutes to notice a new client.

Google's authorization answer contains an access token but no account information, so after you approve, the app reads the account's address from Drive itself (3.0 stopped here with "Google did not say which account was chosen"). Drive does not depend on the device hub: saved accounts are restored as soon as the app starts. **Settings → About → Diagnostics** lists the sign-in steps and the real error codes (Google's code 10 means the OAuth client in step 3 is missing or does not match this build's key).

If this is missing, adding an account says so in plain words instead of failing quietly. Transfers wait for Wi-Fi unless *Use mobile data for Google Drive* is on. Keep offline copies are stored under the app's private files and are the only Drive data kept on the phone.

## Project layout

- `app/src/main/` — Android app source, manifest, and resources
- `app/src/test/` — JVM unit tests; `app/src/test/resources/office/` holds generated Office fixtures
- `tools/make_office_fixtures.py` — regenerates those fixtures (python-docx, openpyxl, python-pptx, Pillow, LibreOffice)
- `app/src/test/resources/seven_z/` and `tools/make_7z_fixtures.sh` — real 7z archives (every supported method, encrypted content and headers, unsupported method, huge dictionary, zero bomb, hostile paths, corrupt, truncated, symlink) and the script that regenerates them (7-Zip, py7zr)
- `app/src/main/java/…/storage/` — the file-manager core with no UI: locations (`StorageProvider` and its local, Common Storage, paired-device and Drive implementations), sorting, categories, the access policy, copy / move / delete engine (`TransferManager`), the 30-day trash, settings
- `app/src/main/java/…/fm/` — the file-manager screens (Home, Browse, Settings, Recently deleted, pairing, dialogs), built in code with the shared glass theme; `SafeThreads` makes every background thread log an unexpected error instead of closing the app
- `app/src/main/java/…/device/` — pairing, the secure channel, the request / reply protocol and the LAN client and host for paired devices (pure Kotlin, tested over real loopback sockets)
- `app/src/main/java/…/commonstorage/` — the Common Storage model, merge engine and sync (pure Kotlin)
- `app/src/main/java/…/drive/` — the Google Drive REST client and provider (pure Kotlin, tested against a fake Drive server)
- `app/src/main/java/…/hub/` — the Android side of devices and Drive: `DeviceHub` (pure Kotlin coordinator), Keystore signer, NSD discovery, the foreground host service, the sync worker, Google sign-in
- `app/src/main/res/` — colours, strings and the launcher / notification icons (`ic_launcher_*`, `ic_stat_files`, legacy PNGs in `mipmap-*`)
- `tools/icon/` — the icon's source (`ic_launcher.svg`) and the 512 px store icon (`ic_launcher_512.png`)
- `app/src/main/java/…/hub/Diag.kt` and `fm/DiagReport.kt` — the notebook of what Drive and pairing did and why they failed, and the Settings → Diagnostics page built from it
- `docs/IMPLEMENTATION_PLAN.md` — how the master plan was covered, design decisions and what was left out
- `app/src/main/java/…/archive/` — the shared archive layer: `ArchiveBackend` contract, `ZipBackend`, `SevenZBackend`, `ArchiveExtractor` (the extraction safety rules, unit tested)
- `gradle/libs.versions.toml` — plugin and library versions
- `gradle/wrapper/` — checked-in Gradle wrapper

## Verification status

This status is for the source in this archive and describes only what was actually run.

**Run (real Gradle 9.6.0, AGP 9.4.1, JDK 21, Android SDK 37):** `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` — **build successful; 878 JVM unit tests ran, 0 failed, 2 skipped (both skips pre-existing, Office corpus tools); lint reported 0 errors** (243 warnings, style / upgrade notes such as `UseKtx`, `SetTextI18n`, `NotifyDataSetChanged`, `GradleDependency`). `aapt2 dump badging` on the built APK shows package `com.filemanager.app`, the label "File Manager" and version 3.5 (17).

**3.5 has not been started anywhere** (no device or emulator here): the new category screens, the "Allow this device?" request, the always-on sync notification, SD card insertion and removal, the font-size cap and every layout are checked by compiling, unit tests and reading the code, not by looking at them. The tablet-to-phone connection fix is tested between two hubs over loopback sockets, not between two real devices.

**3.3 has not been started anywhere.** 3.1 and 3.2 ran on a real tablet without crashing, but Drive and paired phones did not work there and the colours were an old purple palette: a leftover `res/values-night` from the original project overrode this version's colours. The 3.3 build deletes such leftovers (and says so), Diagnostics has a "Theme:" line, and a phone that is paired but not sharing now says how to turn sharing on. **Unzip a new version into a new, empty folder**, because unzipping over an old one keeps files the new version removed.

**3.1 ran on a real tablet and did not crash; Drive and paired devices did not work there** (3.2 fixes the reasons found in the code: no account name from Google, a shared start-up step that hid its errors; see `CHANGES.md`). Whether they now work on that tablet is **not verified**: there is no Google account, Drive client, tablet or second phone here.

**3.0 crashed on launch, and 3.1 fixed it.** 3.0 was never started on a phone; the Browse screen asked for the bottom bar before the bar existed (`lateinit property nav has not been initialized`, from a real logcat). 3.1 builds the bar first and has `LaunchSafetyTest` (source and manifest checks, because an Activity cannot be started on the JVM here: Robolectric's runtime jar cannot be downloaded). Those checks would have caught that crash and a second one found in the same audit (the Drive sign-in screen had a theme AppCompat rejects), but **no check has started the app.**

What the tests actually exercise: the pairing and secure-channel protocol over real loopback sockets (wrong, reused and expired codes, a modified or replayed message, malformed and oversized frames, a host that is not the one in the QR code, an unpaired or removed device); Common Storage merge and sync as scripted multi-phone scenarios (edits made apart and kept as both versions, edit versus delete, deletes and restores, low space, corrupted transfers, three phones that never meet all at once, hostile paths); the Drive client against a fake Google Drive server (listing, paging, search, resumable upload with interruptions, rename / move / trash, export of Google Docs, quota, rate limits, expired tokens); the hub's pairing, availability and sync rules; copy / move / delete / trash rules; sorting, categories and the manifest's permission list. Generated Office fixtures from 2.0 were rendered in desktop Chromium at phone, landscape and tablet sizes.

**Not run:** starting the app and looking at any screen (the sandbox has no device or emulator, so the Home, Browse, dialogs, every viewer and the new launcher icon in a real launcher were checked by compiling, unit tests, layout / contrast arithmetic and, for the icon, by drawing its vector paths in a browser, never on a phone), installation on a device or emulator, instrumented tests, TalkBack, rotation / split-screen / picture-in-picture, release build and R8, and the real Android WebView, `PdfRenderer`, LibVLC and Media3 output. Also not run, because they need hardware, accounts or Play services: **mDNS discovery (`NsdManager`) between two real phones, the Android Keystore key, pairing with the Google code scanner, a real Google sign-in and a real Drive account, SD card / USB volumes, MediaStore categories and limited (no all-files access) mode, the Android 17 local-network permission prompt, and the foreground "available" notification.** Treat everything about touch feel, smoothness, animation and visual polish as unverified until tried on hardware, and run the checklist below before releasing.

### Manual device checklist

**File manager (3.0, re-checked for 3.1)**

0000. **3.5 checks:** install on both devices (uninstall the old app first) and pair again; on the tablet open the phone's card and open a folder and a photo from it (the phone must have the app open, or Common Storage on); Home has Internal storage and the SD card on top and the other devices below each other; Documents has the tabs and size headings, Audio shows cover art, Videos is a grid with durations, Photos shows albums; insert and remove the SD card with the app open and see the card and its space update; Settings, Diagnostics shows the storage list and the time each size was read; with Common Storage on, a notification says the app keeps your devices in sync; the text size looks the same with the system font set to Large.
000. **3.3 checks:** Settings, About, Diagnostics says "Theme: matches this version" and the accent is green, not lilac; a dialog (for example Add storage, Drive sign-in help) shows its buttons clearly; pair two phones and answer *Allow* on both, then open each from the other's Home (a phone that answered *Not now* explains how to turn sharing on); with no SD card Internal storage fills the first row; Drive shows "isn't set up for this build yet" with the help button until your OAuth client exists.
00. **Add storage** (3.2): the top row of Home has only Internal storage and the SD card; *Add storage → Google Drive* opens Google's screen and, after you approve, a Google Drive card appears under *Other storage and devices*; if it fails, a dialog says why (code 10 = OAuth client missing, see above) and *Settings → About → Diagnostics* has the details; *Add storage → Another phone or tablet* opens the pairing page, and a failed pairing names the address that failed. Open `Android/data` in Browse: it explains the Android restriction and *Open in system Files* starts your Files app. Check Home, Browse, Settings and the pairing page on a tablet and in landscape: centred column, nothing cut off in the capacity numbers.
0. **Start the app first** (3.0 crashed here): the launcher shows the green folder icon and the name "File Manager"; the app opens on Home without closing; also with a Google account sign-in (*Settings → Google Drive → Add Google account* opens the Google screen, not a crash).
1. First launch: Home looks like the reference (pure black, `#1A1A1A` cards, green storage bars, coloured category tiles); the all-files-access explanation appears once, *Not now* keeps limited mode working (media categories, "Allow access" cards for the rest); granting it opens Browse on internal storage.
2. Browse: breadcrumb taps, list ⇄ grid, folders first, every sort, hidden files switch, long-press selection with Copy / Move / Share / Delete / More, the paste bar, a big copy that continues with the screen off (notification, Cancel), name clash choices (Keep both / Replace / Skip), delete → Recently deleted → restore, empty / denied / loading states, search in this folder and in all locations.
3. SD card and USB: they appear as their own cards when inserted and disappear when removed; browsing, copying to and from them.
4. Open a file from Browse and Back returns to the same folder and scroll position; open the same file from another app's Open with / Share (still works, still no launcher clutter in Recents).
5. Pairing: *Show code* on phone A, *Scan or type* on phone B (scan, then again with the typed code); a second use of the same code fails; an expired code fails; the Android 17 local-network prompt appears with its explanation; both phones then ask about Common Storage once.
6. Remote phone: it shows Connected / Not reachable honestly (Wi-Fi off, other phone's app closed with *Make available* off, then on); browse, search and copy from it; opening a remote file copies it first (progress); nothing can be changed on it; *Remove device* on one side makes the other refuse it.
7. *Make this device available*: notification with *Turn off*, works with the screen off for a while, is gone after turning off, is not restarted by a reboot.
8. Common Storage with two phones: add a file on A, it appears on B; edit the same file on both while apart, reconnect (both versions kept); delete on A, it goes to Recently deleted on B; low space pauses with a clear message; *Remove Common Storage from this phone* leaves the other phone's copy alone; one phone off the Wi-Fi for a day, then back.
9. Google Drive (after the OAuth set-up above): sign in, browse My Drive, open a Google Doc (arrives as .docx), upload, rename, move, delete → Drive trash, Keep offline, airplane mode shows offline states, a second account, *Use mobile data for Google Drive* off blocks transfers on mobile data.
10. Look: the launcher icon (round, square and, on Android 13+, the themed one), every screen, dialog, menu and sheet in the same black glass with the green accent; no grey or white flash; TalkBack reads the cards, tiles, rows and selection state; 200 % font size; both orientations.

**3.4 on screen (none of this could be run where it was built; please check it on a phone)**

- Home: Images opens a grid of your pictures, newest first; Videos the same with a play mark; Audio, Documents, Archives, APKs open lists; Downloads opens the Download folder. If one is empty, Settings, Diagnostics says why.
- Browse tab: the storage list only. Open a storage: the Home / Browse bar disappears; go back to the list: it returns.
- Select files, Copy, choose the SD card (or Common Storage), open a folder, paste: the files arrive; try a name clash.
- Pair two phones, put an SD card in one: the other phone shows "SD card" next to "Internal storage"; open a folder, then turn the first phone's sharing off: the folder still opens as a saved view with the banner.
- A video on the other phone starts within a few seconds and seeks; a long document shows a progress bar with Cancel.
- Every menu and dialog is flat black with no gradient; Settings has one card per section.

**Viewers (unchanged since 2.0, now on the same pure black)**

11. Open one file of every type from another app, press Back: that app must be in front and File Manager must not stay in Recents when it was only used as a viewer.
12. PDF: a 500+ page file shows page 1 at once; pages of different sizes keep their relative sizes; pinch out to 0.5× (stays centred, no jump), in past 8× (rubber band), pinching also pans, double-tap fit / 2.5×, text sharp a moment after you stop; the right-edge handle appears while scrolling, drags smoothly and fades; text selection, links, search, rotation, TalkBack.
13. Word / Excel / PowerPoint / OpenDocument real documents: layout, tables, images, sheet tabs, slide swipe, a Notes button only on slides with notes; a renamed file; a file from a pipe-only provider; password-protected, `.doc`, truncated files; phones open in Reading layout and tablets in Page layout (automatic); slides fill the width in portrait and fit in landscape; rotating keeps the place; no "webpage could not be loaded" page.
14. Text: pinch past 200 % keeps the position; selection works; very large files pinch without freezing; links open only after confirming.
15. Image: opens whole; swipe to the next picture (follows the finger; resistance at the ends; at an edge when zoomed); no arrows; animated double-tap and pinch zoom; drag down to close; there is no bottom bar, the menu has Share, Save, Open with, File information, Rotate, Open with, Save; round back / menu buttons; everything fades on tap.
16. Video: bars hidden from the first frame; edge swipe reveals them briefly; tap, double-tap skip, scrub, brightness / volume, settings sheet, lock, picture-in-picture, subtitles; camera cut-out in portrait and both landscapes; audio background playback and notification.
17. 7z: folders, preview in a solid archive (progress + Cancel), extract all / selection, encrypted content / headers, wrong password, corrupt file, RAR message.
18. The three-dot menu in every viewer opens *below* the toolbar, never over the icons, also in landscape and when tall (it scrolls).

## Known limitations

- Markdown math is approximate; relative images are not loaded, and large documents may open as source.
- CSV and JSON parsing use bounded in-memory input rather than streaming.
- Older binary Office formats, EPUB and archive formats other than ZIP / CBZ / 7z (RAR, TAR, GZ …) are not rendered in-app. For 7z: multi-part (`.7z.001`) archives, PPMd and Zstandard-compressed archives are reported as unsupported; a very large LZMA dictionary (> 128 MB) is refused rather than risking an out-of-memory crash; previewing a file deep inside a large *solid* archive decodes everything stored before it first (a progress dialog with Cancel is shown and archives whose preview cost would exceed the 4 GB archive limit ask you to extract instead); whether the *content* of a 7z is encrypted is only discovered when a file is opened.
- Office layout is an approximation of the original application's; very complex documents (SmartArt, charts with exotic features, embedded objects) are simplified.
- SVG larger than 4 MB is refused with an explanation instead of being drawn.
- Music queue state is not restored after the playback process is killed.
- PDF: AndroidX PDF (`androidx.pdf`) was reviewed as an alternative renderer and **not** adopted: it is beta and needs a platform SDK extension that API 28–31 devices do not have, while this app supports API 28. The custom view keeps the platform `PdfRenderer` and was made progressive instead; revisit when AndroidX PDF is stable and the minimum SDK allows it.
- **Devices:** same Wi-Fi only (one phone's hotspot works); there is no access across different networks, no Bluetooth / Google Nearby transport and no laptop, Windows or SMB / NAS support (all deliberately outside the plan). A paired phone is read-only. A remote file is copied to a temporary file before it opens (there is no seekable streaming), so a large video from another phone waits for the copy.
- **The secure channel is a purpose-built protocol** (fresh P-256 key agreement, HKDF-SHA256, AES-256-GCM, mutual ECDSA identity proof, one-time pairing code), **not TLS, and it has not been reviewed by an independent security expert.** Its design, and the reasons for not using TLS or Nearby, are in `docs/IMPLEMENTATION_PLAN.md`. Get a review before trusting it with sensitive files.
- **Identity key:** it lives in the Android Keystore. Clearing the app's data or restoring onto a new phone loses it, and every device has to be paired again (`allowBackup` is off on purpose).
- **Common Storage** needs all-files access (it keeps a hidden folder in internal storage) and another reachable paired phone to sync with; with one phone it is just a folder. A removed device keeps the copy it already has.
- **Limited mode** (no all-files access) shows the media categories and everything other apps send, but there is no Storage Access Framework folder provider, so other folders stay out of reach until all-files access is granted.
- **Google Drive** needs the app owner's own Google Cloud OAuth client (see above); Google verification is required before anyone other than listed test users can sign in. Offline copies are explicit (*Keep offline*), not automatic. Drive in a phone with no Play services is not available.
- **Google Play:** `MANAGE_EXTERNAL_STORAGE` is restricted there; a Play release needs the all-files-access declaration (or a limited-mode-only build).
- The debug APK is about 190 MB because LibVLC ships every CPU architecture; a release build should use ABI splits or an app bundle.
- Lint reports style and dependency-upgrade warnings that were not changed (for example `UseKtx`, `GradleDependency`).
- **Android/data and Android/obb** cannot be opened by any app but the system's own Files app (Android 11+; Android 13+ also blocks the folder picker), so Browse explains this instead of listing them. Shizuku / root access and a folder grant on Android 11–12 were not built.
- **Tablet layout** is a centred column (Home up to 600 dp, other screens up to 720 dp), not a two-pane layout.
- There is no light theme. This was a deliberate product decision (one constant glass-black look); bringing light back means a second colour table and re-checking every screen.
- If Gradle says `Redeclaration: class HintPill` (in `HintPill.kt` and `ViewerDock.kt`), a stale `ViewerDock.kt` is still in your working folder: delete `app/src/main/java/com/filemanager/app/ViewerDock.kt` (or, from an older version, `app/src/main/java/com/example/universalviewer/ViewerDock.kt`); it is not part of this project any more.

## Dependencies and third-party notices

| Library | License | Use |
|---|---|---|
| AndroidX (AppCompat, Core-KTX, RecyclerView, DocumentFile) | Apache-2.0 | UI, theme, and folder access |
| Material Components for Android | Apache-2.0 | Theme components |
| AndroidX Media3 1.7.1 | Apache-2.0 | Music playback and media session |
| LibVLC for Android (`org.videolan.android:libvlc-all:3.7.6`) | LGPL-2.1-or-later | Video playback |
| Apache Commons Compress 1.28.0 (+ Commons IO / Lang / Codec, pulled in by it) | Apache-2.0 | Reading 7z archives |
| XZ for Java 1.12 | 0BSD / public domain | LZMA and LZMA2 decoding for 7z |
| ZXing core 3.5.4 | Apache-2.0 | Drawing the pairing QR code |
| Google Play services Code Scanner 16.1.0 | Google APIs terms (Play services) | Scanning the pairing QR code (the scanner has its own camera access) |
| Google Play services Auth 22.0.0 | Google APIs terms (Play services) | Google Drive sign-in and consent |
| AndroidX WorkManager 2.12.0 | Apache-2.0 | The half-hourly Common Storage sync job |
| Kotlin standard library | Apache-2.0 | Language runtime |

PDF rendering, image decoding, and HTML display use Android platform components. The app's PDF structure reader, Markdown parser, JSON/CSV/XML/RTF/Office readers, archive policy and extraction rules, ZIP reader, hex and large-text readers, and code lexer are project code.

LibVLC is developed by VideoLAN. This app is not affiliated with or endorsed by VideoLAN and does not use VLC branding. LibVLC is loaded as separate native libraries; keep it replaceable and do not statically link it. For distribution, retain the applicable license/source notices for the exact LibVLC version shipped, verify the AAR's license and bundled components, and review codec patent obligations for target markets. Source: [VideoLAN VLC for Android](https://code.videolan.org/videolan/vlc-android) and [VideoLAN VLC](https://code.videolan.org/videolan/vlc).

The in-app attribution text is at `app/src/main/res/raw/notices.txt`.

## Future ideas

- Storage Access Framework provider so limited mode can open any folder the user picks.
- Seekable streaming of remote files (instead of copy-then-open) and, if a review of the channel favours it, TLS or Google Nearby as the transport.
- Cross-network device access through a relay the user chooses (explicitly out of scope today).
- Release hardening: ABI splits, R8 rules checked on a device, the all-files-access declaration for Play.
