# Change report — File Manager 3.6 (final build): faster everywhere, a calmer look and a new font, save offline, several Google accounts, tabs and screens that fit any window

Scope: everything in your messages of this round, in order. (1) Finalise: remove the Drive help and other leftovers, zoom the folder view out and make the whole app look good, faster images on Home with everything loaded and its structure saved on the phone, the stuck / not-responding bugs on other devices, tidy every visual box, let the other pictures of a folder open from one picture, smoother animations, better speed. (2) A clean README, a terms of service and (added by me, Google asks for it too) a privacy policy. (3) "Don't skip anything." (4) A new font. (5) Offline access for folders and other devices from the three-dot menu, and the three-dot menu that looked broken when a file is selected. (6) More than one Google account, the email on the storage card, a better-looking Home, the "I open one storage and another opens" bug, the tab bar in landscape, and no visual bugs in floating, landscape or portrait windows.

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful** |
| `aapt2 dump badging` of the built APK | package **com.filemanager.app**, label **File Manager**, version **3.6 (18)** |
| JVM unit tests | **926 run, 0 failed, 2 skipped** (48 new; the 2 skips were already skipped before) |
| `./gradlew :app:lintDebug` | **0 errors**, 252 warnings (3.5 had 243; the new ones are style notes such as `SetTextI18n` and `NotifyDataSetChanged`) |
| The app on a phone or tablet, how any screen, animation or window size looks, two real devices, a real Google account | **NOT DONE here**: there is no device, emulator, second phone or Google account in this environment. What you will see is built from code and tests, not from looking at it |

## 1. Final clean-up

- **Drive help is gone** (`DriveHelp.kt`, its row in Settings, its button in *Add storage* and in the sign-in failure dialog). The two facts it showed (package name and the SHA-1 of the signing key) are still in *Settings, About, Diagnostics*, and the README explains how to register the OAuth client. The error text for a missing client now points to that.
- **Licences are readable in the app**: *Settings, About, Open-source licences* shows `notices.txt` (it was in the project but nothing displayed it), now including the typeface's licence.
- **Docs:** a rewritten `README.md`, `TERMS_OF_SERVICE.md`, `PRIVACY_POLICY.md` and `docs/DEVICE_CHECKLIST.md`. The legal files have **marked placeholders** for your name, email, jurisdiction and public URLs, because I cannot know them.

## 2. Look

- **Font:** Plus Jakarta Sans (five weights bundled, SIL Open Font License 1.1) as the one typeface of every screen, dialog, menu and viewer; the old system sans-serif calls were replaced everywhere (`UvFont`). If the font cannot load, the system font is used.
- **Folder view zoomed out:** list rows 56 dp with a 40 dp icon and 15.5 sp names (they were larger), grid names 12 sp, softer corner radii, album names 14.5 sp, thinner dividers, smaller group headings. Columns now follow the window: albums 3 to 7, videos 4 to 12, grid 3 to 9.
- **Home redesigned** (not just for your screenshots): storage cards have a tinted icon tile, the name in bold (the **email address** for a Google account), one line `status · total`, the amount on the right and a thin bar. On a window of 600 dp or more cards sit two to a row and the categories in a single row of six; on 860 dp or more Home is two panes (storages on the left, categories and Recently deleted on the right). The layout is chosen from the **window** width, so a floating or split window rearranges itself.
- **Tabs:** the bottom bar stays on a phone in portrait; in landscape, on a tablet and in any wide or short window (720 dp wide, or 540 dp wide and wider than tall) the tabs move to a **side rail**, and the open tab is shown in a soft pill in both. Insets (status bar, gesture bar, camera cut-out) are handled for the rail.
- **Menus:** the three-dot menu of a selection was anchored to the full-width bottom bar and dropped *below* it (off the screen or under the gesture area). It now opens **above the More button**, clear of the bar, and scrolls when the window is short. Menus elsewhere open below the toolbar as before. Lists that are only a menu of actions (like *Add storage*) no longer keep an empty column for a tick.

## 3. Windows: landscape, tablet, floating, split-screen

Checked every place that took its size from the **screen** instead of the **window**, and fixed: Recently deleted (width cap), error screens, the image viewer's banner, Markdown table cells, the music player (it was laid out once; now it re-lays out on rotation and sits **side by side** in landscape: artwork left, controls right), the comic viewer (continuous mode re-measures its pages after rotation), Home, Browse columns and the new tab rail. Decode budgets still use the screen size on purpose (they only limit memory).

## 4. Speed, and the images on Home

What I searched and read: Android's *Optimize bitmap memory* and *Generate media thumbnails* guides and the RecyclerView *prefetch* article (links below). The root causes I found in this code, and what changed:

- **Category lists** checked every file on disk (`canonicalFile`, `isFile`) and asked MediaStore again on every visit. Now one pass without per-file checks, and the **structure of every category is saved on the phone** (`CategoryIndex`): the first screen after a start comes from one small file, the real list is read in the background and replaces it only if something changed (a signature compares them, so an unchanged gallery costs no write). **Warm-up after start** reads every category in the background (and warms the thumbnail workers) before you open them. *Settings, Clear temporary files* also clears it.
- **Thumbnails:** a disk cache for local pictures too (160 MB, with the "touched" time written at most every 6 hours instead of on every hit), a **newest-first (LIFO) queue** so what is on screen loads before what you scrolled past, smaller decode sizes, and fewer per-bind allocations in the adapter (shared outline providers, the ripple is reassigned only when the selection changes).
- **Dates:** a date formatter was built on every row; now cached.
- **Lists:** `setHasFixedSize`, a bigger view cache, fewer redraws.

