package app.kiri.email.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.kiri.email.mail.Attachment
import app.kiri.email.mail.Attachments
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The database with the real SQLCipher and Android Keystore, which the unit tests cannot use. */
@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val secrets = SecureStore(context)
    private val db get() = KiriDatabase.get(context, secrets)

    @Before
    @After
    fun clean() {
        db.close()
        for (name in listOf("kiri.db", "kiri-raw.db")) context.deleteDatabase(name)
    }

    private val account = Account(
        "a", "me@example.com", "Me", "imap.example.com", 993, TlsMode.Implicit, "smtp.example.com", 465, TlsMode.Implicit, "Sent", 1,
    )

    @Test
    fun aDatabaseFromTheFirstReleaseIsBroughtUpToDate() {
        val file = context.getDatabasePath("kiri.db")
        file.parentFile?.mkdirs()
        System.loadLibrary("sqlcipher")
        // As Kiri 0.1.0 made it.
        val old = SQLiteDatabase.openOrCreateDatabase(file, secrets.databasePassphrase(), null, null, null)
        old.execSQL(
            "CREATE TABLE accounts (id TEXT PRIMARY KEY NOT NULL, email TEXT NOT NULL, display_name TEXT NOT NULL, imap_host TEXT NOT NULL, " +
                "imap_port INTEGER NOT NULL, imap_tls TEXT NOT NULL, smtp_host TEXT NOT NULL, smtp_port INTEGER NOT NULL, smtp_tls TEXT NOT NULL, " +
                "sent_folder TEXT NOT NULL, created_at INTEGER NOT NULL)",
        )
        old.execSQL(
            "CREATE TABLE messages (id TEXT PRIMARY KEY NOT NULL, account_id TEXT NOT NULL, folder TEXT NOT NULL, uid INTEGER, draft_uid INTEGER, " +
                "draft_dirty INTEGER NOT NULL DEFAULT 0, from_name TEXT NOT NULL, from_address TEXT NOT NULL, to_addrs TEXT NOT NULL, " +
                "cc_addrs TEXT NOT NULL, bcc_addrs TEXT NOT NULL DEFAULT '', subject TEXT NOT NULL, preview TEXT NOT NULL, date_millis INTEGER NOT NULL, " +
                "read INTEGER NOT NULL, starred INTEGER NOT NULL, has_body INTEGER NOT NULL, has_html INTEGER NOT NULL, remote_blocked INTEGER NOT NULL, " +
                "message_id TEXT NOT NULL, in_reply_to TEXT NOT NULL, refs TEXT NOT NULL, size_bytes INTEGER NOT NULL, body_text TEXT NOT NULL, " +
                "body_html TEXT NOT NULL, remote_images TEXT NOT NULL DEFAULT '', reply_to TEXT NOT NULL DEFAULT '', seen_pending INTEGER NOT NULL DEFAULT 0, " +
                "star_pending INTEGER NOT NULL DEFAULT 0, attachments TEXT NOT NULL DEFAULT '')",
        )
        old.execSQL("CREATE INDEX idx_messages_list ON messages(account_id, folder, date_millis)")
        old.execSQL("CREATE UNIQUE INDEX idx_messages_uid ON messages(account_id, folder, uid) WHERE uid IS NOT NULL")
        old.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
        old.version = 8
        old.execSQL("INSERT INTO accounts VALUES ('a', 'me@example.com', 'Me', 'imap.example.com', 993, 'Implicit', 'smtp.example.com', 465, 'Implicit', 'Sent', 1)")
        old.execSQL(
            "INSERT INTO messages (id, account_id, folder, uid, from_name, from_address, to_addrs, cc_addrs, subject, preview, date_millis, read, starred, " +
                "has_body, has_html, remote_blocked, message_id, in_reply_to, refs, size_bytes, body_text, body_html, reply_to) VALUES " +
                "('a:INBOX:7', 'a', 'Inbox', 7, 'Ann', 'ann@example.com', 'me@example.com', '', 'Hello', 'Hi', 5, 0, 1, 1, 0, 0, '<m@x>', '', '', 9, 'Hi there', '', 'list@example.com')",
        )
        old.execSQL("INSERT INTO messages SELECT 'a:INBOX:8', account_id, folder, 8, draft_uid, draft_dirty, from_name, from_address, to_addrs, cc_addrs, bcc_addrs, " +
            "'Picture', preview, date_millis, read, 0, has_body, has_html, remote_blocked, '<n@x>', in_reply_to, refs, size_bytes, body_text, " +
            "'<img src=\"data:image/png;base64,AA\">', remote_images, reply_to, seen_pending, star_pending, attachments FROM messages")
        old.close()

        assertEquals(account, db.accounts().single())
        val message = db.fullMessage("a:INBOX:7")!!
        assertEquals("Hi there", message.bodyText)
        assertEquals("list@example.com", message.summary.replyTo)
        // Its picture is not in the list of files yet, so it is read once more.
        assertFalse(db.summary("a:INBOX:8")!!.hasBody)
        assertTrue(db.summary("a:INBOX:7")!!.hasBody)
        assertEquals(listOf("Hello"), db.messages("a", Folder.Starred, "").map { it.subject })
        draftWithFile()
        // It opens again with the same key, as after an unlock.
        db.close()
        assertEquals("Hi there", db.fullMessage("a:INBOX:7")!!.bodyText)
        assertFalse(context.getDatabasePath("kiri-raw.db").exists())
    }

    @Test
    fun aNewDatabaseIsEncryptedAndHoldsBigMail() {
        db.insertAccount(account)
        draftWithFile()
        db.upsertHeaders(listOf(IncomingHeader("b", "a", Folder.Inbox, 1, "Ann", "ann@example.com", "", "", "Big", 1, false, false, "<b@x>", "", "", 9)))
        // About as much as the limits for text, HTML and pictures allow.
        val text = "\u00e9".repeat(1_000_000)
        val html = "x".repeat(5_000_000)
        db.updateBody("b", "p", text, html, "", "")
        db.close()
        val message = db.fullMessage("b")!!
        assertEquals(text.length, message.bodyText.length)
        assertEquals(html.length, message.bodyHtml.length)
        assertEquals(1, db.messages("a", Folder.Inbox, "big").size)
        db.close()
        val start = context.getDatabasePath("kiri-raw.db").inputStream().use { it.readNBytes(16) }
        assertFalse(String(start, Charsets.ISO_8859_1).startsWith("SQLite format"))
    }

    private fun draftWithFile() {
        val bytes = ByteArray(Attachments.PIECE_BYTES * 3 + 5) { (it * 31).toByte() }
        val file = db.addFile("d", Attachment("a.bin", "application/octet-stream", 0), bytes)
        db.saveDraft("a", "d", "Me", "me@example.com", ComposeSeed(to = "bob@example.com", body = "x", quote = "y", files = listOf(file)), 9)
        assertEquals("xy", db.localDraft("a", "d")!!.seed.text)
        assertEquals("xy", db.fullMessage("d")!!.bodyText)
        assertEquals(listOf(file), db.localDraft("a", "d")!!.seed.files)
        val back = generateSequence(0) { it + 1 }.map { db.filePart(file.id, it) }.takeWhile { it != null }.fold(ByteArray(0)) { all, part -> all + part!! }
        assertArrayEquals(bytes, back)
        assertTrue(db.moveLocalDraft("a", "d", Folder.Drafts, Folder.Outbox, 10))
        db.deleteMessages("a", listOf("d"))
        assertEquals(null, db.filePart(file.id, 0))
    }
}
