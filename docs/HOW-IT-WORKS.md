# How Kiri works

A plain-language guide to the app: what each part does and where it lives. File paths are
inside `app/src/main/java/app/kiri/email/`.

## The big picture

Kiri does not have a mail server of its own. It talks directly to the mail provider you
already use, with two old, widely supported rules: **IMAP** for reading mail from the inbox and
**SMTP** for sending mail. Both run inside a TLS connection, so the username, password and
mail are encrypted on the way.

Everything Kiri keeps on the phone lives in one encrypted database. The key that opens it is
itself locked by a key that Android Keystore made and will not export. Kiri does not use any
Google service: no Google sign-in, no Firebase, no push service.

## Screens

| Screen | What it does | File |
| --- | --- | --- |
| Welcome | Explains the two main points and opens the account form | `ui/setup/SetupScreen.kt` |
| Add account | Email, app password, display name, IMAP and SMTP servers; checks both sign-ins | `ui/setup/SetupScreen.kt` |
| Inbox, Starred and Folders | Search pill (with the settings button, or the account picture once there are several accounts) and search field, grouped message cards, pull to refresh, New message button, searchable folder list with unread counts and pins, multi-select actions | `ui/home/HomeScreen.kt` |
| Accounts | With more than one account, opens from the picture in the search bar; lists the accounts with their unread mail, switches between them, adds one, opens Settings | `ui/home/AccountSheet.kt` |
| Message | Subject, sender, recipients, date, attachments, cleaned body, Star, Mark as unread, Reply, Reply all, Forward, Archive, Move and Delete | `ui/message/MessageScreen.kt` |
| Compose | From (with several accounts), To, Cc, Bcc, subject, body; Send; saves by itself | `ui/compose/ComposeScreen.kt` |
| Settings | Name, password, servers, notifications, last sync and sign out of the open account; Add account; WorkManager sync choices, app lock, Security details card, version and license | `ui/settings/SettingsScreen.kt` |
| Security details | One card with Encrypted storage, Safe HTML view and Secure connections | `ui/settings/SecurityDetailsScreen.kt` |
| License | Apache 2.0 license and third-party notices, read from assets | `ui/settings/LicenseScreen.kt` |
| App lock | Covers the app while the vault is closed and asks for the phone's screen lock or fingerprint | `ui/AppLockScreen.kt` |
| App shell | Loading, lock gate, storage error, welcome or signed-in screens, back stack, link handling | `ui/KiriApp.kt` |

Shared pieces are in `ui/components/`: grouped cards and shapes (`Lists.kt`, `TopBars.kt`),
the search pill and search field (`SearchPill.kt`), message rows and avatars (`MailRow.kt`),
folder labels, the move dialog and the delete-forever dialog (`FolderUi.kt`, `MoveDialog.kt`,
`DeleteDialog.kt`), and the locked HTML
WebView (`MailHtmlView.kt`). Colours and Google Sans Flex are in
`ui/theme/Theme.kt`, the same as Notes and Contacts.

## Where the data work happens