## 5. Other devices: the stuck and not-responding bugs

- **Cause:** a remote file was downloaded on the **one thread that also lists folders**, so a single slow file froze every other open and listing; opening a remote folder waited for a live listing and a live "stat" (30 s timeouts in total) before showing anything; and a remote picture was opened alone, with no neighbours.
- **Fix:** opening a file runs on its own pool (`openPool`, 3 threads) with a **progress bar and Cancel**; a remote folder shows its **saved view at once** and checks the other device in the background; the listing timeout is 15 s per page; per-file locks stop two opens of the same file from downloading it twice; a `RemoteContentProvider` (authority `<package>.remote`) lets viewers read a remote file lazily.
- **Opening a picture inside a folder opens the others:** the pictures of the folder (up to 300 around the one you opened) go to the viewer as a collection, also for another device and for Drive.

## 6. Image viewer and animations

The old page turn faded the picture out, swapped it and faded the next one in. Now it is a real pager: the next picture is **decoded ahead** (the two neighbours, at screen size, on their own thread, kept in a small memory cache), and while you drag, the current picture and its neighbour **move together with your finger**, with no dimming or scaling; on release both glide the rest of the way and the neighbour becomes the page without a blank frame. The full-size decode replaces the quick one in place, **without resetting your zoom**. At either end of the folder the picture resists. Dragging down still closes it. Arrow keys and accessibility steps use the same slide.

## 7. Save offline

- *More → Save offline* on a selection, and *Save this folder offline* in a folder's top-right menu, for **other devices and Google Drive**. It plans first (lists everything, saves the folder listings and the folders on the way from the top, checks free space), then downloads as a queued job with notification, progress, **Cancel** and Retry. A copy is written as `.part` and renamed when complete.
- **Offline use:** saved files open without any connection, saved folders browse from the top with an "Available offline" note, and a saved file wins over a stale temporary copy. Saved files carry the pin mark in lists.
- **Updating:** *Update offline copy* fetches only files whose size or date changed and forgets what the source no longer has. *Remove offline copy* frees the space. *Settings, Saved offline* lists every item with its size and removes one or all.
- **Bug found while testing:** removing a device or Drive account left the copies inside its saved folders on disk. Fixed (and tested).
- Copies are never trimmed by the app and are **not** removed by *Clear temporary files*.

## 8. Several Google accounts, and "another storage opens"

- **Only one account could be added** because Google's authorisation silently reuses the first approved account when none is named. Adding now starts Google's **account chooser** (it always shows, with "Add another account"), then the consent screen for the chosen account. Adding the same address twice says so.
- **Each account shows its email** as the storage name (Home card, Browse list, Settings), with "Google Drive" under it.
- **Wrong storage opened:** a Home card opened Browse first and then asked for the folder; when that storage was not registered (a card drawn just before it went away, or a Drive id whose capital letters differed between the card and the provider) the request was dropped silently and Browse showed its **previous place**. Now the storage is checked first ("That storage isn't available right now"), Drive ids use one lower-case form everywhere, and Browse is shown only after the folder is opened.

## 9. What I could not check

- **How anything looks or feels**: the Home layouts, the rail, the pill, the menu positions, the image pager and every animation are checked by compiling, unit tests and reading the code. Layout arithmetic is tested; pixels are not.
- Floating-window and split-screen behaviour on a real device; rotation of every screen.
- Offline saving of real Drive files, two real devices, a real second Google account, the account chooser itself (it is Google's screen).
- Whether the "other storage opens" bug had other causes on your devices; the ones I found are fixed, but I could not reproduce it.
- Battery behaviour of the always-on sync, SD card hot-plug, release build with R8.

## Needs you

1. Install 3.6 (same package as 3.5, so it updates in place). Go through `docs/DEVICE_CHECKLIST.md`, especially Home in landscape and in a floating window, the selection menu, the image swipe and Save offline.
2. Fill in the **placeholders** in `PRIVACY_POLICY.md` and `TERMS_OF_SERVICE.md` (name, email, date, jurisdiction, public URLs), publish them at public URLs and give those URLs to the OAuth consent screen. Choose a licence for the project and add a `LICENSE` file (the README marks the spot).
3. If the Drive OAuth client for `com.filemanager.app` is not registered yet, follow the README's *Google Drive set-up*; no change is needed for 3.6 itself.
4. If anything still looks wrong, send a screenshot and *Settings, About, Diagnostics*.

## Sources

- [Android Developers, Optimize bitmap memory](https://developer.android.com/topic/performance/graphics/cache-bitmap): keep decoded bitmaps in a memory cache sized from available memory, and a disk cache for what is expensive to decode again.
- [Android Developers, Generate media thumbnails](https://developer.android.com/social-and-messaging/guides/media-thumbnails): ask the system for a thumbnail of the size needed instead of decoding the full file.
- [Medium (Google Developers), RecyclerView prefetch](https://medium.com/google-developers/c2f269075710): the list prepares the next items ahead of the scroll; keep bind cheap.
