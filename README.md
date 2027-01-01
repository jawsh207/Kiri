# Kiri

A secure email client for Android 16+ that works without Google services. Kiri connects
straight to your own mailbox over IMAP and SMTP, keeps mail encrypted on the phone, and draws
HTML in a locked WebView so messages keep their own styles, tables and layout.

It follows the look of [Notes](https://github.com/jawsh207/Notes) and
[Contacts](https://github.com/jawsh207/Contacts): the same `Theme.kt`, Google Sans Flex,
wallpaper colours on Material 3 Expressive, a pinned search pill, grouped cards and the short
bottom bar. Background sync uses **WorkManager only**. There is no UnifiedPush, no FCM and no
other push service.

### About the Name

**Kiri** (`/ˈkiri/`, roughly *KEE-ree* with short, crisp vowels) is the Estonian word for:

- **Letter** — a written message or piece of mail
- **Writing & script** — text itself, as well as typeface or font
- **Pattern** — the geometric motifs found in traditional Estonian craft

The name connects everyday correspondence with clean visual form and calm reading.

## What works in 0.1.0

- **Add an account.** Email address, app password, display name, IMAP and SMTP servers. Common
  providers fill in their servers from the email domain, and the server fields stay hidden unless
  you tap **Change** or the provider is unknown. Kiri
  checks both sign-ins before it saves anything.
- **Several accounts, kept apart.** Add another account in Settings. With more than one, the
  settings button in the search bar becomes a picture of the open account. Tap it to switch, to
  add another one or to open Settings. Inbox, Starred, Folders, search and Outbox all belong to the
  open account; there is no combined inbox. A dot on the picture means that another account has
  unread mail, a message that could not be sent, or a password that its server refused. New mail is sent from the open account, and
  **From** in Compose changes that. Replies stay with the account that got the mail. Every account
  has its own name (such as Work), notifications and last sync in Settings, and signing out of
  one leaves the others alone.
- **Update a password.** After you change a password at your provider, enter the new one in Settings,
  or from the notice above the list when the server refuses the old one. Kiri checks it with both
  servers before saving it, keeps your mail, and sends mail that had stopped because of the old one.
- **Inbox, Starred and Folders.** The newest 200 messages in each server folder sync with the
  server, and so does older starred mail. **Load older mail** at the end of a folder keeps 200 more,
  up to 2,000. Starred lists starred mail from the Inbox, Archive and
  other folders Kiri has synced. Folders has two parts: **Mailboxes** (Sent, Drafts, Outbox while
  something is in it, Archive, Spam and Trash) and **Your folders**, with subfolders indented.
  Archive, Spam and your folders show unread counts, and your folders can be pinned to the top. A folder that does not exist on the
  server shows as empty, not as a sync error. Read and star flags follow the server. New
  message, reply, reply all and forward send over SMTP TLS, and replies follow Reply-To; a copy goes to
  Sent and is appended to the server's Sent mailbox when the provider allows it. Sent also shows
  mail you sent from other devices.
- **Star and mark as unread.** From an open message, or for several selected messages. The change
  shows at once and reaches the server later if the phone is offline.
- **Bottom tabs.** Inbox shows how many saved messages are unread. Folders shows a dot when a
  message in the Outbox could not be sent. An open folder has its
  name and a back button at the top. The tabs hide while you search.
- **Outbox.** Send puts a message in the Outbox and Kiri sends it right away. If the phone is
  offline or the mail server is busy, the message waits and goes out later, also when Kiri is
  closed. With app lock on, it waits until you unlock Kiri. If the server never confirms a message, Kiri
  does not send it again by itself, because it may have arrived. If the server refuses it, it is marked
  **Not sent**; open it to see why, then edit it, send it again or delete it.
- **Archive, delete and move.** Long press a message or tap its sender image to select one or
  more messages, then archive, move or delete them with the buttons that replace the bottom tabs.
  An open message has the same buttons, with Reply and Reply all, in a bar at the bottom.
  **Undo** moves the mail back for a few seconds after each of these. Move lists Inbox and every server folder, including
  user-made folders. Delete moves server mail to Trash; mail already in Trash is removed for
  good. If the server has no Trash folder, Delete removes the mail for good. Kiri asks first
  whenever mail would be removed for good.
- **Drafts.** Compose saves a local draft in the Drafts folder after a short pause and when
  you leave the screen. Kiri uploads it to the server Drafts folder and updates that copy when
  the draft changes. Tap a local draft to edit it again. Sending removes the local draft and
  its server copy and keeps the sent copy in Sent. Deleting a local draft also removes its
  server copy. If the server is unreachable, the copy catches up on the next sync. A draft that
  you send or delete on another device also goes away here, unless it has newer changes. A draft
  you change in another mail app is never overwritten: the newer text takes its place here, or both
  are kept if you changed both.
- **Reading.** The newest small messages are cached for offline reading; older ones load on
  demand. HTML is cleaned to remove trackers, scripts, frames and forms, then drawn in a
  locked WebView with JavaScript off. Styles, tables and layout are kept. Remote images stay
  blocked until you tap **Show remote images** near the sender card; only allowed HTTPS
  images load. Links work only after a tap and only for `http`, `https` and `mailto`, in HTML and in
  plain text.
- **Attachments.** The paper clip in a new message adds files from Android's file picker, so Kiri
  needs no storage permission. They are kept in the encrypted database until the message is sent. With
  app lock on, Kiri locks while the picker is open and brings the draft back after you unlock. Forward
  takes the files of a message along. An open message lists the files sent with it. **Save** puts one in the phone's
  Downloads folder, and **Open** then hands it to another app. A saved file is outside Kiri's
  encryption. Messages over 8 MB open with the start of their text, and each of their files is loaded
  by itself, whatever its size.
- **Search.** Finds words in the sender, recipients, subject and preview of cached mail.
  Letter case is ignored for all letters, including letters outside plain English (for
  example é and É, or Cyrillic). On the Folders tab, the same search bar filters the folder
  list by name.
- **Pull to refresh.** Refreshes the current folder when you pull down.
- **Background sync.** WorkManager asks Android's JobScheduler to sync about every 15 minutes
  on the network type you choose. Notifications are optional, off by default, and never show
  the sender, subject or body. With several accounts they say which one has mail, but only by the
  name you gave it, never by its address.
- **Settings.** For the open account: its name, password, servers, new-mail notifications, last sync and
  sign out. For all accounts: background sync, unmetered networks only, app lock, a **Security details** card that opens Encrypted
  storage, Safe HTML view and Secure connections, and the license (tap the About card).
- **App lock.** Off by default. Turn it on in Settings to ask for the phone's screen lock or
  fingerprint each time Kiri opens and unlocks saved mail. When Kiri locks, it closes the
  database and clears loaded mail from memory. Background sync pauses while Kiri is locked.

### Not in 0.1.0 yet

- **OAuth 2.0 sign-in.** Kiri uses IMAP/SMTP passwords and app passwords only. Gmail needs
  2-step verification and an app password. Outlook.com takes OAuth only, so Outlook, Hotmail, Live and
  MSN mailboxes cannot be added yet. OAuth 2.0 with PKCE in a Custom Tab is the next sign-in step.
- **Files** can be up to 20 per message and 18 MB in total. A mail server can allow less; Kiri
  remembers its limit and says so when you attach a file. Files
  that are over the limit together are named in a forward but not sent along. Encrypted (S/MIME, PGP) parts show a short
  notice instead of the body.
- **Drafts from other mail apps** show in the Drafts folder but are read-only here.
- **No UnifiedPush.** This is on purpose: background sync is WorkManager only.

## Security design

| Area | What Kiri does |
| --- | --- |
| Storage | SQLCipher encrypts the whole database. Its random 256-bit passphrase and each account password are wrapped with a non-exportable AES-256-GCM key in Android Keystore. `PRAGMA secure_delete` and `cipher_memory_security` are on. |
| App lock | Off by default. When on, all secrets move to one vault encrypted with a random data key. That data key is wrapped by a second Keystore key that needs the phone's screen lock or a fingerprint for every use (auth-per-use). Kiri asks for it each time it opens and when it returns from the background. Leaving the screen closes the vault and clears the data key from memory. It also closes the encrypted database and clears loaded mail from memory. Background sync waits until Kiri is unlocked. Turning app lock off moves secrets back to the normal key. |
| Backups | `allowBackup=false`, no cloud backup, no device transfer, no Android Auto Backup rules that include data. |
| Connections | IMAP over implicit TLS or STARTTLS; SMTP over implicit TLS or STARTTLS. TLS 1.3/1.2 only. Hostname checked. Release builds trust system CAs only; dev builds also trust user-installed CAs so a local test server can be used. Credentials are sent only after TLS is active. |
| HTML | Drawn in a locked WebView with JavaScript off, file access off, cookies off and no cache. Jsoup removes scripts, frames, objects, forms, event attributes, unsafe links, CSS imports, trackers and tracking pixels; safe styles, tables and layout stay. Every request is blocked except HTTPS images on the message's allowlist, and those load only after the user taps **Show remote images** near the sender card. The app fetches allowed images itself, rejects redirects to URLs not on the allowlist, requires an image content type, and caps each image at 4 MB. Links open only after a real tap, never by themselves, and only for `http`, `https` and `mailto`. |
| Links | Only `http`, `https` and `mailto`. Others are stripped while cleaning and checked again before opening. Addresses that only browsers accept, with a space or a `\|` in them, are written out properly; ones that hide where they go are stripped. |
| Intents | Kiri's own manifest exports only `MainActivity` (the launcher). WorkManager adds `SystemJobService` (protected by `BIND_JOB_SERVICE`, system only) and `DiagnosticsReceiver` (protected by `DUMP`, system and shell only); its other services and receivers are not exported. The notification uses an explicit immutable PendingIntent. |
| Screen privacy | `FLAG_SECURE` blocks screenshots and the recent-apps preview. Other apps cannot draw overlays over Kiri. Notifications use `VISIBILITY_PRIVATE`. |
| Input | Header values are cleaned and encoded. Addresses are validated. SMTP RCPT uses envelope addresses, so Bcc never appears in headers. |
| Limits | Every header, line, literal, part, MIME depth, body and database list has a size cap. |
| Build | Release builds use R8 with resource shrinking. No Google Play services, Firebase, FCM, Play Integrity, Crashlytics or trackers. |
| Permissions | Kiri asks for `INTERNET`, `ACCESS_NETWORK_STATE`, `USE_BIOMETRIC` (install-time, for the app lock prompt; it gives no access to biometric data), `HIDE_OVERLAY_WINDOWS` (install-time, hides other apps' overlays) and (optional) `POST_NOTIFICATIONS` only. WorkManager's library adds `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED` and `FOREGROUND_SERVICE` so scheduled sync can run and restart after a reboot, plus a signature-level `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`. |

There is no logging of mail content or passwords. SQLCipher's logger is set to a no-op target.
Secrets are never written to Compose saved state.

## Building

You need JDK 21 and the Android SDK with platform 37 and build-tools 36 or newer. `compileSdk = 37`,
`targetSdk = 36` and `minSdk = 36` (Android 16). Kiri does not install on older versions.

```sh
./gradlew :app:assembleDev        # "Kiri Dev" (app.kiri.email.dev)
./gradlew :app:assembleRelease    # "Kiri" (app.kiri.email)
./gradlew :app:testDebugUnitTest  # unit tests
```

The app id is `app.kiri.email` and the app name is `Kiri`. Change them in
`app/build.gradle.kts` and `strings.xml` if you want other names. `version.txt` holds the
version code and name; `CHANGELOG.md` holds the release notes.

Each build also starts an Android 16 emulator (`.github/emulator-test.sh`), which tests the encrypted
database with an update from 0.1.0, syncs at random with a small mail server to check that nothing gets lost, and
opens the shrunk release build.

GitHub Actions (`.github/workflows/build.yml`) runs the unit tests and builds a dev APK on
pushes and pull requests. A tag such as `v0.1.0` builds a signed release APK and attaches it to
a GitHub Release. Signing secrets follow Notes and Contacts: `DEV_KEYSTORE_BASE64`,
`DEV_KEYSTORE_PASSWORD` (alias `letter-dev`), `RELEASE_KEYSTORE_BASE64` and
`RELEASE_KEYSTORE_PASSWORD` (alias `letter`). Dev builds fall back to the debug key when the
dev secret is missing. Release builds in CI require the release key; local release builds fall
back to the debug key when no release key is set.

See [docs/HOW-IT-WORKS.md](docs/HOW-IT-WORKS.md) for a plain-language guide to each part.

## Tests

`app/src/test` checks the parts that are easy to get subtly wrong: MIME parsing (encoded words,
charsets, base64, quoted-printable, multipart, attachments, encrypted parts), HTML cleaning and link
checks, address parsing, IMAP wire helpers, message building (no Bcc leak, no header injection,
dot-stuffing), reply and mailto building, provider presets, and search matching (letter case
ignored, including non-ASCII letters). `ImapClientTest` and `SmtpClientTest` run the real clients against in-process TLS fake IMAP and SMTP servers, so protocol problems show up before a device run.

## Zapstore

Kiri is set up for [Zapstore](https://zapstore.dev), the Nostr app store. `zapstore.yaml` is
the listing: where releases come from (each GitHub release's signed `kiri-release.apk` and its notes)
and the text the store shows.

Releases reach Zapstore through **Actions › Zapstore publish**, run from a phone after each
release. Zapstore won't take the same build twice, so changes to the listing go out with the next
release. It needs a signer app that holds your Nostr key, such as Amber or nsec.app:

1. In the signer, make a bunker connection and copy its `bunker://` link.
2. Here, under **Settings › Secrets and variables › Actions**, add it as a secret named
   `SIGN_WITH`. The same link works for every app and every run.
3. Open **Actions › Zapstore publish › Run workflow**, give your `npub` and run it. Keep the
   signer open: it asks you to approve the connection, within three minutes, then each
   signature.

The first run also claims the app for your key, signing Zapstore's claim with the release key
from this repository's secrets; the key never leaves the run. A claim lasts about two years.
The run builds Zapstore's own publishing tool, zsp, with one added file
(`.github/zapstore/ci_proof_signer.go`) that does that signing. A small patch beside it
(`zsp-signer.patch`) keeps a relay that is down from blocking the request to your signer. The listing shows on zapstore.dev a few minutes
after a run. **Dry run** checks everything (listing, APK, claim) without a signer and sends
nothing.

**Zapstore claim** does the claim alone, for the **Claim this app** button on zapstore.dev:
paste the message it asks you to sign into **Actions › Zapstore claim › Run workflow**, then
copy the `signature:` and `cert:` lines from the run's summary back into the claim dialog.

## License

Apache License 2.0 (see `LICENSE`). Third-party parts are listed in `NOTICE`. Google Sans Flex
is under the SIL Open Font License 1.1 (`app/src/main/assets/licenses/google_sans_flex_OFL.txt`).