| Job | File |
| --- | --- |
| Shared objects, WorkManager worker, scheduler and notification | `background/SyncWorker.kt` |
| Keystore wrapping for the database key and account passwords; app lock vault and device-bound lock key | `data/SecureStore.kt` |
| Encrypted SQLCipher database and its queries | `data/KiriDatabase.kt` |
| Sync, load, send, sign in and sign out | `data/MailRepository.kt` |
| Outbox rules: what waits, what needs you, Message-ID for repeats | `data/Outbox.kt` |
| WorkManager job that sends the Outbox later | `background/OutboxWorker.kt` |
| Order, nesting and unread counts of folders | `data/FolderList.kt` |
| Saving attachments to Downloads | `data/Downloads.kt` |
| Reading picked files, and holding them while Kiri is locked | `data/PickedFiles.kt` |
| The files of a big message, and decoding one while it arrives | `mail/BodyStructure.kt` |
| Attachment names, types and limits | `mail/Attachments.kt` |
| Note of accepted messages until they are in Sent | `data/SentJournal.kt` |
| User settings, the account opened last, and notifications and last sync of each account (DataStore) | `data/Settings.kt` |
| IMAP connections shared for a minute, and closed when a job is cancelled | `data/ImapSessions.kt` |
| IMAP connection and wire helpers | `mail/ImapClient.kt`, `mail/ImapWire.kt` |
| SMTP connection and message building | `mail/SmtpClient.kt` |
| MIME reader, encoded words, addresses | `mail/Mime.kt`, `mail/Addresses.kt` |
| HTML cleaning and link checks | `mail/Html.kt`, `mail/WebAddress.kt`, `mail/LinkCheck.kt` |
| Reply, reply all, forward, links in plain text and `mailto:` links | `mail/Reply.kt` |
| TLS sockets | `mail/Net.kt` |
| Provider server suggestions | `mail/Presets.kt` |
| Everything the screens show | `ui/KiriViewModel.kt` |

## Signing in

You type your email address and a password or app password. Kiri suggests IMAP and SMTP
servers for common domains (Gmail, Yahoo, iCloud, Fastmail, GMX, mail.com); any field
can be edited. Before saving, Kiri logs in to the IMAP server, finds the Sent mailbox, and
logs in to the SMTP server. If either fails, nothing is saved and no password is kept.

After the check passes, the password is encrypted with the Keystore key and stored in private
app storage. The database passphrase is created the same way. Both are left out of Android
backup because `allowBackup` is false and the data extraction rules exclude everything.

A new password for an account is checked the same way, and the old one stays in place until both
servers accept the new one. The saved mail is kept. Then Kiri syncs again and sends the Outbox mail
that had stopped because the old password was refused.

A server that wants another user name than the email address gets the one from the server fields.

OAuth sign-in is not in this version. Use an app password from your provider. Microsoft takes OAuth
only for its own mailboxes, so the form says so instead of trying.

## Several accounts

Kiri shows one account at a time and never mixes their mail. Switching replaces everything on the
main screen: lists, folders, search and Outbox. Kiri remembers which account was open. The same
mailbox cannot be added twice.

Each account has its own locks in `data/MailRepository.kt`, and the background jobs work on all
accounts side by side, so a slow or broken mail server holds up only its own account. Opening Kiri
syncs the open account first and the Inbox of the others behind it. App lock and the sync schedule are
shared.

If an account cannot sync, the account list says why. A refused password also puts the dot on the
account picture, because that account gets no more mail. The background job tries again soon only
after a connection problem or a busy server. After a refused password it waits for its next regular
run, because repeated wrong sign-ins can get an account blocked.

New mail is sent from the open account unless you change **From**. A draft belongs to one mailbox,
so changing From saves it in the new account and then removes it from the old one, here and on
the server. For a reply, From cannot be changed. The Outbox of every account is sent, whichever is
open.

The name you give an account is kept in the encrypted database. Notifications name the account
only when there are several and only by that name, because they can show on the lock screen.
Without a name they say only that there is new mail.

## App lock

App lock is off by default. Turn it on in Settings; the same screen lock or fingerprint
prompt confirms the change. When it is on, all secrets move into one vault encrypted with a
random data key. That data key is wrapped by a second Android Keystore key that needs the
phone's screen lock or a fingerprint for every use. The old non-auth key is deleted.

Each time Kiri opens, or returns from the background, a lock screen asks for the screen lock
or fingerprint before the vault opens and before the database is read. Leaving the screen
closes the vault and clears the data key from memory. It also cancels screen work, clears
loaded mail and closes the database. The next unlock opens the database and loads the lists
again. Background sync waits quietly while Kiri is locked. Turning app lock off asks for
confirmation, moves the secrets back to the normal Keystore key and deletes the lock key. A
rotation or a theme change does not lock the app.

## Sync and background work

