package app.kiri.email.data

import app.kiri.email.mail.Addresses
import app.kiri.email.mail.FetchedBody
import app.kiri.email.mail.ImapClient
import app.kiri.email.mail.ImapWire
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.MailboxInfo
import app.kiri.email.mail.MimeParser
import app.kiri.email.mail.OutgoingMail
import app.kiri.email.mail.RemoteImages
import app.kiri.email.mail.SmtpClient
import app.kiri.email.mail.networkCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/**
 * The one place that combines the network, the encrypted database and the Keystore secrets.
 * Network work runs on [Dispatchers.IO]. A sync fetches the newest 200 headers for a server
 * folder, updates read and star flags, removes mail that has left the folder, and prefetches
 * a limited number of small bodies so recent mail can be read offline. Local drafts stay in
 * the Drafts folder and are kept when server mail is synced or reset.
 */
class MailRepository(
    private val db: KiriDatabase,
    private val secrets: SecureStore,
) {
    /** Serializes server folder changes across sync, delete and move, so a sync cannot bring a deleted row back. */
    private val folderMutex = Mutex()
    /** Serializes draft uploads and server draft deletions across sync and compose. */
    private val draftSyncMutex = Mutex()
    private val draftQueueLock = Any()
    /** Message ids marked read on this phone whose \Seen flag is still being sent to the server. */
    private val pendingSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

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
        )
        val boxes = networkCall {
            ImapClient(probe, form.password).use { imap ->
                imap.connect()
                imap.listMailboxes()
            }
        }
        val roles = ImapWire.specialFolders(boxes)
        networkCall {
            SmtpClient(probe, form.password).use { smtp -> smtp.connect() }
        }
        val id = UUID.randomUUID().toString()
        val account = probe.copy(id = id, sentFolder = roles[Folder.Sent] ?: "Sent")
        secrets.putPassword(id, form.password)
        try {
            db.insertAccount(account)
            storeFolderState(account, boxes)
        } catch (error: Throwable) {
            runCatching { db.deleteAccount(id) }
            secrets.removePassword(id)
            throw error
        }
        account
    }

    private fun checkHost(raw: String): String {
        val host = raw.trim().lowercase(Locale.ROOT)
        if (host.isEmpty() || host.length > 253 || !Regex("^[a-z0-9.-]+$").matches(host)) throw MailException(MailErrorKind.NotConfigured)
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) throw MailException(MailErrorKind.NotConfigured)
        return host
    }

    suspend fun removeAccount(accountId: String) = withContext(Dispatchers.IO) {
        folderMutex.withLock {
            draftSyncMutex.withLock {
                // Delete the rows before the password, so a failed delete never leaves an
                // account that can no longer open its mail.
                db.deleteAccount(accountId)
                secrets.removePassword(accountId)
                val prefix = "$accountId:"
                pendingSeen.filter { it.startsWith(prefix) }.forEach(pendingSeen::remove)
            }
        }
    }

    suspend fun messages(accountId: String, folder: Folder, query: String): List<MessageSummary> =
        withContext(Dispatchers.IO) { db.messages(accountId, folder, query) }

    private fun folderMetaKey(accountId: String, folder: Folder): String = "folder_${accountId}_${folder.key}"

    private fun foldersMetaKey(accountId: String): String = "folders_$accountId"

    /**
     * Saves the server's mailbox list and the folder list for the Folders tab. Returns the
     * server path of each folder. Standard folders need a server mailbox; Drafts is always
     * listed because Kiri keeps its own drafts. Other mailboxes become custom folders.
     */
    private fun storeFolderState(account: Account, boxes: List<MailboxInfo>): Map<String, String> {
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
        val folders = mutableListOf<Folder>()
        folders += Folder.Outbox
        if (roles[Folder.Archive] != null) folders += Folder.Archive
        folders += Folder.Drafts
        if (roles[Folder.Spam] != null) folders += Folder.Spam
        if (roles[Folder.Trash] != null) folders += Folder.Trash
        val custom = usable.map { it.name }
            .filter { it.lowercase(Locale.ROOT) !in systemNames }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .sortedBy { it.lowercase(Locale.ROOT) }
        for (name in custom) folders += Folder.custom(name)
        db.setMeta(foldersMetaKey(account.id), folders.joinToString("\n") { it.key })
        val paths = mutableMapOf(
            Folder.Inbox.key to "INBOX",
            Folder.Outbox.key to "",
        )
        for (folder in Folder.standardServerFolders) roles[folder]?.let { paths[folder.key] = it }
        for (folder in folders) {
            if (folder.isCustom) paths[folder.key] = folder.title ?: ""
        }
        return paths
    }

    /** Server mailbox path for [folder] from the last discovery or folder key. */
    private fun cachedPath(accountId: String, folder: Folder): String? = when {
        folder == Folder.Inbox -> "INBOX"
        folder == Folder.Outbox -> null
        folder.isCustom -> folder.title
        else -> db.meta(folderMetaKey(accountId, folder))
    }

    /** Folders shown in the Folders tab, from the last server LIST. */
    suspend fun folders(accountId: String): List<Folder> = withContext(Dispatchers.IO) { storedFolders(accountId) }

    private fun storedFolders(accountId: String): List<Folder> {
        val saved = db.meta(foldersMetaKey(accountId))
        val out = if (saved != null) {
            saved.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                .map { Folder.fromKey(it) }.distinctBy { it.key }.toMutableList()
        } else {
            // Accounts added before full folder discovery keep their old standard mappings.
            val legacy = mutableListOf<Folder>()
            if (db.meta(folderMetaKey(accountId, Folder.Archive)) != null) legacy += Folder.Archive
            legacy += Folder.Drafts
            if (db.meta(folderMetaKey(accountId, Folder.Spam)) != null) legacy += Folder.Spam
            if (db.meta(folderMetaKey(accountId, Folder.Trash)) != null) legacy += Folder.Trash
            legacy
        }
        if (out.none { it == Folder.Outbox }) out.add(0, Folder.Outbox)
        if (out.none { it == Folder.Drafts }) {
            val archive = out.indexOf(Folder.Archive)
            out.add(if (archive >= 0) archive + 1 else minOf(1, out.size), Folder.Drafts)
        }
        return out
    }

    /** Syncs the Inbox with the server and counts new mail for notifications. */
    suspend fun syncInbox(accountId: String): SyncOutcome = withContext(Dispatchers.IO) {
        folderMutex.withLock {
            val outcome = syncFolderInternal(accountId, Folder.Inbox, notify = true)
            syncDraftCopies(accountId)
            outcome
        }
    }

    /** Syncs one folder with the server. A missing server folder is empty, not an error. */
    suspend fun syncFolder(accountId: String, folder: Folder): SyncOutcome = withContext(Dispatchers.IO) {
        if (folder.isLocalOnly) return@withContext SyncOutcome(0)
        folderMutex.withLock {
            if (folder == Folder.Drafts) draftSyncMutex.withLock { processPendingDraftDeletesLocked(accountId) }
            val outcome = syncFolderInternal(accountId, folder, notify = folder == Folder.Inbox)
            syncDraftCopies(accountId)
            outcome
        }
    }

    private fun syncFolderInternal(accountId: String, folder: Folder, notify: Boolean): SyncOutcome {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        return networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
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
                val validityKey = "uidvalidity_${account.id}_${folder.key}"
                val baselineKey = "baseline_${account.id}"
                val baselineDone = db.meta(baselineKey) == "1"
                val storedValidity = db.meta(validityKey)?.toLongOrNull()
                if (storedValidity != null && storedValidity != 0L && info.uidValidity != 0L && storedValidity != info.uidValidity) {
                    // UIDs were reused for different messages: throw away this folder's server cache.
                    db.clearFolder(account.id, folder)
                    if (folder == Folder.Drafts) db.resetDraftLinks(account.id)
                }
                if (info.uidValidity != 0L) db.setMeta(validityKey, info.uidValidity.toString())

                val allUids = imap.searchAll().sorted()
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val allSet = allUids.toHashSet()
                val cached = db.cachedUids(account.id, folder)
                val stale = cached.keys.filter { it !in allSet }
                if (stale.isNotEmpty()) db.deleteFolderUids(account.id, folder, stale)
                val hadUids = cached.keys.filter { it in allSet }.toHashSet()

                val keep = allUids.takeLast(TRACKED_MESSAGES)
                val keepSet = keep.toHashSet()
                val fetched = imap.fetchHeaders(keep).filter { it.uid in keepSet }
                if (db.account(account.id) == null) return@use SyncOutcome(0)
                val localDrafts = if (folder == Folder.Drafts) db.localDrafts(account.id) else emptyList()
                val pendingDeletes = if (folder == Folder.Drafts) pendingDraftDeletes(account.id) else emptyList()
                val pendingMessageIds = pendingDeletes.filter { it.startsWith("<") }.map { it.lowercase(Locale.ROOT) }.toSet()
                val pendingLegacyUids = pendingDeletes.filterNot { it.startsWith("<") }.mapNotNull { it.toLongOrNull() }.toSet()
                val now = System.currentTimeMillis()
                val fetchedRows = fetched.map { header ->
                    val parsed = MimeParser.parseHeaders(header.headerBytes)
                    val date = MimeParser.parseInternalDate(header.internalDate) ?: parsed.dateMillis ?: now
                    val id = messageId(account.id, folder, header.uid)
                    val serverSeen = header.flags.any { it.equals("\\SEEN", ignoreCase = true) }
                    IncomingHeader(
                        id = id,
                        accountId = account.id,
                        folder = folder,
                        uid = header.uid,
                        fromName = parsed.fromName,
                        fromAddress = parsed.fromAddress,
                        to = parsed.to,
                        cc = parsed.cc,
                        subject = parsed.subject,
                        dateMillis = date,
                        // Keep mail read on this phone while its \Seen update is still on the way.
                        read = serverSeen || id in pendingSeen,
                        starred = header.flags.any { it.equals("\\FLAGGED", ignoreCase = true) },
                        messageId = parsed.messageId,
                        inReplyTo = parsed.inReplyTo,
                        references = parsed.references,
                        sizeBytes = header.sizeBytes,
                    )
                }
                val hiddenUids = mutableSetOf<Long>()
                val rows = if (folder != Folder.Drafts) fetchedRows else {
                    val byUid = localDrafts.filter { it.serverUid != null }.associateBy { it.serverUid!! }
                    val byMessageId = localDrafts.filter { it.messageId.isNotBlank() }
                        .associateBy { it.messageId.lowercase(Locale.ROOT) }
                    val found = mutableMapOf<String, MutableList<Long>>()
                    val kept = mutableListOf<IncomingHeader>()
                    for (row in fetchedRows) {
                        val mid = row.messageId.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
                        if ((mid != null && mid in pendingMessageIds) || row.uid in pendingLegacyUids) {
                            hiddenUids += row.uid
                            continue
                        }
                        val match = byUid[row.uid] ?: mid?.let { byMessageId[it] }
                        if (match != null) {
                            found.getOrPut(match.id) { mutableListOf() } += row.uid
                            hiddenUids += row.uid
                        } else {
                            kept += row
                        }
                    }
                    for (draft in localDrafts) {
                        val uids = found[draft.id].orEmpty().distinct()
                        val canonical = draft.serverUid?.takeIf { it in uids } ?: uids.maxOrNull()
                        when {
                            draft.dirty -> if (canonical != null && canonical != draft.serverUid) {
                                db.updateDraftLink(account.id, draft.id, draft.dateMillis, true, draft.serverUid, canonical)
                            }
                            uids.size == 1 && canonical == draft.serverUid -> Unit
                            // Missing link, duplicate copies or a server copy that differs: upload a fresh copy.
                            else -> db.updateDraftLink(
                                account.id, draft.id, draft.dateMillis, false, draft.serverUid, draft.serverUid,
                            )
                        }
                    }
                    kept
                }
                if (hiddenUids.isNotEmpty()) db.deleteFolderUids(account.id, folder, hiddenUids.toList())
                db.upsertHeaders(rows)
                for (header in fetched) {
                    if (header.flags.any { it.equals("\\SEEN", ignoreCase = true) }) {
                        pendingSeen.remove(messageId(account.id, folder, header.uid))
                    }
                }

                val haveBody = cached.filterValues { it }.keys
                val rowUids = rows.mapTo(HashSet()) { it.uid }
                val dateByUid = rows.associate { it.uid to it.dateMillis }
                val candidates = fetched
                    .filter { it.uid in rowUids && it.uid !in haveBody && it.sizeBytes <= PREFETCH_MAX_BYTES }
                    .sortedByDescending { dateByUid[it.uid] ?: 0L }
                val chosen = mutableListOf<Long>()
                var planned = 0L
                for (candidate in candidates) {
                    if (chosen.size >= PREFETCH_MAX_MESSAGES) break
                    val size = if (candidate.sizeBytes > 0) candidate.sizeBytes else PREFETCH_MAX_BYTES
                    if (planned + size > PREFETCH_TOTAL_BYTES) continue
                    chosen += candidate.uid
                    planned += size
                }
                if (chosen.isNotEmpty()) {
                    val bodies = imap.fetchBodies(chosen)
                    storeBodies(account.id, folder, bodies)
                }

                if (db.account(account.id) == null) return@use SyncOutcome(0)
                if (folder == Folder.Inbox && notify) {
                    db.setMeta(baselineKey, "1")
                    val newCount = if (baselineDone) rows.count { it.uid !in hadUids } else 0
                    SyncOutcome(newCount)
                } else {
                    SyncOutcome(0)
                }
            }
        }
    }

    /**
     * Loads one message for reading. If its body is not cached, it is fetched from its server
     * folder, checked against the size limit, cleaned and saved. Opening marks it as read locally.
     */
    suspend fun openMessage(messageId: String): FullMessage? = withContext(Dispatchers.IO) {
        var summary = db.summary(messageId) ?: return@withContext null
        if (!summary.hasBody && !summary.folder.isLocalOnly && summary.uid != null) {
            if (summary.sizeBytes > MAX_BODY_BYTES) throw MailException(MailErrorKind.TooLarge)
            val account = db.account(summary.accountId) ?: throw MailException(MailErrorKind.NotConfigured)
            val password = secrets.getPassword(account.id) ?: throw MailException(MailErrorKind.Auth)
            val uid = summary.uid
            val folder = summary.folder
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    val path = cachedPath(account.id, folder) ?: throw MailException(MailErrorKind.Protocol)
                    if (imap.selectOrNull(path) == null) throw MailException(MailErrorKind.Protocol)
                    val bodies = imap.fetchBodies(listOf(uid))
                    if (bodies.none { it.uid == uid }) throw MailException(MailErrorKind.Protocol)
                    storeBodies(account.id, folder, bodies)
                }
            }
            summary = db.summary(messageId) ?: return@withContext null
            if (!summary.hasBody) throw MailException(MailErrorKind.Protocol)
        }
        if (!summary.read) {
            db.markRead(messageId, true)
            pendingSeen += messageId
            summary = summary.copy(read = true)
        }
        db.fullMessage(messageId)?.copy(summary = summary)
    }

    /** Best-effort: tells the IMAP server the message was read. Failures do not disturb reading. */
    suspend fun pushSeenFlag(accountId: String, folder: Folder, uid: Long) = withContext(Dispatchers.IO) {
        if (folder.isLocalOnly) return@withContext
        val id = messageId(accountId, folder, uid)
        try {
            val account = db.account(accountId) ?: return@withContext
            val password = secrets.getPassword(accountId) ?: return@withContext
            val path = cachedPath(accountId, folder)
            if (path.isNullOrBlank()) return@withContext
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    imap.select(path)
                    imap.markSeen(uid)
                }
            }
            pendingSeen.remove(id)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Keep the id pending, so the next sync still shows this mail as read.
        }
    }

    /** Moves messages to Archive. */
    suspend fun archiveMessages(accountId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        folderMutex.withLock { moveServerMessages(accountId, ids, Folder.Archive) }
    }

    /** Moves messages to another server folder. User-made folders work the same way. */
    suspend fun moveMessages(accountId: String, ids: List<String>, target: Folder) = withContext(Dispatchers.IO) {
        if (target.isLocalOnly || target == Folder.Outbox) throw MailException(MailErrorKind.Protocol)
        folderMutex.withLock { moveServerMessages(accountId, ids, target) }
    }

    /**
     * Deletes messages. Server mail moves to Trash, or is removed for good when the server has
     * no Trash folder. Mail already in Trash and local Sent and draft rows are removed from the
     * phone.
     */
    suspend fun deleteMessages(accountId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        folderMutex.withLock {
            draftSyncMutex.withLock {
                val wanted = ids.toSet()
                val summaries = wanted.mapNotNull { db.summary(it) }.filter { it.accountId == accountId }
                if (summaries.isEmpty()) return@withLock
                val localDraftRecords = summaries.filter { it.uid == null && it.folder == Folder.Drafts }
                    .mapNotNull { db.localDraft(accountId, it.id) }
                val draftKeys = localDraftRecords.map { it.messageId }.filter { it.isNotBlank() }.distinct()
                if (draftKeys.isNotEmpty()) queueDraftDeletes(accountId, draftKeys)
                val local = summaries.filter { it.uid == null }
                if (local.isNotEmpty()) db.deleteMessages(accountId, local.map { it.id })
                if (draftKeys.isNotEmpty() && removeServerDrafts(accountId, draftKeys)) {
                    removePendingDraftDeletes(accountId, draftKeys)
                    db.deleteServerDraftCopies(accountId, draftKeys)
                }
                val server = summaries.filter { it.uid != null && !it.folder.isLocalOnly }
                if (server.isEmpty()) return@withLock
                val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
                val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
                val trashPath = cachedPath(accountId, Folder.Trash)
                networkCall {
                    ImapClient(account, password).use { imap ->
                        imap.connect()
                        for ((folder, rows) in server.groupBy { it.folder }) {
                            val source = cachedPath(accountId, folder) ?: throw MailException(MailErrorKind.Protocol)
                            if (imap.selectOrNull(source) == null) throw MailException(MailErrorKind.Protocol)
                            val uids = rows.mapNotNull { it.uid }
                            if (folder == Folder.Trash || trashPath.isNullOrBlank()) {
                                imap.deletePermanently(uids)
                            } else {
                                imap.move(uids, trashPath)
                            }
                        }
                    }
                }
                db.deleteMessages(accountId, server.map { it.id })
            }
        }
    }

    private fun moveServerMessages(accountId: String, ids: List<String>, target: Folder) {
        val wanted = ids.toSet()
        val messages = wanted.mapNotNull { db.summary(it) }
            .filter { it.accountId == accountId && it.uid != null && !it.folder.isLocalOnly && it.folder != target }
        if (messages.isEmpty()) return
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        val destination = cachedPath(accountId, target)
        if (destination.isNullOrBlank()) throw MailException(MailErrorKind.Protocol)
        networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                for ((source, rows) in messages.groupBy { it.folder }) {
                    val sourcePath = cachedPath(accountId, source) ?: throw MailException(MailErrorKind.Protocol)
                    if (imap.selectOrNull(sourcePath) == null) throw MailException(MailErrorKind.Protocol)
                    imap.move(rows.mapNotNull { it.uid }, destination)
                }
            }
        }
        db.deleteMessages(accountId, messages.map { it.id })
    }

    /**
     * Sends a message through SMTP over TLS. On success a copy is saved in Sent, and a
     * best-effort copy is appended to the provider's Sent mailbox.
     */
    suspend fun send(accountId: String, draft: OutgoingDraft): SentMessage = withContext(Dispatchers.IO) {
        folderMutex.withLock {
            val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
            val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
            val built = OutgoingMail.build(account, draft)
            val recipients = Addresses.plainList(draft.to + draft.cc + draft.bcc)
            networkCall {
                SmtpClient(account, password).use { smtp ->
                    smtp.connect()
                    smtp.sendMessage(built.bytes, account.email, recipients)
                }
            }
            try {
                networkCall {
                    ImapClient(account, password).use { imap ->
                        imap.connect()
                        imap.append(account.sentFolder.ifBlank { "Sent" }, built.bytes)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The message was sent; the local Sent copy below is what the app shows.
            }
            val subject = MimeParser.cleanHeaderText(draft.subject).ifBlank { "(No subject)" }
            val id = db.insertSent(
                LocalSent(
                    accountId = account.id,
                    fromName = account.displayName,
                    fromAddress = account.email,
                    to = Addresses.formatList(draft.to),
                    cc = Addresses.formatList(draft.cc),
                    subject = subject,
                    preview = MimeParser.collapse(draft.body).take(MimeParser.MAX_PREVIEW_CHARS),
                    dateMillis = draft.dateMillis,
                    messageId = built.messageId,
                    bodyText = draft.body,
                ),
            )
            SentMessage(id)
        }
    }

    /** Saves or updates a draft on this phone under [draftId]. */
    suspend fun saveDraft(accountId: String, draftId: String, seed: ComposeSeed): String = withContext(Dispatchers.IO) {
        draftSyncMutex.withLock {
            val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
            db.saveDraft(accountId, draftId, account.displayName, account.email, seed, System.currentTimeMillis())
        }
    }

    /** Loads a local draft back into the compose screen. */
    suspend fun draftSeed(id: String): ComposeSeed? = withContext(Dispatchers.IO) { db.draftSeed(id) }

    /** Removes a local draft and its copy in the server Drafts folder. */
    suspend fun deleteDraft(accountId: String, id: String) = withContext(Dispatchers.IO) {
        folderMutex.withLock {
            draftSyncMutex.withLock {
                val key = db.localDraft(accountId, id)?.messageId?.takeIf { it.isNotBlank() }
                if (key != null) queueDraftDeletes(accountId, listOf(key))
                db.deleteLocalDraft(accountId, id)
                if (key != null && removeServerDrafts(accountId, listOf(key))) {
                    removePendingDraftDeletes(accountId, listOf(key))
                    db.deleteServerDraftCopies(accountId, listOf(key))
                }
            }
        }
    }

    /**
     * Uploads a dirty local draft to the server Drafts folder. The new copy is appended before
     * old copies with the same Message-ID are removed, so a failed upload keeps the old copy.
     * A missing Drafts folder or a network error leaves the draft dirty for a later retry.
     */
    suspend fun uploadDraft(accountId: String, draftId: String) = withContext(Dispatchers.IO) {
        folderMutex.withLock { draftSyncMutex.withLock { uploadDraftLocked(accountId, draftId) } }
    }

    private fun uploadDraftLocked(accountId: String, draftId: String) {
        val draft = db.localDraft(accountId, draftId) ?: return
        if (!draft.dirty) return
        val account = db.account(accountId) ?: return
        val password = secrets.getPassword(accountId) ?: return
        val path = cachedPath(accountId, Folder.Drafts)
        if (path.isNullOrBlank()) return
        val built = OutgoingMail.buildDraft(account, draft.seed, draft.messageId, draft.dateMillis)
        val newUid = networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                if (imap.selectOrNull(path) == null) return@use null
                val existing = imap.searchHeader("Message-ID", draft.messageId).toSet()
                val appended = imap.append(path, built.bytes, "\\Draft \\Seen")
                val uid = appended ?: imap.searchHeader("Message-ID", draft.messageId).firstOrNull { it !in existing }
                if (uid == null) return@use null
                val old = existing.filter { it != uid }
                if (old.isNotEmpty()) imap.deletePermanently(old)
                uid
            }
        }
        if (newUid == null) throw MailException(MailErrorKind.Protocol)
        db.setDraftUploaded(accountId, draftId, draft.dateMillis, newUid)
    }

    private fun draftDeletesKey(accountId: String): String = "draft_deletes_$accountId"

    private fun pendingDraftDeletes(accountId: String): List<String> = synchronized(draftQueueLock) {
        readPendingDraftDeletes(accountId)
    }

    private fun readPendingDraftDeletes(accountId: String): List<String> =
        db.meta(draftDeletesKey(accountId)).orEmpty().split('\n')
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun queueDraftDeletes(accountId: String, keys: List<String>) {
        val clean = keys.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        synchronized(draftQueueLock) {
            val all = (readPendingDraftDeletes(accountId) + clean).distinct()
            if (all.isNotEmpty()) db.setMeta(draftDeletesKey(accountId), all.joinToString("\n"))
        }
    }

    private fun removePendingDraftDeletes(accountId: String, done: List<String>) {
        synchronized(draftQueueLock) {
            val remaining = readPendingDraftDeletes(accountId).filterNot { it in done }
            if (remaining.isEmpty()) db.removeMeta(draftDeletesKey(accountId))
            else db.setMeta(draftDeletesKey(accountId), remaining.joinToString("\n"))
        }
    }

    /**
     * Deletes server draft copies by Message-ID, or by a queued legacy UID. Returns false when
     * offline or failed so the queue keeps the entry for a later retry.
     */
    private fun removeServerDrafts(accountId: String, keys: List<String>): Boolean {
        if (keys.isEmpty()) return true
        val account = db.account(accountId) ?: return true
        val password = secrets.getPassword(accountId) ?: return false
        return try {
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    val paths = storeFolderState(account, imap.listMailboxes())
                    val path = paths[Folder.Drafts.key]
                    if (path.isNullOrBlank()) return@use true
                    val info = imap.selectOrNull(path) ?: return@use false
                    val storedValidity = db.meta("uidvalidity_${accountId}_${Folder.Drafts.key}")?.toLongOrNull()
                    val validityChanged = storedValidity != null && storedValidity != 0L &&
                        info.uidValidity != 0L && storedValidity != info.uidValidity
                    for (key in keys) {
                        val uids = if (key.startsWith("<")) {
                            imap.searchHeader("Message-ID", key)
                        } else if (validityChanged) {
                            emptyList()
                        } else {
                            listOfNotNull(key.toLongOrNull())
                        }
                        if (uids.isNotEmpty()) imap.deletePermanently(uids)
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
            removePendingDraftDeletes(accountId, pending)
            db.deleteServerDraftCopies(accountId, pending.filter { it.startsWith("<") })
        }
    }

    /** Retries queued draft deletions, then uploads dirty local drafts. */
    private suspend fun syncDraftCopies(accountId: String) {
        draftSyncMutex.withLock {
            processPendingDraftDeletesLocked(accountId)
            for (draft in db.localDrafts(accountId).filter { it.dirty }) {
                try {
                    uploadDraftLocked(accountId, draft.id)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Keep the draft dirty and try again on the next save or sync.
                }
            }
        }
    }

    private fun storeBodies(accountId: String, folder: Folder, bodies: List<FetchedBody>) {
        if (db.account(accountId) == null) return
        for (body in bodies) {
            val id = messageId(accountId, folder, body.uid)
            if (db.summary(id) == null) continue
            val parsed = MimeParser.parse(body.bytes)
            db.updateBody(
                id = id,
                preview = parsed.content.preview,
                bodyText = parsed.content.text,
                bodyHtml = parsed.content.html,
                remoteImages = RemoteImages.encode(parsed.content.images),
            )
        }
    }

    companion object {
        const val TRACKED_MESSAGES = 200
        const val PREFETCH_MAX_MESSAGES = 25
        const val PREFETCH_MAX_BYTES = 1_500_000L
        const val PREFETCH_TOTAL_BYTES = 8_000_000L
        const val MAX_BODY_BYTES = 8_000_000L

        fun messageId(accountId: String, folder: Folder, uid: Long): String =
            if (folder == Folder.Inbox) "$accountId:INBOX:$uid" else "$accountId:${folder.key}:$uid"
    }
}
