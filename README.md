# File Viewer

An Android app that opens files shared or handed off by other apps. It has no launcher activity by design; use Android's **Open with** or **Share** actions to open a file in File Viewer.

- **Application ID:** `com.example.universalviewer`
- **Version:** 1.8 (`versionCode` 9)
- **Minimum Android:** API 28
- **Compile/target SDK:** API 37
- **Language:** Kotlin, View-based UI (no Compose)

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
| Images (incl. SVG, up to 4 MB) | Full-screen picture that always starts whole on screen; pinch and double-tap zoom, rotate, swipe through a collection; *Browse folder* for a lone picture |
| Video | LibVLC; full screen from the first frame (system bars stay hidden, controls are a separate fading layer, picture may extend behind a camera cut-out); transport row, seek bar, VLC-style gestures, one settings sheet (speed, subtitles, audio track when there is a choice, aspect Fit/Fill, rotation, picture-in-picture, lock) |
| Audio | Media3 playback service (keeps playing in the background), queue, sleep timer |
| PDF | Platform `PdfRenderer` drawn by a custom view: first page shows immediately (sizes and text layer load in the background), always fit-width, pinch / double-tap zoom, right-edge scroll handle with a page indicator, search, text selection, links, print |
| HTML | WebView, static by default; interactive mode and online resources are opt-in; source view |
| Text, code, Markdown, JSON, CSV/TSV | Searchable text views with format-specific modes; pinch to resize the text (75 %–300 %); very large files open in a paged reader that pinches too |
| ZIP / 7z / CBZ | Archive browsing, preview and safe extraction with path, size and expansion limits (ZIP and 7z share one browser); 7z asks for a password only when needed; comic reader for CBZ |
| Office: DOCX, DOCM, DOTX, DOTM; XLSX, XLSM, XLTX, XLTM; PPTX, PPTM, PPSX, PPSM, POTX, POTM; ODT, OTT, ODM; ODS, OTS; ODP, OTP | In-app layout-aware rendering (see below) |
| Older Office formats (DOC, XLS, PPT, RTF, XLSB …), other archives (RAR, TAR, GZ …) and unknown files | File information, text fallback, or paged hex viewer; "Open with another app" always available |

The app accepts `VIEW`, `SEND` and `SEND_MULTIPLE` intents. Per-document viewing state (reading position, zoom, speed …) is stored privately and pruned over time.

### Interface rules

All viewers share one look: a 56 dp top bar (back, title, at most one or two icons, a shared overflow menu), content that fills the screen, and no persistent bottom toolbars. There is **one** appearance setting (System / Light / Dark) and one accent colour (violet) used for every highlight, link and control, in both themes; every screen, dialog and menu takes its colours from the same palette (`UvTheme`), including the start-up screen and the Office viewer, which re-draws when the appearance changes. Overflow menus list only actions that apply to the file in front of you; nothing is shown that cannot work. Size and zoom are gestures (pinch, double-tap), never menu rows. Touch targets are at least 44–48 dp. Controls over media fade in and out without moving the content.

Back is handled in one place (`BackPolicy`). Priority: dialog → sheet → search → selection → in-viewer navigation (archive folder, PDF link history, web history) → close the viewer and return to the app that opened it.

### Office rendering

Routing reads each file **once**: a seekable provider is answered from the ZIP directory; a provider that only offers a pipe is *streamed* through a bounded sniffer (`io/ZipSniffer`, no copy written to disk), so an Office file from a cloud or messaging app is recognised without being staged twice. Layouts are fixed per kind (documents: pages; slides: one at a time with swipe / edge taps and a Notes button only when the slide has notes; workbooks: the grid at its real column widths with sheet tabs). Opening is staged and cancellable (source, ZIP directory, model, HTML, WebView) and each stage's time and the failing stage are logged (`OfficeDiagnostics`; never names or content).

What a file's package actually contains decides its family; the file name only chooses between variants of that family (`.docm` stays `.docm`), and the MIME type is the fallback when the name is missing or unrelated. So a `.docx` that is really an `.xlsx` opens correctly. Documents are turned into HTML by project code (`office/`) and shown in a locked-down WebView (JavaScript off, network blocked, strict content security policy). If rendering fails, the viewer shows a plain-language reason and only offers what can work: *Open text view* (only when text can really be extracted), *Open with another app*, *Retry* (only for transient read problems) and *Details* (redacted, no stack traces). Resource budgets bound part sizes, image sizes and nesting.

## Permissions