A sync selects one folder and asks for the newest 200 UIDs by position, so the size of the mailbox
does not matter. **Load older mail** raises that number for one folder, by 200 each time and up to
2,000. For saved rows a sync asks only for the flags: a row without an answer has left the folder and
is removed. A server that counts its changes (CONDSTORE) is asked only for flags that changed since the last
sync. Headers, size and server date never change, so they are fetched only for new messages, in
one request per 40. Rows that are no longer among the newest are removed too, unless they are starred
or hold a change the server does not know yet.

A signed-in connection is kept for a minute and used by the next job of the same account
(`data/ImapSessions.kt`). One that was idle is checked first, and one with an error is never used
again. Locking Kiri, removing an account and changing a password close them all. When a sync, a
download or a draft upload is cancelled, its connection is closed, because a read that waits for a
server cannot be stopped in another way. Sending, moving and deleting always run to the end. If the server says the mailbox's UIDVALIDITY value
changed, the local folder copy is cleared first because old UIDs now mean different messages.
Kiri reads every mailbox from IMAP LIST. Special-use flags, with common English names as a
fallback, map Sent, Archive, Drafts, Spam and Trash. Other mailboxes become user-made folders
in the Folders tab and in the Move dialog. A standard folder that is missing on the server is
not listed, except Drafts (which also holds local drafts). Syncing a missing folder clears its
server rows and returns empty without an error. A ViewModel sync queue runs a folder chosen
while another sync is busy as soon as the first sync ends.

Sent syncs like the other folders. The copy Kiri keeps when it sends a message is replaced by the
server's copy once that appears. Before Kiri adds a copy to the server's Sent folder, it checks
whether the provider has already done so. Opening the Folders tab asks the server for the unread
count of Archive, Spam and up to 60 folders in total. Gmail's All Mail, which Kiri shows as Archive,
has no count because it repeats the Inbox. A server folder that itself lists starred
mail is hidden, because the Starred tab shows the same.

After headers are saved, Kiri fetches full bodies for up to 25 messages under 1.5 MB each and 8 MB in
total, until the newest 200 of the folder have theirs. These can be read offline. Older or larger messages (up to 8 MB) are
fetched when you open them. Of anything over 8 MB only the first 2 MB are fetched, which hold the
text in nearly all mail, and the list of its files comes from the server (BODYSTRUCTURE, read in
`mail/BodyStructure.kt`). Saving one of them asks for that part alone, 1 MB at a time, and writes it to
Downloads while it arrives, so it never has to fit in memory.

Drafts are uploaded after a sync and apart from it, with a lock of their own, because one with files can
take minutes. A failed upload of a draft with files waits 15 minutes and then longer, up to 4 hours. One that the
server refused waits a day, or until the draft changes, and the Drafts list says that it is only on this
phone. The upload has an `X-Kiri-Copy` header that repeats its date, so Kiri knows its own copies from what
another mail app saved. Only copies with this mark, or with the number Kiri got for its own upload, are ever
replaced or deleted. Sent mail does not have this header. A draft that is open in Compose is never removed
by a sync.

The copy for the server's Sent folder is made after sending, from the message kept on the phone, with the same
Message-ID. When that fails it is tried again after each sync, with the same waits as a draft. A wait is noted
before a try with files starts, so one that Android stops halfway counts too.

Before the last step of sending, Kiri notes outside the database that the server may have the message. If
Android stops Kiri before the answer, the next start marks the message as not confirmed and does not send
it again. The note holds only random ids and a time. A write to a mail server that does not move for a minute is
stopped (`mail/Net.kt`); time in which Android had frozen Kiri does not count. Leaving Kiri starts the Outbox job, which keeps a
send that is under way running.

The text of recent mail is loaded last in a sync, after the list and the count of new mail are saved. A message that
the server cannot give, or that breaks the connection, is found and left out, and loaded only when it is opened.

Email links and shared files from other apps come in through `ShareActivity`, which hands them to the one Kiri that
runs. They only fill in the compose screen. Files are taken as content addresses only, never as paths.

