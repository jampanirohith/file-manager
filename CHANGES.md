# Change report — viewer experience pass (v1.8)

Scope: `file_viewer_complete_change_spec.md` (Office opening, PDF, zoom, image, video, menus, theme, 7z). No file-manager features were added, the architecture was not rewritten and nothing was migrated to Compose. The previous pass's report follows this one, unchanged.

## Status at a glance

| Check | Result |
|---|---|
| JVM unit tests (own harness, see README "Verification status") | **483 pass, 0 fail** (384 existing + 99 new) |
| Whole app compiles | Yes, with the Kotlin compiler against `android.jar` + hand-written AndroidX / LibVLC stubs (audio viewer and playback service excluded) |
| `./gradlew assembleDebug`, release build, Android lint | **Not run** (no Android SDK / Google Maven in the build container) |
| Device / emulator, TalkBack, real WebView / `PdfRenderer` / LibVLC output | **Not run** |
| `PinchLayoutInstrumentedTest` | Type-checks; **not run** |

## What changed

**Theme (one look everywhere).** One accent: the teal "secondary" and link colours are gone, links and highlights use the same violet as everything else, in light and dark (`colors.xml`, `values-night/colors.xml`; `NoBlueThemeTest` and `ThemeContrastTest` still pass). `MainActivity` now follows the chosen appearance like every other screen (it was a plain `Activity` and ignored it). The Office viewer no longer swallows theme changes (`uiMode` removed from its `configChanges`), so its pages re-draw in the new colours. New UI (PDF page indicator, notes button, large-text position read-out, 7z password and progress dialogs) takes its colours from the shared palette only.

**Office.** Files are probed once per open (`FileTypeDetector.FileProbe`): seekable providers use the ZIP directory, pipe-only providers are streamed through a bounded, cancellable sniffer (`io/ZipSniffer`, nothing written to disk) instead of silently becoming "generic ZIP". The viewer has fixed layouts (pages / one slide at a time / real-width grid), no layout, zoom-reset, go-to or about rows (More = common file actions), and a Notes button that exists only on slides with notes. Opening is staged and cancellable with per-stage timings and the failing stage logged (`office/OfficeDiagnostics`). Failures are told apart: password-protected modern files (an OLE2 container with a `.docx` / `.xlsx` / `.pptx` name) say so, genuine `.doc` / `.xls` / `.ppt` say "older format", a ZIP that lost its directory is "damaged", a 0-byte file is "empty", encrypted OpenDocument is recognised from its manifest. A generated corpus (python-docx / openpyxl / python-pptx / LibreOffice, ODF conversions, wrong or missing extensions, truncated and fake files) ran through the renderers with no defects found, so the opening problems fixed here are routing, failure classification and cancellation races, not renderer crashes; renderer behaviour on real-world files is still the main unknown.

**PDF.** Opening is progressive: only page 1 is measured before the view appears; the remaining page sizes are learned lazily (the page about to be drawn first, the rest nearest-first when idle) and the text layer is built on its own thread. Previously every page was opened and the whole document structure parsed before anything showed. A re-layout puts the reader back on the same page and fraction (`PdfLayoutMath`, `PdfSizeTable`). One automatic fit-width layout (no Fit / Relative / Page modes), no thumbnails, contents, go-to-page, reset-zoom or layout rows: More holds Print plus the common actions. A right-edge scroll handle (48 dp touch target, excluded from the system back gesture while visible) carries a "12 / 345" indicator beside it; it is drawn in the app's surface colours, fades with the handle and is not a touch target. Stale renders are discarded, out-of-memory retries instead of disabling rendering, `ACTION_SCROLL_FORWARD/BACKWARD` give TalkBack page navigation, a pipe-provider copy can be cancelled. Search distinguishes "Preparing…", "unavailable" (unreadable structure) and "no readable text".

