package app.kiri.email.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import net.zetetic.database.Logger
import net.zetetic.database.NoopTarget
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.RemoteImages
import java.io.Closeable
import java.util.UUID

/** One inbox header ready to be saved. Existing body columns stay as they are on conflict. */
data class IncomingHeader(
    val id: String,
    val accountId: String,
    val folder: Folder = Folder.Inbox,
    val uid: Long,
    val fromName: String,
    val fromAddress: String,
    val to: String,
    val cc: String,
    val subject: String,
    val dateMillis: Long,
    val read: Boolean,
    val starred: Boolean,
    val messageId: String,
    val inReplyTo: String,
    val references: String,
    val sizeBytes: Long,
    val replyTo: String = "",
)

/** A sent message kept only on this phone (also appended to the server's Sent folder). */
data class LocalSent(
    val accountId: String,
    val fromName: String,
    val fromAddress: String,
    val to: String,
    val cc: String,
    val subject: String,
    val preview: String,
    val dateMillis: Long,
    val messageId: String,
    val bodyText: String,
)

/** A local draft row and its link to the uploaded copy in the server Drafts folder. */
data class LocalDraftRecord(
    val id: String,
    val seed: ComposeSeed,
    val messageId: String,
    val dateMillis: Long,
    val serverUid: Long?,
    val dirty: Boolean,
)

/** A whole message row kept in memory, so a removed message can be put back as it was. */
class SavedRow(val id: String, val values: ContentValues)

private const val DRAFT_COLUMNS =
    "id, to_addrs, cc_addrs, bcc_addrs, subject, body_text, in_reply_to, refs, message_id, date_millis, draft_uid, draft_dirty"

/** Splits a search into up to eight folded words. */
internal fun searchWords(query: String): List<String> =
    query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(8)

/** True if every folded word is in at least one field, ignoring case for all scripts. */
internal fun matchesSearchWords(words: List<String>, fields: List<String>): Boolean {
    if (words.isEmpty()) return true
    val folded = fields.map { it.lowercase() }
    return words.all { word -> folded.any { it.contains(word) } }
}

/**
 * The encrypted local store. SQLCipher encrypts the whole file with a random key that is
 * wrapped by Android Keystore (see [SecureStore]). All statements use bound arguments.
 * Data is read with small plain queries; the largest listing is capped at [LIST_LIMIT].
 */
private fun createSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS accounts (
                id TEXT PRIMARY KEY NOT NULL,
                email TEXT NOT NULL,
                display_name TEXT NOT NULL,
                imap_host TEXT NOT NULL,
                imap_port INTEGER NOT NULL,
                imap_tls TEXT NOT NULL,
                smtp_host TEXT NOT NULL,
                smtp_port INTEGER NOT NULL,
                smtp_tls TEXT NOT NULL,
                sent_folder TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id TEXT PRIMARY KEY NOT NULL,
                account_id TEXT NOT NULL,
                folder TEXT NOT NULL,
                uid INTEGER,
                draft_uid INTEGER,
                draft_dirty INTEGER NOT NULL DEFAULT 0,
                from_name TEXT NOT NULL,
                from_address TEXT NOT NULL,
                to_addrs TEXT NOT NULL,
                cc_addrs TEXT NOT NULL,
                bcc_addrs TEXT NOT NULL DEFAULT '',
                subject TEXT NOT NULL,
                preview TEXT NOT NULL,
                date_millis INTEGER NOT NULL,
                read INTEGER NOT NULL,
                starred INTEGER NOT NULL,
                has_body INTEGER NOT NULL,
                has_html INTEGER NOT NULL,
                remote_blocked INTEGER NOT NULL,
                message_id TEXT NOT NULL,
                in_reply_to TEXT NOT NULL,
                refs TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                body_text TEXT NOT NULL,
                body_html TEXT NOT NULL,
                remote_images TEXT NOT NULL DEFAULT '',
                reply_to TEXT NOT NULL DEFAULT '',
                seen_pending INTEGER NOT NULL DEFAULT 0,
                star_pending INTEGER NOT NULL DEFAULT 0,
                attachments TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_list ON messages(account_id, folder, date_millis)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_uid ON messages(account_id, folder, uid) WHERE uid IS NOT NULL")
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        db.version = 8
}

class KiriDatabase private constructor(private val opener: () -> SQLiteDatabase) : Closeable {
    private var connection: SQLiteDatabase? = null

    /** Reopens the encrypted file on the first query after [close]. */
    @get:Synchronized
    private val db: SQLiteDatabase
        get() = connection ?: opener().also { connection = it }

    /** Closes the database so its pages and cached mail leave memory. A later query opens it again. */
    @Synchronized
    override fun close() {
        val open = connection ?: return
        connection = null
        runCatching { open.close() }
    }

