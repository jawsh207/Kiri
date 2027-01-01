package app.kiri.email.data

import app.kiri.email.mail.Addresses
import app.kiri.email.mail.Attachment
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.BODIES_PER_COMMAND
import app.kiri.email.mail.FetchedBody
import app.kiri.email.mail.FetchedHeader
import app.kiri.email.mail.ImapClient
import app.kiri.email.mail.ImapWire
import app.kiri.email.mail.MailAddress
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.MailboxInfo
import app.kiri.email.mail.MimeParser
import app.kiri.email.mail.OutgoingFile
import app.kiri.email.mail.OutgoingMail
import app.kiri.email.mail.ParsedContent
import app.kiri.email.mail.RemoteImages
import app.kiri.email.mail.SecureSocket
import app.kiri.email.mail.SmtpClient
import app.kiri.email.mail.TlsSockets
import app.kiri.email.mail.networkCall
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The one place that combines the network, the encrypted database and the Keystore secrets.
 * Network work runs on [Dispatchers.IO]. A sync fetches the newest 200 headers for a server
 * folder (more after Load older mail), updates read and star flags, removes mail that has left the folder, and prefetches
 * a limited number of small bodies so recent mail can be read offline. Local drafts stay in
 * the Drafts folder and are kept when server mail is synced or reset.
 */
