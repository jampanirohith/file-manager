# Change report — File Manager 3.5: the tablet can reach the phone, the package is now com.filemanager.app, category screens like your reference, always-on sync, faster storage loading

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
