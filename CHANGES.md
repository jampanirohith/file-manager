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

---

# Previous report (3.5) — File Manager 3.5: the tablet can reach the phone, the package is now com.filemanager.app, category screens like your reference, always-on sync, faster storage loading

Scope: everything you asked in this round, in order. (1) "I can see the files of my Android 16 tab in my phone but not the other way, here is the logcat"; Home with other storages below each other; "I still see the package name as universal ... not filemanager"; tablet UI; "the app is getting stuck when opening a file". (2) "Images, videos etc. on Home should always display the files in the specific device" with your four reference screenshots. (3) "music and audio files should also have thumbnails, that is artwork". (4) "The app should always sync all the time". (5) "There are size issues on my mobile ... remove Other and Archives from the home screen". (6) "Solve all the things I told from the start". (7) Your last message: "few bugs while loading storage devices and storage space, search online, implement all the things which can improve the performance".

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful**. `aapt2 dump badging`: package **com.filemanager.app**, label **File Manager**, version **3.5 (17)** |
| JVM unit tests | **878 run, 0 failed, 2 skipped** (46 new; the 2 skips were already skipped before) |
| `./gradlew :app:lintDebug` | **0 errors**, 243 warnings (3.4 had 245) |
| Real sockets in the tests | Pairing and browsing between two hubs, the new "allow this device?" request, sync with the app closed, and the video address timing out / failing, all over real TCP on one machine |
| The app on a phone or tablet, how any screen looks, two real devices, a real video, Drive | **NOT DONE here**: there is no device, emulator, second phone or Google account. What you will see on screen is built from the code and tests, not from looking at it |

## 1. Tablet could not see the phone (your logcat)

**What the log showed.** On the tablet you tapped a video; the video screen stayed black for about 11 seconds until you pressed Back, and the player (VLC) then logged "cannot peek". There was no crash and no error: the player was waiting on an address that never delivered a byte, and nothing ever gave up.

**Why the tablet could not use the phone while the phone could use the tablet.** A phone only listened for other devices while "Make this device available" was on (or while a code was shown), so the tablet found nothing to connect to; and when you showed the QR code on one device, it never learned where the scanning device was, so it could not find it again later.

**What changed**
- **A paired device can always reach this one while the app is open** (it listens whenever a screen is showing and a device is paired). If the other device tries to browse it while it is not sharing, File Manager asks you: **"Allow <device> to browse this phone?"** Allow turns sharing on, and the other device's already-open connection starts working without reconnecting. "Not now" asks again after 5 minutes at most; an unanswered question expires after 10.
- **Pairing teaches both phones where the other is**, whichever showed the code.
- **Common Storage keeps the phone listening all the time** (section 4).
- **A video that does not start now fails with a reason** instead of a black screen: the loopback address answers 504 if the other device sends nothing in 20 s and 502 if it cannot open the file; the first bytes are read before any player starts; and the video screen gives up after 30 s and says why. The "requestLayout() improperly called" warning in the same log is fixed (the player controls are only arranged when the size really changed).
- The messages say what to do: "Open File Manager on <device> (on the same Wi-Fi) and try again", or, if it is open, that it is asking its owner now. Settings, Diagnostics lists the last problem per device and any pending request.

**Limit you must know.** The phone has to be **reachable**: File Manager open on it, or "Make this device available" on, or Common Storage syncing. With the app closed and none of those on, nothing on the phone is listening, and no app can change that without a running service. Not tested with two real devices.

## 2. Package name and look of the app list

`applicationId` and namespace are now **`com.filemanager.app`** (it was `com.example.universalviewer`, which is what Android showed). Source folders, theme names, the log tag and the Gradle project name were renamed too. **Consequences:** it installs next to the old app (uninstall the old one), and pairings, the identity key, Drive sign-in and settings start fresh; the Drive OAuth client must be registered for the new package name with your key's SHA-1 (Settings, Diagnostics, Drive sign-in help shows both). The hidden folder `.UniversalFiles` and the network service name were kept on purpose so existing Common Storage files are found.

## 3. Home

- **Other storage and devices are one full-width card per row**, below each other (the first row is still only this phone and the SD card).
- **Six categories in two rows of three** (Images, Videos, Audio, Documents, Downloads, APKs). **Archives and Other are gone from Home.** Three to a row gives each label room on a narrow phone.
- Home no longer rebuilds identical cards, no longer goes back to "…" on each visit, and counts the categories only when the media index says something changed (or every 2 minutes).

## 4. Always sync