class MailRepository(
    private val db: KiriDatabase,
    private val secrets: SecureStore,
    private val journal: SentJournal,
    private val sockets: TlsSockets = SecureSocket,
) {
    private val sessions = ImapSessions(sockets)

    /** The locks of one account, so a slow mail server holds up only its own account. */
    private class AccountLocks {
        /** Serializes server folder changes across sync, delete and move, so a sync cannot bring a deleted row back. */
        val folders = Mutex()

        /** Serializes draft uploads and server draft deletions across sync and compose. */
        val drafts = Mutex()

        /** One pass over the Outbox at a time, so the app and the background job cannot send twice. */
        val outbox = Mutex()

        /** One pass over the copies for the server's Sent folder at a time. */
        val sentCopies = Mutex()
    }

    private val accountLocks = ConcurrentHashMap<String, AccountLocks>()
    private val draftQueueLock = Any()
    private val outboxFailureLock = Any()
    /** Outbox messages in use right now. They can be neither edited, deleted nor sent again. */
    private val sending: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _changes = MutableStateFlow(0)

    /** The jobs that upload drafts or wait to do so, by account. They end when the account goes. */
    private val uploads = ConcurrentHashMap<String, MutableSet<Job>>()

    /** The draft on the compose screen, if any. A sync never removes it, or its files would go too. */
    @Volatile
    var openDraft: () -> String? = { null }

    /** Goes up when the Outbox changes or the background job syncs, so open screens can follow. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun locks(accountId: String): AccountLocks = accountLocks.computeIfAbsent(accountId) { AccountLocks() }

    /**
     * Runs [block] with the folders of an account locked, and with [drafts] also its drafts. The drafts
     * always come first: an upload can hold them for minutes, and must not hold up the folders with that.
     */
    private suspend fun <T> withFolders(accountId: String, drafts: Boolean = false, block: suspend () -> T): T {
        val locks = locks(accountId)
        return if (drafts) locks.drafts.withLock { locks.folders.withLock { block() } } else locks.folders.withLock { block() }
    }

    /** Every account, in the order they were added. */
    suspend fun accounts(): List<Account> = withContext(Dispatchers.IO) { db.accounts() }

    /**
     * Checks IMAP and SMTP sign-in, finds every server folder, then saves the account.
     * The password is wrapped with the Keystore key only after both servers accept it.
     */
    suspend fun addAccount(form: AccountForm): Account = withContext(Dispatchers.IO) {
        val email = form.email.trim().lowercase(Locale.ROOT)
        if (!Addresses.isValid(email)) throw MailException(MailErrorKind.NotConfigured)
        if (form.password.isEmpty()) throw MailException(MailErrorKind.Auth)
        val imapHost = checkHost(form.imapHost)
        val smtpHost = checkHost(form.smtpHost)
        if (form.imapPort !in 1..65535 || form.smtpPort !in 1..65535) throw MailException(MailErrorKind.NotConfigured)
        // The same mailbox twice would show every message and notification twice.
        if (db.accounts().any { it.email == email }) throw MailException(MailErrorKind.AlreadyAdded)
        val displayName = form.displayName.filter { it == ' ' || it.code >= 0x20 }.replace(Regex("\\s+"), " ").trim().take(80)
            .ifEmpty { email.substringBefore('@') }
        val now = System.currentTimeMillis()
        val probe = Account(
            id = "probe",
            email = email,
            displayName = displayName,
            imapHost = imapHost,
            imapPort = form.imapPort,
            imapTls = form.imapTls,
            smtpHost = smtpHost,
            smtpPort = form.smtpPort,
            smtpTls = form.smtpTls,
            sentFolder = "Sent",
            createdAt = now,
            login = form.login.filter { it.code >= 0x20 }.trim().take(254).takeIf { it != email }.orEmpty(),
        )
        val (boxes, sizeLimit) = checkSignIn(probe, form.password)
        val roles = ImapWire.specialFolders(boxes)
        val id = UUID.randomUUID().toString()
        val account = probe.copy(id = id, sentFolder = roles[Folder.Sent] ?: "Sent")
        secrets.putPassword(id, form.password)
        try {
            db.insertAccount(account)
            storeFolderState(account, boxes)
            noteSizeLimit(id, sizeLimit)
        } catch (error: Throwable) {
            runCatching { db.deleteAccount(id) }
            secrets.removePassword(id)
            throw error
        }
        account
    }

    /** Signs in to both servers of [account]. Returns the mailboxes, which a new account needs, and the size limit for mail. */
    private fun checkSignIn(account: Account, password: String): Pair<List<MailboxInfo>, Long?> {
        val boxes = networkCall {
            ImapClient(account, password, sockets).use { imap ->
                imap.connect()
                imap.listMailboxes()
            }
        }
        val limit = networkCall {
            SmtpClient(account, password, sockets).use { smtp ->
                smtp.connect()
                smtp.sizeLimit
            }
        }
        return boxes to limit
    }

    /**
     * Saves a new password for an account, but only after both servers accept it, so a typing
     * mistake cannot replace one that works. Mail in the Outbox that had stopped because of the old
     * password goes back to waiting.
     */
    suspend fun updatePassword(accountId: String, password: String) = withContext(Dispatchers.IO) {
        if (password.isEmpty()) throw MailException(MailErrorKind.Auth)
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val (_, sizeLimit) = checkSignIn(account, password)
        secrets.putPassword(accountId, password)
        sessions.closeAll()
        // The account can have been removed during the check. Its password must not stay behind.
        if (db.account(accountId) == null) {
            secrets.removePassword(accountId)
            throw MailException(MailErrorKind.NotConfigured)
        }
        noteSizeLimit(accountId, sizeLimit)
        for ((id, kind) in readFailures(accountId)) if (kind == MailErrorKind.Auth) setFailure(accountId, id, null)
        outboxChanged()
    }

    private fun checkHost(raw: String): String {
        val host = raw.trim().lowercase(Locale.ROOT)
        if (host.isEmpty() || host.length > 253 || !Regex("^[a-z0-9.-]+$").matches(host)) throw MailException(MailErrorKind.NotConfigured)
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) throw MailException(MailErrorKind.NotConfigured)
        return host
    }

    /** Saves the user's own name for an account, such as Work, and returns it as it was saved. */
    suspend fun setLabel(accountId: String, label: String): String = withContext(Dispatchers.IO) {
        val clean = label.filter { it == ' ' || it.code >= 0x20 }.replace(Regex("\\s+"), " ").trim().take(MAX_LABEL)
        db.setLabel(accountId, clean)
        clean
    }

    /** Removes one account with its saved mail and password. The other accounts are not touched. */
    suspend fun removeAccount(accountId: String) = withContext(Dispatchers.IO) {
        // An upload could take minutes, and nobody needs it any more.
        uploads[accountId]?.toList()?.forEach { it.cancel() }
        withFolders(accountId, drafts = true) {
            // Delete the rows before the password, so a failed delete never leaves an
            // account that can no longer open its mail.
            db.deleteAccount(accountId)
            secrets.removePassword(accountId)
            journal.clear(accountId)
        }
        sessions.closeAll()
    }

    /** Hangs up idle connections, so none stays signed in while Kiri is locked. */
    fun closeConnections() = sessions.closeAll()

    /** What would be lost with this account: mail not sent yet, and drafts not on the server yet. */
    suspend fun unsentMail(accountId: String): UnsentMail = withContext(Dispatchers.IO) {
        UnsentMail(db.outboxIds(accountId).size, db.localDrafts(accountId).count { it.dirty }, db.unstoredSent(accountId).size)
    }

    suspend fun messages(accountId: String, folder: Folder, query: String): List<MessageSummary> =
        withContext(Dispatchers.IO) { db.messages(accountId, folder, query) }

    /** Unread messages saved from the Inbox, for the badge on its tab. */
    suspend fun inboxUnread(accountId: String): Int =
        withContext(Dispatchers.IO) { db.unreadCount(accountId, Folder.Inbox) }

    /** The Outbox as the screens show it. */
    suspend fun outboxStatus(accountId: String): OutboxStatus = withContext(Dispatchers.IO) { readOutbox(accountId) }

    private fun readOutbox(accountId: String): OutboxStatus {
        val ids = db.outboxIds(accountId)
        return OutboxStatus(ids, sending = ids.filterTo(mutableSetOf()) { it in sending }, failed = readFailures(accountId, ids))
    }

    private fun folderMetaKey(accountId: String, folder: Folder): String = "folder_${accountId}_${folder.key}"

    private fun foldersMetaKey(accountId: String): String = "folders_$accountId"

    /**
     * Saves the server's mailbox list and the folder list for the Folders tab. Returns the
     * server path of each folder. Standard folders need a server mailbox; Drafts is always
     * listed because Kiri keeps its own drafts. Other mailboxes become custom folders.
     */
    private fun storeFolderState(account: Account, boxes: List<MailboxInfo>): Map<String, String> = db.batch {
        val usable = boxes.filter { box ->
            box.name.isNotBlank() &&
                box.name.none { it.code < 0x20 } &&
                box.flags.none { it.equals("\\NOSELECT", ignoreCase = true) || it.equals("\\NONEXISTENT", ignoreCase = true) }
        }
        val roles = ImapWire.specialFolders(usable)
        roles[Folder.Sent]?.let { sent ->
            if (account.sentFolder != sent) db.updateSentFolder(account.id, sent)
        }
        for (folder in Folder.standardServerFolders) {
            val key = folderMetaKey(account.id, folder)
            val path = roles[folder]
            if (!path.isNullOrBlank()) db.setMeta(key, path) else db.removeMeta(key)
        }
        val systemNames = (listOf("inbox") + roles.values.map { it.lowercase(Locale.ROOT) }).toSet()
        // A server's own Starred folder repeats what the Starred tab shows.
        val custom = usable.filter { box -> box.flags.none { it.equals("\\FLAGGED", ignoreCase = true) } }.map { it.name }
            .filter { it.lowercase(Locale.ROOT) !in systemNames }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedBy { ImapWire.decodeMailboxName(it).lowercase(Locale.ROOT) }
        val folders = FolderList.ordered(Folder.standardServerFolders.filter { roles[it] != null } + custom.map { Folder.custom(it) })
        usable.firstNotNullOfOrNull { it.delimiter }?.let { db.setMeta(delimiterKey(account.id), it) }
        db.setMeta(foldersMetaKey(account.id), folders.joinToString("\n") { it.key })
        val paths = mutableMapOf(Folder.Inbox.key to "INBOX")
        for (folder in Folder.standardServerFolders) roles[folder]?.let { paths[folder.key] = it }
        for (folder in folders) {
            if (folder.isCustom) paths[folder.key] = folder.path
        }
        // Drafts and the Outbox live on the phone as well. A list without the Inbox is not a whole one.
        if (usable.any { it.name.equals("INBOX", ignoreCase = true) }) {
            db.forgetOtherFolders(account.id, paths.keys + Folder.Drafts.key + Folder.Outbox.key)
        }
        paths
    }

    /** Server mailbox path for [folder] from the last discovery or folder key. */
    private fun cachedPath(accountId: String, folder: Folder): String? = when {
        folder == Folder.Inbox -> "INBOX"
        folder.isLocalOnly -> null
        folder.isCustom -> folder.path
        else -> db.meta(folderMetaKey(accountId, folder))
    }

    private fun validityKey(accountId: String, folder: Folder): String = "uidvalidity_${accountId}_${folder.key}"

    /**
     * Opens [folder] for work on saved messages. If the server replaced the folder since the last
     * sync, the saved UIDs may now belong to other messages, so nothing is touched.
     */
    private fun selectForAction(imap: ImapClient, accountId: String, folder: Folder) {
        val path = cachedPath(accountId, folder)
        if (path.isNullOrBlank()) throw MailException(MailErrorKind.Protocol)
        val info = imap.select(path)
        val saved = db.meta(validityKey(accountId, folder))?.toLongOrNull() ?: 0L
        if (saved != 0L && info.uidValidity != 0L && saved != info.uidValidity) throw MailException(MailErrorKind.FolderChanged)
    }

    /** Folders shown in the Folders tab, from the last server LIST. */
    suspend fun folders(accountId: String): List<Folder> = withContext(Dispatchers.IO) { storedFolders(accountId) }

    private fun storedFolders(accountId: String): List<Folder> {
        val found = db.meta(foldersMetaKey(accountId)).orEmpty().split('\n').filter { it.isNotEmpty() }.map { Folder.fromKey(it) }
        return FolderList.ordered(found)
    }

    private fun unreadKey(accountId: String): String = "unread_$accountId"
    private fun pinnedKey(accountId: String): String = "pinned_$accountId"
    private fun delimiterKey(accountId: String): String = "delimiter_$accountId"

    /** Unread counts, pins and nesting for the Folders tab, as last saved. */
    suspend fun folderInfo(accountId: String): FolderInfo = withContext(Dispatchers.IO) {
        FolderInfo(
            unread = FolderList.decodeCounts(db.meta(unreadKey(accountId)).orEmpty()),
            pinned = db.meta(pinnedKey(accountId)).orEmpty().split('\n').filter { it.isNotEmpty() }.toSet(),
            delimiter = db.meta(delimiterKey(accountId)) ?: "/",
        )
    }

    /** Keeps one of the user's folders at the top of the Folders tab, or puts it back. */
    suspend fun setPinned(accountId: String, folder: Folder, pinned: Boolean) = withContext(Dispatchers.IO) {
        val now = folderInfo(accountId).pinned
        db.setMeta(pinnedKey(accountId), (if (pinned) now + folder.key else now - folder.key).joinToString("\n"))
    }

    /**
     * Asks the server how much unread mail each folder has. It holds no lock, so opening a folder
     * does not wait for it. Folders where a count says little, such as Sent, are left out.
     */
    suspend fun refreshUnreadCounts(accountId: String): Unit = ImapSessions.cancellable {
        val account = db.account(accountId) ?: return@cancellable
        val password = secrets.getPassword(accountId) ?: return@cancellable
        val folders = storedFolders(accountId).filter { it == Folder.Archive || it == Folder.Spam || it.isCustom }.take(MAX_COUNTED_FOLDERS)
        val counts = networkCall {
            sessions.use(account, password) { imap ->
                // Gmail has no Archive but All Mail, which repeats the unread mail of the Inbox.
                val allMail = imap.listMailboxes().filter { "\\ALL" in it.flags }.map { it.name }
                folders.mapNotNull { folder ->
                    val path = cachedPath(accountId, folder)?.takeIf { it !in allMail } ?: return@mapNotNull null
                    imap.unreadCount(path)?.let { folder.key to it }
                }.toMap()
            }
        }
        if (db.account(accountId) != null) db.setMeta(unreadKey(accountId), FolderList.encodeCounts(counts))
    }

    /** The background sync of the Inbox. Counts new mail for notifications. */
    suspend fun syncInbox(accountId: String): SyncOutcome = ImapSessions.cancellable {
        withFolders(accountId) {
            val outcome = syncFolderInternal(accountId, Folder.Inbox)
            _changes.update { it + 1 }
            outcome
        }
    }

    /**
     * Syncs one folder with the server. A missing server folder is empty, not an error. [syncDrafts] is to follow. False for Drafts
     * while one is being uploaded: that can take minutes, so the caller tries again after [syncDrafts].
     */
    suspend fun syncFolder(accountId: String, folder: Folder): Boolean = ImapSessions.cancellable {
        when (folder) {
            Folder.Outbox -> true
            Folder.Starred -> {
                withFolders(accountId) { syncStarred(accountId) }
                true
            }
            Folder.Drafts -> {
                // An upload must not end halfway through this, or it looks like another app's draft.
                val drafts = locks(accountId).drafts
                if (!drafts.tryLock()) return@cancellable false
                try {
                    withFolders(accountId) {
                        processPendingDraftDeletesLocked(accountId)
                        syncFolderInternal(accountId, folder)
                    }
                } finally {
                    drafts.unlock()
                }
                true
            }
            else -> {
                withFolders(accountId) {
                    syncFolderInternal(accountId, folder)
                    // Kiri is open and shows this mail, so a later notification does not count it again.
                    if (folder == Folder.Inbox) markInboxSeen(accountId)
                }
                true
            }
        }
    }

    private fun highestKey(accountId: String): String = "highest_uid_$accountId"
    private fun seenKey(accountId: String): String = "seen_uid_$accountId"
    private fun depthKey(accountId: String, folder: Folder): String = "depth_${accountId}_${folder.key}"
    private fun modSeqKey(accountId: String, folder: Folder): String = "modseq_${accountId}_${folder.key}"
    private fun olderKey(accountId: String, folder: Folder): String = "older_${accountId}_${folder.key}"

    private fun markInboxSeen(accountId: String) {
        db.meta(highestKey(accountId))?.let { db.setMeta(seenKey(accountId), it) }
    }

    /** The user has Kiri open. New-mail notifications count again from here. */
    suspend fun markSeen() = withContext(Dispatchers.IO) { for (account in db.accounts()) markInboxSeen(account.id) }

    /** How many of the newest messages of [folder] are kept here. */
    private fun depth(accountId: String, folder: Folder): Int =
        db.meta(depthKey(accountId, folder))?.toIntOrNull()?.coerceIn(TRACKED_MESSAGES, MAX_TRACKED_MESSAGES) ?: TRACKED_MESSAGES

    /** True when the server has older mail in [folder] that can still be loaded. */
    suspend fun hasOlder(accountId: String, folder: Folder): Boolean = withContext(Dispatchers.IO) {
        !folder.isLocalOnly && db.meta(olderKey(accountId, folder)) == "1" && depth(accountId, folder) < MAX_TRACKED_MESSAGES
    }

    /** Keeps more of [folder] from now on. The next [syncFolder] loads it. */
    suspend fun keepOlder(accountId: String, folder: Folder) = withContext(Dispatchers.IO) {
        val more = (depth(accountId, folder) + TRACKED_MESSAGES).coerceAtMost(MAX_TRACKED_MESSAGES)
        db.setMeta(depthKey(accountId, folder), more.toString())
    }

    /** Syncs the list of [folder]. Loading text ahead comes last, and a failure there does not undo the rest. */
    private fun syncFolderInternal(accountId: String, folder: Folder): SyncOutcome {
        var done: SyncOutcome? = null
        return try {
            syncList(accountId, folder) { done = it }
        } catch (error: MailException) {
            done ?: throw error
        }
    }

    private fun syncList(accountId: String, folder: Folder, onListed: (SyncOutcome) -> Unit): SyncOutcome {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        return networkCall {
            sessions.use(account, password) { imap ->
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val boxes = imap.listMailboxes()
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val paths = storeFolderState(account, boxes)
                val path = paths[folder.key]
                if (path.isNullOrBlank()) {
                    // Not in LIST: show the folder empty and do not report a sync error.
                    db.clearFolder(account.id, folder)
                    if (folder == Folder.Drafts) db.resetDraftLinks(account.id)
                    return@use SyncOutcome(0)
                }
                val info = imap.selectOrNull(path) ?: throw MailException(MailErrorKind.Protocol)
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val validityKey = validityKey(account.id, folder)
                val highestKey = highestKey(account.id)
                val baselineKey = "baseline_${account.id}"
                val baselineDone = db.meta(baselineKey) == "1"
                val storedValidity = db.meta(validityKey)?.toLongOrNull()
                val replaced = storedValidity != null && storedValidity != 0L && info.uidValidity != 0L && storedValidity != info.uidValidity
                if (replaced) {
                    // UIDs were reused for different messages: throw away this folder's server cache.
                    db.removeMeta(unloadedKey(account.id, folder))
                    db.clearFolder(account.id, folder)
                    if (folder == Folder.Drafts) db.resetDraftLinks(account.id)
                }
                if (info.uidValidity != 0L) db.setMeta(validityKey, info.uidValidity.toString())

                val keep = imap.newestUids(info.exists, depth(account.id, folder))
                // An empty answer for a mailbox with mail is a server fault, not an empty folder.
                if (keep.isEmpty() && info.exists > 0) throw MailException(MailErrorKind.Protocol)
                val keepSet = keep.toHashSet()
                val cached = db.cachedUids(account.id, folder)
                pushPendingFlags(imap, account.id, folder)
                // Starred mail is kept however old it is, so the Starred tab has all of it.
                val starred = if (folder == Folder.Drafts) emptyList() else imap.starredUids()
                val wanted = keep + starred.takeLast(TRACKED_MESSAGES).filter { it !in keepSet }
                val wantedSet = wanted.toHashSet()
                // Mail that is no longer among the newest leaves the phone, or every sync would ask
                // about more of it. A star keeps it, and so does a change the server refused so far.
                val first = keep.firstOrNull()
                val noted = MailFlag.entries.flatMap { flag -> listOf(true, false).flatMap { db.pendingFlagUids(account.id, folder, flag, it) } }.toSet()
                val starredSet = starred.toHashSet()
                val old = cached.keys.filter { first != null && it < first && it !in starredSet && it !in noted }.toSet()
                val checked = cached.keys - old
                // A server that counts its changes is asked only for those since the last sync.
                val since = db.meta(modSeqKey(account.id, folder))?.toLongOrNull()?.takeIf { !replaced }
                val newest = info.highestModSeq
                val counted = since != null && newest != null && newest >= since
                val flags = when {
                    !counted -> imap.fetchFlags(checked)
                    newest == since -> emptyMap()
                    else -> imap.fetchFlags(checked, changedSince = since)
                }
                // Such an answer does not say what is gone, so that is asked apart.
                val present = if (counted) imap.existingUids(checked.filter { it !in keepSet }) else flags.keys
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val stale = cached.keys.filter { it in old || (it !in keepSet && it !in present) }
                db.batch {
                    if (stale.isNotEmpty()) db.deleteFolderUids(account.id, folder, stale)
                    // Sent mail always counts as read, whatever the server says.
                    if (folder != Folder.Sent) applyFlags(account.id, folder, MailFlag.Read, flags)
                    applyFlags(account.id, folder, MailFlag.Starred, flags)
                    db.setMeta(olderKey(account.id, folder), if (info.exists > keep.size) "1" else "0")
                    // The number from before the flags were read, so a change since then is seen next time.
                    if (newest == null) db.removeMeta(modSeqKey(account.id, folder)) else db.setMeta(modSeqKey(account.id, folder), newest.toString())
                }
                // The headers of a message never change, so only new mail is fetched. Drafts are few,
                // and all of them are needed to tell Kiri's own copies from those of other apps.
                val fetched = imap.fetchHeaders(if (folder == Folder.Drafts) wanted else wanted.filter { it !in cached }).filter { it.uid in wantedSet }
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val fetchedRows = fetched.map { incomingHeader(account.id, folder, it) }
                val rows = if (folder == Folder.Drafts) withoutOwnDrafts(imap, account.id, fetchedRows, cached.keys) else fetchedRows
                db.upsertHeaders(rows)
                if (folder == Folder.Sent) db.deleteLocalSentCopies(account.id)

                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val outcome = if (folder == Folder.Inbox) {
                    // UIDs only go up, so new mail is above the highest one seen so far. Older mail
                    // that is loaded later is not new.
                    val highest = if (replaced) 0L else {
                        db.meta(highestKey)?.toLongOrNull() ?: cached.keys.maxOrNull() ?: 0L
                    }
                    val top = maxOf(highest, keep.lastOrNull() ?: 0L)
                    val counts = baselineDone && !replaced
                    val seen = if (counts) db.meta(seenKey(account.id))?.toLongOrNull() ?: highest else top
                    val found = if (!counts) SyncOutcome(0) else SyncOutcome(
                        newCount = db.unreadAbove(account.id, folder, highest),
                        unseenCount = db.unreadAbove(account.id, folder, minOf(seen, highest)),
                    )
                    db.batch {
                        db.setMeta(baselineKey, "1")
                        db.setMeta(highestKey, top.toString())
                        db.setMeta(seenKey(account.id), seen.toString())
                    }
                    found
                } else {
                    SyncOutcome(0)
                }
                onListed(outcome)
                // Older mail that the user loaded is fetched when it is opened, not all of it ahead.
                loadAhead(imap, account.id, folder, keep.takeLast(TRACKED_MESSAGES).toHashSet() + wantedSet.filter { it in starredSet })
                outcome
            }
        }
    }

    private fun unloadedKey(accountId: String, folder: Folder): String = "unloaded_${accountId}_${folder.key}"

    /**
     * Loads the text of some recent mail in [wanted], so that it opens at once and without a connection. A
     * message that the server cannot give is left out from then on, and loaded only when it is opened. When
     * the connection breaks, the ones asked for together are next asked for one by one, to find the bad one.
     */
    private fun loadAhead(imap: ImapClient, accountId: String, folder: Folder, wanted: Set<Long>) {
        val key = unloadedKey(accountId, folder)
        val notes = LoadNotes.decode(db.meta(key).orEmpty())
        val chosen = mutableListOf<Long>()
        var planned = 0L
        for ((uid, bytes) in db.withoutBody(accountId, folder)) {
            if (chosen.size >= PREFETCH_MAX_MESSAGES) break
            val size = if (bytes > 0) bytes else PREFETCH_MAX_BYTES
            if (uid !in wanted || uid in notes.left || size > PREFETCH_MAX_BYTES || planned + size > PREFETCH_TOTAL_BYTES) continue
            chosen += uid
            planned += size
        }
        var now = notes
        for (group in notes.groups(chosen, BODIES_PER_COMMAND)) {
            val bodies = try {
                imap.fetchBodies(group)
            } catch (error: MailException) {
                if (db.account(accountId) != null) db.setMeta(key, LoadNotes.encode(now.broke(group)))
                throw error
            }
            storeBodies(accountId, folder, bodies)
            now = now.loaded(group, bodies.map { it.uid }.toSet())
        }
        if (now != notes && db.account(accountId) != null) db.setMeta(key, LoadNotes.encode(now))
    }

    /**
     * Leaves Kiri's own uploaded drafts out of the server's list, because the phone's copy stands for
     * them, and settles where the two differ. Another mail app that changes such a draft saves a new
     * message, often with the same Message-ID. That newer text is never replaced: a phone copy without
     * changes makes way for it, and one with changes stays beside it.
     */
    private fun withoutOwnDrafts(imap: ImapClient, accountId: String, fetched: List<IncomingHeader>, listed: Set<Long>): List<IncomingHeader> {
        val drafts = db.localDrafts(accountId)
        val waiting = pendingDraftDeletes(accountId).map { it.messageId.lowercase(Locale.ROOT) }.toSet()
        val byUid = drafts.filter { it.serverUid != null }.associateBy { it.serverUid!! }
        val byMessageId = drafts.filter { it.messageId.isNotBlank() }.associateBy { it.messageId.lowercase(Locale.ROOT) }
        val own = mutableMapOf<String, MutableList<Long>>()
        val replaced = mutableSetOf<String>()
        val hidden = mutableListOf<Long>()
        val rows = mutableListOf<IncomingHeader>()
        for (row in fetched) {
            val messageId = row.messageId.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
            val same = messageId?.let { byMessageId[it] }
            // One that is just as Kiri uploads them is left from an upload that broke off. The Message-ID
            // alone says nothing: another app that changes the draft keeps it.
            val mine = byUid[row.uid] ?: same?.takeIf { row.ownCopy }
            when {
                mine != null -> {
                    own.getOrPut(mine.id) { mutableListOf() } += row.uid
                    hidden += row.uid
                }
                // About to be removed from the server. What another app wrote was listed before.
                messageId != null && messageId in waiting && row.ownCopy -> hidden += row.uid
                else -> {
                    if (same != null) replaced += same.id
                    rows += row
                }
            }
        }
        for (draft in drafts) {
            // Changes made here are kept in any case, and uploaded after this.
            if (draft.dirty) continue
            val uid = draft.serverUid
            when {
                // Uploaded, but the server's number for it is not known: upload it once more.
                uid == null -> db.updateDraftLink(accountId, draft.id, draft.dateMillis, false, null, null)
                uid in own[draft.id].orEmpty() -> Unit
                imap.existingUids(listOf(uid)).isNotEmpty() -> Unit
                // On screen now. It stays until it is closed, with its files.
                draft.id == openDraft() -> Unit
                // Changed, sent or deleted on another device: the copy here is out of date.
                draft.id in replaced || imap.searchHeader("Message-ID", draft.messageId).isEmpty() -> db.deleteUnchangedDraft(accountId, draft)
            }
        }
        if (hidden.isNotEmpty()) db.deleteFolderUids(accountId, Folder.Drafts, hidden)
        return rows
    }

    private fun incomingHeader(accountId: String, folder: Folder, header: FetchedHeader): IncomingHeader {
        // A header that cannot be read must not hold up the rest either.
        val parsed = runCatching { MimeParser.parseHeaders(header.headerBytes) }.getOrElse { MimeParser.parseHeaders(ByteArray(0)) }
        val date = MimeParser.messageDate(MimeParser.parseInternalDate(header.internalDate), parsed.dateMillis) ?: System.currentTimeMillis()
        return IncomingHeader(
            id = messageId(accountId, folder, header.uid),
            accountId = accountId,
            folder = folder,
            uid = header.uid,
            fromName = parsed.fromName,
            fromAddress = parsed.fromAddress,
            to = parsed.to,
            cc = parsed.cc,
            subject = parsed.subject,
            dateMillis = date,
            // The database keeps mail read while its \Seen update is still on the way.
            read = folder == Folder.Sent || header.flags.any { it.equals("\\SEEN", ignoreCase = true) },
            starred = header.flags.any { it.equals("\\FLAGGED", ignoreCase = true) },
            messageId = parsed.messageId,
            inReplyTo = parsed.inReplyTo,
            references = parsed.references,
            sizeBytes = header.sizeBytes,
            replyTo = parsed.replyTo,
            ownCopy = parsed.ownCopy,
        )
    }

    /** Takes over one flag for mail that is older than the headers a sync fetches. */
    private fun applyFlags(accountId: String, folder: Folder, flag: MailFlag, flags: Map<Long, Set<String>>) {
        val (on, off) = flags.keys.partition { flag.wire.uppercase(Locale.ROOT) in flags.getValue(it) }
        db.applyServerFlag(accountId, folder, flag, true, on)
        db.applyServerFlag(accountId, folder, flag, false, off)
    }

    /**
     * Finds starred mail without syncing whole folders. Stars are kept per folder on the server, so
     * this looks where mail usually is and where some was starred. Only headers that are missing
     * here are fetched.
     */
    private fun syncStarred(accountId: String) {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        val sources = (listOf(Folder.Inbox, Folder.Archive) + db.starredFolders(accountId)).distinct() - setOf(Folder.Drafts, Folder.Spam, Folder.Trash)
        networkCall {
            sessions.use(account, password) { imap ->
                for (folder in sources) {
                    val path = cachedPath(accountId, folder) ?: continue
                    val info = imap.selectOrNull(path) ?: continue
                    val key = validityKey(accountId, folder)
                    val saved = db.meta(key)?.toLongOrNull() ?: 0L
                    // The server replaced this folder. Its own sync has to start it again first.
                    if (saved != 0L && info.uidValidity != 0L && saved != info.uidValidity) continue
                    if (saved == 0L && info.uidValidity != 0L) db.setMeta(key, info.uidValidity.toString())
                    pushPendingFlags(imap, accountId, folder)
                    val starred = imap.starredUids()
                    val cached = db.cachedUids(accountId, folder).keys
                    db.applyServerFlag(accountId, folder, MailFlag.Starred, true, starred.filter { it in cached })
                    db.applyServerFlag(accountId, folder, MailFlag.Starred, false, cached - starred.toSet())
                    val missing = starred.takeLast(TRACKED_MESSAGES).filter { it !in cached }
                    if (db.account(accountId) == null) return@use
                    db.upsertHeaders(imap.fetchHeaders(missing).map { incomingHeader(accountId, folder, it) })
                }
            }
        }
    }

    /**
     * Loads one message for reading. If its body is not cached, it is fetched from its server
     * folder, checked against the size limit, cleaned and saved. Opening marks it as read locally.
     */
    suspend fun openMessage(messageId: String): FullMessage? = ImapSessions.cancellable {
        var summary = db.summary(messageId) ?: return@cancellable null
        if (!summary.hasBody && !summary.folder.isLocalOnly && summary.uid != null) {
            loadBody(summary)
            summary = db.summary(messageId) ?: return@cancellable null
            if (!summary.hasBody) throw MailException(MailErrorKind.Protocol)
        }
        if (!summary.read) {
            db.setFlag(summary.accountId, listOf(messageId), MailFlag.Read, on = true)
            summary = summary.copy(read = true)
        }
        db.fullMessage(messageId)?.copy(summary = summary)
    }

    private fun loadBody(summary: MessageSummary) =
        if (summary.sizeBytes > MAX_BODY_BYTES) storeBigBody(summary) else storeBodies(summary.accountId, summary.folder, listOf(fetchBody(summary)))

    /** Downloads one whole message from its server folder, within the size limit. */
    private fun fetchBody(summary: MessageSummary): FetchedBody {
        if (summary.sizeBytes > MAX_BODY_BYTES) throw MailException(MailErrorKind.TooLarge)
        return withMessage(summary) { imap, uid ->
            imap.fetchBodies(listOf(uid)).firstOrNull { it.uid == uid } ?: throw MailException(MailErrorKind.Protocol)
        }
    }

    /**
     * Loads what is shown of a message that is too big to load whole: its start, which holds the text
     * in nearly all mail, and the server's list of its files. Without that list the text is still shown.
     */
    private fun storeBigBody(summary: MessageSummary) {
        var start: FetchedBody? = null
        val files = try {
            withMessage(summary) { imap, uid ->
                start = imap.fetchStart(uid, BODY_START_BYTES) ?: throw MailException(MailErrorKind.Protocol)
                imap.fetchFiles(uid)
            }
        } catch (error: MailException) {
            if (start == null || error.kind !in setOf(MailErrorKind.Protocol, MailErrorKind.TooLarge)) throw error
            null
        }
        storeBodies(summary.accountId, summary.folder, listOfNotNull(start), files?.map { it.info })
    }

    /**
     * Hands over the bytes of one attachment in order. Those of received mail are fetched each time
     * and never stored by Kiri. A message written here has its own.
     */
    suspend fun readAttachment(messageId: String, index: Int, out: (ByteArray) -> Unit): Unit = ImapSessions.cancellable {
        val message = db.fullMessage(messageId) ?: throw MailException(MailErrorKind.Protocol)
        when {
            message.summary.uid == null -> readFile(db.draftFiles(messageId).getOrNull(index) ?: throw MailException(MailErrorKind.Protocol), out)
            message.summary.sizeBytes > MAX_BODY_BYTES -> withParts(message, listOf(index)) { _, read -> read(out) }
            else -> out(MimeParser.attachmentBytes(fetchBody(message.summary).bytes, index) ?: throw MailException(MailErrorKind.Protocol))
        }
    }

    /**
     * Loads files of a message that is too big to load whole, one after the other and with one
     * connection. [take] gets the place of the file in the list and a function that loads it.
     */
    private fun withParts(message: FullMessage, wanted: List<Int>, take: (Int, read: ((ByteArray) -> Unit) -> Unit) -> Unit) =
        withMessage(message.summary) { imap, uid ->
            val parts = imap.fetchFiles(uid) ?: throw MailException(MailErrorKind.Protocol)
            for (index in wanted) {
                val part = parts.getOrNull(index)
                // It must be the file that the user saw in the list.
                if (part == null || part.info != message.attachments.getOrNull(index)) throw MailException(MailErrorKind.Protocol)
                take(index) { out -> imap.fetchFile(uid, part, out) }
            }
        }

    /** Runs [block] with the folder of a received message open. */
    private fun <T> withMessage(summary: MessageSummary, block: (ImapClient, Long) -> T): T {
        val uid = summary.uid ?: throw MailException(MailErrorKind.Protocol)
        val account = db.account(summary.accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(account.id) ?: throw MailException(MailErrorKind.Auth)
        return networkCall {
            sessions.use(account, password) { imap ->
                selectForAction(imap, account.id, summary.folder)
                block(imap, uid)
            }
        }
    }

    /** Reads the stored pieces of [file] in order. */
    private fun readFile(file: DraftFile, take: (ByteArray) -> Unit) {
        var part = 0
        while (true) take(db.filePart(file.id, part++) ?: return)
    }

    private fun wholeFile(file: DraftFile): ByteArray {
        val out = ByteArrayOutputStream(file.info.sizeBytes.toInt())
        readFile(file) { out.write(it) }
        return out.toByteArray()
    }

    private fun outgoing(files: List<DraftFile>): List<OutgoingFile> = files.map { file -> OutgoingFile(file.info) { take -> readFile(file, take) } }

    /** Adds a file to the draft [draftId]. The caller has checked the limits in [Attachments]. */
    suspend fun addFile(draftId: String, info: Attachment, bytes: ByteArray): DraftFile = withContext(Dispatchers.IO) { db.addFile(draftId, info, bytes) }

    suspend fun removeFile(id: String) = withContext(Dispatchers.IO) { db.deleteFile(id) }

    /** Tidies up after Kiri was closed while a file was being added. Only when nothing is being written. */
    suspend fun removeStrayFiles() = withContext(Dispatchers.IO) { db.deleteStrayFiles() }

    /** How many bytes of files a message of [accountId] can have, by what its mail server last said. */
    suspend fun fileRoom(accountId: String): Long = withContext(Dispatchers.IO) { Attachments.roomFor(db.meta(sizeLimitKey(accountId))?.toLongOrNull()) }

    private fun sizeLimitKey(accountId: String): String = "smtp_size_$accountId"

    private fun noteSizeLimit(accountId: String, limit: Long?) {
        // Nothing may stay behind of an account that was removed meanwhile.
        if (limit == null || db.account(accountId) == null) db.removeMeta(sizeLimitKey(accountId)) else db.setMeta(sizeLimitKey(accountId), limit.toString())
    }

    /** Copies all files of a forwarded message to the draft [draftId], with one download. At most [room] bytes. */
    suspend fun copyFiles(from: ForwardSource, draftId: String, room: Long): List<DraftFile> = ImapSessions.cancellable {
        val here = if (db.summary(from.id) != null) from.id else from.messageId.takeIf { it.isNotBlank() }?.let { db.findMessage(from.accountId, it) }
        val files = try {
            here?.let { filesOf(it, room) }
        } catch (error: MailException) {
            // What the phone knows can be out of date. Then the message is looked for on the server.
            if (from.messageId.isBlank() || error.kind !in setOf(MailErrorKind.Protocol, MailErrorKind.FolderChanged)) throw error
            null
        } ?: filesOf(findOnServer(from), room)
        val before = db.draftFiles(draftId)
        val total = files.sumOf { it.second.size.toLong() } + before.sumOf { it.info.sizeBytes }
        if (files.size + before.size > Attachments.MAX_FILES || total > room) {
            throw MailException(MailErrorKind.TooLargeToSend)
        }
        db.addForwarded(draftId, files)
    }

    /** Looks through the folders for a message that was moved, saves its header and returns its new id. */
    private fun findOnServer(from: ForwardSource): String {
        if (from.messageId.isBlank()) throw MailException(MailErrorKind.MessageGone)
        val account = db.account(from.accountId) ?: throw MailException(MailErrorKind.MessageGone)
        val password = secrets.getPassword(account.id) ?: throw MailException(MailErrorKind.Auth)
        val usual = listOf(Folder.Archive, Folder.Trash, Folder.Inbox, Folder.Sent)
        val folders = (usual + storedFolders(account.id)).distinct().filter { it != Folder.Drafts && !it.isLocalOnly }.take(MAX_COUNTED_FOLDERS)
        return networkCall {
            sessions.use(account, password) { imap ->
                for (folder in folders) {
                    val path = cachedPath(account.id, folder) ?: continue
                    val info = imap.selectOrNull(path) ?: continue
                    val key = validityKey(account.id, folder)
                    val saved = db.meta(key)?.toLongOrNull() ?: 0L
                    if (saved != 0L && info.uidValidity != 0L && saved != info.uidValidity) continue
                    val uid = newestCopy(imap, from.messageId) ?: continue
                    val header = imap.fetchHeaders(listOf(uid)).firstOrNull { it.uid == uid } ?: continue
                    if (saved == 0L && info.uidValidity != 0L) db.setMeta(key, info.uidValidity.toString())
                    db.upsertHeaders(listOf(incomingHeader(account.id, folder, header)))
                    return@use messageId(account.id, folder, uid)
                }
                throw MailException(MailErrorKind.MessageGone)
            }
        }
    }

    /** All files of a message, or an error, so that no file is missing without notice. */
    private fun filesOf(id: String, room: Long): List<Pair<Attachment, ByteArray>> {
        db.summary(id)?.takeIf { !it.hasBody && it.uid != null }?.let { loadBody(it) }
        val message = db.fullMessage(id) ?: throw MailException(MailErrorKind.Protocol)
        return when {
            message.summary.uid == null -> db.draftFiles(id).map { it.info to wholeFile(it) }
            message.summary.sizeBytes > MAX_BODY_BYTES -> {
                val loaded = mutableListOf<Pair<Attachment, ByteArray>>()
                var left = room
                withParts(message, message.attachments.indices.toList()) { index, read ->
                    val bytes = ByteArrayOutputStream()
                    read { piece ->
                        // The sizes in the list are only close, so what arrives is counted.
                        left -= piece.size
                        if (left < 0) throw MailException(MailErrorKind.TooLargeToSend)
                        bytes.write(piece)
                    }
                    loaded += message.attachments[index] to bytes.toByteArray()
                }
                loaded
            }
            else -> {
                val raw = fetchBody(message.summary).bytes
                message.attachments.mapIndexed { index, info ->
                    info to (MimeParser.attachmentBytes(raw, index) ?: throw MailException(MailErrorKind.Protocol))
                }
            }
        }
    }

    /**
     * Stars or unstars mail, or marks it read or unread, on this phone at once. [pushFlags] tells
     * the server. Taking a star away also clears it from other copies of the same message, or the
     * Starred tab would go on showing one of those.
     */
    suspend fun setFlag(accountId: String, ids: List<String>, flag: MailFlag, on: Boolean) = withContext(Dispatchers.IO) {
        val all = if (flag == MailFlag.Starred && !on) db.copiesOf(accountId, ids) else ids
        db.setFlag(accountId, all, flag, on)
    }

    /** Best-effort: tells the server about flag changes. What fails is sent by the next sync. */
    suspend fun pushFlags(accountId: String) = withContext(Dispatchers.IO) {
        locks(accountId).folders.withLock {
            try {
                val folders = db.foldersWithPendingFlags(accountId).filter { !cachedPath(accountId, it).isNullOrBlank() }
                if (folders.isEmpty()) return@withLock
                val account = db.account(accountId) ?: return@withLock
                val password = secrets.getPassword(accountId) ?: return@withLock
                networkCall {
                    sessions.use(account, password) { imap ->
                        for (folder in folders) {
                            // One folder that was replaced must not hold up the others.
                            try {
                                selectForAction(imap, accountId, folder)
                            } catch (error: MailException) {
                                if (error.kind == MailErrorKind.FolderChanged || error.kind == MailErrorKind.Protocol) continue
                                throw error
                            }
                            pushPendingFlags(imap, accountId, folder)
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The notes stay in the database.
            }
        }
    }

    /** Sends flag changes that have not reached the server. The folder is already selected. */
    private fun pushPendingFlags(imap: ImapClient, accountId: String, folder: Folder) {
        for (flag in MailFlag.entries) for (on in listOf(true, false)) {
            val uids = db.pendingFlagUids(accountId, folder, flag, on)
            if (uids.isEmpty()) continue
            try {
                imap.setFlag(uids, flag, on)
                db.clearPendingFlag(accountId, folder, flag, on, uids)
            } catch (error: MailException) {
                // A read-only folder can refuse flags. That must not stop the sync.
                if (error.kind != MailErrorKind.Protocol) throw error
            }
        }
    }

    /** Moves messages to Archive. Returns what [undoMoves] needs. */
    suspend fun archiveMessages(accountId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        locks(accountId).folders.withLock { moveServerMessages(accountId, ids, Folder.Archive) }
    }

    /** Moves messages to another server folder. Returns what [undoMoves] needs. */
    suspend fun moveMessages(accountId: String, ids: List<String>, target: Folder) = withContext(Dispatchers.IO) {
        if (target.isLocalOnly) throw MailException(MailErrorKind.Protocol)
        locks(accountId).folders.withLock { moveServerMessages(accountId, ids, target) }
    }

    /**
     * Deletes messages. Server mail moves to Trash, or is removed for good when the server has
     * no Trash folder. Drafts and Outbox mail are removed from the phone. A Sent copy that is only
     * on the phone may have a twin on the server that is not synced yet, so that one is looked up
     * and deleted too, or it would come back. Nothing is removed from the server for good unless
     * [allowPermanent] is set, which the screens do only after the user has confirmed it. Returns
     * what [undoMoves] needs.
     */
    suspend fun deleteMessages(accountId: String, ids: List<String>, allowPermanent: Boolean): List<MovedMail> = withContext(Dispatchers.IO) {
        val hasDrafts = savedMail(accountId, ids).any { it.folder == Folder.Drafts }
        withFolders(accountId, drafts = hasDrafts) {
            val summaries = savedMail(accountId, ids)
            val trashPath = cachedPath(accountId, Folder.Trash)
            val server = summaries.filter { it.uid != null && !it.folder.isLocalOnly }
            val sentHere = summaries.filter {
                it.uid == null && it.folder == Folder.Sent && it.messageId.isNotBlank() &&
                    !cachedPath(accountId, Folder.Sent).isNullOrBlank()
            }
            if (!allowPermanent && (server + sentHere).any { it.folder == Folder.Trash || trashPath.isNullOrBlank() }) {
                throw MailException(MailErrorKind.FolderChanged)
            }
            val localDraftRecords = summaries.filter { it.uid == null && it.folder == Folder.Drafts }
                .mapNotNull { db.localDraft(accountId, it.id) }
            val copies = localDraftRecords.map { serverCopy(it) }.filter { it.messageId.isNotBlank() }
            queueDraftDeletes(accountId, copies)
            val local = summaries.filter { it.uid == null && it !in sentHere }
            val queued = local.filter { it.folder == Folder.Outbox }.map { it.id }
            val claimed = queued.filterTo(mutableSetOf()) { sending.add(it) }
            try {
                // A message on its way cannot be called back, so it must not look deleted.
                if (claimed.size < queued.size) throw MailException(MailErrorKind.Sending)
                if (local.isNotEmpty()) db.deleteMessages(accountId, local.map { it.id })
            } finally {
                sending.removeAll(claimed)
                if (queued.isNotEmpty()) outboxChanged()
            }
            if (copies.isNotEmpty() && removeServerDrafts(accountId, copies)) {
                removePendingDraftDeletes(accountId, copies.map { it.messageId })
            }
            if (server.isEmpty() && sentHere.isEmpty()) return@withFolders emptyList()
            val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
            val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
            networkCall {
                sessions.use(account, password) { imap ->
                    for ((folder, rows) in server.groupBy { it.folder }) {
                        selectForAction(imap, accountId, folder)
                        val uids = rows.mapNotNull { it.uid }
                        if (folder == Folder.Trash || trashPath.isNullOrBlank()) {
                            imap.deletePermanently(uids)
                        } else {
                            imap.move(uids, trashPath)
                        }
                    }
                    if (sentHere.isNotEmpty()) {
                        selectForAction(imap, accountId, Folder.Sent)
                        val uids = sentHere.flatMap { imap.searchHeader("Message-ID", it.messageId) }.distinct()
                        when {
                            uids.isEmpty() -> Unit
                            trashPath.isNullOrBlank() -> imap.deletePermanently(uids)
                            else -> imap.move(uids, trashPath)
                        }
                    }
                }
            }
            val moved = if (trashPath.isNullOrBlank()) emptyList() else movedMail(server.filter { it.folder != Folder.Trash }, Folder.Trash)
            db.deleteMessages(accountId, (server + sentHere).map { it.id })
            moved
        }
    }

    /**
     * The saved messages for [ids]. A sync can replace a row while the message is open, for example
     * a Sent copy. Then nothing may be reported as done, so finding none is an error.
     */
    private fun savedMail(accountId: String, ids: List<String>): List<MessageSummary> {
        val found = ids.distinct().mapNotNull { db.summary(it) }.filter { it.accountId == accountId }
        if (found.isEmpty()) throw MailException(MailErrorKind.FolderChanged)
        return found
    }

    private fun moveServerMessages(accountId: String, ids: List<String>, target: Folder): List<MovedMail> {
        val messages = savedMail(accountId, ids).filter { it.uid != null && !it.folder.isLocalOnly && it.folder != target }
        if (messages.isEmpty()) return emptyList()
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        val destination = cachedPath(accountId, target)
        if (destination.isNullOrBlank()) throw MailException(MailErrorKind.Protocol)
        networkCall {
            sessions.use(account, password) { imap ->
                for ((source, rows) in messages.groupBy { it.folder }) {
                    selectForAction(imap, accountId, source)
                    imap.move(rows.mapNotNull { it.uid }, destination)
                }
            }
        }
        val moved = movedMail(messages, target)
        db.deleteMessages(accountId, messages.map { it.id })
        return moved
    }

    /** Mail without a Message-ID cannot be found again after a move, so it has no undo. */
    private fun movedMail(messages: List<MessageSummary>, target: Folder): List<MovedMail> =
        messages.filter { it.messageId.isNotBlank() }
            .mapNotNull { message -> db.savedRow(message.id)?.let { MovedMail(message.messageId, message.folder, target, it) } }

    /** True when [undoMoves] could bring back every message in [ids] after a move. */
    suspend fun canMoveBack(ids: List<String>): Boolean = withContext(Dispatchers.IO) {
        ids.all { id ->
            val message = db.summary(id)
            message != null && message.uid != null && !message.folder.isLocalOnly && message.messageId.isNotBlank()
        }
    }

    /** Puts moved mail back in the lists before the server is asked. [undoMoves] must follow. */
    suspend fun restoreMoved(moves: List<MovedMail>) = withContext(Dispatchers.IO) {
        for (move in moves) db.restoreRow(move.row)
    }

    /**
     * Moves mail back to where it was, after [restoreMoved]. A move gives a message a new number on
     * the server, so it is found by its Message-ID, newest first, and the restored row takes the
     * new number. If the server refuses, the rows are removed again.
     */
    suspend fun undoMoves(accountId: String, moves: List<MovedMail>) = withContext(Dispatchers.IO) {
        locks(accountId).folders.withLock {
            try {
                val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
                val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
                networkCall {
                    sessions.use(account, password) { imap ->
                        for ((route, items) in moves.groupBy { it.to to it.from }) moveBack(imap, accountId, route.first, route.second, items)
                    }
                }
            } catch (error: Throwable) {
                runCatching { db.deleteMessages(accountId, moves.map { it.row.id }) }
                throw error
            }
        }
    }

    private fun moveBack(imap: ImapClient, accountId: String, to: Folder, from: Folder, items: List<MovedMail>) {
        val target = cachedPath(accountId, to) ?: throw MailException(MailErrorKind.Protocol)
        val source = cachedPath(accountId, from) ?: throw MailException(MailErrorKind.Protocol)
        // Both folders are only searched here, so saved message numbers do not matter.
        imap.select(target)
        imap.move(items.map { newestCopy(imap, it.messageId) ?: throw MailException(MailErrorKind.Protocol) }, source)
        // The mail is back. If its new number cannot be read now, the next sync finds it.
        val uids = try {
            imap.select(source)
            items.map { newestCopy(imap, it.messageId) }
        } catch (_: Exception) {
            return
        }
        for ((item, uid) in items.zip(uids)) {
            if (uid == null) continue
            // The row can have been starred or read since it was put back.
            db.restoreRow(db.savedRow(item.row.id) ?: item.row, messageId(accountId, from, uid), uid)
            if (from == Folder.Inbox) {
                // Mail that is put back must not be announced as new.
                val key = highestKey(accountId)
                db.setMeta(key, maxOf(db.meta(key)?.toLongOrNull() ?: 0L, uid).toString())
            }
        }
    }

    private fun newestCopy(imap: ImapClient, messageId: String): Long? = imap.searchHeader("Message-ID", messageId).maxOrNull()

    /**
     * Saves the message and puts it in the Outbox, where [sendOutbox] picks it up. The server's
     * draft copy is removed, so that another device does not offer a message already on its way.
     */
    suspend fun queueMessage(accountId: String, draftId: String, seed: ComposeSeed) = withContext(Dispatchers.IO) {
        // The compose screen says this first. Nothing may go out with files missing.
        check(seed.filesOf == null) { "Files missing" }
        saveDraft(accountId, draftId, seed)
        val stored = db.draftFiles(draftId).map { it.id }.toSet()
        if (seed.files.any { it.id !in stored }) throw MailException(MailErrorKind.FilesMissing)
        val copy = db.localDraft(accountId, draftId)?.let { serverCopy(it) }
        // The move comes first: a removed server copy would otherwise look like a deleted draft.
        if (!db.moveLocalDraft(accountId, draftId, Folder.Drafts, Folder.Outbox, System.currentTimeMillis())) {
            throw MailException(MailErrorKind.Protocol)
        }
        if (copy != null) queueDraftDeletes(accountId, listOf(copy))
        outboxChanged()
    }

    /**
     * Takes a message out of the Outbox and back to Drafts, so it can be edited without being
     * sent meanwhile. Null when it is being sent right now or is already gone.
     */
    suspend fun editQueued(accountId: String, id: String): ComposeSeed? = withContext(Dispatchers.IO) {
        if (!sending.add(id)) return@withContext null
        try {
            val message = db.localDraft(accountId, id, Folder.Outbox) ?: return@withContext null
            val reason = readFailures(accountId)[id]
            // The same Message-ID is about to be uploaded again and must not be deleted there.
            removePendingDraftDeletes(accountId, listOf(message.messageId))
            if (!db.moveLocalDraft(accountId, id, Folder.Outbox, Folder.Drafts, System.currentTimeMillis())) {
                return@withContext null
            }
            setFailure(accountId, id, null)
            message.seed.copy(sendError = reason)
        } finally {
            sending.remove(id)
            outboxChanged()
        }
    }

    /** Lets [sendOutbox] try a message again after a failure that had stopped it. */
    suspend fun retryQueued(accountId: String, id: String) = withContext(Dispatchers.IO) {
        setFailure(accountId, id, null)
        outboxChanged()
    }

    /**
     * Sends every message in the Outbox that has not failed for good, one at a time. The app and
     * [app.kiri.email.background.OutboxWorker] can both call this; the lock makes them take turns.
     * [onSent] runs as soon as the server has a message, before the copy for its Sent folder.
     */
    suspend fun sendOutbox(accountId: String, onSent: () -> Unit = {}): OutboxResult = withContext(Dispatchers.IO) {
        val result = locks(accountId).outbox.withLock {
            // Messages the server already has must leave the Outbox first, or they would go twice.
            finishSends(accountId)
            var sent = 0
            var failed: MailErrorKind? = null
            // Kiri was stopped while it waited for the answer to these, so they may have arrived.
            for (record in journal.unanswered(accountId)) {
                val queuedAt = db.localDraft(accountId, record.draftId, Folder.Outbox)?.dateMillis
                if (queuedAt == record.dateMillis && record.draftId !in readFailures(accountId)) {
                    setFailure(accountId, record.draftId, MailErrorKind.Unconfirmed)
                    failed = MailErrorKind.Unconfirmed
                    outboxChanged()
                }
                journal.removeUnanswered(record)
            }
            for (id in db.outboxIds(accountId)) {
                currentCoroutineContext().ensureActive()
                if (id in readFailures(accountId) || !sending.add(id)) continue
                outboxChanged()
                try {
                    if (sendQueued(accountId, id, onSent)) sent++
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // Nothing is wrong with the message: Kiri has locked and cannot read its data.
                    if (isLocked()) throw error
                    val kind = (error as? MailException)?.kind ?: MailErrorKind.Protocol
                    val queuedAt = db.localDraft(accountId, id, Folder.Outbox)?.dateMillis ?: 0L
                    if (!OutboxRules.keepsWaiting(kind, queuedAt, System.currentTimeMillis())) {
                        setFailure(accountId, id, kind)
                        failed = kind
                        journal.unanswered(accountId).filter { it.draftId == id }.forEach { journal.removeUnanswered(it) }
                    }
                } finally {
                    sending.remove(id)
                    outboxChanged()
                }
            }
            OutboxResult(sent, failed, waiting = readOutbox(accountId).waiting > 0)
        }
        // After all messages, as a copy with files takes as long as the sending did.
        storeSentCopies(accountId)
        result
    }

    /** True while a message is on its way to a mail server. */
    val isSending: Boolean get() = sending.isNotEmpty()

    /** Waits until no message is on its way. It needs no data, so it also works while Kiri is locked. */
    suspend fun awaitSending() {
        changes.first { sending.isEmpty() }
    }

    /**
     * Puts sent mail into the server's Sent folder that is not there yet. What fails is tried again by
     * [syncDrafts], with the same waits as a draft.
     */
    private suspend fun storeSentCopies(accountId: String) {
        locks(accountId).sentCopies.withLock {
            try {
                val waits = readWaits(sentWaitsKey(accountId))
                for (message in db.unstoredSent(accountId)) {
                    currentCoroutineContext().ensureActive()
                    if (DraftRules.mustWait(waits[message.id], message.dateMillis, System.currentTimeMillis())) continue
                    val failed = withWait(accountId, sentWaitsKey(accountId), message) { storeSentCopy(accountId, message) }.exceptionOrNull()
                    // The others would fail in the same way.
                    if ((failed as? MailException)?.kind == MailErrorKind.Network) break
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Kiri has locked. The next sync goes on.
            }
        }
    }

    private fun storeSentCopy(accountId: String, message: LocalDraftRecord) {
        val account = db.account(accountId) ?: return
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        val seed = message.seed
        networkCall {
            sessions.use(account, password) { imap ->
                val sentPath = account.sentFolder.ifBlank { "Sent" }
                // Some providers save a copy by themselves. A second one would show twice in Sent.
                val stored = imap.selectOrNull(sentPath) != null && imap.searchHeader("Message-ID", message.messageId).isNotEmpty()
                if (!stored) {
                    val draft = OutgoingDraft(
                        to = recipients(seed.to),
                        cc = recipients(seed.cc),
                        bcc = recipients(seed.bcc),
                        subject = seed.subject,
                        body = seed.text,
                        inReplyTo = seed.inReplyTo.takeIf { it.isNotBlank() },
                        references = seed.references.takeIf { it.isNotBlank() },
                        dateMillis = message.dateMillis,
                        files = outgoing(seed.files),
                    )
                    // With the same Message-ID as the message that was sent.
                    val token = message.messageId.removePrefix("<").substringBefore('@')
                    imap.append(sentPath, OutgoingMail.build(account, draft, token).bytes, dateMillis = message.dateMillis)
                }
            }
        }
        db.setSentStored(accountId, message.id)
    }

    /**
     * Sends one Outbox message through SMTP over TLS. Then it becomes the Sent copy, which
     * [storeSentCopies] puts on the server. False if it is already gone.
     *
     * Once the server has accepted the message, nothing here may fail or be lost, because the
     * Outbox would send it again. App lock can close the database at any moment, so the result is
     * noted in [journal] first and [finishSends] can complete it later. This does not suspend, so
     * cancelling cannot split it.
     */
    private fun sendQueued(accountId: String, id: String, onSent: () -> Unit): Boolean {
        val account = db.account(accountId) ?: return false
        val message = db.localDraft(accountId, id, Folder.Outbox) ?: return false
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        val seed = message.seed
        val draft = OutgoingDraft(
            to = recipients(seed.to),
            cc = recipients(seed.cc),
            bcc = recipients(seed.bcc),
            subject = seed.subject,
            body = seed.text,
            inReplyTo = seed.inReplyTo.takeIf { it.isNotBlank() },
            references = seed.references.takeIf { it.isNotBlank() },
            dateMillis = message.dateMillis,
            files = outgoing(seed.files),
        )
        val token = OutboxRules.messageToken(id, message.dateMillis)
        val built = OutgoingMail.build(account, draft, token)
        networkCall {
            SmtpClient(account, password, sockets).use { smtp ->
                smtp.connect()
                runCatching { noteSizeLimit(accountId, smtp.sizeLimit) }
                val record = SentRecord(accountId, id, token, message.dateMillis)
                try {
                    smtp.sendMessage(
                        built.bytes,
                        account.email,
                        Addresses.plainList(draft.to + draft.cc + draft.bcc),
                        onLastStep = { runCatching { journal.addUnanswered(record) } },
                    ) {
                        runCatching { journal.add(record) }
                        runCatching { journal.removeUnanswered(record) }
                    }
                } catch (error: MailException) {
                    // The server said no, so it does not have the message.
                    if (error.kind != MailErrorKind.Unconfirmed) runCatching { journal.removeUnanswered(record) }
                    throw error
                }
            }
        }
        // Fails when Kiri has locked meanwhile. The next unlock finishes it.
        runCatching { finishSends(accountId) }
        outboxChanged()
        onSent()
        return true
    }

    /** The compose screen checked these already, so a list that cannot be read is an error. */
    private fun recipients(typed: String): List<MailAddress> =
        Addresses.parseUserList(typed) ?: throw MailException(MailErrorKind.NotConfigured)

    private fun isLocked(): Boolean = secrets.isLockEnabled() && !secrets.isUnlocked()

    private fun outboxChanged() = _changes.update { it + 1 }

    /** Moves messages that the mail server has already accepted to Sent. Safe to run again. */
    suspend fun completeSends(accountId: String) = withContext(Dispatchers.IO) { finishSends(accountId) }

    private fun finishSends(accountId: String) {
        for (record in journal.entries(accountId)) {
            // Signed out while the message was on its way: there is nothing to move it to.
            val account = db.account(accountId) ?: return journal.clear(accountId)
            val draft = db.localDraft(accountId, record.draftId, Folder.Outbox)
            if (draft != null) {
                val to = Addresses.parseUserList(draft.seed.to).orEmpty()
                val cc = Addresses.parseUserList(draft.seed.cc).orEmpty()
                queueDraftDeletes(accountId, listOf(serverCopy(draft)))
                db.finishSend(
                    LocalSent(
                        accountId = accountId,
                        fromName = account.displayName,
                        fromAddress = account.email,
                        to = Addresses.formatList(to),
                        cc = Addresses.formatList(cc),
                        subject = MimeParser.cleanHeaderText(draft.seed.subject).ifBlank { "(No subject)" },
                        preview = MimeParser.collapse(draft.seed.text).take(MimeParser.MAX_PREVIEW_CHARS),
                        dateMillis = record.dateMillis,
                        messageId = OutgoingMail.messageId(account, record.messageToken),
                        bodyText = draft.seed.text,
                        bcc = Addresses.formatList(Addresses.parseUserList(draft.seed.bcc).orEmpty()),
                        inReplyTo = draft.seed.inReplyTo,
                        references = draft.seed.references,
                    ),
                    record.draftId,
                )
            }
            journal.remove(record)
        }
    }

    /** Saves or updates a draft on this phone under [draftId]. */
    suspend fun saveDraft(accountId: String, draftId: String, seed: ComposeSeed): Unit = withContext(Dispatchers.IO) {
        // No lock here: a sync or upload can hold it for as long as the network takes, and text
        // the user has typed must be safe at once. An upload in progress notices the newer save
        // by its date and leaves the draft marked for another upload.
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        db.saveDraft(accountId, draftId, account.displayName, account.email, seed, System.currentTimeMillis())
        // A draft that was emptied and written again keeps its Message-ID. A delete still waiting
        // for that ID would remove the new copy from the server, and then the draft here.
        val messageId = db.localDraft(accountId, draftId)?.messageId ?: return@withContext
        removePendingDraftDeletes(accountId, listOf(messageId))
    }

    /** Loads a local draft back into the compose screen, or null if it is gone. */
    suspend fun draftSeed(id: String): ComposeSeed? = withContext(Dispatchers.IO) {
        db.draftSeed(id)
    }

    /**
     * Removes a local draft and queues its server copy for removal. It does not wait for the
     * network; [flushDraftDeletes] or the next sync removes the server copy.
     */
    suspend fun deleteDraft(accountId: String, id: String) = withContext(Dispatchers.IO) {
        db.localDraft(accountId, id)?.let { queueDraftDeletes(accountId, listOf(serverCopy(it))) }
        db.deleteLocalDraft(accountId, id)
    }

    /** Removes the server copies of drafts that were sent or deleted on this phone. */
    suspend fun flushDraftDeletes(accountId: String) = withContext(Dispatchers.IO) {
        locks(accountId).drafts.withLock { processPendingDraftDeletesLocked(accountId) }
    }

    /**
     * Uploads a dirty local draft to the server Drafts folder. The new copy is appended before
     * old copies with the same Message-ID are removed, so a failed upload keeps the old copy.
     * A missing Drafts folder or a network error leaves the draft dirty for a later retry by [syncDrafts].
     */
    suspend fun uploadDraft(accountId: String, draftId: String): Unit = ImapSessions.cancellable {
        asUpload(accountId) { locks(accountId).drafts.withLock { tryUpload(accountId, draftId) } }
    }

    /** Runs [block] as a job that [removeAccount] can stop. */
    private suspend fun asUpload(accountId: String, block: suspend () -> Unit) {
        val job = currentCoroutineContext().job
        val jobs = uploads.computeIfAbsent(accountId) { ConcurrentHashMap.newKeySet() }
        jobs += job
        try {
            block()
        } finally {
            jobs -= job
        }
    }

    /** Uploads one draft and notes how long to wait before the next try when that fails. */
    private suspend fun tryUpload(accountId: String, draftId: String) {
        val draft = db.localDraft(accountId, draftId)?.takeIf { it.dirty } ?: return
        withWait(accountId, waitsKey(accountId), draft) { uploadDraftLocked(accountId, draftId) }.getOrThrow()
    }

    /**
     * Runs one try to put [message] on the server and notes how long to wait before the next one. The note is
     * made before the try: Android can stop Kiri during a long upload, and that has to count as well.
     */
    private suspend fun withWait(accountId: String, key: String, message: LocalDraftRecord, block: suspend () -> Unit): Result<Unit> {
        val before = readWaits(key)[message.id]
        fun note(wait: DraftWait?) {
            val all = readWaits(key).let { if (wait == null) it - message.id else it + (message.id to wait) }
                .filterKeys { db.summary(it)?.accountId == accountId }
            if (all.isEmpty() || db.account(accountId) == null) db.removeMeta(key) else db.setMeta(key, DraftRules.encode(all))
        }
        fun after(refused: Boolean) = DraftRules.after(before, message.dateMillis, refused, message.seed.files.isNotEmpty(), System.currentTimeMillis())
        after(refused = false)?.let { note(it) }
        return try {
            block()
            if (message.id in readWaits(key)) note(null)
            Result.success(Unit)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if ((error as? MailException)?.kind in setOf(MailErrorKind.NotStored, MailErrorKind.TooLarge)) runCatching { note(after(refused = true)) }
            Result.failure(error)
        }
    }

    private fun waitsKey(accountId: String): String = "draft_waits_$accountId"

    private fun sentWaitsKey(accountId: String): String = "sent_waits_$accountId"

    private fun readWaits(key: String): Map<String, DraftWait> = DraftRules.decode(db.meta(key).orEmpty())

    /** Drafts that are only on this phone because the mail server did not take them. */
    suspend fun refusedDrafts(accountId: String): Set<String> = withContext(Dispatchers.IO) {
        val waits = readWaits(waitsKey(accountId)).filterValues { it.refused }
        if (waits.isEmpty()) emptySet()
        else db.localDrafts(accountId).filter { it.dirty && waits[it.id]?.dateMillis == it.dateMillis }.map { it.id }.toSet()
    }

    private fun uploadDraftLocked(accountId: String, draftId: String) {
        val draft = db.localDraft(accountId, draftId) ?: return
        if (!draft.dirty) return
        val account = db.account(accountId) ?: return
        val password = secrets.getPassword(accountId) ?: return
        val path = cachedPath(accountId, Folder.Drafts)
        if (path.isNullOrBlank()) return
        val built = OutgoingMail.buildDraft(account, draft.seed, draft.messageId, draft.dateMillis, outgoing(draft.seed.files))
        val newUid = networkCall {
            sessions.use(account, password) { imap ->
                if (imap.selectOrNull(path) == null) return@use null
                val existing = imap.searchHeader("Message-ID", draft.messageId).toSet()
                // Left from an upload that broke off before Kiri got the number of the copy.
                val leftovers = if ((existing - setOfNotNull(draft.serverUid)).isEmpty()) emptySet()
                else imap.fetchHeaders(existing.sorted()).filter { MimeParser.parseHeaders(it.headerBytes).ownCopy }.map { it.uid }.toSet()
                val appended = imap.append(path, built.bytes, "\\Draft \\Seen")
                val uid = appended ?: imap.searchHeader("Message-ID", draft.messageId).firstOrNull { it !in existing }
                if (uid == null) return@use null
                // Noted first: if the rest fails, the new copy must still be known as Kiri's own.
                db.setDraftUploaded(accountId, draftId, draft.dateMillis, uid)
                // Only copies that Kiri uploaded are replaced. Any other was written by another mail app,
                // and may be newer than what this phone has.
                val old = existing.filter { it != uid && (it in leftovers || it == draft.serverUid) }
                if (old.isNotEmpty()) imap.deletePermanently(old)
                uid
            }
        }
        if (newUid == null) throw MailException(MailErrorKind.Protocol)
    }

    private fun failuresKey(accountId: String): String = "outbox_failed_$accountId"

    /** Why messages in the Outbox failed. Notes for messages that have left it are ignored. */
    private fun readFailures(accountId: String, ids: List<String> = db.outboxIds(accountId)): Map<String, MailErrorKind> =
        OutboxRules.decodeFailures(db.meta(failuresKey(accountId)).orEmpty()).filterKeys { it in ids }

    private fun setFailure(accountId: String, id: String, kind: MailErrorKind?) = synchronized(outboxFailureLock) {
        val rest = readFailures(accountId) - id
        val all = if (kind == null) rest else rest + (id to kind)
        if (all.isEmpty()) db.removeMeta(failuresKey(accountId))
        else db.setMeta(failuresKey(accountId), OutboxRules.encodeFailures(all))
    }

    private fun draftDeletesKey(accountId: String): String = "draft_deletes_$accountId"

    /** The copy of a draft on the server: its Message-ID, and its number there when that is known. */
    private data class ServerCopy(val messageId: String, val uid: Long?)

    private fun serverCopy(draft: LocalDraftRecord) = ServerCopy(draft.messageId, draft.serverUid)

    private fun pendingDraftDeletes(accountId: String): List<ServerCopy> = synchronized(draftQueueLock) {
        readPendingDraftDeletes(accountId)
    }

    private fun readPendingDraftDeletes(accountId: String): List<ServerCopy> =
        db.meta(draftDeletesKey(accountId)).orEmpty().split('\n').filter { it.isNotBlank() }
            .map { line -> ServerCopy(line.substringBefore('\t').trim(), line.substringAfter('\t', "").trim().toLongOrNull()) }

    private fun writePendingDraftDeletes(accountId: String, copies: List<ServerCopy>) {
        if (copies.isEmpty()) db.removeMeta(draftDeletesKey(accountId))
        else db.setMeta(draftDeletesKey(accountId), copies.joinToString("\n") { "${it.messageId}\t${it.uid ?: ""}" })
    }

    private fun queueDraftDeletes(accountId: String, copies: List<ServerCopy>) {
        val clean = copies.filter { it.messageId.isNotBlank() }
        if (clean.isEmpty()) return
        synchronized(draftQueueLock) { writePendingDraftDeletes(accountId, (readPendingDraftDeletes(accountId) + clean).distinct()) }
    }

    private fun removePendingDraftDeletes(accountId: String, messageIds: List<String>) = synchronized(draftQueueLock) {
        val before = readPendingDraftDeletes(accountId)
        if (before.isNotEmpty()) writePendingDraftDeletes(accountId, before.filterNot { it.messageId in messageIds })
    }

    /**
     * Deletes the server copies of drafts, but not a version that another mail app wrote, which has the same
     * Message-ID and may never have been seen on this phone. Returns false when
     * offline or failed so the queue keeps the entry for a later retry.
     */
    private fun removeServerDrafts(accountId: String, copies: List<ServerCopy>): Boolean {
        val account = db.account(accountId) ?: return true
        val password = secrets.getPassword(accountId) ?: return false
        return try {
            networkCall {
                sessions.use(account, password) { imap ->
                    val paths = storeFolderState(account, imap.listMailboxes())
                    val path = paths[Folder.Drafts.key]
                    if (path.isNullOrBlank()) return@use true
                    if (imap.selectOrNull(path) == null) return@use false
                    for ((messageId, all) in copies.groupBy { it.messageId }) {
                        val uids = imap.searchHeader("Message-ID", messageId)
                        if (uids.isEmpty()) continue
                        val uploaded = imap.fetchHeaders(uids).filter { MimeParser.parseHeaders(it.headerBytes).ownCopy }.map { it.uid }
                        imap.deletePermanently(uids.filter { uid -> uid in uploaded || all.any { it.uid == uid } })
                    }
                    true
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private fun processPendingDraftDeletesLocked(accountId: String) {
        val pending = pendingDraftDeletes(accountId)
        if (pending.isEmpty()) return
        if (removeServerDrafts(accountId, pending)) {
            removePendingDraftDeletes(accountId, pending.map { it.messageId })
        }
    }

    /**
     * Retries queued draft deletions, then uploads changed local drafts. It follows a sync, but apart from
     * it: a draft with files can take minutes, and the synced mail and other folders do not wait for that.
     * Copies of sent mail that are still missing on the server go last.
     */
    suspend fun syncDrafts(accountId: String): Unit = ImapSessions.cancellable {
        asUpload(accountId) {
            syncDraftCopies(accountId)
            storeSentCopies(accountId)
        }
    }

    private suspend fun syncDraftCopies(accountId: String) {
        locks(accountId).drafts.withLock {
            processPendingDraftDeletesLocked(accountId)
            val waits = readWaits(waitsKey(accountId))
            for (draft in db.localDrafts(accountId).filter { it.dirty }) {
                // One with files is too big to upload while the user still works on it.
                if (draft.id == openDraft() && draft.seed.files.isNotEmpty()) continue
                if (DraftRules.mustWait(waits[draft.id], draft.dateMillis, System.currentTimeMillis())) continue
                try {
                    tryUpload(accountId, draft.id)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Keep the draft dirty and try again on the next save or sync.
                }
            }
        }
    }

    /**
     * The content of a message. One that Kiri cannot read gets a note instead, or it would end every sync of
     * its folder.
     */
    private fun readContent(raw: ByteArray): ParsedContent = try {
        MimeParser.parse(raw).content
    } catch (_: Exception) {
        ParsedContent(MimeParser.UNREADABLE_NOTICE, "", MimeParser.UNREADABLE_NOTICE)
    } catch (_: StackOverflowError) {
        ParsedContent(MimeParser.UNREADABLE_NOTICE, "", MimeParser.UNREADABLE_NOTICE)
    }

    /** Saves the text of [bodies]. [files] is a better list of files than an incomplete message gives. */
    private fun storeBodies(accountId: String, folder: Folder, bodies: List<FetchedBody>, files: List<Attachment>? = null) {
        if (db.account(accountId) == null) return
        for (body in bodies) {
            val id = messageId(accountId, folder, body.uid)
            if (db.summary(id) == null) continue
            val content = readContent(body.bytes)
            db.updateBody(
                id = id,
                preview = content.preview,
                bodyText = content.text,
                bodyHtml = content.html,
                remoteImages = RemoteImages.encode(content.images),
                attachments = Attachments.encode(files ?: content.attachments),
            )
        }
    }

    companion object {
        const val TRACKED_MESSAGES = 200

        /** The most of one folder that Load older mail can bring to the phone. */
        const val MAX_TRACKED_MESSAGES = 2_000
        const val MAX_COUNTED_FOLDERS = 60
        const val MAX_LABEL = 30
        const val PREFETCH_MAX_MESSAGES = 25
        const val PREFETCH_MAX_BYTES = 1_500_000L
        const val PREFETCH_TOTAL_BYTES = 8_000_000L
        const val MAX_BODY_BYTES = 8_000_000L

        /** How much of a bigger message is loaded to show its text. */
        const val BODY_START_BYTES = 2_000_000

        fun messageId(accountId: String, folder: Folder, uid: Long): String =
            if (folder == Folder.Inbox) "$accountId:INBOX:$uid" else "$accountId:${folder.key}:$uid"
    }
}
