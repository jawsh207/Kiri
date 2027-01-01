# Changelog

All notable changes to Kiri are listed here. Releases use the version from `version.txt`.

## 0.2.0

Attachments, forwarding and many fixes. Please update: in 0.1.0 one email made for it could stop the Inbox
from syncing, and a draft that you changed on another device could be lost. Install it over 0.1.0, your mail
and accounts stay.

New:

- Kiri is offered for email links, and for sharing text and files from other apps.
- A long press on a link shows where it goes. A link that names another address than the one it opens is
  shown before it opens.
- Pinch a message to zoom.
- **Attach files** to a message with the paper clip: up to 20 files with 18 MB in total. They are kept
  encrypted on the phone until the message is sent.
- **Forward**, with the files of the message. It is not sent while files are still missing, and it
  carries on after a lock or a failed download.
- **Load older mail** at the end of a folder, up to 2,000 messages.
- Messages over 8 MB open with the start of their text. Their files can be saved one by one and
  forwarded, without loading the whole message.
- A separate user name, for mail servers that do not use the email address to sign in.
- The form says at once that Outlook, Hotmail, Live and MSN mailboxes cannot be added yet.

Fixes:

- A message is no longer sent again by itself when the mail server is slow to confirm it or the
  connection drops at that moment. Kiri waits up to ten minutes for the answer. If none comes, the
  message is marked **Not sent** with a note that it may have arrived, and you decide.
- A draft that you changed in another mail app is no longer replaced by the older copy on the phone. If
  both changed, both are kept.
- Text after a picture in the middle of a message, and text that a mailing list adds at the end, is shown.
- Signing out says how many unsent messages and drafts would be lost.
- Every new-mail notification alerts again, and it counts all new mail since Kiri was last open.
- A sent message is noted as sent as soon as the server has it.
- Web and email addresses in plain-text mail can be tapped.
- Links and pictures whose address has a space, a `|`, an accent or an underscore in it, or is very long, work.
  So do pictures that come through a service with the real address inside its own. Mail that is already on
  the phone keeps what it has.
- Signing out, updating a password and locking no longer wait for a slow server.
- A draft that you changed on another device is never deleted by this phone, also when an upload broke off,
  or when you send or delete the draft here.
- One message that the mail server cannot give no longer stops notifications and loading ahead.
- Mail that was moved from another provider shows the date it was written, not the day it was moved. Mail
  that is already on the phone keeps the date it has.
- A mail made to be slow to read can no longer stop the Inbox from syncing, and one that Kiri cannot read
  no longer holds up its folder.
- Forwarding takes along the pictures that a message shows in its text. They can also be saved.
- The copy in the server's Sent folder has the time the message was sent, also when it gets there later.
- Starred mail of a folder that was deleted or renamed on another device goes away.
- A star or a read mark no longer jumps back for a moment when two refreshes overlap.
- A message is never sent without its files. A sync no longer removes a draft that is open in Compose, and
  Send stops when a file is not on the phone any more.
- When Android stops Kiri while the mail server confirms a message, the message is marked **Not sent**
  with a note that it may have arrived. It is not sent again by itself.
- Sending stops after a minute in which nothing moves, so one stuck connection does not hold up the Outbox.
- A file that arrives incomplete is not saved as if it were whole, and a full phone is no longer reported as
  a network problem.
- An upload of a draft that broke off no longer leaves a second draft.
- A forward finds the files of the original also when that was moved meanwhile.
- Changing **From** says at once when the files are too large for the other account.
- Text whose sender names the wrong character set, or none, shows curly quotes, the euro sign and accents.
- Lines that the sender's app wrapped (`format=flowed`) are joined again.
- The copy of a sent message for the server's Sent folder is tried again when it fails, and signing out says
  when one is missing.
- A large message goes on when you leave Kiri, instead of starting again.
- Sent, Drafts, Spam and Archive are found on servers that only give them a name in another language.
- An attachment that you removed from Downloads can be saved again.
- A message that crashes the web view twice is shown as plain text.

Faster and lighter:

- A long forwarded text stands below the message instead of in the text field, which made typing slow.
- Leaving Kiri does not wait for a large file that is being stored.
- A very long plain-text message opens with its start and a **Show all** button.
- Lists open faster, because they no longer read the text of every stored message.
- A draft with files is not uploaded while you still write it, and opening Drafts does not wait for one.
- Uploading a draft with files no longer holds up new mail, archiving, moving and deleting.
- A draft that the mail server does not take is marked **Only on this phone** and tried again after a day or
  when it changes, not at every sync.
- With mail servers that support it, a sync asks only for read marks and stars that changed.
- Text is loaded ahead for the newest 200 messages of a folder. Older ones load when you open them.
- A sync fetches headers only for new mail, and connections are shared for a minute.
- While you write, the server's copy of a draft is updated less often.
- Mail that is no longer among the newest leaves the phone, unless it is starred.
- New installs open their database faster. An existing one keeps its slower kind of key.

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