While Common Storage is on and a paired device shares it: the phone **listens all the time**, discovery stays on, a sync runs **every 45 seconds**, 5 seconds after any change, and when the app opens; background sync runs every **15 minutes** (Android's minimum) when the app is not running. Android only allows this with a visible notification, so there is one: "Keeping your devices in sync" (or "Available to your paired devices" with Turn off, when sharing is on). Settings says Common Storage syncs by itself.
**Limits:** same Wi-Fi only; not started after a phone restart until you open the app once; battery-saving settings on some phones can still stop the service, and then it resumes when the app is opened.

## 5. Category screens like your reference (this device's files only)

Every category reads **this device's own files from every storage of this device** (phone, SD card, USB), never another device's or Drive's.
- **Photos:** albums, 3 per row, rounded covers with the album name and the number of pictures under them; Camera and Screenshots first; an album opens its pictures as a grid; no count or sort row on the album list.
- **Videos:** 4 columns edge to edge, the length ("00:19") on each video, "N items in total" and the sort row; a list / grid button in the top bar.
- **Documents:** tabs **All / DOC / XLS / PPT / PDF / TXT**, rows like "8.0 MB | 6 Feb 2025" (this year's files show "6 February"), and when sorted by size the headings **"1 MB–10 MB"** and so on.
- **Audio:** rows with the **song's artwork** (the picture inside the file, else a cover picture in its folder: cover, folder, album, front, artwork in jpg, png or webp, else the music icon). Songs on a paired device send their artwork too. Artwork is cached on disk.
- **Not done:** the fast-scroll handle at the right edge of the lists, and the **OFD** tab (a Chinese document format; OFD files fall under TXT). Everything above is from the code and tests; **not seen on a screen**.

## 6. Size issues on your phone

Text now follows the system font size only up to **1.2x** (and not below 0.85x) on every screen, so a large font setting no longer pushes the fixed-height cards, tiles and bars out of shape; Home's labels shrink to fit; a rotation or window resize on the tablet is handled (column count and margins are worked out again). **Not done:** a different layout for very large "display size" settings; I could not see your phone, so if something still looks wrong, send a screenshot.

## 7. Storage loading and space bugs, and speed (your last message)

**What I found in the code (the likely causes of the bugs you saw)**
- The list of storages was read **on the main thread** every time the app resumed, and the space of each storage was read one after another, so one slow SD card delayed every other card and the Browse list could stay on its spinner.
- Home re-read everything **three times** per resume (resume, a device answering, a sync finishing).
- Every start showed "…" until all sizes arrived; a card whose size failed stayed on "Size unavailable".
- Checking paired devices (up to 12 s when one is off) ran on the one shared background thread, so opening the hub, the listener and the sync notification waited behind it.
- A Google account's size was asked of Google on every resume.
- An SD card inserted or removed while the app was open was not noticed until the next resume; a USB drive was missed on Android 9 and 10.

**What changed**
- Sizes are read **all at once with a 4-second limit**, each card drawn the moment its own number arrives, one read per storage at a time (a stuck card cannot pile up threads), and the **last known size is kept on disk** so Home shows numbers immediately and corrects them. A removed card's size is forgotten.
- The storage list is read **off the main thread**, only when Android reports a card was mounted, ejected or removed (or after 60 s), and an unchanged list leaves everything alone. A card inserted or pulled while you look at Home or Browse shows at once; if you were inside the removed storage you are taken back to the list.
- A USB drive on Android 9 and 10 is found by its mount point; a card is measured from its own folder (the system's statistics service only handles the phone's own storage).
- Device checks, the Common Storage size and Drive sizes run on their **own threads** with their own freshness (Drive: 5 minutes, saved between runs); a device answering only redraws the cards.
- Folders are listed with **one file-system call per file instead of five**, and the item counts under folders are filled in a moment after the list appears (the first screenful is counted before). Reloading an unchanged folder no longer redraws the rows. Android's own documentation says shared storage is served through a user-space service on Android 11 and later, with the cost "especially visible in mid and low-end devices"; fewer calls is the part an app can control.
- A debug build logs main-thread file, database and network work (StrictMode), so a freeze can be found from a log.
- **Not changed on purpose:** release shrinking (R8) stays off because I cannot run a release build here; baseline profiles need a device.

## 8. Your earlier requests, where they stand

Solved and unchanged from earlier versions: the launch crash, the rename to File Manager and its icons, the black glassy theme and flat menus, the Home / Browse bar only on the storage list, copy between storages, SD card of another phone, saved folders and previews, streaming, Office / PDF / video / image viewer work. **Not solved and cannot be on Android 13 and newer:** opening Android/data and Android/obb (the system forbids it for every app; the app explains this and offers the system Files app). Two items remain open: the fast-scroll handle and the OFD tab above.

## What I could not check

- **How anything looks** (every screen above), and whether the phone-to-tablet connection now works on your two real devices.
- Always-on sync over hours, battery behaviour, and the effect of your phone maker's battery settings.
- SD card insertion/removal and USB drives (no hardware); the speed-ups are measured by reasoning and tests, not on your phone.
- Google Drive (no account here).

## Needs you

1. Uninstall the old app after trying 3.5 (new package name), pair your devices again, and register the new package name in the Drive OAuth client.
2. Install 3.5 on **both** devices, open File Manager on both, then try the tablet to the phone again: tap Allow when the phone asks.
3. If a storage card still loads wrongly, open Settings, Diagnostics and send me the text, with a screenshot.

## Sources

- [Android Open Source Project, FUSE passthrough](https://source.android.com/docs/core/storage/fuse-passthrough): FUSE storage is slower than the older design, "especially visible in mid and low-end devices"; passthrough (Android 12 kernels) covers reads and writes only.
- [Stack Overflow answer (mirror)](https://kiwix.lema.org/stackoverflow.com_en_all_2023-11/a/57126727): the system storage-statistics service works for the primary volume; other volumes are measured from their folder.
- The Android reference pages for the storage-statistics service and for volume callbacks came back without their text through my reading tool, so those two behaviours are from my own knowledge, not confirmed from the pages.

---

# Previous report (3.4) — File Manager 3.4: clean black menus, Images and Videos that open, other devices' SD cards, saved folders, previews and real streaming

Scope: your messages after 3.3 ("make everything dark black like the screenshots ... clean like a system", "the images, videos etc. on the home screen are not working", "the bottom Browse should only show phone storage", "I should be able to copy from one storage to another", "I can't see the SD card of one device on my other devices", "thumbnails and folder structure should be loaded and cached for network storage and other devices", "can we stream videos", "optimise the image viewer and the home screen", "research the buttons, keep only the wanted things", and "the bottom Browse and Home should disappear when I am seeing a storage").

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful**; the APK reports **File Manager 3.4 (16)** |
| JVM unit tests | **832 run, 0 failed, 2 skipped** (60 new; the 2 skips were already skipped before) |
| `./gradlew :app:lintDebug` | **0 errors**, 245 warnings (3.3 had 229; all are style notes such as UseKtx and SetTextI18n) |
| Real sockets in the tests | The loopback streaming server (200, 206, 416, 404, 405, 502, HEAD, seeks, 10 players at once) and a host showing two storages to a paired device (SD card browsed, read, searched, previews) run over real TCP |
| The app on a phone or tablet, how any screen looks, Drive, two real phones, a real video playing | **NOT DONE here**: there is no device or emulator, no Google account and no second phone. Everything below that is about what you will see is built from the code and the tests, not from looking at it |

## "Images, videos etc. on Home are not working"

I could not see your phone, so the cause is not confirmed. The most likely one: Android 11 and newer refuse some SQL in a media query (the old code sorted with `lower(...)` and matched extensions with `lower(_data)`), and the old code turned that refusal into an **empty list without saying so**. What changed:

- The queries use only plain columns, sorted in the app. If Android still refuses, a second simpler query is tried; if that fails too, you now get **a message with the reason** (and a line in Settings, Diagnostics) instead of an empty screen.
- **What a tile shows when you tap it:** Images and Videos open as a **grid of the pictures / videos themselves** (square thumbnails, play mark on videos, newest first). Audio, Documents, Archives and APKs open as a list of files, each with its folder under the name. **Downloads opens the Download folder** (it is a place, not a search). Every category sorts newest first until you pick another order, and "Show in folder" is in the selection menu to jump to where a file lives.
- Tapping a picture or video opens the viewer straight away, with the other pictures / videos of that list as the swipe collection.

## Browse tab and the bottom bar

- The **Browse tab opens the list of storages**: Internal storage, SD card, Common Storage, Google Drive accounts, paired devices (each with free space and, for devices, whether it is reachable). Tapping one opens it.
- **The Home / Browse bar is shown only on that storage list.** The moment you open a storage, a folder, a category or search, it is gone and the list uses the full height; it comes back when you go back to the storage list. (It is asked for when you tap, not when the list arrives, so it does not flash.)
- The three-dot menu there is **Select, Sort by, List/Grid view, Show/Hide hidden files, Refresh**; on the storage list **Add storage, Refresh**. "Locations…" and "Settings" are gone from Browse (Settings is on Home; Add storage is one button).

## Copying from one storage to another

- Select files, tap **Copy** or **Move**, and the app opens the **storage list as the destination picker** ("Copy to" / "Move to"): choose Internal storage, the SD card, Common Storage or a Drive account, open the folder, and tap the paste bar. "This folder" is the first row so you can drop into the folder you came from. Storages that cannot be written to are shown dimmed with the reason.
- **Another phone is read-only by design** (nothing in the protocol can change its files), so you can copy **from** it **to** your storages, but not **to** it. To get a file onto another device, copy it into **Common Storage**, which syncs to your paired devices.
- Moving from a read-only place is not offered (it needs Delete); Copy is.
- Checked in the tests: folder trees, name clashes (keep both, replace, skip), cancel half way (the half-copied folder is removed), a read-only source (original kept), and a big folder now lists its destination **once per folder** instead of once per file, which matters for Drive.

## Other devices: SD card, saved folders, previews

- **The SD card of another phone now shows** (both phones need 3.4): a phone with more than one storage lists "Internal storage" and "SD card" as the first folders; the breadcrumb names them ("Realme › SD card › DCIM"). An SD card taken out while connected disappears from the list. A phone on an older version still shows its internal storage only, as before.
- **Folders are saved on this phone** the first time you open them (devices and Drive): names, sizes, dates, never file contents. When the device cannot be reached later, you see **"Saved view from <time>. <Device> can't be reached right now." with Retry**, and you can still browse every folder you have opened. Files you have opened before are kept for 14 days and marked "On this phone"; the rest are dimmed "Needs <device>". When you open a device folder, its sub-folders (up to 24) are read and saved in the background so the next tap is instant and works offline too.
- **Previews:** pictures and videos of another phone and of Drive show their thumbnails. The other phone makes them (3.4 needed there), they travel as small JPEGs, are saved on disk (96 MB cap) and reused. A failed device is not asked again for 30 seconds, an older phone that cannot make previews for 10 minutes, and a failed preview is not remembered as "no picture".
- Settings, Storage: **Clear temporary files** now also clears previews; **Clear saved folder views** clears the saved listings. Removing a device or account forgets its saved folders.

## Streaming (videos and music from another device or Drive)

- **Before:** every file from another phone or Drive was downloaded completely, then opened. **Now** a video or song from a device or Drive plays **while it is fetched**: the app starts a tiny web address that exists only inside the phone (127.0.0.1, an unguessable one per file, GET and HEAD with byte ranges) and hands it to the video or music player. Seeking asks for the part wanted; the connection to the other phone reads ahead so playback does not stall at every chunk. Videos next to the chosen one become the queue (up to the normal limit).
- A video or song of unknown size is not streamed (a player cannot seek in it) and downloads first like any other file; if the playback cannot be set up you get a short message. Documents, pictures and archives download first, now with a **progress bar and Cancel** for anything over 4 MB.
- A network security setting allows plain http **to 127.0.0.1 and localhost only**; every other address keeps Android's default (no cleartext).

## Look: flat black, plain menus

- **Surfaces are flat now:** menus, dialogs, sheets, cards and banners are solid `#1A1A1A` with a hairline edge on the `#000000` canvas; the gradient sheen is gone (the colour names stay, fully transparent). The bottom bar is `#0B0B0B`.
- **The three-dot menu** is text only, 48 dp rows, 236 dp wide, one hairline between groups, a short fade. **Dialogs** have 24 dp corners and no gradient.
- **Settings:** one card per section with hairlines between rows (was one card per row with gaps); smaller text; sizes shown for temporary files and saved folders.
- **Home:** the eight categories sit in **two full rows of four** (before: 3 + 3 + 2 with a hole); corner radius 16, gap 8, cards 100 dp, tiles 84 dp. Buttons kept: Search, the three-dot menu (Refresh, Settings), Add storage, Recently deleted. Nothing else.
- **Image viewer:** the bottom Share / Info pill is removed (both were already in the menu, so everything was offered twice); only back, name and the three-dot menu remain, and they fade with a tap. Pictures are decoded at about twice the screen size (2048 to 4096 px) when the full-resolution detail can be read back on zoom, and only two decodes run at once; a decode that has not started yet is skipped when you have already swiped past that picture.

## Smaller things

- Version 3.4 (16). Category counts and lists log their failures. The Android 11 media-query rules are pinned by a test so they cannot come back.

## Not changed on purpose

- The package name stays `com.example.universalviewer` (changing it breaks Drive sign-in and updates).
- Other phones stay read-only; there is no write protocol.
- No access across different networks; paired devices still need the same Wi-Fi (a hotspot works).
- Streaming is for video and audio only; documents and pictures from another device are copied first.

## What I could not check

- **How anything looks.** No screen was available; sizes and colours come from the code. If a screen still looks wrong, send a screenshot.
- **Playback of a streamed video or song** on a phone (the server and the byte ranges are tested over real sockets; the players' use of the address is reasoned, not run).
- **Previews, saved folders and the SD card between two real phones**; the host and client are tested over loopback on one machine.
- **Google Drive** (no account here): Drive previews, saved Drive folders and copy to Drive follow the same code but were not run against Google.
- **The Images / Videos cause on your phone** (above).

## Needs you

1. Install 3.4 on **both** phones (the SD card and previews come from the other phone's side).
2. If Images or Videos are still empty, open **Settings, Diagnostics** and send me the text: it now says why.
3. Tell me what still looks off, with a screenshot.

---

# Previous report (3.3) — File Manager 3.3: the theme you saw was an old one, devices that did not share, Drive code 8, a calmer Home

Scope: your two screenshots from the tablet (a paired phone that would not open: "Couldn't open this folder - Unknown request", and "Google Drive didn't connect ... code 8 ... UNREGISTERED_ON_API_CONSOLE") plus "solve all the bugs, the home screen is not looking good, size everything perfectly symmetrically and maybe decrease the size a bit".

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful**; the APK reports version 3.3 (15) |
| JVM unit tests | **772 run, 0 failed, 2 skipped** (20 new: `FileManager33Test`, `SharingOffTest`; the 2 skips were already skipped before) |
| `./gradlew :app:lintDebug` | **0 errors**, 229 warnings |
| The build removing leftover files | **Run for real**: stale `values-night` files were planted in the project, `:app:preBuild` and `:app:mergeDebugResources` deleted them and printed what they removed |
| The app on your tablet, Google sign-in, a second phone, how any screen looks | **NOT DONE here** (no device, emulator or Google account; Robolectric cannot be downloaded) |

## Why the theme looked wrong (this is probably the main "theme bug")

I measured the pixels of your screenshot. The accent colour on your tablet is exactly **#BB86FC** (a lilac) with button text **#1F0A3D**. Those two values are not in this version. They are in the `res/values-night/colors.xml` that **your original project had**, and which my zips stopped containing from 2.0 onwards. **Unzipping a new version over an old folder does not delete files the new version no longer has**, so that old file stayed in your project. The app always runs in night mode, so Android always chose the old file over the new `res/values/colors.xml`: purple instead of the green accent, greyer surfaces, and dialog buttons in dark purple on dark grey (the nearly invisible "CLOSE" in your second screenshot). Every version since 3.0 may have been showing you this old palette, not the one I wrote. I cannot see your folder, so this is the best explanation of an exact colour match, not something I could confirm there.

What changed:
- **The build now deletes those leftovers itself** (`app/build.gradle.kts`, task `removeObsoleteFiles`, runs before resources are merged): `res/values-night/colors.xml`, `res/values-night/themes.xml` and the old `ViewerDock.kt`. It prints "Removed ... (left over from an older version of this project)" when it does. I tested this by planting the files and running the build.
- **Settings, About, Diagnostics now has a "Theme:" line** that says whether the colours in use match this version, and the app writes the same to its log at start.
- **Every dialog button is coloured by the app** (accent green) instead of whatever the platform theme resolved to, so a button can no longer be dark on dark.
- If you still see purple after installing 3.3, delete the folder `app/src/main/res/values-night` yourself (or unzip into a new empty folder) and tell me what Diagnostics says on the Theme line.

## Paired device said "Unknown request"

Cause: a paired phone accepts a connection when Common Storage is on, but it only answers file requests when **Make this device available** is on. With that off it had no answer for "list this folder", and the reply was the meaningless "Unknown request". Home still said "Connected".

- A phone that is not sharing now answers **"<name> isn't sharing its files yet. On <name>, open File Manager, go to Settings, Devices, and turn on Make this device available."** and Browse shows it under the title "That device isn't sharing its files". A phone with an older File Manager (which still says "Unknown request") gets the same advice, plus "or runs an older File Manager".
- **Pairing now asks each phone: "Let <other phone> browse this phone?"** (Allow turns "Make this device available" on and starts its notification; Not now leaves it off). Before, pairing alone made the phones "Connected" but able to see nothing.
- Both phones need 3.3 for the clear message from the other side; the guidance for older phones is produced on the browsing phone.

## Google Drive: code 8

`UNREGISTERED_ON_API_CONSOLE` (code 8) is Google's other way of saying what code 10 says: **no OAuth client exists for this app's package name and signing key.** 3.2 only recognised code 10, so it showed the raw text and no help button. Now both show "Google Drive isn't set up for this build yet", with a **Drive sign-in help** button that shows the package name and the SHA-1 of the key your installed build is signed with. **I cannot do the registration for you**; it has to be made once in your own Google Cloud project (the help lists the four steps), and no code change can replace it.

## Home

- **One grid** for the whole screen: 16 dp margin on both sides, 10 dp between neighbours, the same 20 dp corner radius on every card, tile and row.
- **Smaller:** storage cards 112 dp tall (were 136), category tiles 92 dp (were 108), title 30 sp (34), capacity text up to 22 sp (26), rows 52 dp (56 and 60), on a column at most 600 dp wide on a tablet (720).
- **No holes:** with no SD card the Internal storage card takes the whole first row (3.2 left half the row empty); an odd last card under "Other storage and devices" takes the whole row. With an SD card the first row is two equal cards.
- Browse's toolbar, breadcrumb and "N items in total / sort" row now line up with its centred list on a tablet (before they sat at the far edges while the list was in the middle).
- "Synced 0 minutes ago" now says "Synced just now".

## Not changed on purpose

- The package name `com.example.universalviewer`, the protocol names `_universalfiles._tcp.` and `.UniversalFiles/CommonStorage` (changing them breaks Drive sign-in and talking to older installs).
- Android/data and Android/obb: unchanged from 3.2 (no permission can open them on Android 11 and newer; Browse explains this and opens the phone's own Files app there).

## What I could not check

Starting 3.3 on a device, how Home now looks (I changed numbers, not pictures I could see), whether the planted-file cleanup also works from Android Studio's own sync (I ran it with Gradle on the command line), real Google sign-in, two phones pairing, and whether Allow at pairing behaves on your phones' battery settings.

---

# Previous report (3.2) — File Manager 3.2: Drive and devices fixed at the root, new Home, Android folder explained

Scope: your logcat from the tablet and "analyse these errors: Google Drive and other devices storage are not working", "bugs in the theme", "the top row should hold two: phone, SD (nothing if there is no SD); below that the other devices and storages; one common Add storage button for Drive or new devices", and "I can't see files in the Android folder, any way, like giving the app full admin permissions". Full detail: `docs/IMPLEMENTATION_PLAN.md` (section 8).

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful**; the APK reports version 3.2 (14) |
| JVM unit tests | **752 run, 0 failed, 2 skipped** (15 new: `FileManager32Test`) |
| `./gradlew :app:lintDebug` | **0 errors**, 229 warnings |
| The app on your tablet, Google sign-in, a second phone, how any screen looks | **NOT DONE here** (no device, emulator or Google account; Robolectric cannot be downloaded) |

## What your log showed (and did not show)

Your log has **no crash and no exception from the app**. The two lines that repeat hundreds of times, `Access denied finding property "ro.vendor.config.lgsi.project"` and `avc: denied { read } ... vendor_lenovotb_init_prop`, are Lenovo's own graphics / system code being refused a system property; every app on that tablet prints them. The Google line `mismatch between getCallingPackage ... and getLaunchedFromPackage` is a harmless message of Play services when it opens its consent screen from another app. The lines that would say why Drive and devices failed are cut off in what you pasted. So I read the code that runs when you tap those cards, and found real faults:

- **Google Drive could never finish signing in.** After you approved, the app asked Google's answer which account you chose. By Google's own documentation that answer carries an access token but **no account information**, so the app always stopped with "Google did not say which account was chosen". Now the account's address is read from Drive itself right after approval (Drive's `about` call, which the Drive permission allows).
- **Drive and devices shared one start-up step that hid its errors.** Adding a Drive account, the pairing code and the device list all waited on the device hub (which opens the Keystore), and every background failure was swallowed without a trace. If that step failed for any reason, both features did nothing and nothing was reported, which fits a log with no error. Drive no longer depends on the hub at all, saved Google accounts are restored the moment the app starts, and every failure is now written down and shown.
- **A failed pairing now says why**: which addresses were tried, and whether they timed out or were refused, plus the real reason when no pairing code could be opened or the scanner was missing. Some routers (guest networks, "AP isolation") stop phones on the same Wi-Fi from talking to each other; a phone's hotspot always works.
- **Google Drive needs a registration only you can make**: an OAuth client for the package name and the signing key of the build you installed. Without it Google refuses with code 10 whatever the app does. The app now shows exactly what to register (package name, the SHA-1 of this install's key, the steps) under **Add storage → Drive sign-in help** and in Settings, with Copy and Share.
- **Diagnostics** (Settings → About → Diagnostics): Android and screen, network, Play services, the local-network permission, the signing key, paired devices and the last 250 things Drive and pairing did, with the real error text. No file names, contents or email addresses. If a feature still fails, open it, tap Share, and send it to me.

## New Home

- **Top row: Internal storage and the SD card / USB drive.** With none inserted the second place stays empty (it does not become a different card). Nothing else goes in that row.
- **Under "Other storage and devices":** further USB drives, Common Storage, one card per Google account, one per paired device, two to a row.
- **One "Add storage" button** at the end: Google Drive (or another Google account), another phone or tablet, Drive sign-in help. The separate "Add device" and "Google Drive: Add" cards are gone.
- Capacity text shrinks to fit its card (it would have been cut off in a two-up row on a phone).

## Tablet look

The app was laid out for phones, so on your 2944 x 1840 tablet Home's categories, Settings, the file list and the pairing page stretched edge to edge. Content is now a centred column (at most 720 dp wide) on Home, Browse (list and grid), Recently deleted, Settings and the pairing page; the Home toolbar lines up with it. Phones are narrower than that, so nothing changes there. **I could not look at the result**; if something still looks wrong, send a screenshot and I will fix exactly that.

## The Android folder (Android/data and Android/obb)

No permission opens them: **since Android 11 the system keeps every app out of those two folders, including apps with All files access**, and on Android 13 and newer even the system folder picker refuses them. What it can be done with: the phone's own Files app, a computer over USB (many phones still list them), or Shizuku / root. File Manager now says this when you open one of those folders (before, it showed a misleading "Allow access to your files" even though access was already allowed) and has a button that asks the system Files app to open the folder (some phones open the storage root instead). **Shizuku support was not added**: it needs a new library that cannot be downloaded here right now, an app you must install and start over wireless debugging, and could not be tried without a phone. The app's own folder in Android/data stays open.

## Other fixes

- A folder Android refuses while All files access is already on no longer says "Allow access to your files"; it says Android doesn't let apps open it.
- Pairing addresses in the 100.64.x.x range (some hotspots and routers) are now offered too.
- Drive storage sizes are fetched on their own thread so a slow Google account cannot delay paired devices.

## Needs you

- **Register the OAuth client for Drive** (Add storage → Drive sign-in help shows the values). Until then Google Drive cannot work, in any build.
- Install 3.2 on the tablet, try Add storage → Google Drive; if it fails, open Settings → About → Diagnostics, Share, and send me the text.
- Everything in the earlier reports under "Needs you" still applies.

---

# Previous report (3.1) — launch crash fixed, renamed, new icon, viewers fully black

Scope: your logcat of the launch crash and "solve all the bugs and rename the app to File Manager and create icons also analyse everything", plus "the file viewing should also follow the dark theme I sent of file manager". Full detail: `docs/IMPLEMENTATION_PLAN.md` (section 7 is new).

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful**; the APK reports name "File Manager", version 3.1 (13), adaptive launcher icon |
| JVM unit tests | **737 run, 0 failed, 2 skipped** (5 new: `LaunchSafetyTest`) |
| `./gradlew :app:lintDebug` | **0 errors**, 227 warnings (style / upgrade notes, unchanged in kind) |
| Starting the app on a phone or emulator, looking at any screen or at the icon in a launcher | **NOT DONE** (no device or emulator here; Robolectric cannot be downloaded: HTTP 429) |
| Two real phones, mDNS, Keystore, Google sign-in, SD / USB, MediaStore, limited mode, Android 17 permission prompt | **Not run** |

## The crash (my mistake in 3.0)

`FileManagerActivity.onCreate` built the Browse screen **before** the bottom bar. Browse's first draw tells the activity to show or hide the bar, and the bar did not exist yet: `UninitializedPropertyAccessException: lateinit property nav has not been initialized` (your logcat: `applyNav` ← `setNavVisible` ← `BrowseScreen.renderHeader` ← `BrowseScreen.<init>` ← `onCreate`). 3.0 had never been started on a phone, so nothing caught it. **Fix:** the bar is built first, and `applyNav()` ignores a call that arrives before it exists. A regression test checks both (source-level, see below).

## Other bugs found by reading every screen again

- **Add Google account would have crashed too.** `DriveSignInActivity` is an `AppCompatActivity` but was declared with a platform translucent theme, which AppCompat rejects on start. It now uses the AppCompat-based translucent theme. `LaunchSafetyTest` checks every AppCompat activity in the manifest against `themes.xml`; I confirmed that test fails with the old theme and passes with the fix.
- **A crash on any background thread would have closed the whole app.** All of the file manager's executors (browse, thumbnails, trash, settings, home, transfers, sync timer, hub, cleanup) now log an unexpected error (tag `FileManager`) instead of dying; the LAN accept loop and host pool do the same. Delete, details, paste, search, Home's counts, the device probe and the foreground-service start now catch unexpected errors too, so one bad file or volume gives a message or an empty result, not a crash.
- The copy / move / delete notification uses a proper status-bar glyph (a folder) instead of the launcher icon.

## Renamed to "File Manager"

Launcher label, notification titles and channel names, dialogs, Settings → About, pairing texts, the in-app notices, the README and the docs. **Not renamed on purpose:** the application id `com.example.universalviewer` (changing it would make Android treat this as a different app, drop its data, and break the Google OAuth client you register for the package name), the mDNS type `_universalfiles._tcp.` and the hidden `.UniversalFiles/CommonStorage` folder (renaming would orphan existing copies). The Home heading stays "My Files", as in your screenshot.

## New icons

A green folder with a paper sheet in it, on a black adaptive background; a one-colour version for Android 13+ themed icons; a folder glyph for the status bar; legacy square and round PNGs for every density (Android 8 and older); a 512 px store icon and the SVG source in `tools/icon/`. I drew the actual vector files to pictures in a browser at launcher, small and monochrome sizes and looked at them; **I have not seen how your launcher (ColorOS) masks or themes them.**

## File viewing follows the file manager's black

Every viewer already took its colours from the shared palette; the audit found the last grey leftovers and made them black like Home and Browse:

- viewer surface, PDF backdrop, code gutter and the fallback palette: `#0F0F0F` → `#000000`;
- the PDF view's own defaults (used before the palette is applied): backdrop `#000000`, page indicator `#1A1A1A`, scroll handle green `#0DDC96` (it was the old violet);
- Markdown code blocks use the `#1A1A1A` card colour, so they stay visible on the black page.

Already black and unchanged: Office viewer chrome (`#000000`, text `#EDEDED`, accent green), HTML source view, image / video / audio surfaces, menus, sheets and dialogs. Document pages (PDF pages, Office pages) keep the colours of the document on purpose.

## What the tests can and cannot show

The 5 new `LaunchSafetyTest` tests read the source and manifest: the bottom bar is assigned before Home / Browse are built, no property sits after `init` in those two screens, every AppCompat activity has an AppCompat theme, the app name is "File Manager" and no source string still says "Universal Files". They would have caught this crash, and the Drive theme, but they do not start an Activity: **that needs a phone.**

## Needs you

- **Install 3.1 and open it.** If anything else closes the app, send me the logcat (filter `AndroidRuntime`, and `FileManager` for errors that were caught) and I will fix it from that.
- If Android refuses to install 3.1 over 3.0 (a different signing key), uninstall 3.0 first; paired devices then have to be paired again because the identity key goes with the app's data.
- ColorOS stops background apps aggressively; if *Make this device available* or the half-hourly sync stops by itself, that is the likely cause (not tested here).
- Everything under "Needs you" in the 3.0 report below still applies (Drive OAuth client, the secure channel has had no outside review, run the README checklist).

---

# Previous report (3.0) — the viewer becomes a file manager (the app was then called Universal Files)

Scope: your master project plan (`UNIVERSAL_FILES_MASTER_PROJECT_PLAN.md`) plus two follow-ups: the theme must be pure black like your current "My Files" screen (viewers included), and the image viewer must not carry unwanted buttons. Full detail: `docs/IMPLEMENTATION_PLAN.md` (coverage table, decisions, permissions, theme, verification).

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful** |
| JVM unit tests | **732 run, 0 failed, 2 skipped** (235 new since 2.0) |
| `./gradlew :app:lintDebug` | **0 errors**, 226 warnings (style / upgrade notes); two real old-Android crashes it found were fixed |
| Looking at any screen, installing on a phone | **NOT DONE** (no device or emulator here) |
| Two real phones, mDNS, Keystore, Google sign-in, SD / USB, MediaStore, limited mode, Android 17 permission prompt | **Not run** |

## What was added

- **Launchable file manager**: Home (storage cards, eight categories, Recently deleted) and Browse (breadcrumb, list / grid, folders first, sort, hidden files, selection with Copy / Move / Share / Delete / More, search, refresh, empty / loading / denied / offline states). `MainActivity` is still the exported Open-with / Share receiver.
- **Copy / move / delete engine** with progress notification and Cancel, name-clash choices, 30-day recycle bin per volume.
- **Paired devices**: QR or typed code, mutual identity proof, browse / search / copy from another phone on the same Wi-Fi, read-only.
- **Common Storage**: a hidden folder replicated between your own devices, conflict copies, delete with 30-day bin on every device, low-space pause, background sync every 30 minutes on Wi-Fi.
- **Google Drive**: multiple accounts, browse, search, quota, Docs / Sheets / Slides export, resumable upload, rename / move / trash, Keep offline.
- **Settings**: devices, Common Storage, Drive accounts, hidden files, sort, mobile-data switch for Drive.

## Theme and the two follow-ups

- **Theme from your screenshot**: true black `#000000`, `#1A1A1A` glass cards, green accent `#0DDC96` (storage bars, links, switches, primary buttons) replacing the violet everywhere, coloured category tiles, `#1F1F1F` bottom bar. The viewers use the same palette. The breadcrumb is green rather than the reference's blue so there is one accent.
- **Image viewer**: the bottom pill now has only **Share** and **File information**. Rotate, Open with and Save are in the ⋮ menu. The Office "Reading / Page layout" menu row was removed: the layout is chosen from the screen width.

## Permissions

All-files access (asked after an explanation), media permissions for limited mode, `ACCESS_LOCAL_NETWORK` (Android 17 runtime prompt), multicast and network state, foreground-service types for "Make this device available" and transfers, notifications, internet. Never: camera, Bluetooth, location, `WRITE_SETTINGS`, battery-optimisation exemption. `ManifestPermissionsTest` enforces it. Details in the README.

## Not built (and why)

Google Nearby / Bluetooth transport, a Storage Access Framework folder provider for limited mode, seekable streaming of remote video (remote files are copied before opening), access across different networks, laptop / SMB / NAS (excluded by the plan).

## Needs you

- **Google Drive** works only after you create an OAuth Android client for `com.example.universalviewer` with your signing key's SHA-1, enable the Drive API and add yourself as a test user (README, "Google Drive").
- **The secure channel is custom** (not TLS) and has had no outside review.
- Run the README's device checklist before relying on any of it.

---

# Previous report (v2.0) — Office fix, true page sizes, VLC-style player, new photo viewer (v2.0)

Scope: your message "all the PDF pages are getting sized to same size", the Office "net::ERR_HTTP_RESPONSE_CODE_FAILURE" error, the look of the app, the video player (should look like VLC), the photo viewer (too rigid) and the three-dot menu opening over the top options. No file-manager features were added, nothing was migrated to Compose. The v1.9 report follows this one, unchanged.

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful** |
| JVM unit tests | **497 run, 0 failed, 2 skipped** (13 new) |
| `./gradlew :app:lintDebug` | **0 errors**, 169 warnings (style / upgrade notes) |
| Looking at the real screens (video, photo viewer, menu, theme) | **NOT DONE** — see "What I could not verify" |
| Device / emulator, Android WebView, PdfRenderer, LibVLC, TalkBack, gesture feel | **Not run** |

## What I could not verify (please read)

You asked me to load the screens and check them. I could not. This sandbox has no phone and no emulator (no hardware virtualisation), and the one tool that can draw real Android screens on a computer (Robolectric) needs a runtime download from Maven Central that answered *HTTP 429, retry after about 5 hours*. So **every visual change below is checked only by compiling, by unit tests of the logic, and by arithmetic on the layout (the widest row fits a 300 dp window, and so on), not by looking at a screenshot.** Treat the look of the new video controls, photo viewer, menu and glass theme as unseen until you run them. If something looks wrong, a screenshot is all I need to fix it.

## "doc is not loading" — net::ERR_HTTP_RESPONSE_CODE_FAILURE (root cause found)

The Office viewer blocks network access from the page it shows. Its filter, however, answered **every** request with HTTP 403, including the page's own `data:` document and the pictures that are embedded in it as `data:` URIs. Chromium therefore reported the page itself as failed: "The webpage at data:text/html… could not be loaded because: net::ERR_HTTP_RESPONSE_CODE_FAILURE". This also explains your earlier logcat, which showed the conversion succeeding and a "first paint" (the error page is what painted).

- New `office/WebRequestPolicy`: the main page is never blocked; embedded `data:` and `about:` content is allowed; everything else (http, https, file, content, ftp, blob, javascript) is still blocked. The filter now returns `null` (load normally) for allowed requests.
- If the page still fails to load for any reason, the viewer now shows its normal failure screen with the text fallback and "Open with another app" instead of Chrome's error page.
- `WebRequestPolicyTest` covers the rules.

## PDF pages all the same size (fixed)

Every page used to be stretched to full screen width on its own, so an A5 page, an A3 landscape page and a receipt all came out the same width. Now the whole document uses **one scale**: the most common page width fills the screen, and every other page keeps its true size relative to it (a half-width page is drawn half as wide and centred; a page wider than the screen is shrunk to fit). Page sizes are read from the PDF structure up front, so the layout is right from the start and does not jump when pages are opened. Tests: `PdfLayoutMathTest`, `PdfSizeTableTest`.

## Three-dot menu opening over the top options

The menu used to be placed from the *button's* bottom edge minus 6 dp, which is inside the toolbar, so the card overlapped the lower part of the bar and the icons beside the button (and could flip above the button on short screens). It is now attached to the button by the system (`showAsDropDown`) and always starts **below the whole toolbar**; on a short screen it scrolls instead of flipping up. The placement is plain arithmetic in `MenuPlacement` with unit tests (card never above the toolbar bottom; fits the window; keeps a few rows on tiny windows). I did not see the old bug on a screen, so this is based on reading the code.

## Video player — now laid out like VLC

New `VideoChrome` (views only): a full-width fade from black at the top (back arrow, file name and position in the folder, subtitles, the shared ⋮ menu) and at the bottom (elapsed time, seek bar, total time; under it one row of flat icons: **lock** on the left; **previous · back 10 s · play/pause · forward 10 s · next** in the middle; **playback settings** on the right). The floating glass capsules and the buttons in the middle of the picture are gone; the picture is never boxed in. Previous / next appear only when the video was opened with others (dimmed at either end), back / forward 10 s appear when there is room (always without a collection; with one, on windows wider than 520 dp — double-tap still skips in either case). Gestures, resume, subtitles, speed, aspect, PiP, lock and the settings sheet are unchanged.

## Photo viewer — less rigid

The boxed toolbar is gone. A round glass **back** button and a round glass **⋮** button float at the top corners with the name and "3 / 12 · size · date" between them; one glass **pill** at the bottom holds Share, Rotate, File information and Open with. Everything fades away together with the system bars when you tap the picture. Swiping now also eases the picture down slightly while you drag, and settles back with a soft curve. Still no arrows on screen.

## "Aurora black" theme

Still one theme, true black. The filled primary button and the play-button disc gradient now run violet → soft mint (`uv_gradient_end` `#7FE0C4`, hue 166°, so the "no blue" test still holds and the label contrast test passes). Glass panels, sheets, menus and search bars are unchanged from v1.9. I judged the earlier look "flat", but I could not compare screenshots, so I kept the changes small; tell me which screens still look wrong.

## Housekeeping

Version 2.0 (code 11). New tests: `WebRequestPolicyTest`, `MenuPlacementTest`, updated `PdfLayoutMathTest` / `PdfSizeTableTest`. README updated.

---

# Previous report — one glass theme, fluid zoom, Office fit (v1.9)

Scope (v1.9): your message with the v1.8 zip, the Gradle error, the Office logcat, and three follow-ups (PDF zoom fluidity; theme / three-dot menu / settings / image arrows / buttons). No file-manager features were added, nothing was migrated to Compose. The v1.8 report follows this one, unchanged.

## Status at a glance

| Check | Result |
|---|---|
| `./gradlew :app:assembleDebug` (Gradle 9.6.0, AGP 9.4.1, JDK 21) | **Successful** |
| JVM unit tests | **484 run, 0 failed, 2 skipped** |
| `./gradlew :app:lintDebug` | **0 errors**, 169 warnings (style / upgrade notes) |
| Office pages rendered in desktop Chromium at 360×690, 780×330, 900×1200 | Looked at; fit-to-width / fit-to-screen correct |
| Device / emulator, Android WebView, PdfRenderer, LibVLC, TalkBack, gesture feel | **Not run** |

## Your build error

`Redeclaration: class HintPill` at `HintPill.kt:13` and `ViewerDock.kt:174`: your working folder still contains an old `ViewerDock.kt` that declares `HintPill` too. The zip you sent has no such file (the class was moved to `HintPill.kt` and `ViewerDock.kt` was removed). Delete `app/src/main/java/com/example/universalviewer/ViewerDock.kt` from your local project; with the files in this archive the project builds.

## Office "not working" (from the logcat)

The log shows the pipeline succeeding: `detected=OFFICE`, DOCX parsed and turned into HTML in about 0.3 s, the WebView painted at 392 ms. What failed was the display: the page was handed to the WebView at its fixed page width and Android shrank it to roughly 43 % on a phone, the "reflow" layout broke words mid-line, and the first WebView was created on the main thread (`Skipped 31 frames`). Fixed:

- The renderer now receives the real screen size (`office/Html.Fit`) and scales the page with a CSS `zoom` wrapper to exactly the screen width; a single slide is fitted in both directions (a landscape phone shows the whole slide, a portrait phone fills the width and centres it).
- Documents open in a readable full-width **Reading layout** on phones (< 600 dp) and **Page layout** on tablets; *More → Page layout / Reading layout* switches and is remembered. The reading layout was rewritten (no mid-word breaks, images and tables kept inside the column).
- Rotation and split-screen re-fit the page and keep the reading position.
- WebView creation is guarded (a missing or broken WebView shows a message, not a blank screen) and a spare WebView is built after the first frame.
- Office pages are always drawn on the black theme; the document keeps its paper colours.
- The two `A resource failed to call close` lines at 12:15:16 could not be traced to one cause from the truncated log (the warning is raised when the garbage collector finds an unclosed file handle, so it can come from any earlier open). I audited every place that opens a stream or descriptor (all use `use {}` or are closed by their owner) and hardened the two probe paths that could leave a channel for the garbage collector: `io/AndroidSources` (`open`, `openSeekable`) and `PdfSession.seekable`. Whether this silences your warning is unconfirmed; if it still appears, send the full logcat around it (with the line above it).

## One constant glass-black theme

- One palette, one appearance: true black canvas, panes of dark glass for everything that floats (menus, sheets, dialogs, search bars, media controls), one violet accent, no blue. The light theme, the night-mode colour table and the *Appearance* setting are removed, so no screen can show a different look (`ThemeContrastTest` and `NoBlueThemeTest` were updated and pass).
- Shared builders in `ViewerUi` (`glass`, `glassIconButton`, `pillButton`, `chip`, `switchView`, `searchBarBackground`) are used by every viewer; leftover per-screen colours were replaced. All search bars (text, hex, large text, PDF, Office) are now the same glass pill.
- **Buttons:** round glass discs for icon buttons, pills for text buttons, a soft press-in animation, one filled violet pill for the primary action.
- **Three-dot menu:** a 22 dp glass card, 52 dp rows with a quiet icon, title and optional subtitle, hairline dividers, it grows out of the button; destructive rows are red-toned.
- **Settings (the sheet and the option / choice dialogs):** a 28 dp glass sheet with a grab handle that slides in; rows are grouped into rounded cards, page-opening rows show a chevron, the selected choice shows a check, toggles are pill switches, the header has a title and one close / back control.

## PDF fluidity

Zoom range 0.5×–8× (pages shrink and stay centred when zoomed out), a soft rubber band past either end that springs back, pinching also pans, animated double-tap (fit ⇄ 2.5×), sharp tiles are drawn after the fingers settle (less work during the gesture), vertical edge glow, smoother fling. `PdfLayoutMath` is unchanged. Feel on a device is **unverified**.

## Image viewer

No on-screen arrows. Swipe sideways and the picture follows your finger to the next one in the folder (resistance at the ends, no wrap-around, only when the picture is against the edge if you are zoomed in); drag down to close; zoom and double-tap are animated with a rubber band. Comic (CBZ) pages use the same zoom view.

## Video player

Floating glass title capsule at the top (no full-width scrim), round glass transport buttons, one floating glass seek card at the bottom, glass volume / brightness meters, loading box, skip read-outs and resume note; controls glide a few dp as they fade. Gestures and behaviour are unchanged.

## Housekeeping

Version 1.9 (code 10). Removed 14 unused icons and 3 unused colour tokens that lint flagged. README rewritten where it was out of date (theme, Office fit, PDF zoom, image swipe, verification status).

## Decisions that need the owner

1. **Light theme removed** on purpose (your request for one constant theme). Bringing it back means a second colour table.
2. **`INTERNET` permission** stays declared for the HTML viewer's opt-in "Allow online resources"; **`MANAGE_EXTERNAL_STORAGE`** stays for the optional "browse the picture's folder" feature (Google Play restricts it; see README).
3. **PlaybackService is exported** (Media3 requirement; lint notes it).
4. **Nothing was run on a device**; see the checklist in the README before releasing.

---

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
