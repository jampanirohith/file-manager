# Privacy Policy – File Manager

**Effective date:** [DATE – fill in]  ·  **App version:** 3.6  ·  **Application ID:** `com.filemanager.app`

File Manager ("the app") is published by **[DEVELOPER NAME OR COMPANY – fill in]** ("I", "me", "the developer"). You can reach me at **[CONTACT EMAIL – fill in]**.

This policy explains what the app does with your information. The short version: **the app works on your own phone. I run no servers for it, I receive none of your files, and the app contains no advertising, analytics or tracking.** Information leaves your phone only when you ask the app to talk to Google Drive or to a device you paired yourself.

## 1. What the app can access, and why

| Information | Why the app needs it | Where it goes |
|---|---|---|
| **Files and folders on this phone** (names, sizes, dates, contents) | It is a file manager: to list, open, copy, move, rename, share and delete the files you choose | Stays on the phone. Only sent to another app when you use *Share* or *Open with*. |
| **Photos, videos and audio** (via Android's media index) | To build the Images, Videos and Audio screens, thumbnails, album artwork and durations | Stays on the phone |
| **Files of your paired devices** | To browse them and copy files you choose | Travels only between your own devices over your Wi-Fi, encrypted (section 3) |
| **Your Google account email address and Google Drive files** (if you add a Drive account) | To show your Drive as a storage and to list, download, upload, rename, move and trash the files you ask for | Exchanged only between your phone and Google (section 2) |
| **Device name and a public identity key** (if you pair devices) | To recognise your paired devices and refuse others | Stored on the phone and given to the device you pair with |
| **Notifications permission** | To show transfer progress and the "keeping your devices in sync" notice | Stays on the phone |

The app does not request your location, contacts, microphone or camera. (The pairing QR code is scanned by Google's code scanner in Google Play services, which has its own camera access and policies; typing the code works without it.)

## 2. Google user data (Google Drive)

If you add a Google account, the app asks Google for permission to **see, edit, create and delete your Google Drive files** (the scope `https://www.googleapis.com/auth/drive`). The app needs this broad scope because a file manager must show files it did not create.

- **Sign-in is Google's own screen.** The app never sees or stores your password. Access tokens are obtained from Google Play services when needed and are not stored by the app.
- **What the app stores about your account:** the email address you added (to label the storage and to ask Google for a token), the folder listings it has fetched (cached for speed), and the **files you chose to open or save offline** (section 4).
- **What the app does with Drive data:** only what you ask for on screen – list, search, open, download, upload, rename, move, trash, export Google Docs/Sheets/Slides to Office files, show free space. Drive data is **not sent to me or to anyone else**, is **not used for advertising**, is **not sold**, and is **not used to train any model**. No person reads it.
- **Limited Use.** The app's use and transfer of information received from Google APIs to any other app will adhere to the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the Limited Use requirements.
- **Removing access.** Remove the account in the app (*Settings → Google Drive*, or press and hold its card on Home) – this also deletes its saved offline copies and cached listings from the phone and revokes the app's access. You can also revoke access at [myaccount.google.com/permissions](https://myaccount.google.com/permissions).

## 3. Paired devices

You can pair the app on two of your own devices with a one-time code on the same Wi-Fi network. After pairing, the devices exchange folder listings and the files you open or copy **directly with each other** over your local network. The connection is encrypted and each side proves its identity to the other. No data passes through any server of mine. A paired device can only read; it cannot change or delete anything on the other. You can remove a paired device in *Settings* at any time; it is refused from its next connection. The channel uses a purpose-built protocol that has **not** been independently audited.

## 4. What is stored on your phone

All of the following stays in the app's private storage on your phone and is deleted when you uninstall the app:

- thumbnails and previews, saved folder views of other devices and Drive, the saved structure of your categories, and temporary copies of remote files you opened (the last are removed automatically after about two weeks) – *Settings → Clear temporary files* removes them;
- **offline copies** you chose to keep (*Save offline*) – they stay until you remove them (*Remove offline copy*, or *Settings → Saved offline*);
- Common Storage, if you turn it on, which keeps a hidden folder in your internal storage that is synchronised only between your own devices;
- your settings, the list of paired devices and the Google account addresses you added;
- the Recently deleted folder (items are removed for good after 30 days);
- a short **local diagnostics log** of what sign-in and pairing did and why they failed. It has secrets redacted, never leaves the phone by itself, and you decide whether to copy or share it from *Settings → About → Diagnostics*.

## 5. Sharing, selling and tracking

I do **not** sell your information, share it for advertising, or build profiles. The app has **no ads, no analytics, no crash-reporting service and no third-party trackers**. The only network connections the app makes are to Google (for Drive and sign-in), to devices you paired, and – only if you switch on *Allow online resources* for one HTML document, which asks each time – to the web addresses that document references. Files you open are shown by components of Android (for example the system WebView, PDF renderer and image decoder) and by the bundled open-source libraries listed in the app's notices; none of them is configured to report back.

## 6. Security

Data in transit between your devices is encrypted (key agreement P-256, AES-256-GCM). The identity key is kept in the Android Keystore. Network traffic to Google uses HTTPS. No system is perfectly secure; keep your phone updated and locked.

## 7. Children

The app is not directed to children under 13 (or the minimum age of digital consent in your country), and I do not knowingly collect information from them. Because the app collects nothing, there is nothing to delete, but contact me if you have a concern.

## 8. Your choices and rights

You can at any time: remove a Google account or a paired device, delete offline copies and caches, withdraw any permission in Android's settings, or uninstall the app. Because I hold none of your data, I cannot access, correct or delete it for you; Google's own tools control what Google holds about your Drive. If privacy law where you live gives you further rights, write to the address above and I will answer.

## 9. Changes

If the app changes what it does with information, I will update this policy and the effective date above, and the new version will be published at **[PUBLIC URL OF THIS POLICY – fill in]**. Continuing to use the app after a change means you accept the updated policy.

## 10. Contact

**[DEVELOPER NAME OR COMPANY]** · **[CONTACT EMAIL]** · **[POSTAL ADDRESS, if required where you publish]**
