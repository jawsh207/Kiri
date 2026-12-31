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
import app.kiri.email.mail.Attachment
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.RemoteImages
import java.io.Closeable
import java.util.UUID

/** One inbox header ready to be saved. Existing body columns stay as they are on conflict. */
data class IncomingHeader(
    val id: String,
    val accountId: String,
    val folder: Folder,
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
    /** True for a draft just as Kiri uploaded it. */
    val ownCopy: Boolean = false,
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
    /** Kept to make the copy for the server again. */
    val bcc: String = "",
    val inReplyTo: String = "",
    val references: String = "",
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
    "id, to_addrs, cc_addrs, bcc_addrs, subject, body_text, in_reply_to, refs, message_id, date_millis, draft_uid, draft_dirty, files_from, quote_text"

/** Splits a search into up to eight folded words. */
internal fun searchWords(query: String): List<String> =
    query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(8)

/** True if every folded word is in at least one field, ignoring case for all scripts. */
internal fun matchesSearchWords(words: List<String>, fields: List<String>): Boolean {
    if (words.isEmpty()) return true
    val folded = fields.map { it.lowercase() }
    return words.all { word -> folded.any { it.contains(word) } }
}

/** Goes up when the tables change. A change also has to say what happens to a file of the version before. */
private const val SCHEMA_VERSION = 12

/** The version of Kiri 0.1.0, the oldest that can be on a phone. */
private const val OLDEST_VERSION = 8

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
            created_at INTEGER NOT NULL,
            login TEXT NOT NULL DEFAULT ''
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
            attachments TEXT NOT NULL DEFAULT '',
            files_from TEXT NOT NULL DEFAULT '',
            quote_text TEXT NOT NULL DEFAULT ''
        )
        """.trimIndent(),
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_list ON messages(account_id, folder, date_millis)")
    db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_uid ON messages(account_id, folder, uid) WHERE uid IS NOT NULL")
    db.execSQL(MESSAGE_ID_INDEX)
    db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    createFileTables(db)
    db.version = SCHEMA_VERSION
}

/**
 * Files added to messages written here. The bytes are in pieces, as one row can only hold so much.
 * They go with their message, however that is removed.
 */
private fun createFileTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS files (id TEXT PRIMARY KEY NOT NULL, message_id TEXT NOT NULL, " +
            "position INTEGER NOT NULL, name TEXT NOT NULL, type TEXT NOT NULL, size_bytes INTEGER NOT NULL)",
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_message ON files(message_id, position)")
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS file_parts (file_id TEXT NOT NULL, part INTEGER NOT NULL, data BLOB NOT NULL, PRIMARY KEY (file_id, part))",
    )
    db.execSQL(
        "CREATE TRIGGER IF NOT EXISTS files_gone AFTER DELETE ON files BEGIN DELETE FROM file_parts WHERE file_id = OLD.id; END",
    )
    db.execSQL(
        "CREATE TRIGGER IF NOT EXISTS message_gone AFTER DELETE ON messages WHEN OLD.uid IS NULL " +
            "BEGIN DELETE FROM files WHERE message_id = OLD.id; END",
    )
}

private const val MESSAGE_ID_INDEX = "CREATE INDEX IF NOT EXISTS idx_messages_message_id ON messages(account_id, message_id COLLATE NOCASE)"

/**
 * Brings a database from an earlier release up to date, one version at a time and all in one
 * transaction, so a stop halfway leaves the old one. Add a step here for every new version; never
 * change an old step.
 */
private fun upgradeSchema(db: SQLiteDatabase, from: Int) {
    if (from < 9) {
        db.execSQL("ALTER TABLE accounts ADD COLUMN login TEXT NOT NULL DEFAULT ''")
        db.execSQL(MESSAGE_ID_INDEX)
    }
    if (from < 10) createFileTables(db)
    if (from < 11) db.execSQL("ALTER TABLE messages ADD COLUMN files_from TEXT NOT NULL DEFAULT ''")
    if (from < 12) {
        db.execSQL("ALTER TABLE messages ADD COLUMN quote_text TEXT NOT NULL DEFAULT ''")
        // Pictures shown in the text are now listed as well. Such mail is read once more for that.
        db.execSQL("UPDATE messages SET has_body = 0 WHERE uid IS NOT NULL AND body_html LIKE '%src=\"data:image/%'")
    }
    db.version = SCHEMA_VERSION
}

/**
 * The encrypted local store. SQLCipher encrypts the whole file with a random key that is
 * wrapped by Android Keystore (see [SecureStore]). All statements use bound arguments.
 * Data is read with small plain queries; the largest listing is capped at [LIST_LIMIT].
 */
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

    /** Runs [block] as one write, which is much quicker than many and leaves nothing half done. */
    @Synchronized
    fun <T> batch(block: () -> T): T {
        val open = db
        open.beginTransaction()
        try {
            val result = block()
            open.setTransactionSuccessful()
            return result
        } finally {
            open.endTransaction()
        }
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
            put("login", account.login)
        }
        db.insertOrThrow("accounts", null, values)
    }

    @Synchronized
    fun updateSentFolder(accountId: String, sentFolder: String) {
        val values = ContentValues().apply { put("sent_folder", sentFolder) }
        db.update("accounts", values, "id = ?", arrayOf(accountId))
    }

    /** Saves the user's own name for an account. An empty [label] removes it. */
    @Synchronized
    fun setLabel(accountId: String, label: String) {
        // The account may just have been removed. Its name must not stay behind.
        if (label.isEmpty() || account(accountId) == null) removeMeta("label_$accountId") else setMeta("label_$accountId", label)
    }

    @Synchronized
    fun accounts(): List<Account> {
        val out = mutableListOf<Account>()
        db.rawQuery("$ACCOUNT_SELECT ORDER BY created_at ASC", null).use { cursor ->
            while (cursor.moveToNext()) out += cursor.toAccount()
        }
        return out
    }

    @Synchronized
    fun account(id: String): Account? {
        db.rawQuery("$ACCOUNT_SELECT WHERE id = ?", arrayOf(id)).use { cursor ->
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
                "key = ? OR key = ? OR key = ? OR key = ? OR key LIKE ? OR key LIKE ? OR key LIKE ? OR key LIKE ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ? OR key = ? OR key LIKE ? OR key = ?",
                arrayOf("label_$accountId", "baseline_$accountId", "highest_uid_$accountId", "seen_uid_$accountId", "depth_${accountId}_%", "older_${accountId}_%", "uidvalidity_${accountId}_%", "folder_${accountId}_%", "folders_$accountId", "draft_deletes_$accountId", "outbox_failed_$accountId", "unread_$accountId", "pinned_$accountId", "delimiter_$accountId", "smtp_size_$accountId", "draft_waits_$accountId", "modseq_${accountId}_%", "sent_waits_$accountId"),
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
        label = getString(getColumnIndexOrThrow("label")),
        login = getString(getColumnIndexOrThrow("login")),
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

    /** Mail in [folder] whose body is not stored yet, newest first: UID and size. */
    @Synchronized
    fun withoutBody(accountId: String, folder: Folder): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        db.rawQuery(
            "SELECT uid, size_bytes FROM messages WHERE account_id = ? AND folder = ? AND uid IS NOT NULL AND has_body = 0 ORDER BY date_millis DESC",
            arrayOf(accountId, folder.key),
        ).use { cursor -> while (cursor.moveToNext()) out += cursor.getLong(0) to cursor.getLong(1) }
        return out
    }

    /** How many unread messages in [folder] have a UID above [uid]. */
    @Synchronized
    fun unreadAbove(accountId: String, folder: Folder, uid: Long): Int {
        db.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE account_id = ? AND folder = ? AND read = 0 AND uid > CAST(? AS INTEGER)",
            arrayOf(accountId, folder.key, uid.toString()),
        ).use { cursor -> return if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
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
     * Removes the server mail of all folders that are not in [listed], with the notes about them. A folder
     * that was deleted or renamed on another device would otherwise stay in Starred for good.
     */
    fun forgetOtherFolders(accountId: String, listed: Set<String>) = batch {
        val stored = mutableListOf<String>()
        db.rawQuery("SELECT DISTINCT folder FROM messages WHERE account_id = ?", arrayOf(accountId)).use { cursor ->
            while (cursor.moveToNext()) stored += cursor.getString(0)
        }
        for (key in stored.filter { it !in listed }) {
            clearFolder(accountId, Folder.fromKey(key))
            for (note in listOf("uidvalidity", "modseq", "depth", "older")) removeMeta("${note}_${accountId}_$key")
        }
    }

    /**
     * Turns a sent Outbox message into its Sent copy in one step. Does nothing when the message is already
     * gone, so finishing the same send twice cannot make a second copy.
     */
    @Synchronized
    fun finishSend(sent: LocalSent, draftId: String) {
        db.beginTransaction()
        try {
            if (localDraft(sent.accountId, draftId, Folder.Outbox) != null) {
                val sentId = UUID.randomUUID().toString()
                val files = Attachments.encode(draftFiles(draftId).map { it.info })
                // The files go with the message, before removing the old row would take them along.
                db.execSQL("UPDATE files SET message_id = ? WHERE message_id = ?", arrayOf<Any?>(sentId, draftId))
                db.delete("messages", "account_id = ? AND id = ?", arrayOf(sent.accountId, draftId))
                insertSent(sent, sentId, files)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun insertSent(sent: LocalSent, id: String, files: String) {
        val values = ContentValues().apply {
            put("id", id)
            put("attachments", files)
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
            put("bcc_addrs", sent.bcc)
            put("in_reply_to", sent.inReplyTo)
            put("refs", sent.references)
            // Until the server has its copy. See [unstoredSent].
            put("draft_dirty", 1)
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
    fun saveDraft(accountId: String, draftId: String, fromName: String, fromAddress: String, seed: ComposeSeed, dateMillis: Long) {
        val folderKey = Folder.Drafts.key
        val subject = seed.subject.replace('\n', ' ').replace('\r', ' ').trim()
        val preview = seed.text.take(5_000).replace(Regex("\\s+"), " ").trim().take(160)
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
            put("body_text", seed.body)
            put("quote_text", seed.quote)
            put("body_html", "")
            put("remote_images", "")
        }
        db.beginTransaction()
        try {
            // Signing out can finish first. Its mail must not come back.
            checkNotNull(account(accountId)) { "Account removed" }
            // A message that changes its sender gets a new id, and its files follow it.
            for (file in seed.files) db.execSQL("UPDATE files SET message_id = ? WHERE id = ?", arrayOf<Any?>(draftId, file.id))
            val files = draftFiles(draftId).map { it.info }
            values.put("attachments", Attachments.encode(files))
            values.put("size_bytes", seed.text.toByteArray(Charsets.UTF_8).size + files.sumOf { it.sizeBytes })
            // [addForwarded] clears this. A save that was under way then must not bring it back, or the
            // files would be added twice.
            if (seed.filesOf == null) values.put("files_from", "")
            val updated = db.update(
                "messages",
                values,
                "id = ? AND account_id = ? AND folder = ? AND uid IS NULL",
                arrayOf(draftId, accountId, folderKey),
            )
            if (updated == 0) {
                values.put("id", draftId)
                values.putNull("draft_uid")
                values.put("files_from", seed.filesOf.orEmpty())
                db.insertOrThrow("messages", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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
                        files = draftFiles(id),
                        filesOf = cursor.getString(12).ifEmpty { null },
                        quote = cursor.getString(13),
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

    /** Sent mail whose copy is not in the server's Sent folder yet. */
    @Synchronized
    fun unstoredSent(accountId: String): List<LocalDraftRecord> = readLocalDrafts(
        "SELECT $DRAFT_COLUMNS FROM messages WHERE account_id = ? AND folder = ? AND uid IS NULL AND draft_dirty = 1 ORDER BY date_millis ASC",
        arrayOf(accountId, Folder.Sent.key),
    )

    @Synchronized
    fun setSentStored(accountId: String, id: String) {
        db.execSQL("UPDATE messages SET draft_dirty = 0 WHERE account_id = ? AND id = ? AND folder = ?", arrayOf<Any?>(accountId, id, Folder.Sent.key))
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

    /**
     * UIDs of the listed server drafts with [messageId]. Kiri's own copies are never listed, so these
     * were written by another mail app, and are not Kiri's to replace.
     */
    @Synchronized
    fun listedDraftUids(accountId: String, messageId: String): Set<Long> {
        val out = mutableSetOf<Long>()
        db.rawQuery(
            "SELECT uid FROM messages WHERE account_id = ? AND folder = ? AND uid IS NOT NULL AND message_id = ? COLLATE NOCASE",
            arrayOf(accountId, Folder.Drafts.key, messageId),
        ).use { cursor -> while (cursor.moveToNext()) out += cursor.getLong(0) }
        return out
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
            "SELECT to_addrs, cc_addrs, bcc_addrs, subject, body_text, in_reply_to, refs, files_from, quote_text FROM messages WHERE id = ? AND folder = ? AND uid IS NULL",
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
                files = draftFiles(id),
                filesOf = cursor.getString(7).ifEmpty { null },
                quote = cursor.getString(8),
            )
        }
    }

    // ---- Files of messages written here --------------------------------------------------

    /** The files of a message written here, in the order they were added. */
    @Synchronized
    fun draftFiles(messageId: String): List<DraftFile> {
        val out = mutableListOf<DraftFile>()
        db.rawQuery("SELECT id, name, type, size_bytes FROM files WHERE message_id = ? ORDER BY position ASC", arrayOf(messageId)).use { cursor ->
            while (cursor.moveToNext()) out += DraftFile(cursor.getString(0), Attachment(cursor.getString(1), cursor.getString(2), cursor.getLong(3)))
        }
        return out
    }

    /** Stores a file for [messageId], after the ones it has. The message itself may be saved later. */
    fun addFile(messageId: String, info: Attachment, bytes: ByteArray): DraftFile {
        val file = storeParts(info, bytes)
        batch { insertFile(messageId, file) }
        return file
    }

    /**
     * Stores the bytes of a file in several short steps, so that a draft can be saved in between. The file
     * counts only once [insertFile] has noted it. [deleteStrayFiles] removes what is left when that never happens.
     */
    private fun storeParts(info: Attachment, bytes: ByteArray): DraftFile {
        val file = DraftFile(UUID.randomUUID().toString(), info.copy(sizeBytes = bytes.size.toLong(), inText = false))
        val starts = (bytes.indices step Attachments.PIECE_BYTES).withIndex()
        for (step in starts.chunked(PARTS_PER_STEP)) batch {
            for ((part, start) in step) {
                db.execSQL(
                    "INSERT INTO file_parts (file_id, part, data) VALUES (?, ?, ?)",
                    arrayOf<Any?>(file.id, part, bytes.copyOfRange(start, minOf(start + Attachments.PIECE_BYTES, bytes.size))),
                )
            }
        }
        return file
    }

    /** Notes a file whose bytes are stored. Only inside [batch]. */
    private fun insertFile(messageId: String, file: DraftFile) {
        val pieces = (file.info.sizeBytes + Attachments.PIECE_BYTES - 1) / Attachments.PIECE_BYTES
        db.rawQuery("SELECT COUNT(*) FROM file_parts WHERE file_id = ?", arrayOf(file.id)).use { cursor ->
            check(cursor.moveToFirst() && cursor.getLong(0) == pieces) { "File not stored whole" }
        }
        db.execSQL(
            "INSERT INTO files (id, message_id, position, name, type, size_bytes) " +
                "VALUES (?, ?, (SELECT COALESCE(MAX(position), 0) + 1 FROM files WHERE message_id = ?), ?, ?, ?)",
            arrayOf<Any?>(file.id, messageId, messageId, file.info.name, file.info.type, file.info.sizeBytes),
        )
    }

    /** Adds the files of a forwarded message to [draftId] and notes that none are missing any more. */
    fun addForwarded(draftId: String, files: List<Pair<Attachment, ByteArray>>): List<DraftFile> {
        val stored = files.map { (info, bytes) -> storeParts(info, bytes) }
        batch {
            db.execSQL("UPDATE messages SET files_from = '' WHERE id = ? AND uid IS NULL", arrayOf<Any?>(draftId))
            for (file in stored) insertFile(draftId, file)
        }
        return stored
    }

    @Synchronized
    fun deleteFile(id: String) {
        db.delete("files", "id = ?", arrayOf(id))
    }

    /** One piece of a file, or null after the last. */
    @Synchronized
    fun filePart(id: String, part: Int): ByteArray? {
        db.rawQuery("SELECT data FROM file_parts WHERE file_id = ? AND part = CAST(? AS INTEGER)", arrayOf(id, part.toString())).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getBlob(0) else null
        }
    }

    /** A received message with this Message-ID, best one that has its text. For one that was moved. */
    @Synchronized
    fun findMessage(accountId: String, messageId: String): String? {
        db.rawQuery(
            "SELECT id FROM messages WHERE account_id = ? AND message_id = ? COLLATE NOCASE AND uid IS NOT NULL AND folder != ? " +
                "ORDER BY has_body DESC LIMIT 1",
            arrayOf(accountId, messageId, Folder.Drafts.key),
        ).use { cursor -> return if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    /** Removes files whose message was never saved, because Kiri was closed at that moment. */
    @Synchronized
    fun deleteStrayFiles() {
        db.execSQL("DELETE FROM files WHERE message_id NOT IN (SELECT id FROM messages WHERE uid IS NULL)")
        db.execSQL("DELETE FROM file_parts WHERE file_id NOT IN (SELECT id FROM files)")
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

    /**
     * Only columns that stand before the text in a row. To read one after it, SQLite goes through the
     * whole text, which made a list read and decrypt every stored message.
     */
    private val summaryColumns =
        "id, account_id, folder, uid, from_name, from_address, to_addrs, cc_addrs, subject, preview, date_millis, read, starred, has_body, message_id, refs, size_bytes"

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
        db.rawQuery("SELECT $summaryColumns, reply_to FROM messages WHERE id = ?", arrayOf(id)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toSummary() else null
        }
    }

    @Synchronized
    fun fullMessage(id: String): FullMessage? {
        db.rawQuery("SELECT $summaryColumns, reply_to, body_text, quote_text, body_html, remote_images, attachments FROM messages WHERE id = ?", arrayOf(id)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val summary = cursor.toSummary()
            return FullMessage(
                summary = summary,
                bodyText = cursor.getString(cursor.getColumnIndexOrThrow("body_text")) + cursor.getString(cursor.getColumnIndexOrThrow("quote_text")),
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
        batch {
            for (id in ids) {
                db.execSQL(
                    "UPDATE messages SET $column = ?, $pending = CASE WHEN uid IS NULL THEN 0 ELSE ? END WHERE id = ? AND account_id = ?",
                    arrayOf<Any?>(if (on) 1 else 0, note, id, accountId),
                )
            }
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
                "SELECT id FROM messages WHERE account_id = ? AND message_id != '' AND message_id = (SELECT message_id FROM messages WHERE id = ?) COLLATE NOCASE",
                arrayOf(accountId, id),
            ).use { cursor -> while (cursor.moveToNext()) out += cursor.getString(0) }
        }
        return out
    }

    /** Takes over a flag from the server for [uids], unless it was just changed here. */
    @Synchronized
    fun applyServerFlag(accountId: String, folder: Folder, flag: MailFlag, on: Boolean, uids: Collection<Long>) {
        val (column, pending) = flagColumns(flag)
        val value = if (on) 1 else 0
        for (chunk in uids.chunked(500)) {
            db.execSQL(
                "UPDATE messages SET $column = $value WHERE account_id = ? AND folder = ? AND $column != $value " +
                    "AND $pending = 0 AND uid IN (${chunk.joinToString(",")})",
                arrayOf<Any?>(accountId, folder.key),
            )
        }
    }

    /** Removes the phone's own Sent copies that the server's Sent folder now has. */
    @Synchronized
    fun deleteLocalSentCopies(accountId: String) {
        db.execSQL(
            "DELETE FROM messages WHERE account_id = ? AND folder = ? AND uid IS NULL AND message_id != '' AND EXISTS (" +
                "SELECT 1 FROM messages AS server WHERE server.account_id = messages.account_id AND server.folder = messages.folder " +
                "AND server.uid IS NOT NULL AND server.message_id = messages.message_id COLLATE NOCASE)",
            arrayOf<Any?>(accountId, Folder.Sent.key),
        )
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
        references = getString(getColumnIndexOrThrow("refs")),
        sizeBytes = getLong(getColumnIndexOrThrow("size_bytes")),
        replyTo = getColumnIndex("reply_to").let { if (it < 0) "" else getString(it) },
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
        /** Above the most mail a folder keeps here, with room for older starred mail. */
        const val LIST_LIMIT = 2_500

        /** How many pieces of a file are stored in one step, about 1 MB. */
        private const val PARTS_PER_STEP = 4

        /** Every column of an account, with the user's own name for it from the meta table. */
        private const val ACCOUNT_SELECT =
            "SELECT id, email, display_name, imap_host, imap_port, imap_tls, smtp_host, smtp_port, smtp_tls, sent_folder, created_at, login, " +
                "COALESCE((SELECT value FROM meta WHERE meta.key = 'label_' || accounts.id), '') AS label FROM accounts"

        /** A flag was set or cleared on this phone and the server does not know yet. */
        const val PENDING_ON = 1
        const val PENDING_OFF = 2
        /** Made by Kiri 0.1.0, which let SQLCipher derive the key from the passphrase. */
        private const val OLD_DB_NAME = "kiri.db"
        private const val DB_NAME = "kiri-raw.db"

        /**
         * [key] in SQLCipher's raw form. The key is 32 random bytes already. Deriving another one from
         * it, as for a password that people choose, adds no safety and makes every unlock slow.
         */
        internal fun rawKey(key: ByteArray): ByteArray {
            val hex = "0123456789abcdef"
            val out = ByteArray(key.size * 2 + 3)
            out[0] = 'x'.code.toByte()
            out[1] = '\''.code.toByte()
            for ((index, byte) in key.withIndex()) {
                out[2 + index * 2] = hex[(byte.toInt() shr 4) and 0xF].code.toByte()
                out[3 + index * 2] = hex[byte.toInt() and 0xF].code.toByte()
            }
            out[out.lastIndex] = '\''.code.toByte()
            return out
        }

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
            // A database keeps the kind of key it was made with.
            val old = app.getDatabasePath(OLD_DB_NAME).takeIf { it.exists() }
            val file = old ?: app.getDatabasePath(DB_NAME)
            file.parentFile?.mkdirs()
            val secret = secrets.databasePassphrase()
            val passphrase = if (old != null) secret.copyOf() else rawKey(secret)
            secret.fill(0)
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
                    val from = database.version
                    // Stops with the storage error screen instead of failing later in odd ways.
                    check(from in OLDEST_VERSION..SCHEMA_VERSION) { "Unknown database version" }
                    if (from < SCHEMA_VERSION) {
                        database.beginTransaction()
                        try {
                            upgradeSchema(database, from)
                            database.setTransactionSuccessful()
                        } finally {
                            database.endTransaction()
                        }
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
