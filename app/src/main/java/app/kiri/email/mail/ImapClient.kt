package app.kiri.email.mail

import app.kiri.email.data.Account
import app.kiri.email.data.TlsMode
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.Socket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One message header from a UID FETCH. */
data class FetchedHeader(
    val uid: Long,
    val flags: Set<String>,
    val sizeBytes: Long,
    val internalDate: String?,
    val headerBytes: ByteArray,
)

/** One raw message body from a UID FETCH. */
data class FetchedBody(val uid: Long, val bytes: ByteArray)

/** The message flags Kiri changes, with their IMAP names. */
enum class MailFlag(val wire: String) {
    Read("\\Seen"),
    Starred("\\Flagged"),
}

/** How many whole messages [ImapClient.fetchBodies] asks for with one command. */
const val BODIES_PER_COMMAND = 5

/**
 * The selected mailbox's state. [highestModSeq] is the number of its newest change, or null when the
 * server does not count changes.
 */
data class SelectInfo(val exists: Int, val uidValidity: Long, val highestModSeq: Long? = null)

/**
 * A small IMAP4rev1 client for one account, written for Kiri. It only opens TLS
 * connections (implicit TLS or STARTTLS), logs in with the account's app password, and
 * implements just what the inbox, reading and Sent copy need. Every line and literal has a
 * size limit. Commands are sent one at a time and each response must end with its tag.
 */
