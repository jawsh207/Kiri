# Changelog

All notable changes to Kiri are listed here. Releases use the version from `version.txt`.

## 0.1.0

First working version. Needs Android 16 or later.

- Add mail accounts with IMAP and SMTP over TLS (implicit TLS or STARTTLS), with server
  suggestions for common providers and a sign-in check before saving.
- Several accounts, kept apart: switch with the picture that takes the place of the settings button, choose the sender in
  Compose, and set a name and notifications for each account.
- Update an account's password in Settings, without signing out.
- Inbox sync with the newest 200 headers, flags, offline bodies for recent small mail, and
  on-demand loading for older mail.
- Read messages in a locked WebView with HTML styles kept. Trackers, scripts, frames and
  forms are removed, but text inside a form is kept; remote images stay blocked until the user taps **Show remote images**
  near the sender card, then load over HTTPS; links must use http, https or mailto.
- Write, reply and reply all over SMTP TLS, with a copy in Sent and a best-effort append to the
  server's Sent mailbox.
- Replies go to the Reply-To address when the sender set one.
- Kiri asks before mail is removed from the server for good.
- Search cached mail, pull to refresh, and sync in the background with WorkManager only
  (no UnifiedPush, no FCM). Search ignores letter case for all letters, including letters
  outside plain English.
- Archive, delete and move show at once and finish in the background, also through rotation. If
  the server refuses, the mail comes back with a notice. Move opens only when
  there is a folder to move to, and it closes when a target is picked.
- The Inbox tab shows the unread count. The Folders tab shows a dot when a message in the
  Outbox could not be sent.
- Messages go through the Outbox. They wait there while the phone is offline or the mail server
  is busy, and are sent later, also when Kiri is closed. A message the server refuses is marked
  **Not sent** with the reason, and can be edited, sent again or deleted.
- An open folder shows its name and a back button. The bottom tabs hide during search, and
  the selection buttons take their place while messages are selected.
- Three tabs: Inbox, Starred and Folders. Folders lists the mailboxes and your own folders apart,
  with unread counts, indented subfolders and pins.
- Star messages and mark them as unread, also while offline.
- Undo after Archive, Move and Delete.
- Attachments are listed with each message and can be saved to Downloads.
- Pictures placed in a message are shown in it.
- Sent syncs with the server and shows mail sent from other devices.
- The actions of an open message stay in a bar at the bottom.
- The message list follows the phone's 12-hour or 24-hour clock.
- Setup hides the server fields for providers it knows.
- Optional app lock bound to the phone's screen lock or fingerprint; while locked, Kiri
  closes the database and clears loaded mail from memory, and background sync waits.
- Optional private notifications that never show sender, subject or body, also when a message could
  not be sent in the background.
- Lists keep their place when you go back, and refresh when you return to Kiri.
- Settings shows app lock on its own card, and a **Security details** card that opens Encrypted
  storage, Safe HTML view and Secure connections in one card.
- Encrypted database (SQLCipher) with a Keystore-wrapped key; Keystore-wrapped account
  passwords; no Android backup or device transfer; screenshots and overlays blocked.
- Apache 2.0 license, NOTICE and license screen, Google Sans Flex OFL text, unit tests and a
  GitHub Actions build.
