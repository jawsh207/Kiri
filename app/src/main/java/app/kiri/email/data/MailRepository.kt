package app.kiri.email.data

import android.content.Context
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.FetchedBody
import app.kiri.email.mail.ImapClient
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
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
 * Network work runs on [Dispatchers.IO]. A sync fetches the newest 200 headers, updates read
 * and star flags, removes mail that has left the inbox, and prefetches a limited number of
 * small bodies so recent mail can be read offline. Older mail is fetched on demand.
 */
class MailRepository(
    @Suppress("unused") private val context: Context,
    private val db: KiriDatabase,
    private val secrets: SecureStore,
) {
    suspend fun accounts(): List<Account> = withContext(Dispatchers.IO) { db.accounts() }

    /**
     * Checks IMAP and SMTP sign-in, finds the Sent mailbox, then saves the account.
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
        val sentFolder = networkCall {
            ImapClient(probe, form.password).use { imap ->
                imap.connect()
                imap.findSentFolder()
            }
        }
        networkCall {
            SmtpClient(probe, form.password).use { smtp -> smtp.connect() }
        }
        val id = UUID.randomUUID().toString()
        val account = probe.copy(id = id, sentFolder = sentFolder.ifBlank { "Sent" })
        secrets.putPassword(id, form.password)
        try {
            db.insertAccount(account)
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

    /** Syncs the inbox with the server. */
    suspend fun syncInbox(accountId: String): SyncOutcome = withContext(Dispatchers.IO) {
        val account = db.account(accountId) ?: throw MailException(MailErrorKind.NotConfigured)
        val password = secrets.getPassword(accountId) ?: throw MailException(MailErrorKind.Auth)
        networkCall {
            ImapClient(account, password).use { imap ->
                imap.connect()
                val info = imap.select(Folder.Inbox.name)
                val validityKey = "uidvalidity_${account.id}_INBOX"
                val baselineKey = "baseline_${account.id}"
                val baselineDone = db.meta(baselineKey) == "1"
                val storedValidity = db.meta(validityKey)?.toLongOrNull()
                if (storedValidity != null && storedValidity != 0L && info.uidValidity != 0L && storedValidity != info.uidValidity) {
                    // UIDs were reused for different messages: throw away this folder's cache.
                    db.clearFolder(account.id, Folder.Inbox)
                }
                if (info.uidValidity != 0L) db.setMeta(validityKey, info.uidValidity.toString())

                val allUids = imap.searchAll().sorted()
                val allSet = allUids.toHashSet()
                val cached = db.cachedUids(account.id, Folder.Inbox)
                val stale = cached.keys.filter { it !in allSet }
                if (stale.isNotEmpty()) db.deleteInboxUids(account.id, stale)
                val hadUids = cached.keys.filter { it in allSet }.toHashSet()

                val keep = allUids.takeLast(TRACKED_MESSAGES)
                val keepSet = keep.toHashSet()
                val fetched = imap.fetchHeaders(keep).filter { it.uid in keepSet }
                val now = System.currentTimeMillis()
                val rows = fetched.map { header ->
                    val parsed = MimeParser.parseHeaders(header.headerBytes)
                    val date = MimeParser.parseInternalDate(header.internalDate) ?: parsed.dateMillis ?: now
                    IncomingHeader(
                        id = inboxId(account.id, header.uid),
                        accountId = account.id,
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

                val haveBody = db.cachedUids(account.id, Folder.Inbox).filterValues { it.hasBody }.keys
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
                    storeBodies(account.id, bodies)
                }

                db.setMeta(baselineKey, "1")
                val newCount = if (baselineDone) rows.count { it.uid !in hadUids } else 0
                SyncOutcome(newCount)
            }
        }
    }

    /**
     * Loads one message for reading. If its body is not cached, it is fetched from the inbox,
     * checked against the size limit, cleaned and saved. Opening marks it as read locally.
     */
    suspend fun openMessage(messageId: String): FullMessage? = withContext(Dispatchers.IO) {
        var summary = db.summary(messageId) ?: return@withContext null
        if (!summary.hasBody && summary.folder == Folder.Inbox && summary.uid != null) {
            if (summary.sizeBytes > MAX_BODY_BYTES) throw MailException(MailErrorKind.TooLarge)
            val account = db.account(summary.accountId) ?: throw MailException(MailErrorKind.NotConfigured)
            val password = secrets.getPassword(account.id) ?: throw MailException(MailErrorKind.Auth)
            val uid = summary.uid
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    imap.select(Folder.Inbox.name)
                    val bodies = imap.fetchBodies(listOf(uid))
                    if (bodies.none { it.uid == uid }) throw MailException(MailErrorKind.Protocol)
                    storeBodies(account.id, bodies)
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
    suspend fun pushSeenFlag(accountId: String, uid: Long) = withContext(Dispatchers.IO) {
        val account = db.account(accountId) ?: return@withContext
        val password = secrets.getPassword(accountId) ?: return@withContext
        try {
            networkCall {
                ImapClient(account, password).use { imap ->
                    imap.connect()
                    imap.select(Folder.Inbox.name)
                    imap.markSeen(uid)
                }
            }
        } catch (_: Exception) {
            // The next sync will show the server's flag again; nothing is lost.
        }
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

    private fun storeBodies(accountId: String, bodies: List<FetchedBody>) {
        for (body in bodies) {
            val id = inboxId(accountId, body.uid)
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
    }
}
