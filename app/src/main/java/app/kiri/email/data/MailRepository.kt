package app.kiri.email.data

import android.content.Context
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
import kotlinx.coroutines.Dispatchers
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
    @Suppress("unused") private val context: Context,
    private val db: KiriDatabase,
    private val secrets: SecureStore,
) {
    /** Folders the account shows in the Folders tab plus their server mailbox paths. */
    private data class FolderState(val folders: List<Folder>, val paths: Map<String, String>)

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
        db.deleteAccount(accountId)
        secrets.removePassword(accountId)
    }

    suspend fun messages(accountId: String, folder: Folder, query: String): List<MessageSummary> =
        withContext(Dispatchers.IO) { db.messages(accountId, folder, query) }

    suspend fun summary(messageId: String): MessageSummary? = withContext(Dispatchers.IO) { db.summary(messageId) }

    private fun folderMetaKey(accountId: String, folder: Folder): String = "folder_${accountId}_${folder.key}"

    private fun foldersMetaKey(accountId: String): String = "folders_$accountId"

    /**
     * Saves the server's mailbox list and returns the folders to show. Standard folders need
     * a server mailbox; Drafts is always shown because Kiri keeps its own drafts. Other
     * user-made mailboxes are added as custom folders.
     */
    private fun storeFolderState(account: Account, boxes: List<MailboxInfo>): FolderState {
        val usable = boxes.filter { box ->
            box.name.isNotBlank() &&
                box.name.none { it.code < 0x20 } &&
                box.flags.none { it.equals("\\NOSELECT", ignoreCase = true) || it.equals("\\NONEXISTENT", ignoreCase = true) }
        }
        val roles = ImapWire.specialFolders(usable)
        for (folder in listOf(Folder.Sent) + Folder.standardServerFolders) {
            val key = folderMetaKey(account.id, folder)
            val path = roles[folder]
            if (!path.isNullOrBlank()) db.setMeta(key, path) else db.removeMeta(key)
        }
        roles[Folder.Sent]?.let { sent ->
            if (account.sentFolder != sent) db.updateSentFolder(account.id, sent)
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
        roles[Folder.Sent]?.let { paths[Folder.Sent.key] = it }
        for (folder in Folder.standardServerFolders) roles[folder]?.let { paths[folder.key] = it }
        for (folder in folders) {
            if (folder.isCustom) paths[folder.key] = folder.title ?: ""
        }
        return FolderState(folders, paths)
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
        syncFolderInternal(accountId, Folder.Inbox, notify = true)
    }

    /** Syncs one folder with the server. A missing server folder is empty, not an error. */
    suspend fun syncFolder(accountId: String, folder: Folder): SyncOutcome = withContext(Dispatchers.IO) {
        if (folder.isLocalOnly) return@withContext SyncOutcome(0)
        syncFolderInternal(accountId, folder, notify = folder == Folder.Inbox)
    }

    private fun syncFolderInternal(accountId: String, folder: Folder, notify: Boolean): SyncOutcome {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        return networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                val state = storeFolderState(account, imap.listMailboxes())
                val path = state.paths[folder.key]
                if (path.isNullOrBlank()) {
                    db.clearFolder(account.id, folder)
                    return@use SyncOutcome(0)
                }
                val info = imap.selectOrNull(path)
                if (info == null) {
                    // The server does not have this mailbox. Show it empty and do not error.
                    db.clearFolder(account.id, folder)
                    return@use SyncOutcome(0)
                }
                val validityKey = "uidvalidity_${account.id}_${folder.key}"
                val baselineKey = "baseline_${account.id}"
                val baselineDone = db.meta(baselineKey) == "1"
                val storedValidity = db.meta(validityKey)?.toLongOrNull()
                if (storedValidity != null && storedValidity != 0L && info.uidValidity != 0L && storedValidity != info.uidValidity) {
                    // UIDs were reused for different messages: throw away this folder's server cache.
                    db.clearFolder(account.id, folder)
                }
                if (info.uidValidity != 0L) db.setMeta(validityKey, info.uidValidity.toString())

                val allUids = imap.searchAll().sorted()
                val allSet = allUids.toHashSet()
                val cached = db.cachedUids(account.id, folder)
                val stale = cached.keys.filter { it !in allSet }
                if (stale.isNotEmpty()) db.deleteFolderUids(account.id, folder, stale)
                val hadUids = cached.keys.filter { it in allSet }.toHashSet()

                val keep = allUids.takeLast(TRACKED_MESSAGES)
                val keepSet = keep.toHashSet()
                val fetched = imap.fetchHeaders(keep).filter { it.uid in keepSet }
                val now = System.currentTimeMillis()
                val rows = fetched.map { header ->
                    val parsed = MimeParser.parseHeaders(header.headerBytes)
                    val date = MimeParser.parseInternalDate(header.internalDate) ?: parsed.dateMillis ?: now
                    IncomingHeader(
                        id = messageId(account.id, folder, header.uid),
                        accountId = account.id,
                        folder = folder,
                        uid = header.uid,
                        fromName = parsed.fromName,
                        fromAddress = parsed.fromAddress,
                        to = parsed.to,
                        cc = parsed.cc,
                        subject = parsed.subject,
                        dateMillis = date,
                        read = header.flags.any { it.equals("\\SEEN", ignoreCase = true) },
                        starred = header.flags.any { it.equals("\\FLAGGED", ignoreCase = true) },
                        messageId = parsed.messageId,
                        inReplyTo = parsed.inReplyTo,
                        references = parsed.references,
                        sizeBytes = header.sizeBytes,
                    )
                }
                db.upsertHeaders(rows)

                val haveBody = cached.filterValues { it.hasBody }.keys
                val dateByUid = rows.associate { it.uid to it.dateMillis }
                val candidates = fetched
                    .filter { it.uid !in haveBody && it.sizeBytes <= PREFETCH_MAX_BYTES }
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
                    val state = storeFolderState(account, imap.listMailboxes())
                    val path = state.paths[folder.key] ?: throw MailException(MailErrorKind.Protocol)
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
            summary = summary.copy(read = true)
        }
        db.fullMessage(messageId)?.copy(summary = summary)
    }

    /** Best-effort: tells the IMAP server the message was read. Failures do not disturb reading. */
    suspend fun pushSeenFlag(accountId: String, folder: Folder, uid: Long) = withContext(Dispatchers.IO) {
        if (folder.isLocalOnly) return@withContext
        val account = db.account(accountId) ?: return@withContext
        val password = secrets.getPassword(accountId) ?: return@withContext
        val path = when {
            folder == Folder.Inbox -> "INBOX"
            folder.isCustom -> folder.title
            else -> db.meta(folderMetaKey(accountId, folder))
        }
        if (path.isNullOrBlank()) return@withContext
        try {
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    imap.select(path)
                    imap.markSeen(uid)
                }
            }
        } catch (_: Exception) {
            // The next sync will show the server's flag again; nothing is lost.
        }
    }

    /** Moves messages to Archive. */
    suspend fun archiveMessages(accountId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        moveServerMessages(accountId, ids, Folder.Archive)
    }

    /** Moves messages to another server folder. User-made folders work the same way. */
    suspend fun moveMessages(accountId: String, ids: List<String>, target: Folder) = withContext(Dispatchers.IO) {
        if (target.isLocalOnly || target == Folder.Outbox) throw MailException(MailErrorKind.Protocol)
        moveServerMessages(accountId, ids, target)
    }

    /**
     * Deletes messages. Server mail moves to Trash, or is removed for good when the server has
     * no Trash folder. Mail already in Trash and local Sent and draft rows are removed from the
     * phone.
     */
    suspend fun deleteMessages(accountId: String, ids: List<String>) = withContext(Dispatchers.IO) {
        val wanted = ids.toSet()
        val summaries = wanted.mapNotNull { db.summary(it) }.filter { it.accountId == accountId }
        if (summaries.isEmpty()) return@withContext
        val local = summaries.filter { it.uid == null }
        if (local.isNotEmpty()) db.deleteMessages(accountId, local.map { it.id })
        val server = summaries.filter { it.uid != null && !it.folder.isLocalOnly }
        if (server.isEmpty()) return@withContext
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                val state = storeFolderState(account, imap.listMailboxes())
                val trashPath = state.paths[Folder.Trash.key]
                for ((folder, rows) in server.groupBy { it.folder }) {
                    val source = state.paths[folder.key] ?: continue
                    if (imap.selectOrNull(source) == null) continue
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

    private fun moveServerMessages(accountId: String, ids: List<String>, target: Folder) {
        val wanted = ids.toSet()
        val messages = wanted.mapNotNull { db.summary(it) }
            .filter { it.accountId == accountId && it.uid != null && !it.folder.isLocalOnly && it.folder != target }
        if (messages.isEmpty()) return
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                val state = storeFolderState(account, imap.listMailboxes())
                val destination = state.paths[target.key]
                if (destination.isNullOrBlank()) throw MailException(MailErrorKind.Protocol)
                for ((source, rows) in messages.groupBy { it.folder }) {
                    val sourcePath = state.paths[source.key] ?: continue
                    if (imap.selectOrNull(sourcePath) == null) continue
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

    /** Saves or updates a draft on this phone. Returns the draft id. */
    suspend fun saveDraft(accountId: String, draftId: String?, seed: ComposeSeed): String = withContext(Dispatchers.IO) {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        db.saveDraft(accountId, draftId, account.displayName, account.email, seed, System.currentTimeMillis())
    }

    /** Loads a local draft back into the compose screen. */
    suspend fun draftSeed(id: String): ComposeSeed? = withContext(Dispatchers.IO) { db.draftSeed(id) }

    /** Removes a local draft from the Drafts folder. */
    suspend fun deleteDraft(accountId: String, id: String) = withContext(Dispatchers.IO) {
        if (db.summary(id)?.accountId == accountId) db.deleteLocalDraft(id)
    }

    private fun storeBodies(accountId: String, folder: Folder, bodies: List<FetchedBody>) {
        for (body in bodies) {
            val id = messageId(accountId, folder, body.uid)
            if (db.summary(id) == null) continue
            val parsed = MimeParser.parse(body.bytes)
            db.updateBody(
                id = id,
                preview = parsed.content.preview,
                hasHtml = parsed.content.html.isNotBlank(),
                remoteBlocked = parsed.content.remoteBlocked,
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

        fun inboxId(accountId: String, uid: Long): String = "$accountId:INBOX:$uid"

        fun messageId(accountId: String, folder: Folder, uid: Long): String =
            if (folder == Folder.Inbox) inboxId(accountId, uid) else "$accountId:${folder.key}:$uid"
    }
}
