# File Viewer

An Android app that opens files shared or handed off by other apps. It has no launcher activity by design; use Android's **Open with** or **Share** actions to open a file in File Viewer.

- **Application ID:** `com.example.universalviewer`
- **Version:** 1.7 (`versionCode` 8)
- **Minimum Android:** API 28
- **Compile/target SDK:** API 37
- **Language:** Kotlin

## Build

1. Open this repository's root folder in Android Studio.
2. Install Android SDK Platform 37 and a compatible JDK, then allow Gradle sync to finish.
3. Build with **Build → Make Project**, or run `gradlew.bat :app:assembleDebug` on Windows (`./gradlew :app:assembleDebug` on macOS/Linux).
4. Run JVM unit tests with `gradlew.bat :app:testDebugUnitTest` (or `./gradlew :app:testDebugUnitTest`).

The checked-in Gradle wrapper uses Gradle 9.6.0. Dependencies are resolved from Google Maven and Maven Central, so the first build needs network access. Android Gradle Plugin 9.0.0 and SDK 37 compatibility should be confirmed in the installed Android Studio/SDK environment.

## What it opens

| File type | Viewer |
|---|---|
| Images | Image viewer with collection browsing, rotation, and zoom |
| Video | LibVLC playback with subtitles, playback controls, and picture-in-picture |
| Audio | Media3 playback service, queue, and sleep timer |
| PDF | Platform `PdfRenderer` with text search, selection, outline, and page controls |
| HTML | WebView with static, interactive, and source modes |
| Text, code, Markdown, JSON, CSV/TSV | Searchable text and format-specific views |
| ZIP / CBZ | Archive browsing; ZIP extraction includes path and size limits |
| DOCX, XLSX, PPTX, ODT, ODS, ODP | In-app layout-aware Office rendering |
| Other and unknown files | File information, text fallback, or paged hex viewer |

The app accepts `VIEW`, `SEND`, and `SEND_MULTIPLE` intents. It requests access to related files through Android's system folder picker when needed. Per-document viewing state is stored privately and pruned over time.

## Project layout

- `app/src/main/` — Android app source, manifest, and resources
- `app/src/test/` — JVM unit tests and test fixtures
- `gradle/libs.versions.toml` — plugin and library versions
- `gradle/wrapper/` — checked-in Gradle wrapper

## Verification status

The project notes record 266 JVM tests passing on a previous source baseline. Later source changes were not covered by that run. For the latest changes, source-level XML/resource checks and PDF layout/selection smoke checks were recorded as passing. A current Gradle build, lint run, instrumented test, and device/emulator run have not been completed. Treat Android UI behavior, real dependency/API compatibility, and playback as unverified until built and tested in Android Studio on a device or emulator.

## Known limitations

- Markdown math is approximate; relative images are not loaded, and large documents may open as source.
- CSV and JSON parsing use bounded in-memory input rather than streaming.
- Legacy Office formats, EPUB, and some archive formats are not rendered in-app.
- Office layout, PDF rendering, codec behavior, and large-file performance need testing with real documents and devices.
- Music queue state is not restored after the playback process is killed.

## Dependencies and third-party notices

| Library | License | Use |
|---|---|---|
| AndroidX (AppCompat, Core-KTX, RecyclerView, DocumentFile) | Apache-2.0 | UI, theme, and folder access |
| Material Components for Android | Apache-2.0 | Theme components |
| AndroidX Media3 1.7.1 | Apache-2.0 | Music playback and media session |
| LibVLC for Android (`org.videolan.android:libvlc-all:3.7.6`) | LGPL-2.1-or-later | Video playback |
| Kotlin standard library | Apache-2.0 | Language runtime |

PDF rendering, image decoding, and HTML display use Android platform components. The app's PDF structure reader, Markdown parser, JSON/CSV/XML/RTF/Office readers, archive policy, hex and large-text readers, and code lexer are project code.

LibVLC is developed by VideoLAN. This app is not affiliated with or endorsed by VideoLAN and does not use VLC branding. LibVLC is loaded as separate native libraries; keep it replaceable and do not statically link it. For distribution, retain the applicable license/source notices for the exact LibVLC version shipped, verify the AAR's license and bundled components, and review codec patent obligations for target markets. Source: [VideoLAN VLC for Android](https://code.videolan.org/videolan/vlc-android) and [VideoLAN VLC](https://code.videolan.org/videolan/vlc).

The in-app attribution text is at `app/src/main/res/raw/notices.txt`.

## Future ideas

- Add a VS Code-style file sidebar that can browse all file types.
- Add an option to open the current working directory.
- Explore cross-device content access, similar to Lenovo Smart Connect.
