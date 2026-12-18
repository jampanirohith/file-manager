# Device checklist

Nothing in this project has been started on a real device by its author. Before you rely on a build, go through this list on **a phone (portrait and landscape)**, **a tablet** and, if you can, **a floating or split-screen window**. Tick what works; open an issue for anything that looks or behaves wrongly, with the *Settings → About → Diagnostics* text.

## 0. Start

- [ ] The app opens on Home without closing; the launcher shows the green folder icon and the name *File Manager*.
- [ ] The text is Plus Jakarta Sans everywhere (rounded, geometric), also in dialogs and menus.
- [ ] Text looks the same size with the system font set to *Large*.

## 1. Home

- [ ] Phone, portrait: Internal storage and SD card in the first row; other storages one per row below; six category tiles in two rows of three.
- [ ] Each Google account card shows its **email address** as the name and "Google Drive" under it.
- [ ] Rotate to landscape and drag into a floating window: cards and tiles rearrange to the window (more columns, two panes on a wide window), nothing is clipped, no empty gaps, no overlapping text.
- [ ] Opening a card opens **that** storage (not the one you looked at last); a storage that has just gone away says so instead of opening something else.
- [ ] Images / Videos / Audio / Documents show the files of **this device**; the second visit is instant.

## 2. Tabs

- [ ] Phone portrait: bottom bar with Home and Browse; the open tab sits in a pill.
- [ ] Landscape, tablet, wide or short floating window: a side rail on the left instead; no bottom bar; content is not under the system bars or the camera cut-out.
- [ ] Inside a storage or folder the tabs stay where they are.

## 3. Browse and selection

- [ ] Folder view is calm and readable (not zoomed in): rows, grid, albums, video grid.
- [ ] Long-press a file: the bar at the bottom shows Copy / Move / Share / Delete / More; **More opens a menu above the bar** with every row visible and nothing under the gesture area; it scrolls on a short window.
- [ ] The three-dot menu of the folder opens below the toolbar in every window size.
- [ ] Copy and move between internal storage, SD card, Common Storage, another device and Drive; progress, Cancel and Retry.

## 4. Other devices

- [ ] Pair two devices (QR and typed code). Each shows the other's storages; open a folder, then turn the other device's sharing off: the folder still opens as a saved view.
- [ ] Open a file on the other device: the app never freezes; videos start within seconds; other files show a progress bar and Cancel; Back works at any moment.
- [ ] Open a picture inside a folder of the other device, then swipe: the other pictures of that folder open.

## 5. Save offline

- [ ] Select files or a folder on another device (and on Drive) → *More → Save offline*; progress and a notification; *Save this folder offline* in the folder's top-right menu.
- [ ] Switch off Wi-Fi and mobile data (or move the other device away): the saved files open and the saved folders browse from the top, with an "Available offline" note.
- [ ] *Update offline copy* fetches only what changed; *Remove offline copy* frees the space; *Settings → Saved offline* lists everything.
- [ ] Removing a device or a Drive account removes its offline copies too.

## 6. Google Drive (after the OAuth client exists)

- [ ] *Add storage → Google Drive* shows Google's account chooser; add a second and a third account; each card shows its own address; adding the same account twice says it is already added.
- [ ] Browse, open a Google Doc (arrives as .docx), upload, rename, move, trash.
- [ ] No "Drive sign-in help" anywhere; a missing OAuth client is explained in plain words with the error code.

## 7. Image viewer

- [ ] Opens the picture whole; swipe sideways: the next picture slides in **beside your finger** (no fade, no blank page); swipe back and forth quickly; resistance at both ends.
- [ ] Pinch / double-tap zoom; zoomed in, a swipe pans instead of turning the page; drag down to close.
- [ ] Rotation and a floating window keep it centred; the banner "See the other pictures" (when shown) fits the window.

## 8. Other viewers

- [ ] PDF, Office, text, ZIP / 7z / CBZ (comic in continuous mode after rotating), video, **audio (artwork beside the controls in landscape)**.
- [ ] The three-dot menu in every viewer opens below the toolbar and never over the icons.

## 9. Windows and devices

- [ ] Portrait, landscape, split-screen, floating window (resize it while the app is open), tablet portrait and landscape: no overlapping, clipped or stretched element, no dark box that should not be there.
- [ ] Display cut-out and gesture bar: nothing hides behind them.
- [ ] Settings, Recently deleted and pairing pages stay a readable width, centred.

## 10. Housekeeping

- [ ] *Settings → Clear temporary files* does not remove offline copies; *Clear saved folder views* does not either.
- [ ] *Settings → About → Open-source licences* shows the libraries and the typeface licence.
- [ ] Common Storage and the "keeping your devices in sync" notification (if you use them).