Background sync is a single periodic WorkManager job named `kiri-inbox-sync`, about every
15 minutes, with a network rule (any connection, or unmetered only). WorkManager uses Android's
JobScheduler, so there is no push service, no always-on connection and no UnifiedPush. Coming back to
Kiri shows what the job found, and syncs again if the last sync was over a minute ago. The
first sync after adding an account only sets a baseline, so old mail does not cause a
notification. Later syncs notify only when unread mail arrived with a UID above the highest one
seen before, and you turned notifications on. The number in the notification is all unread mail that
arrived since Kiri was last open.
Each account has its own notification. It never shows who wrote or what the subject is. Tapping it opens
the Inbox of that account.

## Reading mail safely

A message body is parsed on a background thread. Kiri reads the MIME tree up to a limited
depth and number of parts, lists attachments, and keeps the plain-text and HTML parts in the order they
were sent. Text that is only plain is put into HTML mail as text. When a sender puts both forms of one
text side by side, one is used.
Encoded words, base64 and quoted-printable are decoded with size caps, in any character set the
phone knows. Without a usable name for it, text is read as UTF-8 or else as Windows-1252, as Latin-1 always is. Invisible characters that can disguise text are dropped; the joiners that Persian,
Indic scripts and emoji need are kept.

Attachments are only listed: name, type and size are stored, not the file. Their names are cleaned
so they cannot point to another folder or hide their real ending. Pictures that the HTML shows in
place, such as a pasted screenshot, are stored inside the cleaned HTML, up to 1 MB per message. Bigger
ones, and types other than PNG, JPEG, GIF and WebP, are listed as files instead. Save downloads the message again, takes the file out and writes it to
Downloads through Android's media store, which needs no permission. Kiri does not use the system's
save screen, because opening another screen would lock Kiri when app lock is on. A saved file is no
longer encrypted by Kiri.

Mail can hold anything, so no pattern used on it may try the same characters in many ways: the time to read a
message grows only with its size. `MimeParserTest` checks that with hostile mail. A message that still cannot be
read gets a note as its text, so it does not end the sync of its folder.

Pictures that a message shows in its text come last in its list of files, folded into one row. A forward takes
them along.

A link whose text names another address than the one it opens is shown before it opens (`mail/LinkCheck.kt`).
A long press shows the address of any link.
Marks around the address and invisible characters do not hide it. When more words follow, only an address
with `https://` or `www.` counts, because names such as Booking.com look like one too.