    // ---- Accounts ------------------------------------------------------------------------

    @Synchronized
    fun insertAccount(account: Account) {
        val values = ContentValues().apply {
            put("id", account.id)
            put("email", account.email)
            put("display_name", account.displayName)
            put("imap_host", account.imapHost)
            put("imap_port", account.imapPort)
            put("imap_tls", account.imapTls.name)
            put("smtp_host", account.smtpHost)
            put("smtp_port", account.smtpPort)
            put("smtp_tls", account.smtpTls.name)
            put("sent_folder", account.sentFolder)
            put("created_at", account.createdAt)
        }
        db.insertOrThrow("accounts", null, values)
    }

    @Synchronized
    fun updateSentFolder(accountId: String, sentFolder: String) {
        val values = ContentValues().apply { put("sent_folder", sentFolder) }
        db.update("accounts", values, "id = ?", arrayOf(accountId))
    }

    @Synchronized
    fun accounts(): List<Account> {
        val out = mutableListOf<Account>()
        db.rawQuery("SELECT id, email, display_name, imap_host, imap_port, imap_tls, smtp_host, smtp_port, smtp_tls, sent_folder, created_at FROM accounts ORDER BY created_at ASC", null).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toAccount()
        }
        return out
    }

    @Synchronized
    fun account(id: String): Account? {
        db.rawQuery("SELECT id, email, display_name, imap_host, imap_port, imap_tls, smtp_host, smtp_port, smtp_tls, sent_folder, created_at FROM accounts WHERE id = ?", arrayOf(id)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toAccount() else null
        }
    }

    @Synchronized
    fun deleteAccount(accountId: String) {
        db.beginTransaction()
        try {
            db.delete("messages", "account_id = ?", arrayOf(accountId))
            db.delete("accounts", "id = ?", arrayOf(accountId))
            db.delete(
                "meta",
                "key = ? OR key = ? OR key LIKE ? OR key LIKE ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ?",
                arrayOf("baseline_$accountId", "highest_uid_$accountId", "uidvalidity_${accountId}_%", "folder_${accountId}_%", "folders_$accountId", "draft_deletes_$accountId", "outbox_failed_$accountId", "unread_$accountId", "pinned_$accountId", "delimiter_$accountId"),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.toAccount(): Account = Account(
        id = getString(getColumnIndexOrThrow("id")),
        email = getString(getColumnIndexOrThrow("email")),
        displayName = getString(getColumnIndexOrThrow("display_name")),
        imapHost = getString(getColumnIndexOrThrow("imap_host")),
        imapPort = getInt(getColumnIndexOrThrow("imap_port")),
        imapTls = TlsMode.valueOf(getString(getColumnIndexOrThrow("imap_tls"))),
        smtpHost = getString(getColumnIndexOrThrow("smtp_host")),
        smtpPort = getInt(getColumnIndexOrThrow("smtp_port")),
        smtpTls = TlsMode.valueOf(getString(getColumnIndexOrThrow("smtp_tls"))),
        sentFolder = getString(getColumnIndexOrThrow("sent_folder")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
    )

    // ---- Inbox sync ----------------------------------------------------------------------

    /** Server UID to whether its body is already stored. */
    @Synchronized
    fun cachedUids(accountId: String, folder: Folder): Map<Long, Boolean> {
        val out = LinkedHashMap<Long, Boolean>()
        db.rawQuery("SELECT uid, has_body FROM messages WHERE account_id = ? AND folder = ? AND uid IS NOT NULL", arrayOf(accountId, folder.key)).use { cursor ->
            while (cursor.moveToNext()) {
                out[cursor.getLong(0)] = cursor.getInt(1) != 0
            }
        }
        return out
    }

    @Synchronized
    fun upsertHeaders(rows: List<IncomingHeader>) {
        if (rows.isEmpty()) return
        val sql = """
            INSERT INTO messages (
                id, account_id, folder, uid, from_name, from_address, to_addrs, cc_addrs, subject, preview,
                date_millis, read, starred, has_body, has_html, remote_blocked, message_id, in_reply_to, refs,
                size_bytes, reply_to, body_text, body_html
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, 0, 0, 0, ?, ?, ?, ?, ?, '', '')
            ON CONFLICT(id) DO UPDATE SET
                folder = excluded.folder,
                uid = excluded.uid,
                from_name = excluded.from_name,
                from_address = excluded.from_address,
                to_addrs = excluded.to_addrs,
                cc_addrs = excluded.cc_addrs,
                subject = excluded.subject,
                date_millis = excluded.date_millis,
                read = CASE messages.seen_pending WHEN $PENDING_ON THEN 1 WHEN $PENDING_OFF THEN 0 ELSE excluded.read END,
                starred = CASE messages.star_pending WHEN $PENDING_ON THEN 1 WHEN $PENDING_OFF THEN 0 ELSE excluded.starred END,
                message_id = excluded.message_id,
                in_reply_to = excluded.in_reply_to,
                refs = excluded.refs,
                size_bytes = excluded.size_bytes,
                reply_to = excluded.reply_to
        """.trimIndent()
        db.beginTransaction()
        try {
            for (row in rows) {
                db.execSQL(
                    sql,
                    arrayOf<Any?>(
                        row.id, row.accountId, row.folder.key, row.uid, row.fromName, row.fromAddress, row.to, row.cc,
                        row.subject, row.dateMillis, if (row.read) 1 else 0, if (row.starred) 1 else 0,
                        row.messageId, row.inReplyTo, row.references, row.sizeBytes, row.replyTo,
                    ),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun updateBody(id: String, preview: String, bodyText: String, bodyHtml: String, remoteImages: String, attachments: String) {
        db.execSQL(
            "UPDATE messages SET body_text = ?, body_html = ?, remote_images = ?, attachments = ?, has_body = 1, preview = ? WHERE id = ?",
            arrayOf<Any?>(bodyText, bodyHtml, remoteImages, attachments, preview, id),
        )
    }

    @Synchronized
    fun deleteFolderUids(accountId: String, folder: Folder, uids: List<Long>) {
        if (uids.isEmpty()) return
        db.beginTransaction()
        try {
            for (uid in uids) db.delete("messages", "account_id = ? AND folder = ? AND uid = ?", arrayOf(accountId, folder.key, uid.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun deleteMessages(accountId: String, ids: List<String>) {
        if (ids.isEmpty()) return
        db.beginTransaction()
        try {
            for (id in ids) db.delete("messages", "account_id = ? AND id = ?", arrayOf(accountId, id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun savedRow(id: String): SavedRow? {
        db.rawQuery("SELECT * FROM messages WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return SavedRow(id, ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) })
        }
    }

    /**
     * Puts a removed message back. With [newId] and [newUid] it takes the number that the server
     * gave it after moving it back, and replaces the row that stood in for it.
     */
    @Synchronized
    fun restoreRow(row: SavedRow, newId: String = row.id, newUid: Long? = null) {
        val values = ContentValues(row.values)
        values.put("id", newId)
        if (newUid != null) values.put("uid", newUid)
        db.beginTransaction()
        try {
            db.delete("messages", "id = ?", arrayOf(row.id))
            db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun clearFolder(accountId: String, folder: Folder) {
        // Local drafts have no UID. Keep them when server rows are cleared or reset.
        db.delete("messages", "account_id = ? AND folder = ? AND uid IS NOT NULL", arrayOf(accountId, folder.key))
    }

    /**
     * Turns a sent Outbox message into its Sent copy in one step. Does nothing when the message is already
     * gone, so finishing the same send twice cannot make a second copy.
     */
    @Synchronized
    fun finishSend(sent: LocalSent, draftId: String): Boolean {
        db.beginTransaction()
        try {
            val removed = db.delete(
                "messages",
                // Versions before the Outbox sent straight from Drafts.
                "account_id = ? AND id = ? AND folder IN (?, ?) AND uid IS NULL",
                arrayOf(sent.accountId, draftId, Folder.Outbox.key, Folder.Drafts.key),
            )
            if (removed > 0) insertSent(sent)
            db.setTransactionSuccessful()
            return removed > 0
        } finally {
            db.endTransaction()
        }
    }

    private fun insertSent(sent: LocalSent) {
        val id = UUID.randomUUID().toString()
        val values = ContentValues().apply {
            put("id", id)
            put("account_id", sent.accountId)
            put("folder", Folder.Sent.key)
            putNull("uid")
            put("from_name", sent.fromName)
            put("from_address", sent.fromAddress)
            put("to_addrs", sent.to)
            put("cc_addrs", sent.cc)
            put("subject", sent.subject)
            put("preview", sent.preview)
            put("date_millis", sent.dateMillis)
            put("read", 1)
            put("starred", 0)
            put("has_body", 1)
            put("has_html", 0)
            put("remote_blocked", 0)
            put("message_id", sent.messageId)
            put("in_reply_to", "")
            put("refs", "")
            put("size_bytes", sent.bodyText.toByteArray(Charsets.UTF_8).size.toLong())
            put("body_text", sent.bodyText)
            put("body_html", "")
            put("remote_images", "")
        }
        db.insertOrThrow("messages", null, values)
    }

    /**
     * Saves a local draft in the Drafts folder under [draftId]. Repeated saves with the same
     * id update one row, so a quick Back or Send cannot make a second copy.
     */
    @Synchronized
    fun saveDraft(accountId: String, draftId: String, fromName: String, fromAddress: String, seed: ComposeSeed, dateMillis: Long): String {
        val folderKey = Folder.Drafts.key
        val subject = seed.subject.replace('\n', ' ').replace('\r', ' ').trim()
        val preview = seed.body.replace(Regex("\\s+"), " ").trim().take(160)
        val values = ContentValues().apply {
            put("account_id", accountId)
            put("folder", folderKey)
            putNull("uid")
            put("draft_dirty", 1)
            put("from_name", fromName)
            put("from_address", fromAddress)
            put("to_addrs", seed.to)
            put("cc_addrs", seed.cc)
            put("bcc_addrs", seed.bcc)
            put("subject", subject)
            put("preview", preview)
            put("date_millis", dateMillis)
            put("read", 1)
            put("starred", 0)
            put("has_body", 1)
            put("has_html", 0)
            put("remote_blocked", 0)
            put("message_id", "<$draftId@kiri.local>")
            put("in_reply_to", seed.inReplyTo)
            put("refs", seed.references)
            put("size_bytes", seed.body.toByteArray(Charsets.UTF_8).size.toLong())
            put("body_text", seed.body)
            put("body_html", "")
            put("remote_images", "")
        }
        db.beginTransaction()
        try {
            // Signing out can finish first. Its mail must not come back.
            checkNotNull(account(accountId)) { "Account removed" }
            val updated = db.update(
                "messages",
                values,
                "id = ? AND account_id = ? AND folder = ? AND uid IS NULL",
                arrayOf(draftId, accountId, folderKey),
            )
            if (updated == 0) {
                values.put("id", draftId)
                values.putNull("draft_uid")
                db.insertOrThrow("messages", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return draftId
    }

    /** All local drafts for an account, with their server copy links. */
    @Synchronized
    fun localDrafts(accountId: String): List<LocalDraftRecord> = readLocalDrafts(
        "SELECT $DRAFT_COLUMNS FROM messages WHERE account_id = ? AND folder = ? AND uid IS NULL ORDER BY date_millis DESC, id DESC",
        arrayOf(accountId, Folder.Drafts.key),
    )

    /** One local draft, or with [folder] set to Outbox, one message waiting to be sent. */
    @Synchronized
    fun localDraft(accountId: String, id: String, folder: Folder = Folder.Drafts): LocalDraftRecord? = readLocalDrafts(
        "SELECT $DRAFT_COLUMNS FROM messages WHERE account_id = ? AND id = ? AND folder = ? AND uid IS NULL LIMIT 1",
        arrayOf(accountId, id, folder.key),
    ).firstOrNull()

    /**
     * Moves a local message between Drafts and Outbox. Its link to the server draft is dropped, as
     * that copy is removed; back in Drafts it is marked for a fresh upload.
     */
    @Synchronized
    fun moveLocalDraft(accountId: String, id: String, from: Folder, to: Folder, dateMillis: Long): Boolean {
        val values = ContentValues().apply {
            put("folder", to.key)
            putNull("draft_uid")
            put("draft_dirty", if (to == Folder.Drafts) 1 else 0)
            put("date_millis", dateMillis)
        }
        return db.update(
            "messages",
            values,
            "account_id = ? AND id = ? AND folder = ? AND uid IS NULL",
            arrayOf(accountId, id, from.key),
        ) > 0
    }

    /** Ids of the messages in the Outbox, oldest first. */
    @Synchronized
    fun outboxIds(accountId: String): List<String> {
        val out = mutableListOf<String>()
        db.rawQuery(
            "SELECT id FROM messages WHERE account_id = ? AND folder = ? ORDER BY date_millis ASC, id ASC",
            arrayOf(accountId, Folder.Outbox.key),
        ).use { cursor -> while (cursor.moveToNext()) out += cursor.getString(0) }
        return out
    }

    private fun readLocalDrafts(sql: String, args: Array<String>): List<LocalDraftRecord> {
        val out = mutableListOf<LocalDraftRecord>()
        db.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                out += LocalDraftRecord(
                    id = id,
                    seed = ComposeSeed(
                        to = cursor.getString(1),
                        cc = cursor.getString(2),
                        bcc = cursor.getString(3),
                        subject = cursor.getString(4),
                        body = cursor.getString(5),
                        inReplyTo = cursor.getString(6),
                        references = cursor.getString(7),
                        draftId = id,
                    ),
                    messageId = cursor.getString(8),
                    dateMillis = cursor.getLong(9),
                    serverUid = if (cursor.isNull(10)) null else cursor.getLong(10),
                    dirty = cursor.getInt(11) != 0,
                )
            }
        }
        return out
    }

    /** Marks a draft uploaded; a save that happened during the upload keeps it dirty. */
    @Synchronized
    fun setDraftUploaded(accountId: String, id: String, expectedDateMillis: Long, serverUid: Long) {
        db.execSQL(
            "UPDATE messages SET draft_uid = ?, draft_dirty = CASE WHEN date_millis = ? THEN 0 ELSE 1 END " +
                "WHERE account_id = ? AND id = ? AND folder = ? AND uid IS NULL",
            arrayOf<Any?>(serverUid, expectedDateMillis, accountId, id, Folder.Drafts.key),
        )
    }

    /** Links a server copy and marks the draft for upload only if it matches the sync snapshot. */
    @Synchronized
    fun updateDraftLink(
        accountId: String,
        id: String,
        expectedDateMillis: Long,
        expectedDirty: Boolean,
        expectedServerUid: Long?,
        serverUid: Long?,
    ) {
        db.execSQL(
            "UPDATE messages SET draft_uid = ?, draft_dirty = 1 " +
                "WHERE account_id = ? AND id = ? AND folder = ? AND uid IS NULL " +
                "AND date_millis = ? AND draft_dirty = ? AND draft_uid IS ?",
            arrayOf<Any?>(
                serverUid,
                accountId,
                id,
                Folder.Drafts.key,
                expectedDateMillis,
                if (expectedDirty) 1 else 0,
                expectedServerUid,
            ),
        )
    }

    /** Removes cached server Drafts rows that belong to deleted local drafts. */
    @Synchronized
    fun deleteServerDraftCopies(accountId: String, messageIds: List<String>) {
        if (messageIds.isEmpty()) return
        db.beginTransaction()
        try {
            for (messageId in messageIds) {
                db.delete(
                    "messages",
                    "account_id = ? AND folder = ? AND uid IS NOT NULL AND lower(message_id) = lower(?)",
                    arrayOf(accountId, Folder.Drafts.key, messageId),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Clears all server links after a Drafts folder reset so drafts upload a fresh copy. */
    @Synchronized
    fun resetDraftLinks(accountId: String) {
        db.execSQL(
            "UPDATE messages SET draft_uid = NULL, draft_dirty = 1 WHERE account_id = ? AND folder = ? AND uid IS NULL",
            arrayOf<Any?>(accountId, Folder.Drafts.key),
        )
    }

    @Synchronized
    fun draftSeed(id: String): ComposeSeed? {
        db.rawQuery(
            "SELECT to_addrs, cc_addrs, bcc_addrs, subject, body_text, in_reply_to, refs FROM messages WHERE id = ? AND folder = ? AND uid IS NULL",
            arrayOf(id, Folder.Drafts.key),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return ComposeSeed(
                to = cursor.getString(0),
                cc = cursor.getString(1),
                bcc = cursor.getString(2),
                subject = cursor.getString(3),
                body = cursor.getString(4),
                inReplyTo = cursor.getString(5),
                references = cursor.getString(6),
                draftId = id,
            )
        }
    }

    @Synchronized
    fun deleteLocalDraft(accountId: String, id: String) {
        db.delete("messages", "account_id = ? AND id = ? AND folder = ? AND uid IS NULL", arrayOf(accountId, id, Folder.Drafts.key))
    }

    /** Removes a draft whose server copy is gone, unless it changed after the sync read it. */
    @Synchronized
    fun deleteUnchangedDraft(accountId: String, draft: LocalDraftRecord) {
        db.execSQL(
            "DELETE FROM messages WHERE account_id = ? AND id = ? AND folder = ? AND uid IS NULL " +
                "AND date_millis = ? AND draft_dirty = 0 AND draft_uid IS ?",
            arrayOf<Any?>(accountId, draft.id, Folder.Drafts.key, draft.dateMillis, draft.serverUid),
        )
    }

    // ---- Reading -------------------------------------------------------------------------

    private val summaryColumns =
        "id, account_id, folder, uid, from_name, from_address, to_addrs, cc_addrs, subject, preview, date_millis, read, starred, has_body, message_id, in_reply_to, refs, size_bytes, reply_to"

    /**
     * Lists messages newest first. [query] matches sender, recipients, subject or preview text,
     * ignoring case for any script, with every word required. Blank returns the newest
     * [LIST_LIMIT] messages. [Folder.Starred] lists starred mail from every folder but Spam and
     * Trash.
     */
    @Synchronized
    fun messages(accountId: String, folder: Folder, query: String): List<MessageSummary> {
        val words = searchWords(query)
        val out = mutableListOf<MessageSummary>()
        // SQLite's lower() folds ASCII letters only, so the word match runs in Kotlin. A String
        // array picks rawQuery(String, String[]); the Object... overload does not bind correctly
        // on SQLCipher for Android.
        db.rawQuery(
            if (folder == Folder.Starred) {
                "SELECT $summaryColumns FROM messages WHERE account_id = ? AND starred = 1 AND folder NOT IN (?, ?) " +
                    "ORDER BY date_millis DESC, id DESC"
            } else {
                "SELECT $summaryColumns FROM messages WHERE account_id = ? AND folder = ? ORDER BY date_millis DESC, id DESC"
            },
            if (folder == Folder.Starred) {
                arrayOf(accountId, Folder.Spam.key, Folder.Trash.key)
            } else {
                arrayOf(accountId, folder.key)
            },
        ).use { cursor ->
            val subject = cursor.getColumnIndexOrThrow("subject")
            val fromName = cursor.getColumnIndexOrThrow("from_name")
            val fromAddress = cursor.getColumnIndexOrThrow("from_address")
            val to = cursor.getColumnIndexOrThrow("to_addrs")
            val cc = cursor.getColumnIndexOrThrow("cc_addrs")
            val preview = cursor.getColumnIndexOrThrow("preview")
            while (cursor.moveToNext() && out.size < LIST_LIMIT) {
                if (words.isNotEmpty()) {
                    val fields = listOf(
                        cursor.getString(subject),
                        cursor.getString(fromName),
                        cursor.getString(fromAddress),
                        cursor.getString(to),
                        cursor.getString(cc),
                        cursor.getString(preview),
                    )
                    if (!matchesSearchWords(words, fields)) continue
                }
                out += cursor.toSummary()
            }
        }
        return if (folder == Folder.Starred) withoutCopies(out) else out
    }

    /**
     * Gmail keeps every message in All Mail as well, which Kiri shows as Archive. The copy in the
     * other folder is kept, because actions on it do what the user expects.
     */
    private fun withoutCopies(list: List<MessageSummary>): List<MessageSummary> {
        val elsewhere = list.filter { it.folder != Folder.Archive }.map { it.messageId.lowercase() }.toSet()
        return list.filter { it.folder != Folder.Archive || it.messageId.isBlank() || it.messageId.lowercase() !in elsewhere }
    }

    /** How many saved messages in [folder] are unread. */
    @Synchronized
    fun unreadCount(accountId: String, folder: Folder): Int {
        db.rawQuery("SELECT COUNT(*) FROM messages WHERE account_id = ? AND folder = ? AND read = 0", arrayOf(accountId, folder.key)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    @Synchronized
    fun summary(id: String): MessageSummary? {
        db.rawQuery("SELECT $summaryColumns FROM messages WHERE id = ?", arrayOf(id)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toSummary() else null
        }
    }

    @Synchronized
    fun fullMessage(id: String): FullMessage? {
        db.rawQuery("SELECT $summaryColumns, body_text, body_html, remote_images, attachments FROM messages WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val summary = cursor.toSummary()
            return FullMessage(
                summary = summary,
                bodyText = cursor.getString(cursor.getColumnIndexOrThrow("body_text")),
                bodyHtml = cursor.getString(cursor.getColumnIndexOrThrow("body_html")),
                remoteImages = RemoteImages.decode(cursor.getString(cursor.getColumnIndexOrThrow("remote_images"))),
                attachments = Attachments.decode(cursor.getString(cursor.getColumnIndexOrThrow("attachments"))),
            )
        }
    }

    private fun flagColumns(flag: MailFlag): Pair<String, String> = when (flag) {
        MailFlag.Read -> "read" to "seen_pending"
        MailFlag.Starred -> "starred" to "star_pending"
    }

    /** Sets or clears a flag here, with a note to tell the server when the message is on it. */
    @Synchronized
    fun setFlag(accountId: String, ids: Collection<String>, flag: MailFlag, on: Boolean) {
        val (column, pending) = flagColumns(flag)
        val note = if (on) PENDING_ON else PENDING_OFF
        for (id in ids) {
            db.execSQL(
                "UPDATE messages SET $column = ?, $pending = CASE WHEN uid IS NULL THEN 0 ELSE ? END WHERE id = ? AND account_id = ?",
                arrayOf<Any?>(if (on) 1 else 0, note, id, accountId),
            )
        }
    }

    /** Messages in [folder] whose [flag] was changed to [on] here and not yet on the server. */
    @Synchronized
    fun pendingFlagUids(accountId: String, folder: Folder, flag: MailFlag, on: Boolean): List<Long> {
        val out = mutableListOf<Long>()
        val note = if (on) PENDING_ON else PENDING_OFF
        db.rawQuery(
            "SELECT uid FROM messages WHERE account_id = ? AND folder = ? AND uid IS NOT NULL AND ${flagColumns(flag).second} = $note",
            arrayOf(accountId, folder.key),
        ).use { cursor -> while (cursor.moveToNext()) out += cursor.getLong(0) }
        return out
    }

    /** Drops the notes for changes the server has, but keeps one that was reversed meanwhile. */
    @Synchronized
    fun clearPendingFlag(accountId: String, folder: Folder, flag: MailFlag, on: Boolean, uids: List<Long>) {
        val pending = flagColumns(flag).second
        val note = if (on) PENDING_ON else PENDING_OFF
        for (chunk in uids.chunked(500)) {
            db.execSQL(
                "UPDATE messages SET $pending = 0 WHERE account_id = ? AND folder = ? AND $pending = $note AND uid IN (${chunk.joinToString(",")})",
                arrayOf<Any?>(accountId, folder.key),
            )
        }
    }

    /** Folders that hold flag changes the server does not know yet. */
    @Synchronized
    fun foldersWithPendingFlags(accountId: String): List<Folder> =
        folderKeys("SELECT DISTINCT folder FROM messages WHERE account_id = ? AND uid IS NOT NULL AND (seen_pending != 0 OR star_pending != 0)", accountId)

    /** Server folders that hold starred mail on this phone. */
    @Synchronized
    fun starredFolders(accountId: String): List<Folder> =
        folderKeys("SELECT DISTINCT folder FROM messages WHERE account_id = ? AND uid IS NOT NULL AND starred = 1", accountId)

    private fun folderKeys(sql: String, accountId: String): List<Folder> {
        val out = mutableListOf<Folder>()
        db.rawQuery(sql, arrayOf(accountId)).use { cursor ->
            while (cursor.moveToNext()) out += Folder.fromKey(cursor.getString(0))
        }
        return out
    }

    /** Ids of every saved copy of the messages in [ids], found by Message-ID. */
    @Synchronized
    fun copiesOf(accountId: String, ids: Collection<String>): Set<String> {
        val out = ids.toMutableSet()
        for (id in ids) {
            db.rawQuery(
                "SELECT id FROM messages WHERE account_id = ? AND message_id != '' AND message_id = (SELECT message_id FROM messages WHERE id = ?)",
                arrayOf(accountId, id),
            ).use { cursor -> while (cursor.moveToNext()) out += cursor.getString(0) }
        }
        return out
    }

    /** Removes stars the server no longer has from [uids], unless one was just set here. */
    @Synchronized
    fun clearStars(accountId: String, folder: Folder, uids: List<Long>) {
        for (chunk in uids.chunked(500)) {
            db.execSQL(
                "UPDATE messages SET starred = 0 WHERE account_id = ? AND folder = ? AND star_pending = 0 AND uid IN (${chunk.joinToString(",")})",
                arrayOf<Any?>(accountId, folder.key),
            )
        }
    }

    /** Removes the phone's own Sent copies that the server's Sent folder now has. */
    @Synchronized
    fun deleteLocalSentCopies(accountId: String, messageIds: Collection<String>) {
        for (messageId in messageIds) {
            db.delete(
                "messages",
                "account_id = ? AND folder = ? AND uid IS NULL AND lower(message_id) = lower(?)",
                arrayOf(accountId, Folder.Sent.key, messageId),
            )
        }
    }

    private fun Cursor.toSummary(): MessageSummary = MessageSummary(
        id = getString(getColumnIndexOrThrow("id")),
        accountId = getString(getColumnIndexOrThrow("account_id")),
        folder = Folder.fromKey(getString(getColumnIndexOrThrow("folder"))),
        uid = if (isNull(getColumnIndexOrThrow("uid"))) null else getLong(getColumnIndexOrThrow("uid")),
        fromName = getString(getColumnIndexOrThrow("from_name")),
        fromAddress = getString(getColumnIndexOrThrow("from_address")),
        to = getString(getColumnIndexOrThrow("to_addrs")),
        cc = getString(getColumnIndexOrThrow("cc_addrs")),
        subject = getString(getColumnIndexOrThrow("subject")),
        preview = getString(getColumnIndexOrThrow("preview")),
        dateMillis = getLong(getColumnIndexOrThrow("date_millis")),
        read = getInt(getColumnIndexOrThrow("read")) != 0,
        starred = getInt(getColumnIndexOrThrow("starred")) != 0,
        hasBody = getInt(getColumnIndexOrThrow("has_body")) != 0,
        messageId = getString(getColumnIndexOrThrow("message_id")),
        inReplyTo = getString(getColumnIndexOrThrow("in_reply_to")),
        references = getString(getColumnIndexOrThrow("refs")),
        sizeBytes = getLong(getColumnIndexOrThrow("size_bytes")),
        replyTo = getString(getColumnIndexOrThrow("reply_to")),
    )

    // ---- Small key/value store -----------------------------------------------------------

    @Synchronized
    fun meta(key: String): String? {
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    @Synchronized
    fun setMeta(key: String, value: String) {
        db.execSQL("INSERT INTO meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf<Any?>(key, value))
    }

    @Synchronized
    fun removeMeta(key: String) {
        db.delete("meta", "key = ?", arrayOf(key))
    }

    companion object {
        const val LIST_LIMIT = 300

        /** A flag was set or cleared on this phone and the server does not know yet. */
        const val PENDING_ON = 1
        const val PENDING_OFF = 2
        private const val DB_NAME = "kiri.db"

        @Volatile
        private var instance: KiriDatabase? = null

        fun get(context: Context, secrets: SecureStore): KiriDatabase =
            instance ?: synchronized(this) {
                instance ?: KiriDatabase { openConnection(context, secrets) }.also { instance = it }
            }

        private fun openConnection(context: Context, secrets: SecureStore): SQLiteDatabase {
            // SQLCipher's native library must be loaded once per process. Turn its logging off.
            Logger.setTarget(NoopTarget())
            System.loadLibrary("sqlcipher")
            val app = context.applicationContext
            val file = app.getDatabasePath(DB_NAME)
            file.parentFile?.mkdirs()
            val passphrase = secrets.databasePassphrase()
            val hook = object : SQLiteDatabaseHook {
                override fun preKey(connection: SQLiteConnection) = Unit
                override fun postKey(connection: SQLiteConnection) {
                    // Keep keys out of swap where possible, and overwrite deleted rows with zeros.
                    // executeRaw is needed: these PRAGMAs report a result column, which execute() refuses.
                    connection.executeRaw("PRAGMA cipher_memory_security = ON;", emptyArray(), null)
                    connection.executeRaw("PRAGMA secure_delete = ON;", emptyArray(), null)
                }
            }
            val database = try {
                SQLiteDatabase.openOrCreateDatabase(file, passphrase, null, null, hook)
            } finally {
                passphrase.fill(0)
            }
            try {
                if (database.version == 0) {
                    database.beginTransaction()
                    try {
                        createSchema(database)
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                } else {
                    database.beginTransaction()
                    try {
                        if (database.version < 4) {
                            if (database.version < 2) {
                                database.execSQL("ALTER TABLE messages ADD COLUMN remote_images TEXT NOT NULL DEFAULT ''")
                            }
                            // Version 4 keeps the original HTML styles for the WebView. Drop bodies
                            // cleaned by older versions so they load again on demand.
                            database.execSQL(
                                "UPDATE messages SET has_body = 0, has_html = 0, remote_blocked = 0, body_text = '', body_html = '', remote_images = '' WHERE folder = ?",
                                arrayOf(Folder.Inbox.key),
                            )
                            database.version = 4
                        }
                        if (database.version < 5) {
                            // Version 5 stores Bcc for local drafts so editing keeps every recipient.
                            database.execSQL("ALTER TABLE messages ADD COLUMN bcc_addrs TEXT NOT NULL DEFAULT ''")
                            database.version = 5
                        }
                        if (database.version < 6) {
                            // Version 6 links local drafts to their uploaded server Drafts copy.
                            database.execSQL("ALTER TABLE messages ADD COLUMN draft_uid INTEGER")
                            database.execSQL("ALTER TABLE messages ADD COLUMN draft_dirty INTEGER NOT NULL DEFAULT 0")
                            database.execSQL(
                                "UPDATE messages SET draft_dirty = 1 WHERE folder = ? AND uid IS NULL",
                                arrayOf(Folder.Drafts.key),
                            )
                            database.execSQL(
                                "UPDATE messages SET message_id = '<' || id || '@kiri.local>' " +
                                    "WHERE folder = ? AND uid IS NULL AND (message_id IS NULL OR message_id = '')",
                                arrayOf(Folder.Drafts.key),
                            )
                            database.version = 6
                        }
                        if (database.version < 7) {
                            // Version 7 adds Reply-To and remembers read marks the server has not
                            // got yet. It also drops server bodies saved by the older, less strict
                            // HTML cleaner, so they are fetched and cleaned again.
                            database.execSQL("ALTER TABLE messages ADD COLUMN reply_to TEXT NOT NULL DEFAULT ''")
                            database.execSQL("ALTER TABLE messages ADD COLUMN seen_pending INTEGER NOT NULL DEFAULT 0")
                            database.execSQL(
                                "UPDATE messages SET has_body = 0, body_text = '', body_html = '', remote_images = '' WHERE uid IS NOT NULL",
                            )
                            database.version = 7
                        }
                        if (database.version < 8) {
                            // Version 8 remembers star changes and lists attachments. Saved server
                            // mail is fetched again, because its attachments were left out before.
                            database.execSQL("ALTER TABLE messages ADD COLUMN star_pending INTEGER NOT NULL DEFAULT 0")
                            database.execSQL("ALTER TABLE messages ADD COLUMN attachments TEXT NOT NULL DEFAULT ''")
                            database.execSQL("UPDATE messages SET has_body = 0, body_text = '', body_html = '', remote_images = '' WHERE uid IS NOT NULL")
                            database.version = 8
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            } catch (error: Throwable) {
                runCatching { database.close() }
                throw error
            }
            return database
        }
    }
}