| Permission | Why | Notes |
|---|---|---|
| `INTERNET` | Only the HTML viewer's opt-in **Allow online resources** (off by default, not remembered, asks each time) | Declared explicitly: without it that option cannot work. Every other viewer renders offline; the Office and SVG web views block network loads. Remove the permission and that one option if you want a fully offline app. |
| `READ_EXTERNAL_STORAGE` (≤ API 32), `MANAGE_EXTERNAL_STORAGE` | Optional: lets a lone photo be swiped through with the other pictures in its folder | Nothing is read until the user turns it on; every viewer works without it, and **Choose a folder** (system picker) needs no permission. **Release note:** Google Play restricts "All files access" to apps whose core purpose needs it. If you publish on Play, remove this permission and rely on the folder picker, or replace the feature with a MediaStore query. |
| `WRITE_EXTERNAL_STORAGE` (≤ API 28) | Save to Downloads on Android 9 | Capped by `maxSdkVersion`. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS` | Background music and its notification | |

`ManifestPermissionsTest` fails if a permission is added without updating the reviewed list. The merged manifest also contains `ACCESS_NETWORK_STATE` (from a dependency); check it after dependency upgrades with `./gradlew :app:processDebugMainManifest` and look at `app/build/intermediates/merged_manifest/debug/`.

## Project layout

- `app/src/main/` — Android app source, manifest, and resources
- `app/src/test/` — JVM unit tests; `app/src/test/resources/office/` holds generated Office fixtures
- `tools/make_office_fixtures.py` — regenerates those fixtures (python-docx, openpyxl, python-pptx, Pillow, LibreOffice)
- `app/src/test/resources/seven_z/` and `tools/make_7z_fixtures.sh` — real 7z archives (every supported method, encrypted content and headers, unsupported method, huge dictionary, zero bomb, hostile paths, corrupt, truncated, symlink) and the script that regenerates them (7-Zip, py7zr)
- `app/src/main/java/…/archive/` — the shared archive layer: `ArchiveBackend` contract, `ZipBackend`, `SevenZBackend`, `ArchiveExtractor` (the extraction safety rules, unit tested)
- `gradle/libs.versions.toml` — plugin and library versions
- `gradle/wrapper/` — checked-in Gradle wrapper

## Verification status

This status is for the source in this archive and describes only what was actually run.

**Run (in a container with no Android SDK and no access to Google Maven):** the whole app (463 classes) was compiled with the Kotlin compiler against `android.jar` (API 36) plus hand-written *stubs* of the AndroidX, LibVLC and Media3 surface the code touches, with the audio viewer and playback service replaced by a placeholder; and **483 JVM unit tests passed, 0 failed** (the 384 that existed plus 99 new ones) with JUnit 4 and Commons Compress 1.25 / XZ 1.9 from the distribution. The new tests cover: relative text scale, the Office streaming sniffer and failure refinement, Office stage diagnostics, PDF layout / anchor math and progressive page sizes, video gesture-axis and scrub rules, the shared archive layer, and real 7z archives (see below). A new instrumented test, `PinchLayoutInstrumentedTest`, type-checks but has **not been run**.

**Not run:** `./gradlew` (so: no `assembleDebug`, no release build, no Android lint, no R8), any installation on a device or emulator, instrumented tests, TalkBack, rotation / split-screen / picture-in-picture behaviour, real WebView and `PdfRenderer` output, LibVLC and Media3, and the pinned library versions themselves (Commons Compress **1.28.0**, XZ **1.12**: the tests ran against 1.25.0 / 1.9; the code uses only API present in both, but run the unit tests once with Gradle to confirm). The stubs are hand-written, so a signature that differs from the real AndroidX would only show up at your first Gradle build. Treat everything about touch feel, smoothness, rendering and visual polish as **unverified until tried on hardware**, and run the checklist below before releasing.

### Manual device checklist

1. Open one file of every type from a file manager, press Back: the file manager must be in front and File Viewer must not remain in Recents.
2. Open two different PDFs in a row, and the same PDF twice: each opens once, Back returns to the file manager.
3. PDF: a 500+ page file shows page 1 at once; fit-width on mixed page sizes; pinch / double-tap zoom without jumps; the right-edge handle appears while scrolling, drags smoothly, its "12 / 345" label sits beside it, is legible on light and dark, and fades; the system Back gesture does not fire while dragging it; search says "Preparing…" while the text layer loads; text selection and links; rotation keeps the page; TalkBack can step through pages.
4. Word / Excel / PowerPoint / OpenDocument real documents: layout, tables, images, sheet tabs, slide swipe, a Notes button only on slides with notes; a renamed file (`.docx` that is an `.xlsx`); the same file opened from a cloud / messaging app (pipe-only provider); a password-protected file (should say "password-protected"); a `.doc` (should say older format); a truncated file; switching appearance while a document is open.
5. Text: pinch past 200 % keeps the reading position; selection still works; a very large file pinches without freezing; links in plain text and in code open only after confirming.
6. Image: opens whole on screen; swipe to next only when already against the edge; *Browse folder* for a lone picture.
7. Video: bars hidden from the first frame and never return while controls show; a swipe from the edge reveals them transiently; tap, double-tap skip, sideways scrub, vertical brightness / volume (no accidental seeks), settings sheet, lock, picture-in-picture entry and return (immersive again), subtitles; with a camera cut-out in portrait and in both landscape directions: controls clear of the cut-out, picture behind it; audio: background playback and notification.
8. 7z: browse folders; preview a file in a solid archive (progress + Cancel); extract all and a selection (progress, cancel, no half-written file); encrypted content (asks when a file is opened), encrypted headers (asks first), wrong password (asks again); a corrupt file and a RAR (clear messages).
9. TalkBack on every viewer; font size 200 %; light and dark themes.

## Known limitations

- Markdown math is approximate; relative images are not loaded, and large documents may open as source.
- CSV and JSON parsing use bounded in-memory input rather than streaming.
- Older binary Office formats, EPUB and archive formats other than ZIP / CBZ / 7z (RAR, TAR, GZ …) are not rendered in-app. For 7z: multi-part (`.7z.001`) archives, PPMd and Zstandard-compressed archives are reported as unsupported; a very large LZMA dictionary (> 128 MB) is refused rather than risking an out-of-memory crash; previewing a file deep inside a large *solid* archive decodes everything stored before it first (a progress dialog with Cancel is shown and archives whose preview cost would exceed the 4 GB archive limit ask you to extract instead); whether the *content* of a 7z is encrypted is only discovered when a file is opened.
- Office layout is an approximation of the original application's; very complex documents (SmartArt, charts with exotic features, embedded objects) are simplified.
- SVG larger than 4 MB is refused with an explanation instead of being drawn.
- Music queue state is not restored after the playback process is killed.
- PDF: AndroidX PDF (`androidx.pdf`) was reviewed as an alternative renderer and **not** adopted: it is beta and needs a platform SDK extension that API 28–31 devices do not have, while this app supports API 28. The custom view keeps the platform `PdfRenderer` and was made progressive instead; revisit when AndroidX PDF is stable and the minimum SDK allows it.
- Lint reports style and dependency-upgrade warnings that were not changed (for example `UseKtx`, `GradleDependency`).

## Dependencies and third-party notices

| Library | License | Use |
|---|---|---|
| AndroidX (AppCompat, Core-KTX, RecyclerView, DocumentFile) | Apache-2.0 | UI, theme, and folder access |
| Material Components for Android | Apache-2.0 | Theme components |
| AndroidX Media3 1.7.1 | Apache-2.0 | Music playback and media session |
| LibVLC for Android (`org.videolan.android:libvlc-all:3.7.6`) | LGPL-2.1-or-later | Video playback |
| Apache Commons Compress 1.28.0 (+ Commons IO / Lang / Codec, pulled in by it) | Apache-2.0 | Reading 7z archives |
| XZ for Java 1.12 | 0BSD / public domain | LZMA and LZMA2 decoding for 7z |
| Kotlin standard library | Apache-2.0 | Language runtime |

PDF rendering, image decoding, and HTML display use Android platform components. The app's PDF structure reader, Markdown parser, JSON/CSV/XML/RTF/Office readers, archive policy and extraction rules, ZIP reader, hex and large-text readers, and code lexer are project code.

LibVLC is developed by VideoLAN. This app is not affiliated with or endorsed by VideoLAN and does not use VLC branding. LibVLC is loaded as separate native libraries; keep it replaceable and do not statically link it. For distribution, retain the applicable license/source notices for the exact LibVLC version shipped, verify the AAR's license and bundled components, and review codec patent obligations for target markets. Source: [VideoLAN VLC for Android](https://code.videolan.org/videolan/vlc-android) and [VideoLAN VLC](https://code.videolan.org/videolan/vlc).

The in-app attribution text is at `app/src/main/res/raw/notices.txt`.

## Future ideas

- Add a VS Code-style file sidebar that can browse all file types.
- Add an option to open the current working directory.
- Explore cross-device content access, similar to Lenovo Smart Connect.