Every address in mail is read by `mail/WebAddress.kt` as a browser would read it, and then written out
properly: spaces and other loose characters are escaped and names with accents get their DNS form. So the
checks see the same address that opens later. Addresses with a `\` or a missing slash, and names that mean
another site by newer rules (with `ß`), are not repaired and lose their link.

HTML is cleaned to remove trackers. Scripts, frames, objects, forms, SVG, canvas, every event
attribute, unsafe links, CSS `@import`, tracker hosts and tracking pixels (1x1 or hidden) are
removed. Cleaned CSS never contains `</`, so it cannot end its `<style>` block and add HTML that
was not cleaned. Links keep only `http`, `https` and `mailto`, and relative or other links lose their
link. Styles, tables, classes and safe HTTPS images are kept, so mail keeps its own layout.
The app records the allowed HTTPS image URLs.

The cleaned HTML is stored in the encrypted database and drawn by `MailHtmlView.kt` in a
locked WebView. JavaScript, file access, content access, cookies, DOM storage and cache are
off. Every network request is blocked, except HTTPS images on the message's allowlist after
you tap **Show remote images** near the sender card; all other requests get a transparent
pixel. Allowed image URLs are normalized, then fetched by the app itself: redirects must
stay on the allowlist, the response must be an image, and each image is capped at 4 MB.
Links open only after you tap them (a page that tries to navigate by itself is ignored): web
links go to your browser, and `mailto:` links
open the compose screen. The scheme is checked twice: while cleaning and again before opening.

Opening a message marks it read in the database and tells the server in the background. If that
fails, the message stays read on the phone and the next sync of its folder tells the server again.

Archive and Move use IMAP UID MOVE when the server offers it. Otherwise Kiri copies the
messages, sets the `\Deleted` flag and expunges them. Delete moves mail to Trash; mail already
in Trash is marked `\Deleted` and expunged. A Sent copy that
is only on the phone is looked up in the server's Sent folder by its Message-ID and deleted there
too, or it would come back with the next sync.
Before mail is removed from the server for good, Kiri asks. Common Trash names in several
languages are recognised when the server sends no special-use flags. If the server replaced a
folder since the last sync (a new UIDVALIDITY), actions on it stop and ask for a refresh, because
saved UIDs could belong to other messages.

Archive, Move and Delete take mail off the list at once and do the work on the server behind it. If
the server refuses, the mail comes back with a notice. If Android stops Kiri first, the next sync
shows the mail where the server has it.

Undo is offered for a few seconds afterwards. The mail is back on the list at once and is then
really moved back: a move gives a message a new number on the server, so Kiri finds it by its
Message-ID, moves it and takes over the new number. Mail that was removed for good, drafts and mail without a Message-ID have no
Undo.

Star, unstar, read and unread change the phone first and leave a note (`star_pending`,
`seen_pending`). Kiri then tells the server. If that fails, the note stays, the next sync does not
overwrite the change, and Kiri tries again. Starred is not a folder on the server but a view of
starred mail from all folders except Spam and Trash. Each sync also asks for starred mail older
than the newest 200. Opening the Starred tab does not sync whole folders: it asks the Inbox, Archive
and folders with stars only for starred mail. Gmail keeps every message in All Mail as well, so a message that is also in
another folder shows once.

After an action succeeds, the affected local rows are removed and the list reloads; the target
folder loads its new rows on its next sync. Delete falls back to permanent removal when the
server has no Trash mailbox. Archive and Move are hidden when the target folder is missing;
Move is also hidden when there is no other folder to move to. They keep
running through rotation. While messages are selected, the action buttons take the place
of the bottom tabs and swiping between tabs is off, so a stray touch cannot drop the selection.

## Sending mail

Forward starts a new message with the text, the sender and the date, and then copies the files of the
message to it with one download: all of them, or none and a notice. The draft notes which message the files come from (`files_from`)
until they are there. If Kiri locks, you leave or the download fails, opening the draft starts it
again, and Send waits until the files are added or you leave them out. Files that are over
the limit for one message are only named in the text.

The paper clip opens Android's file picker. The draft is saved first, even when it is empty, because the
picker is another app: with app lock on, Kiri locks behind it. The answer is held in `PickedFiles` until
the draft is open again, after the next unlock if need be. A picked file is read whole and stored in the
encrypted database at once, so it can be sent later without access to the original. Up to 20 files and
18 MB fit, which is about 25 MB in the message. A mail server that says it takes less (`SIZE` in the
answer to EHLO) lowers that. Kiri notes the limit at every sign-in to it.

Compose checks the recipient fields and splits them into addresses. Reply fills the Reply-To
address or else the sender (or, for your own Sent copy, its recipients), a `Re:` subject, a plain-text quote and the reply
headers. Reply all keeps the other recipients and drops your own address.

`OutgoingMail` builds a plain-text UTF-8 message. Names and subjects that are not plain ASCII
are RFC 2047 encoded. Line breaks and control characters are removed from headers so no one
can add a header through an address, subject or message ID. The body is base64 encoded. Bcc
addresses go only to the SMTP envelope (`RCPT TO`), never into the message headers. Lines that
start with a dot are doubled for SMTP DATA.

Compose saves local drafts in the Drafts folder (no server UID) after a short pause and on
Back. It also saves at once when Kiri leaves the screen, before app lock closes the database. Tapping a local draft opens it in Compose with To, Cc, Bcc, Subject, Body and reply
headers. Each local draft also has a copy in the server Drafts folder. Kiri appends it with
`(\Draft \Seen)` and stores the server UID from APPENDUID (or from
`UID SEARCH HEADER Message-ID` when APPENDUID is missing). When the draft changes, Kiri
appends the new copy first and then deletes the copy it uploaded before, known by its UID. A failed
upload leaves the old copy and keeps the draft marked dirty. While you type, an upload waits for 20
seconds; leaving Compose or Kiri uploads at once. A draft with files is only uploaded then, as every
upload sends all of it again.

Another mail app that changes the draft saves a new message, often with the same Message-ID. Kiri
never deletes that one. If the draft on the phone has no newer changes, it is removed and the other
version shows in the list, where it can be read but not edited yet. If both changed, both stay.
When a draft goes to the Outbox or is deleted, Kiri queues its Message-ID for server deletion before the
local row is removed, then deletes matching server copies. Failed uploads and deletions stay
marked in the local database and retry on a save or sync. Pending deletions run before a
Drafts sync reads headers, so deleted drafts do not come back as server drafts. Local drafts
are kept when server mail syncs or resets, and their uploaded copies are hidden from the
server list. A Drafts UIDVALIDITY change clears server links and uploads fresh copies because
old UIDs now mean different messages. If an uploaded draft without newer changes is gone from the
server, it was sent or deleted on another device, so the local draft is removed too. Saving a
draft never waits for the network. If the server has no Drafts folder, local drafts still
work on the phone.

Send saves the message and moves it from Drafts to the Outbox, which closes the compose screen.
Its copy in the server Drafts folder is removed. The app starts sending at once and also sets up
a one-time WorkManager job named `kiri-outbox`, so a message still goes out when the app is
closed or the phone is offline. While Kiri is open, it also sends as soon as the phone is back
online. That job uses any connection and does not follow the background
sync settings, because you asked for the message to be sent. With app lock on, the job cannot
read the mail or the password, so the message waits until you unlock Kiri.

When a try fails, the reason decides what happens (`data/Outbox.kt`). Without a connection the
message waits as long as it takes. If the server answers "try later", Kiri keeps trying for two
days. If the connection ends after the whole
message was handed over but before the server answers, the message may have arrived. Kiri waits up to
ten minutes for the answer, as RFC 5321 asks, and then leaves it to you. For that and for anything else, such as a refused address or password, it stops, marks the message
**Not sent** and shows a dot on the Folders tab. If that happens in the background, a private
notification says so; tapping it opens the Outbox of that account. Kiri asks for the notification permission when a message first has to wait. Opening the message shows the reason, with Send
now, Edit and Delete. Edit moves it back to Drafts, so it cannot go out while you change it. A
message that is being sent cannot be edited or deleted.

Every try of a message carries the same Message-ID and date, so mail servers can recognise a repeat,
but not all of them do. That is why Kiri does not repeat a message that may have arrived.

Kiri sends through SMTP over TLS with AUTH PLAIN or AUTH LOGIN. It only sends credentials
after TLS is active. The moment the server accepts the message, Kiri notes
that in a small journal (`data/SentJournal.kt`), turns the Outbox message into the local Sent copy in one
database step, and tries to append the message to the server's Sent mailbox. If a later step
fails, the send still counts as done because the message already left. If app lock closes the
database in the middle, the journal lets the next unlock finish the move, so a sent message
is never sent again from the Outbox. The journal is outside the encrypted database because it must be
writable while Kiri is locked; it holds only random ids and a time.

## What is stored

The SQLCipher file `kiri-raw.db` holds five tables. Its key is 32 random bytes that are used as they
are. Databases from Kiri 0.1.0 are called `kiri.db` and stay in use; there SQLCipher derives the key
from those bytes, which makes unlocking slower. A new version of the tables is reached step by step in
`upgradeSchema`, in one transaction.

- `accounts`: server settings, display name and, if it differs, the user name. No password.
- `messages`: headers, flags, recipients (including Bcc for local drafts), preview, cleaned
  body text and cleaned HTML. Local Sent messages and local drafts have no server UID. Local
  drafts also store `draft_uid` (the uploaded server Drafts UID) and `draft_dirty` (needs
  upload or link repair). `seen_pending` and `star_pending` mark read and star changes that have not reached the server, and
  `attachments` lists the files of a message.
- `files` and `file_parts`: the files of drafts, Outbox messages and local Sent copies, in pieces of
  228 kB. Triggers remove them together with their message.
- `meta`: the first-sync baseline flag, the highest Inbox UID seen, the highest one from when Kiri was last open, how much of each folder is
  kept and whether the server has more, the last seen UIDVALIDITY for each folder, discovered
  server folder paths, the folder list shown in the Folders tab with its unread counts and pins, queued server draft
  deletion Message-IDs when the server was unreachable, the name you gave each account, and the ids of Outbox messages
  that could not be sent, each with the kind of error.

The database uses `PRAGMA secure_delete = ON` so deleted rows are overwritten, and
`PRAGMA cipher_memory_security = ON` to reduce secrets in swap. SQLCipher's own logging is
turned off. DataStore holds only settings, the random id of the account opened last, and the notification choice and last sync
time/error message of each account.

Signing out first says how many messages in the Outbox and drafts that are not on the server would be
lost. It then removes the account row, its messages, its settings and its saved password. The other
accounts are not touched. Mail on the server
is not touched. The database file itself stays, encrypted, and is reused if you add an account
again.

## Permissions

| Permission | Why |
| --- | --- |
| Internet | IMAP and SMTP connections |
| Network state | WorkManager waits for the network type you choose |
| Notifications | Optional; asked when you turn on new-mail notifications or when a message first has to wait |
| Biometric | Install-time permission for the app lock screen lock/fingerprint prompt; gives no access to biometric data |
| Hide overlay windows | Install-time permission; hides other apps' overlay windows while Kiri is open |
| Wake lock, receive boot completed, foreground service | Added by the WorkManager library, not by Kiri's own code, so a scheduled sync can run and be rescheduled after a reboot |
| Dynamic receiver permission (signature level) | Added by AndroidX; only this app's signed copy can send it |

There is no storage, contacts, location, camera or Google services permission. Screenshots and
the recent-apps preview are blocked with `FLAG_SECURE`. Other apps cannot draw overlays over
Kiri.

## Tests

Tests in `app/src/test` run on the computer. They cover MIME parsing, HTML cleaning and link
checks, address parsing, IMAP wire helpers, message building and dot-stuffing, reply and
mailto building, provider presets, and search matching (letter case ignored, including
non-ASCII letters), attachment names and lists, folder order and nesting, the Outbox rules, and what belongs to which account. `ImapClientTest` and `SmtpClientTest` also run the real
IMAP and SMTP clients against in-process TLS fake servers: implicit TLS and STARTTLS, AUTH
PLAIN and LOGIN, files of many sizes and names, the size limit of a server, a lost answer after sending, shared and cancelled connections, wrong passwords, untrusted certificates, rejected recipients and chunked
fetches. They run before every CI build.

Dev builds trust user-installed CAs (release builds do not), so a test certificate can be
installed on a test device to connect to a local fake server.

## Publishing on Zapstore

Releases also go to Zapstore, the Nostr app store, by hand from the Actions tab.
`zapstore.yaml` is the store listing. `.github/workflows/zapstore-publish.yml` builds Zapstore's
publishing tool with one added file, `.github/zapstore/ci_proof_signer.go`, which signs the app's
claim with the release key from the repository's secrets, and publishes the newest release
signed through a bunker (the `SIGN_WITH` secret). `.github/zapstore/zsp-signer.patch` keeps a
relay that is down from blocking the request to the signer. `.github/workflows/zapstore-claim.yml`
signs a claim message from zapstore.dev on its own. See the README's Zapstore section.