class ImapClient(
    private val account: Account,
    private val password: String,
    private val sockets: TlsSockets = SecureSocket,
) : Closeable {
    private var socket: Socket? = null

    /** The TCP connection under [socket], which another thread can close at any moment. */
    @Volatile
    private var tcp: Socket? = null

    @Volatile
    private var aborted = false
    private lateinit var input: BufferedInputStream
    private lateinit var output: OutputStream
    private var nextTag = 1
    private var authenticated = false
    private val capabilities = mutableSetOf<String>()

    fun connect() {
        networkCall {
            val target = when (account.imapTls) {
                TlsMode.Implicit -> sockets.connectTls(account.imapHost, account.imapPort, ::track)
                TlsMode.StartTls -> sockets.openTcp(account.imapHost, account.imapPort, ::track)
            }
            attach(target)
            val greeting = readLogicalLine().text
            when {
                greeting.startsWith("* PREAUTH", ignoreCase = true) -> authenticated = true
                greeting.startsWith("* OK", ignoreCase = true) -> authenticated = false
                else -> throw MailException(MailErrorKind.Protocol)
            }
            capability()
            if (account.imapTls == TlsMode.StartTls) {
                command("STARTTLS")
                val upgraded = sockets.upgrade(target, account.imapHost, account.imapPort)
                attach(upgraded)
                capabilities.clear()
                capability()
            }
            if (!authenticated) {
                command("LOGIN ${ImapWire.quote(account.signInName)} ${ImapWire.quote(password)}", noIsAuth = true)
                authenticated = true
                capability()
            }
        }
    }

    /** Asks the server for nothing, to find out whether a connection that was idle still works. */
    fun check() {
        networkCall { command("NOOP") }
    }

    /**
     * Closes the connection from another thread. A read that waits for the server then fails at once,
     * because nothing else can stop it.
     */
    fun abort() {
        aborted = true
        runCatching { tcp?.close() }
    }

    private fun track(target: Socket) {
        tcp = target
        if (aborted) runCatching { target.close() }
    }

    /** All mailboxes from LIST, including folders made by the user. */
    fun listMailboxes(): List<MailboxInfo> {
        val lines = listResponse().untagged.map { line ->
            // A mailbox name can come as a literal. readLogicalLine removed the {n} marker, so
            // put the name back as a quoted string for parseMailboxes.
            val literal = line.literals.firstOrNull()
            if (literal != null) {
                line.text.trimEnd() + " " + ImapWire.quote(String(literal, Charsets.UTF_8))
            } else {
                line.text
            }
        }
        return ImapWire.parseMailboxes(lines)
    }

    /**
     * Asks for special-use flags by name when the server supports it, because such a server may
     * leave them out of a plain LIST. Without them, Sent and Trash can go unrecognised.
     */
    private fun listResponse(): ImapResponse {
        if ("SPECIAL-USE" in capabilities && "LIST-EXTENDED" in capabilities) {
            try {
                return command("LIST \"\" \"*\" RETURN (SPECIAL-USE)")
            } catch (error: MailException) {
                // Refused: fall back to a plain LIST. A broken connection is a real failure.
                if (error.kind != MailErrorKind.Protocol) throw error
            }
        }
        return command("LIST \"\" \"*\"")
    }

    fun select(folder: String): SelectInfo =
        selectOrNull(folder) ?: throw MailException(MailErrorKind.Protocol)

    /** Selects [folder], or returns null when the server says the mailbox does not exist. */
    fun selectOrNull(folder: String): SelectInfo? {
        val tag = newTag()
        write("$tag SELECT ${ImapWire.quote(folder)}\r\n")
        val response = readResponse(tag)
        return when (response.status.uppercase()) {
            "OK" -> {
                val lines = response.untagged.map { it.text }
                SelectInfo(
                    exists = ImapWire.parseExists(lines) ?: 0,
                    uidValidity = ImapWire.parseUidValidity(lines) ?: 0L,
                    highestModSeq = if ("CONDSTORE" in capabilities) ImapWire.parseHighestModSeq(lines) else null,
                )
            }
            "NO" -> null
            else -> throw MailException(MailErrorKind.Protocol)
        }
    }

    /**
     * The newest [count] UIDs in the selected mailbox, in ascending order. [exists] is the
     * message count from SELECT. Asking by sequence number keeps the reply small, however many
     * messages the mailbox holds.
     */
    fun newestUids(exists: Int, count: Int): List<Long> {
        if (exists <= 0 || count <= 0) return emptyList()
        val first = maxOf(1, exists - count + 1)
        return command("FETCH $first:* (UID)").untagged
            .filter { it.text.contains("FETCH", ignoreCase = true) }
            .mapNotNull { ImapWire.parseFetchMeta(it.text)?.uid }
            .distinct().sorted().takeLast(count)
    }

    /** Which of [uids] are still in the selected mailbox. */
    fun existingUids(uids: Collection<Long>): Set<Long> {
        val out = HashSet<Long>()
        for (chunk in uids.chunked(500)) {
            val response = command("UID SEARCH UID ${chunk.joinToString(",")}")
            out += ImapWire.parseSearch(response.untagged.map { it.text })
        }
        out.retainAll(uids.toSet())
        return out
    }

    /** UIDs in the selected mailbox whose [field] header contains [value]. */
    fun searchHeader(field: String, value: String): List<Long> {
        val safeField = field.filter { it.isLetterOrDigit() || it == '-' }.take(40)
        if (safeField.isEmpty()) return emptyList()
        val response = command("UID SEARCH HEADER $safeField ${ImapWire.quote(value)}")
        return ImapWire.parseSearch(response.untagged.map { it.text })
    }

    /** Fetches selected headers, flags, size and server date for [uids]. Never marks as read. */
    fun fetchHeaders(uids: List<Long>): List<FetchedHeader> {
        if (uids.isEmpty()) return emptyList()
        val fields = "FROM TO CC REPLY-TO SUBJECT DATE MESSAGE-ID IN-REPLY-TO REFERENCES ${OutgoingMail.COPY_HEADER.uppercase(Locale.US)}"
        val out = mutableListOf<FetchedHeader>()
        for (chunk in uids.chunked(40)) {
            val response = command(
                "UID FETCH ${chunk.joinToString(",")} (UID FLAGS RFC822.SIZE INTERNALDATE BODY.PEEK[HEADER.FIELDS ($fields)])",
            )
            for (line in response.untagged) {
                // The server may also report a flag change here. That line has no headers, and
                // saving it would blank the sender and subject.
                if (!line.text.contains("BODY[HEADER", ignoreCase = true)) continue
                val meta = ImapWire.parseFetchMeta(line.text) ?: continue
                out += FetchedHeader(meta.uid, meta.flags, meta.sizeBytes, meta.internalDate, line.literals.firstOrNull() ?: ByteArray(0))
            }
        }
        return out
    }

    /**
     * The current flags of [uids], in upper case. A message that is missing from the answer is gone. With
     * [changedSince] only messages that changed after that number are in the answer.
     */
    fun fetchFlags(uids: Collection<Long>, changedSince: Long? = null): Map<Long, Set<String>> {
        val only = if (changedSince == null) "" else " (CHANGEDSINCE $changedSince)"
        val out = HashMap<Long, Set<String>>()
        for (chunk in uids.chunked(500)) {
            for (line in command("UID FETCH ${chunk.joinToString(",")} (UID FLAGS)$only").untagged) {
                if (!line.text.contains("FLAGS", ignoreCase = true)) continue
                val meta = ImapWire.parseFetchMeta(line.text) ?: continue
                out[meta.uid] = meta.flags
            }
        }
        return out
    }

    /** Fetches full raw messages without marking them as read. The caller caps total size. */
    fun fetchBodies(uids: List<Long>): List<FetchedBody> {
        if (uids.isEmpty()) return emptyList()
        val out = mutableListOf<FetchedBody>()
        for (chunk in uids.chunked(BODIES_PER_COMMAND)) {
            val response = try {
                command("UID FETCH ${chunk.joinToString(",")} (UID BODY.PEEK[])")
            } catch (_: RefusedException) {
                // One message that the server cannot give must not take the others with it.
                if (chunk.size > 1) for (uid in chunk) out += fetchBodies(listOf(uid))
                continue
            }
            for (line in response.untagged) {
                if (!line.text.contains("FETCH", ignoreCase = true)) continue
                val uid = ImapWire.parseFetchMeta(line.text)?.uid ?: continue
                val bytes = line.literals.firstOrNull() ?: continue
                out += FetchedBody(uid, bytes)
            }
        }
        return out
    }

    /**
     * Fetches only the first [bytes] bytes of a message, for one that is too big to load whole. The
     * text comes before the files in nearly all mail. Never marks as read.
     */
    fun fetchStart(uid: Long, bytes: Int): FetchedBody? {
        for (line in command("UID FETCH $uid (UID BODY.PEEK[]<0.$bytes>)").untagged) {
            if (!line.text.contains("FETCH", ignoreCase = true)) continue
            if (ImapWire.parseFetchMeta(line.text)?.uid != uid) continue
            return FetchedBody(uid, line.literals.firstOrNull() ?: continue)
        }
        return null
    }

    /** The files of a message as the server lists them, or null when the answer cannot be read. */
    fun fetchFiles(uid: Long): List<MailPart>? {
        for (line in command("UID FETCH $uid (UID BODYSTRUCTURE)").untagged) {
            if (!line.text.contains("BODYSTRUCTURE", ignoreCase = true)) continue
            if (ImapWire.parseFetchMeta(line.text)?.uid != uid) continue
            return BodyStructure.files(line.text, line.literalAt, line.literals)
        }
        return null
    }

    /**
     * Loads one file of a message and hands over its decoded bytes as they arrive. It is asked for in
     * pieces, so a big file never has to fit in memory. Never marks as read.
     */
    fun fetchFile(uid: Long, part: MailPart, out: (ByteArray) -> Unit) {
        if (!SECTION.matches(part.section)) throw MailException(MailErrorKind.Protocol)
        val decoder = PartDecoder(part.encoding, out)
        var offset = 0L
        while (true) {
            val piece = fetchPiece(uid, part.section, offset)
            decoder.write(piece.bytes)
            offset += piece.bytes.size
            // The size the server gave can be a little off, so only an answer that is short ends it.
            if (piece.isAll || piece.bytes.isEmpty() || (piece.bytes.size < PIECE_BYTES && offset >= part.encodedBytes)) break
            if (offset > part.encodedBytes * 2 + PIECE_BYTES) throw MailException(MailErrorKind.Protocol)
        }
        // A file that is clearly too short was cut off, and must not pass for the whole one.
        if ((offset == 0L && part.encodedBytes > 0) || offset < part.encodedBytes / 10 * 9) throw MailException(MailErrorKind.Protocol)
        decoder.finish()
    }

    /** Some bytes of a part. [isAll] is set when the server ignored the range and sent the whole part. */
    private class Piece(val bytes: ByteArray, val isAll: Boolean)

    private fun fetchPiece(uid: Long, section: String, offset: Long): Piece {
        for (line in command("UID FETCH $uid (UID BODY.PEEK[$section]<$offset.$PIECE_BYTES>)").untagged) {
            if (!line.text.contains("BODY[$section]", ignoreCase = true)) continue
            if (ImapWire.parseFetchMeta(line.text)?.uid != uid) continue
            // A short piece may come as a quoted string, and nothing at all as NIL.
            val bytes = line.literals.firstOrNull()
                ?: QUOTED_PIECE.find(line.text)?.groupValues?.get(1)?.replace(Regex("\\\\(.)"), "$1")?.toByteArray(Charsets.UTF_8)
                ?: ByteArray(0)
            // The answer says where the piece starts. Anything else would be put together wrongly.
            val start = line.text.substringAfter("[$section]").let { PIECE_START.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            if (bytes.isNotEmpty() && (start ?: 0L) != offset) throw MailException(MailErrorKind.Protocol)
            return Piece(bytes, isAll = start == null)
        }
        // The message is gone, or the server does not know this part.
        throw MailException(MailErrorKind.Protocol)
    }

    /** Sets or clears [flag] for [uids] in the selected mailbox. */
    fun setFlag(uids: List<Long>, flag: MailFlag, on: Boolean) {
        val sign = if (on) '+' else '-'
        for (chunk in uids.chunked(500)) command("UID STORE ${chunk.joinToString(",")} ${sign}FLAGS.SILENT (${flag.wire})")
    }

    /** UIDs of the starred messages in the selected mailbox, in ascending order. */
    fun starredUids(): List<Long> =
        ImapWire.parseSearch(command("UID SEARCH FLAGGED").untagged.map { it.text }).distinct().sorted()

    /** How many messages in [folder] are unread, without selecting it. Null if the server refuses. */
    fun unreadCount(folder: String): Int? = try {
        ImapWire.parseUnseen(command("STATUS ${ImapWire.quote(folder)} (UNSEEN)").untagged.map { it.text })
    } catch (error: MailException) {
        if (error.kind != MailErrorKind.Protocol) throw error
        null
    }

    /** Moves messages to [destination]. Uses UID MOVE when offered, else COPY + delete + expunge. */
    fun move(uids: List<Long>, destination: String) {
        val set = uidSet(uids) ?: return
        if (capabilities.contains("MOVE")) {
            command("UID MOVE $set ${ImapWire.quote(destination)}")
            return
        }
        command("UID COPY $set ${ImapWire.quote(destination)}")
        command("UID STORE $set +FLAGS.SILENT (\\Deleted)")
        expunge(set)
    }

    /** Permanently removes messages from the selected mailbox. */
    fun deletePermanently(uids: List<Long>) {
        val set = uidSet(uids) ?: return
        command("UID STORE $set +FLAGS.SILENT (\\Deleted)")
        expunge(set)
    }

    private fun expunge(set: String) {
        if (capabilities.contains("UIDPLUS")) {
            command("UID EXPUNGE $set")
            return
        }
        // Plain EXPUNGE removes every \Deleted message in the mailbox, including mail the
        // user did not select. Clear \Deleted on the others, expunge, then put it back.
        val wanted = set.split(',').mapNotNull { it.toLongOrNull() }.toSet()
        val others = ImapWire.parseSearch(command("UID SEARCH DELETED").untagged.map { it.text })
            .filter { it !in wanted }
        if (others.isEmpty()) {
            command("EXPUNGE")
            return
        }
        for (chunk in others.chunked(5000)) {
            command("UID STORE ${chunk.joinToString(",")} -FLAGS.SILENT (\\Deleted)")
        }
        try {
            command("EXPUNGE")
        } catch (error: Throwable) {
            restoreDeleted(others)
            throw error
        }
        restoreDeleted(others)
    }

    private fun restoreDeleted(uids: List<Long>) {
        for (chunk in uids.chunked(5000)) {
            runCatching { command("UID STORE ${chunk.joinToString(",")} +FLAGS.SILENT (\\Deleted)") }
        }
    }

    private fun uidSet(uids: List<Long>): String? {
        val clean = uids.filter { it > 0 }.distinct().sorted()
        if (clean.isEmpty()) return null
        if (clean.size > 10_000) throw MailException(MailErrorKind.Protocol)
        return clean.joinToString(",")
    }

    /**
     * Appends [message] to [folder] with [flags]. Returns the new UID when the server sends
     * APPENDUID (UIDPLUS), else null. The message is sent as one IMAP literal. The error is
     * [MailErrorKind.NotStored] when the server does not take it. [dateMillis] is the date it gets there.
     */
    fun append(folder: String, message: ByteArray, flags: String = "\\Seen", dateMillis: Long? = null): Long? {
        if (message.size > MAX_APPEND_BYTES) throw MailException(MailErrorKind.TooLarge)
        // Without a date, the server takes the time of the upload.
        val date = dateMillis?.let { " \"${INTERNAL_DATE.format(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC))}\"" }.orEmpty()
        var uid: Long? = null
        networkCall {
            val tag = newTag()
            write("$tag APPEND ${ImapWire.quote(folder)} ($flags)$date {${message.size}}\r\n")
            var done: LogicalLine? = null
            while (done == null) {
                val line = readLogicalLine()
                val text = line.text
                if (text.startsWith("+")) {
                    watchedWrite(tcp, output) {
                        it.write(message)
                        it.write(CRLF)
                        it.flush()
                    }
                    val usual = socket?.soTimeout ?: 0
                    if (message.size > 1_000_000) socket?.soTimeout = APPEND_TIMEOUT_MS
                    val response = readResponse(tag)
                    socket?.soTimeout = usual
                    if (!response.status.equals("OK", ignoreCase = true)) throw MailException(MailErrorKind.NotStored)
                    uid = APPENDUID.find(response.text)?.groupValues?.get(1)?.toLongOrNull()
                    return@networkCall
                }
                if (text.startsWith("$tag ")) done = line
            }
            // The server refused before accepting the literal.
            if (!done!!.text.startsWith("$tag OK", ignoreCase = true)) throw MailException(MailErrorKind.NotStored)
            uid = APPENDUID.find(done!!.text)?.groupValues?.get(1)?.toLongOrNull()
        }
        return uid
    }

    override fun close() {
        try {
            val open = socket
            if (open != null && open.isConnected && !open.isClosed) {
                val tag = newTag()
                write("$tag LOGOUT\r\n")
            }
        } catch (_: Exception) {
            // Closing anyway.
        } finally {
            runCatching { socket?.close() }
            runCatching { tcp?.close() }
        }
    }

    // ---- Wire handling -------------------------------------------------------------------

    /** One answer line. [literals] were sent apart from [text], each at its place in [literalAt]. */
    private class LogicalLine(val text: String, val literals: List<ByteArray>, val literalAt: List<Int>)

    private class ImapResponse(
        val untagged: List<LogicalLine>,
        val status: String,
        val text: String,
    )

    private fun attach(target: Socket) {
        socket = target
        input = BufferedInputStream(target.getInputStream(), 16 * 1024)
        output = target.getOutputStream()
    }

    private fun newTag(): String = "A%04d".format(Locale.US, nextTag++)

    private fun write(text: String) {
        output.write(text.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun command(text: String, noIsAuth: Boolean = false): ImapResponse {
        val tag = newTag()
        write("$tag $text\r\n")
        val response = readResponse(tag)
        return when (response.status.uppercase()) {
            "OK" -> response
            "NO" -> throw RefusedException(if (noIsAuth) MailErrorKind.Auth else MailErrorKind.Protocol)
            else -> throw RefusedException(MailErrorKind.Protocol)
        }
    }

    private fun readResponse(tag: String): ImapResponse {
        val untagged = mutableListOf<LogicalLine>()
        while (true) {
            if (untagged.size > MAX_RESPONSE_LINES) throw MailException(MailErrorKind.Protocol)
            val line = readLogicalLine()
            val text = line.text
            if (text.startsWith("$tag ") || text == tag) {
                val rest = text.removePrefix(tag).trim()
                val status = rest.substringBefore(' ').trim()
                if (status.isEmpty()) throw MailException(MailErrorKind.Protocol)
                return ImapResponse(untagged, status, rest)
            }
            untagged += line
        }
    }

    private fun readLogicalLine(): LogicalLine {
        val text = StringBuilder()
        val literals = mutableListOf<ByteArray>()
        val literalAt = mutableListOf<Int>()
        var totalLiterals = 0
        while (true) {
            val line = readRawLine(partOfLong = text.take(LINE_START_CHARS).contains("BODYSTRUCTURE", ignoreCase = true))
            val literal = LITERAL.find(line)
            if (literal != null) {
                text.append(line, 0, literal.range.first)
                val size = literal.groupValues[1].toIntOrNull() ?: throw MailException(MailErrorKind.Protocol)
                if (size < 0 || size > MAX_LITERAL_BYTES) throw MailException(MailErrorKind.TooLarge)
                totalLiterals += size
                if (totalLiterals > MAX_LITERAL_BYTES) throw MailException(MailErrorKind.TooLarge)
                literals += readExactly(size)
                literalAt += text.length
            } else {
                text.append(line)
                break
            }
        }
        return LogicalLine(text.toString(), literals, literalAt)
    }

    /**
     * Reads one CRLF- or LF-ended line. The line end is not included in the result. [partOfLong] is set
     * when it goes on with an answer that may be long.
     */
    private fun readRawLine(partOfLong: Boolean = false): String {
        val bytes = java.io.ByteArrayOutputStream(128)
        var limit = MAX_LINE_BYTES
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (bytes.size() == 0) throw MailException(MailErrorKind.Network)
                break
            }
            if (value == '\n'.code) break
            if (value != '\r'.code) {
                if (bytes.size() >= limit) {
                    if (limit == MAX_LONG_LINE_BYTES || !(partOfLong || mayBeLong(bytes))) throw MailException(MailErrorKind.Protocol)
                    limit = MAX_LONG_LINE_BYTES
                }
                bytes.write(value)
            }
        }
        return String(bytes.toByteArray(), Charsets.ISO_8859_1)
    }

    /** A SEARCH reply has every UID on one line, and a BODYSTRUCTURE every part. Only those may be longer. */
    private fun mayBeLong(bytes: java.io.ByteArrayOutputStream): Boolean {
        val start = String(bytes.toByteArray(), 0, LINE_START_CHARS, Charsets.ISO_8859_1)
        return start.startsWith("* SEARCH ", ignoreCase = true) || start.contains("BODYSTRUCTURE", ignoreCase = true)
    }

    private fun readExactly(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var read = 0
        while (read < count) {
            val got = input.read(bytes, read, count - read)
            if (got < 0) throw MailException(MailErrorKind.Network)
            read += got
        }
        return bytes
    }

    private fun capability() {
        capabilities.clear()
        val lines = command("CAPABILITY").untagged.map { it.text }
        for (line in lines) {
            if (line.startsWith("* CAPABILITY", ignoreCase = true)) {
                line.substring("* CAPABILITY".length).trim()
                    .split(' ').filter { it.isNotEmpty() }.forEach { capabilities += it.uppercase() }
            }
        }
    }

    private companion object {
        const val MAX_LINE_BYTES = 64 * 1024
        const val MAX_LONG_LINE_BYTES = 4 * 1024 * 1024
        const val LINE_START_CHARS = 200
        const val MAX_RESPONSE_LINES = 10_000
        /** How much of a file is asked for at a time. */
        const val PIECE_BYTES = 1024 * 1024
        private val SECTION = Regex("[1-9]\\d{0,4}(\\.[1-9]\\d{0,4}){0,50}")
        private val INTERNAL_DATE = DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US)
        private val PIECE_START = Regex("^<(\\d{1,18})>")
        private val QUOTED_PIECE = Regex("BODY\\[[^]]*](?:<\\d+>)? \"((?:[^\"\\\\]|\\\\.)*)\"", RegexOption.IGNORE_CASE)
        const val MAX_LITERAL_BYTES = 10 * 1024 * 1024
        const val MAX_APPEND_BYTES = 26 * 1024 * 1024

        /** A server needs a while to take and store a message with files. */
        private const val APPEND_TIMEOUT_MS = 3 * 60 * 1000
        val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)
        val LITERAL = Regex("\\{(\\d+)\\}$")
        val APPENDUID = Regex("\\[APPENDUID\\s+\\d+\\s+(\\d+)]", RegexOption.IGNORE_CASE)
    }
}