**Zoom and text.** `PinchLayout` was rewritten: the scale detector sees every event exactly once (in `dispatchTouchEvent`), interception only decides ownership, parents are told not to intercept during a pinch and the flag is always released (up, cancel, focus loss, detach). Text size is a relative scale (`text/TextScale`, 75 %–300 %, old absolute sizes converted on first read) and the 200 % ceiling is gone; the reading anchor (top line and fraction) is captured when the pinch starts and restored in the same layout pass; very large texts re-lay out when the fingers lift. The very-large-text reader pinches too (re-binds visible rows only, keeps the first visible line's pixel offset) and its position read-out/scrubber now floats and fades. Removed: text size sheet, +/- rows, go to line/row, open link row (links are tappable in place, in code views too, and still ask first).

**Image.** One fit (whole picture on screen); no fit menu. One contextual *Browse folder* row for a lone picture (the folder picker when the app may not read the folder). A swipe to the next picture counts only if the picture was already against that edge when the finger landed.

**Video.** Full screen from the first frame; showing controls never brings the system bars back (they re-hide on resume, focus and leaving PiP). The picture may extend behind a cut-out and every overlay is placed in the safe area. The sideways-vs-vertical decision is made once from total travel (`VideoLogic.decideAxis`), so brightness / volume swipes can't become seeks; scrub speed scales with duration. Aspect: Fit and Fill only (saved Stretch / 16:9 / 4:3 / original read back as Fit). Audio-track row only when there is a choice, previous/next in the top bar only for real collections, no full-screen dim, controls hide after 2.4 s.

**7z.** `.7z` is a new file type with its own activity on a shared archive browser (`ArchiveViewerActivity`; ZIP moved onto it behind `ArchiveBackend` with the same behaviour). `SevenZBackend` uses Commons Compress through a read-only channel over the existing `RandomAccess` (no archive in memory), one reader at a time, byte counting and the existing `ArchivePolicy` limits, a 128 MB decoder-memory ceiling, password kept only as a wiped char array, symlinks written as plain files, hostile paths skipped. Extraction rules live in `ArchiveExtractor` and are unit-tested against an in-memory destination and real archives. New dependencies: `commons-compress:1.28.0` (latest stable in Apache's release catalog) and `xz:1.12`.

## Decisions that need the owner

1. **Two new dependencies** (Apache-2.0 / 0BSD); listed in the README and in-app notices. Release builds are not minified, so no R8 rules were needed; revisit if you enable R8.
2. **AndroidX PDF was not adopted** (beta, needs a platform extension API 28–31 lack); the existing renderer was made progressive instead.
3. **Saved preferences are not migrated except text size**: stored PDF fit, image fit, Office layout and video aspect values other than Fit/Fill are simply ignored.
4. **7z limits**: PPMd, Zstandard and multi-part archives are reported unsupported; this follows the library and is not a bug.

## Not verified

Everything about touch feel, smoothness, rendering and appearance; Gradle build and lint; the pinned library versions (tests ran on Commons Compress 1.25.0 / XZ 1.9); behaviour on cut-out devices, PiP and TalkBack; real-world Office files beyond the generated corpus; the instrumented pinch test. The README has a device checklist for each.

## Files

Added: `archive/{ArchiveBackend,ArchiveExtractor,RandomAccessChannel,SevenZBackend,ZipBackend}`, `ArchiveViewerActivity`, `SevenZViewerActivity`, `io/ZipSniffer`, `office/OfficeDiagnostics`, `pdf/PdfSizeTable`, `text/TextScale`, `tools/make_7z_fixtures.sh`, `app/src/test/resources/seven_z/*`, `PinchLayoutInstrumentedTest`, and tests `archive/{SevenZBackendTest,ArchiveExtractorTest,ZipBackendTest,RandomAccessChannelTest}`, `io/ZipSnifferTest`, `text/TextScaleTest`, `office/{OfficeRoutingFailureTest,OfficeDiagnosticsTest}`, `pdf/PdfSizeTableTest`, plus new cases in `PdfLayoutMathTest`, `VideoLogicTest` and `FileClassifierTest`.

Rewritten or heavily modified: `PinchLayout`, `PdfDocView`, `PdfSession`, `PdfLayoutMath`, `PdfViewerActivity`, `PdfContents`, `OfficeViewerActivity`, `OfficeFailure`, `FileTypeDetector`, `MainActivity`, `TextViewerActivity`, `LargeTextActivity`, `ImageViewerActivity`, `ZoomImageView`, `VideoViewerActivity`, `VideoLogic`, `ZipViewerActivity`, `ViewerStateStore`, `FileClassifier`, `FileType`, `ViewerRouter`, `AndroidManifest.xml`, colour resources, build files, README, notices.

---

# Change report — File Viewer reliability and UI pass

Scope: the items in `File_Viewer_Reliability_and_UI_Improvement_Plan.md`. No file-manager, sidebar or cross-device features were added, the architecture was not rewritten, and nothing was migrated to Compose.

## Status at a glance

| Check | Result |
|---|---|
| `:app:testDebugUnitTest` | 384 tests, 0 failures, 2 skipped (`OfficeCorpusTest`, `OfficeHtmlDumpTest`: env-gated by design) |
| `:app:assembleDebug` | Succeeded |
| `:app:lintDebug` | 0 errors, 166 warnings (9 errors before this pass, all fixed) |
| Run on a device / emulator | **Not done** — none was available |

Everything below that concerns touch behaviour, rendering quality, smoothness or accessibility with a screen reader is implemented and compiles, but has **not** been seen running. See "Not verified".

## P0 — Back, close and task behaviour

- `BackPolicy` (new) installs one back handler per viewer with explicit layers, highest first: dialog → sheet → search → selection → in-viewer navigation → close. `BackPolicy.up()` / `close()` give the toolbar arrow the same result as the system Back gesture.
- `RouteSupport` (new) and `MainActivity` do type detection off the main thread with a `GenerationToken`, so a late result from an earlier open can no longer navigate after a newer one or after the activity finished. Permission grants for the incoming URI are carried to the viewer.
- Viewer activities use `documentLaunchMode="intoExisting"` and `autoRemoveFromRecents`, and finish themselves so Back returns to the app that sent the file.
- `ShareCache` (new) replaces the stale-cache behaviour for shared files; `SharedTextStore` retries deletes that failed earlier and gives up only 30 days after expiry (`TempShareRecords.survivors`).
- `Redact` (new) removes file names, URIs and exception text from logs and from user-visible messages.
- The root cause of the "Back doesn't return" report was found by code review, not reproduced on a device.

## P1 — Office rendering and failures

- New format table (`OfficeFormats`): DOCX/DOCM/DOTX/DOTM, XLSX/XLSM/XLTX/XLTM, PPTX/PPTM/PPSX/PPSM/POTX/POTM, ODT/OTT/ODM, ODS/OTS, ODP/OTP. DOC/XLS/PPT/RTF/XLSB are recognised and reported as not rendered. Detection prefers package contents over name and MIME type.
- Renderers (`Html.kt`, `OdfRenderer.kt`, `PptxRenderer.kt`, `XlsxReader.kt`, `XNode.kt`, `OfficeDocument.kt`, `OfficeAndroid.kt`) were repaired against fixtures generated with python-docx / openpyxl / python-pptx / LibreOffice (`tools/make_office_fixtures.py`, `app/src/test/resources/office`).
- `OfficeFailure` (new) classifies failures: not a package, encrypted, damaged, unsupported, empty, too large, access, I/O, renderer, WebView. Each gets plain wording and only the actions that can work: text view (only when text can be extracted), open with another app, Retry (only for I/O and WebView), redacted details. No stack traces, no fallback loops.
- The Office viewer no longer has a bottom dock.

## PDF viewer

- No persistent dock and no permanent zoom buttons; a minimal top bar that hides with a tap; a page pill that appears while scrolling and fades; fit-width default (`PdfLayoutMath`); pinch zoom; search on demand; floating text-selection menu; outline, thumbnails and print kept in the overflow menu.
- `PdfDocView` / `PdfSession` / `PdfLayoutMath` were adjusted for the above, and `PdfLayoutMathTest` extended.
- Reference points used: Google's PDF viewer and Android's own document viewers (minimal chrome, content first, fit-to-width default).

## Video and audio

- Video: immersive player; tap to show or hide controls, auto-hide while playing; one centre control row (previous/next only when a queue exists); one seek bar with times; one settings sheet for speed, subtitles, audio track, aspect ratio, rotation, picture-in-picture and screen lock; the duplicate speed/aspect/orientation chips removed; lifecycle and PiP clean-up tightened.
- Audio: the options pill is gone; queue, speed, sleep timer and stop live in a single menu; the background `PlaybackService` is unchanged in behaviour.

## Other viewers

- `ViewerDock` was deleted from the image, text, HTML, ZIP/CBZ, hex and document viewers; their capabilities moved to the top bar, the overflow menu or a sheet. `HintPill` (small transient hint) was extracted from it.
- Image: collection navigation, rotate, fit toggle, zoom accessibility actions, folder suggestions as a banner. Text: display sheet, search as a toolbar action. HTML: page menu, a proper empty/error state. CBZ, hex, large-text, ZIP: friendly failure screens, 44–48 dp controls.
- `ViewerUi` gained `fade()` and a structured problem screen used by every viewer's failure state.

## Security, limits and housekeeping

- SVG input is bounded to 4 MB (`BoundedRead`); larger files get an explanation rather than a crash.
- HTML folder grants are reference-aware (`GrantPolicy`, `ViewerStateStore`): a grant is released only when no remembered document still uses the folder, and the oldest are evicted beyond 24.
- Manifest: `INTERNET` declared (see decisions); `MANAGE_EXTERNAL_STORAGE` documented and kept; package-visibility `<queries>` for the all-files settings screens; `ManifestPermissionsTest` guards the permission list, the absence of a launcher, and the exported components.
- `gradlew` is executable; README rewritten (versions, formats, permissions, verification status).
- Lint errors fixed: missing `@RequiresApi`, a Media3 constant, an unstable-API opt-in, byte-order-mark escapes in source, `AppCompatCustomView` suppressions with reasons, and `performClick` overrides.
- Theme and colour resources were tidied to one set of rules (top bar height, surfaces, text contrast).

## Decisions that need the owner

1. **`INTERNET`** — the merged manifest previously had only `ACCESS_NETWORK_STATE`, so the HTML viewer's "Allow online resources" switch could never load anything. I declared `INTERNET` for that opt-in only. If you prefer a fully offline app, remove the permission *and* that switch.
2. **`MANAGE_EXTERNAL_STORAGE`** — kept so a single photo can be swiped with its folder neighbours; it is optional and nothing reads storage until the user enables it. Google Play restricts this permission; for a Play build remove it and rely on the folder picker (or a MediaStore query).
3. **`PlaybackService` stays exported** — required by Media3 session clients; lint's `ExportedService` warning is accepted.

## Not verified

- Nothing was installed or run on a device or emulator. Unconfirmed: gesture feel and smoothness of the PDF viewer, text-selection handles, WebView rendering of Office/HTML pages, LibVLC playback, picture-in-picture, rotation and split-screen, TalkBack output, and the visual polish of every screen.
- The single-slide vertical centring added to the Office slide renderer was not looked at in a browser after the last edit.
- The Back-bug fix is based on reading the code.
- Real-world documents beyond the generated fixtures were not tried; `OfficeCorpusTest` is there to run over your own set (see the test's header for how).
- 166 lint warnings remain (mostly `UseKtx` style hints and dependency-version notices).

A device checklist is in the README.

## Files

Added: `BackPolicy`, `HintPill`, `Redact`, `RouteSupport`, `ShareCache`, `office/OfficeFailure`, `office/OfficeFormats`, `util/BoundedRead`, `util/GrantPolicy`, `res/drawable/ic_timer.xml`, `tools/make_office_fixtures.py`, `app/src/test/resources/office/*`, and tests: `BackPolicyTest`, `ManifestPermissionsTest`, `OfficeTextExtractTest`, `RedactTest`, `RouteSupportTest`, `ShareCacheTest`, `TempShareRecordsTest`, `office/OfficeCorpusTest`, `office/OfficeFailureTest`, `office/OfficeFixtureTest`, `office/OfficeFormatsTest`, `office/OfficeHtmlDumpTest`, `util/BoundedReadTest`, `util/GrantPolicyTest`.

Removed: `ViewerDock.kt`.

Modified: `AndroidManifest.xml`, `README.md`, `colors.xml`, `themes.xml`, and in `app/src/main/java/com/example/universalviewer/`: `CbzViewerActivity`, `CodeTextView`, `CsvParser`, `DocumentViewerActivity`, `DownloadsWriter`, `FileClassifier`, `FileTypeDetector`, `HexViewerActivity`, `HtmlViewerActivity`, `ImageViewerActivity`, `LargeTextActivity`, `MainActivity`, `MediaViewerActivity`, `MiniXml`, `OfficeText`, `OfficeViewerActivity`, `PdfViewerActivity`, `PinchLayout`, `PlaybackService`, `ShareNaming`, `SharedTextStore`, `SheetPanel`, `TextViewerActivity`, `VideoViewerActivity`, `ViewerRouter`, `ViewerStateStore`, `ViewerUi`, `ViewerUtils`, `ZipViewerActivity`, `ZoomImageView`, `office/{Html,OdfRenderer,OfficeAndroid,OfficeDocument,PptxRenderer,XNode,XlsxReader}`, `pdf/{PdfDocView,PdfLayoutMath,PdfSession}`, `text/JsonFormatter`, and the test `pdf/PdfLayoutMathTest`.
