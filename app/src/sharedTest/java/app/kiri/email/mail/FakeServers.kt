package app.kiri.email.mail

import app.kiri.email.data.Account
import app.kiri.email.data.TlsMode
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.KeyStore
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/**
 * Test certificates and TLS contexts. A throwaway PKCS12 file is made with keytool, once per
 * test run. The same file is the server's key and the client's only trusted root. Android has no keytool,
 * so for the tests on an emulator the file is made before they are built, and lies in their resources.
 */
object TestTls {
    private const val STORE_PASS = "changeit"

    private val goodStore: File by lazy { makeStore("localhost", "dns:localhost,ip:127.0.0.1") }

    /** A certificate for a name that does not match localhost, to test hostname checks. */
    private val wrongStore: File by lazy { makeStore("other.example", "dns:other.example") }

    private fun makeStore(cn: String, san: String): File {
        val file = File.createTempFile("kiri-tls-", ".p12")
        val made = TestTls::class.java.getResourceAsStream("/kiri-test-$cn.p12")
        if (made != null) {
            made.use { input -> file.outputStream().use { input.copyTo(it) } }
            file.deleteOnExit()
            return file
        }
        file.delete()
        file.deleteOnExit()
        val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val command = listOf(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "30", "-dname", "CN=$cn", "-ext", "SAN=$san",
            "-storetype", "PKCS12", "-keystore", file.absolutePath,
            "-storepass", STORE_PASS, "-keypass", STORE_PASS, "-noprompt",
        )
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "keytool failed: $output" }
        return file
    }

    fun serverContext(wrongHost: Boolean = false): SSLContext {
        val keys = KeyStore.getInstance("PKCS12")
        FileInputStream(if (wrongHost) wrongStore else goodStore).use { keys.load(it, STORE_PASS.toCharArray()) }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagers.init(keys, STORE_PASS.toCharArray())
        return SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
    }

    fun clientContext(wrongHost: Boolean = false): SSLContext {
        val keys = KeyStore.getInstance("PKCS12")
        FileInputStream(if (wrongHost) wrongStore else goodStore).use { keys.load(it, STORE_PASS.toCharArray()) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(keys)
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    /** Client sockets that trust the test certificate, as the app trusts the system store. */
    fun sockets(wrongHost: Boolean = false): TlsSockets = TlsSockets { clientContext(wrongHost) }

    /** An account for the local test servers. With [smtp] the port and TLS mode are for SMTP. */
    fun account(host: String, port: Int, tls: TlsMode, smtp: Boolean = false) = Account(
        id = "id",
        email = FakeImapServer.USER,
        displayName = "Test User",
        imapHost = host,
        imapPort = if (smtp) 993 else port,
        imapTls = if (smtp) TlsMode.Implicit else tls,
        smtpHost = host,
        smtpPort = if (smtp) port else 465,
        smtpTls = if (smtp) tls else TlsMode.Implicit,
        sentFolder = "Sent",
        createdAt = 0L,
    )
}

/** A socket with line and byte helpers that the fake servers use. */
internal class Wire(private val socket: Socket) {
    private var input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
    private var output: OutputStream = socket.getOutputStream()

    fun replaceSocket(next: Socket) {
        input = BufferedInputStream(next.getInputStream(), 16 * 1024)
        output = next.getOutputStream()
    }

    /** Reads one line up to LF and returns it without the CR/LF, or null at end of stream. */
    fun readLine(): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else String(bytes.toByteArray(), Charsets.ISO_8859_1)
            if (value == '\n'.code) break
            if (value != '\r'.code) bytes.write(value)
        }
        return String(bytes.toByteArray(), Charsets.ISO_8859_1)
    }

    fun readBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var read = 0
        while (read < count) {
            val got = input.read(bytes, read, count - read)
            if (got < 0) break
            read += got
        }
        return bytes
    }

    fun write(text: String) {
        output.write(text.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
    }
}

/** Upgrades an accepted plain socket to a server-side TLS socket after STARTTLS. */
internal fun upgradeServer(socket: Socket, context: SSLContext): SSLSocket {
    val ssl = context.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
    ssl.useClientMode = false
    ssl.startHandshake()
    return ssl
}

/** Splits an IMAP command line into tokens. Quoted strings are unescaped. */
internal fun imapTokens(line: String): List<String> {
    val out = mutableListOf<String>()
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == ' ') { i++; continue }
        if (ch == '"') {
            val text = StringBuilder()
            i++
            while (i < line.length && line[i] != '"') {
                if (line[i] == '\\' && i + 1 < line.length) i++
                text.append(line[i])
                i++
            }
            i++
            out += text.toString()
        } else if (ch == '(') {
            val end = line.indexOf(')', i)
            val stop = if (end < 0) line.length else end + 1
            out += line.substring(i, stop)
            i = stop
        } else {
            var j = i
            while (j < line.length && line[j] != ' ') j++
            out += line.substring(i, j)
            i = j
        }
    }
    return out
}

/**
 * A small fake IMAP server that speaks enough IMAP4rev1 for [ImapClient]: CAPABILITY, LOGIN,
 * STARTTLS, LIST, SELECT, UID SEARCH, UID FETCH (headers and bodies), UID STORE, APPEND and
 * LOGOUT. It is stateful, so tests can check what the client sent and what was stored.
 */
class FakeImapServer(
    val tls: TlsMode = TlsMode.Implicit,
    private val context: SSLContext = TestTls.serverContext(),
    private val wrongHostContext: SSLContext? = null,
) : Closeable {
    class StoredMessage(val uid: Long, val raw: ByteArray, val flags: MutableSet<String>, val internalDate: String) {
        fun headerBytes(): ByteArray {
            val text = String(raw, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            val headers = if (split >= 0) text.substring(0, split) + "\r\n\r\n" else text
            return headers.toByteArray(Charsets.ISO_8859_1)
        }
    }

    val messages = Collections.synchronizedList(mutableListOf<StoredMessage>())
    val moved = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
    val copied = Collections.synchronizedList(mutableListOf<Pair<Long, String>>())
    val appended = Collections.synchronizedList(mutableListOf<ByteArray>())
    val commands = Collections.synchronizedList(mutableListOf<String>())
    val loginPasswords = Collections.synchronizedList(mutableListOf<String>())
    val failure = AtomicReference<Throwable?>(null)

    @Volatile var user: String = USER
    @Volatile var password: String = PASSWORD
    @Volatile var sentMailbox: String? = "Sent Items"
    @Volatile var literalMailbox: String? = null
    @Volatile var moveCapable: Boolean = true
    @Volatile var uidPlus: Boolean = true
    @Volatile var uidValidity: Long = 42L
    @Volatile var extendedList: Boolean = false
    @Volatile var refuseExtendedList: Boolean = false
    /** Sent before every header FETCH, as a server does when another client changes a flag. */
    @Volatile var flagUpdate: String? = null
    @Volatile var rejectLogin: Boolean = false
    @Volatile var refusedStatus: Set<String> = emptySet()
    @Volatile var loginOverTls: Boolean? = null
    @Volatile var plaintextLoginRefused: Boolean = false
    @Volatile var tlsActive: Boolean = tls == TlsMode.Implicit
    @Volatile var scriptedReject: Boolean = false

    /** Takes a FETCH of whole messages and never answers it. */
    @Volatile var hangOnBodies: Boolean = false

    /** What the server answers for the structure of a message, and the bytes of its parts. */
    val structures = java.util.concurrent.ConcurrentHashMap<Long, String>()
    val sections = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /** The number of the newest change. With it the server counts changes (CONDSTORE). */
    @Volatile var modSeq: Long? = null

    /** The number of the last change of a message. One without a number never changed. */
    val changedAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** Answers an upload with NO after it has the whole message, as a full mailbox does. */
    @Volatile var refuseAppend: Boolean = false

    /** A message whose text the server cannot give. With [badBodyEndsConnection] it even hangs up. */
    @Volatile var badBody: Long = -1
    @Volatile var badBodyEndsConnection: Boolean = false

    /** Takes an uploaded message and never answers. */
    @Volatile var hangOnAppend: Boolean = false

    /** Stores an uploaded message and then hangs up without an answer. */
    @Volatile var dropAfterAppend: Boolean = false

    /** Sends the whole part, whatever range was asked for. */
    @Volatile var ignoreRange: Boolean = false

    /** Keeps appended messages in [messages], under UIDs that go up from here. */
    @Volatile var storeAppendedFrom: Long? = null
    private val sessionCount = java.util.concurrent.atomic.AtomicInteger()

    /** How many connections were made. */
    val sessions: Int get() = sessionCount.get()

    private val listener: ServerSocket
    val port: Int
    private val acceptThread: Thread

    init {
        val raw = if (tls == TlsMode.Implicit) {
            (wrongHostContext ?: context).serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        } else {
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        }
        listener = raw
        port = raw.localPort
        acceptThread = Thread {
            try {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    Thread { runSession(socket) }.apply { isDaemon = true }.start()
                }
            } catch (_: Throwable) {
                // Listener was closed.
            }
        }.apply { isDaemon = true; name = "fake-imap-accept" }
        acceptThread.start()
    }

    private fun runSession(accepted: Socket) {
        try {
            val wire = Wire(accepted)
            sessionCount.incrementAndGet()
            if (tls == TlsMode.Implicit && accepted is SSLSocket) accepted.startHandshake()
            wire.write("* OK [CAPABILITY IMAP4rev1 STARTTLS AUTH=PLAIN] Fake IMAP ready\r\n")
            while (true) {
                val line = wire.readLine() ?: break
                commands += line
                val tokens = imapTokens(line)
                if (tokens.size < 2) continue
                val tag = tokens[0]
                val command = tokens[1].uppercase()
                when {
                    scriptedReject -> {
                        wire.write("$tag NO Scripted failure\r\n")
                    }
                    command == "CAPABILITY" -> {
                        val extras = buildList {
                            if (moveCapable) add("MOVE")
                            if (uidPlus) add("UIDPLUS")
                            if (modSeq != null) add("CONDSTORE")
                            if (extendedList) add("SPECIAL-USE LIST-EXTENDED")
                        }.joinToString(" ")
                        val caps = if (tls == TlsMode.StartTls && !tlsActive) "IMAP4rev1 STARTTLS" else "IMAP4rev1 AUTH=PLAIN $extras"
                        wire.write("* CAPABILITY $caps\r\n$tag OK CAPABILITY completed\r\n")
                    }
                    command == "NOOP" -> wire.write("$tag OK NOOP completed\r\n")
                    command == "STARTTLS" -> {
                        wire.write("$tag OK Begin TLS negotiation now\r\n")
                        wire.replaceSocket(upgradeServer(accepted, wrongHostContext ?: context))
                        tlsActive = true
                    }
                    command == "LOGIN" -> {
                        val givenUser = tokens.getOrNull(2).orEmpty()
                        val givenPassword = tokens.getOrNull(3).orEmpty()
                        loginPasswords += givenPassword
                        if (tls == TlsMode.StartTls && !tlsActive) {
                            plaintextLoginRefused = true
                            wire.write("$tag NO STARTTLS required first\r\n")
                        } else if (rejectLogin || givenUser != user || givenPassword != password) {
                            loginOverTls = tlsActive
                            wire.write("$tag NO [AUTHENTICATIONFAILED] Invalid credentials\r\n")
                        } else {
                            loginOverTls = tlsActive
                            wire.write("$tag OK [CAPABILITY IMAP4rev1] Logged in\r\n")
                        }
                    }
                    command == "LIST" && line.contains("RETURN") && refuseExtendedList -> wire.write("$tag BAD Unknown option\r\n")
                    command == "LIST" -> {
                        wire.write("* LIST (\\HasNoChildren) \"/\" \"INBOX\"\r\n")
                        if (sentMailbox != null) wire.write("* LIST (\\HasNoChildren \\Sent) \"/\" \"$sentMailbox\"\r\n")
                        literalMailbox?.let { name ->
                            val bytes = name.toByteArray(Charsets.UTF_8)
                            wire.write("* LIST (\\HasNoChildren \\Archive) \"/\" {${bytes.size}}\r\n")
                            wire.write(bytes)
                            wire.write("\r\n")
                        }
                        wire.write("* LIST (\\HasNoChildren \\Archive) \"/\" \"Archive\"\r\n")
                        wire.write("* LIST (\\HasNoChildren \\Drafts) \"/\" \"Drafts\"\r\n")
                        wire.write("* LIST (\\HasNoChildren \\Junk) \"/\" \"Spam\"\r\n")
                        wire.write("* LIST (\\HasNoChildren \\Trash) \"/\" \"Trash\"\r\n")
                        wire.write("$tag OK LIST completed\r\n")
                    }
                    command == "STATUS" -> {
                        if (tokens.getOrNull(2) in refusedStatus) {
                            wire.write("$tag NO No such mailbox\r\n")
                        } else {
                            val unread = sortedMessages().count { "\\Seen" !in it.flags }
                            wire.write("* STATUS \"${tokens.getOrNull(2)}\" (UNSEEN $unread)\r\n$tag OK STATUS completed\r\n")
                        }
                    }
                    command == "SELECT" -> {
                        wire.write("* ${messages.size} EXISTS\r\n")
                        wire.write("* OK [UIDVALIDITY $uidValidity] UIDs valid\r\n")
                        modSeq?.let { wire.write("* OK [HIGHESTMODSEQ $it] Highest\r\n") }
                        wire.write("* FLAGS (\\Seen \\Answered \\Flagged \\Deleted \\Draft)\r\n")
                        wire.write("$tag OK [READ-WRITE] SELECT completed\r\n")
                    }
                    command == "FETCH" -> {
                        val first = tokens.getOrNull(2).orEmpty().substringBefore(':').toIntOrNull() ?: 1
                        val lines = StringBuilder()
                        sortedMessages().forEachIndexed { index, message ->
                            if (index + 1 >= first) lines.append("* ${index + 1} FETCH (UID ${message.uid})\r\n")
                        }
                        wire.write("$lines$tag OK FETCH completed\r\n")
                    }
                    command == "UID" -> {
                        val sub = tokens.getOrNull(2)?.uppercase()
                        when (sub) {
                            "SEARCH" -> {
                                val asked = if (tokens.getOrNull(3).equals("UID", ignoreCase = true)) parseUidSet(tokens.getOrNull(4).orEmpty()).toSet() else null
                                val header = if (tokens.getOrNull(3).equals("HEADER", ignoreCase = true)) tokens.getOrNull(5).orEmpty() else null
                                val flagged = tokens.getOrNull(3).equals("FLAGGED", ignoreCase = true)
                                val uids = sortedMessages().filter { asked == null || it.uid in asked }
                                    .filter { !flagged || "\\Flagged" in it.flags }
                                    .filter { header == null || String(it.headerBytes(), Charsets.ISO_8859_1).contains(header) }
                                    .joinToString(" ") { it.uid.toString() }
                                wire.write("* SEARCH${if (uids.isEmpty()) "" else " $uids"}\r\n")
                                wire.write("$tag OK SEARCH completed\r\n")
                            }
                            "FETCH" -> handleFetch(wire, tag, tokens.getOrNull(3).orEmpty(), line)
                            "STORE" -> {
                                val wanted = parseUidSet(tokens.getOrNull(3).orEmpty())
                                for (uid in wanted) {
                                    val message = messages.firstOrNull { it.uid == uid } ?: continue
                                    val off = tokens.getOrNull(4).orEmpty().startsWith("-")
                                    for (flag in listOf("\\Seen", "\\Flagged")) {
                                        if (!line.contains(flag, ignoreCase = true)) continue
                                        if (off) message.flags -= flag else message.flags += flag
                                    }
                                    if (line.contains("\\Deleted", ignoreCase = true)) message.flags += "\\Deleted"
                                }
                                wire.write("$tag OK STORE completed\r\n")
                            }
                            "MOVE" -> {
                                if (!moveCapable) {
                                    wire.write("$tag BAD MOVE not supported\r\n")
                                } else {
                                    val wanted = parseUidSet(tokens.getOrNull(3).orEmpty())
                                    val dest = tokens.getOrNull(4).orEmpty()
                                    for (uid in wanted) {
                                        if (messages.removeIf { it.uid == uid }) moved += uid to dest
                                    }
                                    wire.write("$tag OK MOVE completed\r\n")
                                }
                            }
                            "COPY" -> {
                                val wanted = parseUidSet(tokens.getOrNull(3).orEmpty())
                                val dest = tokens.getOrNull(4).orEmpty()
                                for (uid in wanted) if (messages.any { it.uid == uid }) copied += uid to dest
                                wire.write("$tag OK COPY completed\r\n")
                            }
                            "EXPUNGE" -> {
                                val wanted = parseUidSet(tokens.getOrNull(3).orEmpty())
                                messages.removeIf { it.uid in wanted && it.flags.contains("\\Deleted") }
                                wire.write("$tag OK EXPUNGE completed\r\n")
                            }
                            else -> wire.write("$tag BAD Unknown UID command\r\n")
                        }
                    }
                    command == "EXPUNGE" -> {
                        messages.removeIf { it.flags.contains("\\Deleted") }
                        wire.write("$tag OK EXPUNGE completed\r\n")
                    }
                    command == "APPEND" -> {
                        val folder = tokens.getOrNull(2)
                        val literal = Regex("\\{(\\d+)\\}$").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (folder == null) {
                            wire.write("$tag BAD Missing folder\r\n")
                        } else {
                            wire.write("+ Ready for literal data\r\n")
                            val data = wire.readBytes(literal)
                            wire.readLine()
                            appended += data
                            val uid = storeAppendedFrom ?: 100L
                            if (storeAppendedFrom != null && !refuseAppend) {
                                storeAppendedFrom = uid + 1
                                messages += StoredMessage(uid, data, mutableSetOf(), "17-Jun-2025 10:30:00 +0000")
                            }
                            if (hangOnAppend) Thread.sleep(60_000)
                            if (dropAfterAppend) break
                            if (refuseAppend) wire.write("$tag NO [OVERQUOTA] Mailbox is full\r\n")
                            else wire.write("$tag OK [APPENDUID $uidValidity $uid] APPEND completed\r\n")
                        }
                    }
                    command == "LOGOUT" -> {
                        wire.write("* BYE Fake IMAP logging out\r\n$tag OK LOGOUT completed\r\n")
                        break
                    }
                    else -> wire.write("$tag BAD Unknown command\r\n")
                }
            }
        } catch (error: Throwable) {
            // A failed TLS handshake or a client that hangs up is expected in error tests.
            if (!listener.isClosed && error !is SSLException && error !is SocketException) {
                failure.compareAndSet(null, error)
            }
        } finally {
            // Without this, a client that closes its side waits for the server until it times out.
            runCatching { accepted.close() }
        }
    }

    private fun sortedMessages(): List<StoredMessage> = synchronized(messages) { messages.sortedBy { it.uid } }

    private fun parseUidSet(set: String): List<Long> = set.split(',').mapNotNull { it.trim().toLongOrNull() }

    private fun handleFetch(wire: Wire, tag: String, set: String, commandLine: String) {
        val wanted = set.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
        val headersOnly = commandLine.contains("HEADER.FIELDS", ignoreCase = true)
        val limit = Regex("BODY\\.PEEK\\[]<0\\.(\\d+)>").find(commandLine)?.groupValues?.get(1)?.toInt()
        if (hangOnBodies && commandLine.contains("BODY.PEEK[]")) Thread.sleep(60_000)
        if (commandLine.contains("BODY.PEEK[]") && badBody in wanted) {
            if (badBodyEndsConnection) throw SocketException("The server broke off")
            wire.write("$tag NO Some messages could not be fetched\r\n")
            return
        }
        if (headersOnly) flagUpdate?.let { wire.write("$it\r\n") }
        val since = Regex("CHANGEDSINCE (\\d+)").find(commandLine)?.groupValues?.get(1)?.toLong()
        var seq = 0
        for (message in sortedMessages()) {
            seq++
            if (message.uid !in wanted) continue
            if (since != null && (changedAt[message.uid] ?: 0) <= since) continue
            if (commandLine.contains("BODYSTRUCTURE")) {
                structures[message.uid]?.let { wire.write("* $seq FETCH (UID ${message.uid} BODYSTRUCTURE $it)\r\n") }
                continue
            }
            val piece = Regex("BODY\\.PEEK\\[([0-9.]+)]<(\\d+)\\.(\\d+)>").find(commandLine)
            if (piece != null) {
                val (section, from, count) = piece.destructured
                val bytes = sections["${message.uid}/$section"] ?: continue
                if (ignoreRange) {
                    wire.write("* $seq FETCH (UID ${message.uid} BODY[$section] {${bytes.size}}\r\n")
                    wire.write(bytes)
                    wire.write(")\r\n")
                    continue
                }
                val start = minOf(from.toInt(), bytes.size)
                val part = bytes.copyOfRange(start, minOf(start + count.toInt(), bytes.size))
                if (part.isEmpty()) {
                    wire.write("* $seq FETCH (UID ${message.uid} BODY[$section]<$from> \"\")\r\n")
                } else {
                    wire.write("* $seq FETCH (UID ${message.uid} BODY[$section]<$from> {${part.size}}\r\n")
                    wire.write(part)
                    wire.write(")\r\n")
                }
                continue
            }
            if (headersOnly) {
                val fields = Regex("HEADER\\.FIELDS \\(([^)]*)\\)", RegexOption.IGNORE_CASE).find(commandLine)
                    ?.groupValues?.get(1)?.split(' ')?.map { it.trim().uppercase() }?.filter { it.isNotEmpty() }.orEmpty()
                val headerBytes = filterHeaders(message.headerBytes(), fields)
                val flags = message.flags.joinToString(" ")
                wire.write("* $seq FETCH (UID ${message.uid} FLAGS ($flags) RFC822.SIZE ${message.raw.size} INTERNALDATE \"${message.internalDate}\" BODY[HEADER.FIELDS (${fields.joinToString(" ")})] {${headerBytes.size}}\r\n")
                wire.write(headerBytes)
                wire.write(")\r\n")
            } else if (commandLine.contains("(UID FLAGS)")) {
                wire.write("* $seq FETCH (UID ${message.uid} FLAGS (${message.flags.joinToString(" ")}))\r\n")
            } else if (limit != null) {
                val start = message.raw.copyOf(minOf(limit, message.raw.size))
                wire.write("* $seq FETCH (UID ${message.uid} BODY[]<0> {${start.size}}\r\n")
                wire.write(start)
                wire.write(")\r\n")
            } else {
                wire.write("* $seq FETCH (UID ${message.uid} BODY[] {${message.raw.size}}\r\n")
                wire.write(message.raw)
                wire.write(")\r\n")
            }
        }
        wire.write("$tag OK FETCH completed\r\n")
    }

    private fun filterHeaders(headerBytes: ByteArray, fields: List<String>): ByteArray {
        val text = String(headerBytes, Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        val kept = mutableListOf<String>()
        var keep = false
        for (line in lines) {
            if (line.isEmpty()) break
            if (line[0] == ' ' || line[0] == '\t') {
                if (keep) kept += line
                continue
            }
            val name = line.substringBefore(':').trim().uppercase()
            keep = name in fields
            if (keep) kept += line
        }
        return (kept.joinToString("\r\n") + "\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
    }

    fun addMessage(uid: Long, raw: String, flags: Set<String> = emptySet(), internalDate: String = "17-Jun-2025 10:30:00 +0000") {
        messages += StoredMessage(uid, raw.toByteArray(Charsets.ISO_8859_1), flags.toMutableSet(), internalDate)
    }

    /** Waits briefly for the server thread to record [needle] in its command log. */
    fun awaitCommand(needle: String, timeoutMs: Long = 2000): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            if (synchronized(commands) { commands.any { it.contains(needle, ignoreCase = true) } }) return true
            Thread.sleep(10)
        }
        return false
    }

    fun assertOk() {
        failure.get()?.let { throw AssertionError("Fake IMAP server failed", it) }
    }

    override fun close() {
        runCatching { listener.close() }
        assertOk()
    }

    companion object {
        const val USER = "me@example.com"
        const val PASSWORD = "app password 123"
    }
}

/**
 * A small fake SMTP server for [SmtpClient]: EHLO/HELO, STARTTLS, AUTH PLAIN and LOGIN,
 * MAIL FROM, RCPT TO, DATA (with dot un-stuffing), RSET and QUIT. It records the envelope,
 * the delivered message and the raw DATA command so tests can check what went on the wire.
 */
class FakeSmtpServer(
    val tls: TlsMode = TlsMode.Implicit,
    private val context: SSLContext = TestTls.serverContext(),
    private val wrongHostContext: SSLContext? = null,
) : Closeable {
    @Volatile var user: String = FakeImapServer.USER
    @Volatile var password: String = FakeImapServer.PASSWORD
    @Volatile var mechanisms: List<String> = listOf("PLAIN", "LOGIN")
    @Volatile var rejectAuth: Boolean = false
    @Volatile var plainNeedsChallenge: Boolean = false
    @Volatile var rejectedRecipients: Set<String> = emptySet()
    @Volatile var busyRecipients: Set<String> = emptySet()
    @Volatile var tlsActive: Boolean = tls == TlsMode.Implicit
    @Volatile var authOverTls: Boolean? = null
    @Volatile var plaintextAuthRefused: Boolean = false
    @Volatile var envelopeFrom: String? = null
    @Volatile var envelopeTo: List<String> = emptyList()
    @Volatile var delivered: ByteArray? = null
    @Volatile var rawData: String? = null
    @Volatile var sawStuffedDotLine: Boolean = false
    @Volatile var sawDataEndMarker: Boolean = false
    @Volatile var sawRset: Boolean = false
    @Volatile var sawQuit: Boolean = false
    @Volatile var greetingOverride: String? = null

    /** What happens once the whole message has arrived: a pause, then an answer or a dropped line. */
    @Volatile var answerDelayMs: Long = 0
    @Volatile var dropAfterData: Boolean = false
    val deliveries = java.util.concurrent.atomic.AtomicInteger()

    val commands = Collections.synchronizedList(mutableListOf<String>())
    val failure = AtomicReference<Throwable?>(null)

    private val listener: ServerSocket
    val port: Int

    init {
        val raw = if (tls == TlsMode.Implicit) {
            (wrongHostContext ?: context).serverSocketFactory.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        } else {
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        }
        listener = raw
        port = raw.localPort
        Thread {
            try {
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    Thread { runSession(socket) }.apply { isDaemon = true }.start()
                }
            } catch (_: Throwable) {
                // Listener was closed.
            }
        }.apply { isDaemon = true; name = "fake-smtp-accept" }.start()
    }

    private fun runSession(accepted: Socket) {
        try {
            if (tls == TlsMode.Implicit && accepted is SSLSocket) accepted.startHandshake()
            val wire = Wire(accepted)
            wire.write(greetingOverride ?: "220 fake.smtp ESMTP Fake SMTP ready\r\n")
            var currentRecipients = mutableListOf<String>()
            var currentFrom: String? = null
            while (true) {
                val line = wire.readLine() ?: break
                commands += line
                val upper = line.uppercase()
                when {
                    upper.startsWith("EHLO") -> {
                        val lines = mutableListOf("fake.smtp greets you", "SIZE 5242880", "8BITMIME")
                        if (tls == TlsMode.StartTls && !tlsActive) {
                            lines += "STARTTLS"
                        } else {
                            if (mechanisms.isNotEmpty()) lines += "AUTH ${mechanisms.joinToString(" ")}"
                        }
                        val text = buildString {
                            for ((index, item) in lines.withIndex()) {
                                append("250")
                                append(if (index == lines.lastIndex) " " else "-")
                                append(item)
                                append("\r\n")
                            }
                        }
                        wire.write(text)
                    }
                    upper.startsWith("HELO") -> wire.write("250 fake.smtp\r\n")
                    upper == "STARTTLS" -> {
                        if (tls != TlsMode.StartTls || tlsActive) {
                            wire.write("454 4.7.0 TLS not available\r\n")
                        } else {
                            wire.write("220 2.0.0 Ready to start TLS\r\n")
                            wire.replaceSocket(upgradeServer(accepted, wrongHostContext ?: context))
                            tlsActive = true
                        }
                    }
                    upper.startsWith("AUTH ") -> {
                        if (tls == TlsMode.StartTls && !tlsActive) {
                            plaintextAuthRefused = true
                            wire.write("538 5.7.11 Encryption required for requested authentication mechanism\r\n")
                        } else {
                            authOverTls = tlsActive
                            handleAuth(wire, line)
                        }
                    }
                    upper.startsWith("MAIL FROM:") -> {
                        currentFrom = extractAddress(line.substringAfter(":"))
                        currentRecipients = mutableListOf()
                        wire.write("250 2.1.0 Sender OK\r\n")
                    }
                    upper.startsWith("RCPT TO:") -> {
                        val address = extractAddress(line.substringAfter(":"))
                        if (address in rejectedRecipients) {
                            wire.write("550 5.1.1 Mailbox unavailable\r\n")
                        } else if (address in busyRecipients) {
                            wire.write("450 4.2.0 Try again later\r\n")
                        } else {
                            currentRecipients += address
                            wire.write("250 2.1.5 Recipient OK\r\n")
                        }
                    }
                    upper == "DATA" -> {
                        wire.write("354 End data with <CR><LF>.<CR><LF>\r\n")
                        val raw = StringBuilder()
                        val message = java.io.ByteArrayOutputStream()
                        while (true) {
                            val dataLine = wire.readLine() ?: break
                            if (dataLine == ".") {
                                sawDataEndMarker = true
                                break
                            }
                            raw.append(dataLine).append("\r\n")
                            val clean = if (dataLine.startsWith("..")) {
                                sawStuffedDotLine = true
                                dataLine.substring(1)
                            } else if (dataLine.startsWith(".")) {
                                dataLine.substring(1)
                            } else {
                                dataLine
                            }
                            message.write((clean + "\r\n").toByteArray(Charsets.ISO_8859_1))
                        }
                        envelopeFrom = currentFrom
                        envelopeTo = currentRecipients.toList()
                        rawData = raw.toString()
                        delivered = message.toByteArray()
                        deliveries.incrementAndGet()
                        if (answerDelayMs > 0) Thread.sleep(answerDelayMs)
                        if (dropAfterData) {
                            accepted.close()
                            break
                        }
                        wire.write("250 2.0.0 Message queued\r\n")
                    }
                    upper == "RSET" -> {
                        sawRset = true
                        currentFrom = null
                        currentRecipients = mutableListOf()
                        wire.write("250 2.0.0 Reset\r\n")
                    }
                    upper == "QUIT" -> {
                        sawQuit = true
                        wire.write("221 2.0.0 Bye\r\n")
                        break
                    }
                    else -> wire.write("502 5.5.2 Command not recognized\r\n")
                }
            }
        } catch (error: Throwable) {
            // A failed TLS handshake or a client that hangs up is expected in error tests.
            if (!listener.isClosed && error !is SSLException && error !is SocketException) {
                failure.compareAndSet(null, error)
            }
        } finally {
            // Without this, a client that closes its side waits for the server until it times out.
            runCatching { accepted.close() }
        }
    }

    private fun extractAddress(rest: String): String {
        val open = rest.indexOf('<')
        val close = rest.indexOf('>', open + 1)
        return if (open >= 0 && close > open) rest.substring(open + 1, close).trim() else rest.trim()
    }

    private fun handleAuth(wire: Wire, line: String) {
        val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val mechanism = parts.getOrNull(1)?.uppercase().orEmpty()
        if (mechanism !in mechanisms) {
            wire.write("504 5.5.4 Unrecognized authentication type\r\n")
            return
        }
        if (mechanism == "PLAIN") {
            val initial = parts.getOrNull(2)
            val tokenLine = if (initial == null || plainNeedsChallenge) {
                wire.write("334 \r\n")
                wire.readLine().orEmpty().trim()
            } else {
                initial
            }
            val decoded = String(Base64.getDecoder().decode(tokenLine), Charsets.UTF_8)
            checkPlain(wire, decoded)
            return
        }
        if (mechanism == "LOGIN") {
            wire.write("334 VXNlcm5hbWU6\r\n")
            val userLine = wire.readLine().orEmpty().trim()
            commands += "<login-user>"
            wire.write("334 UGFzc3dvcmQ6\r\n")
            val passwordLine = wire.readLine().orEmpty().trim()
            commands += "<login-password>"
            val givenUser = String(Base64.getDecoder().decode(userLine), Charsets.UTF_8)
            val givenPassword = String(Base64.getDecoder().decode(passwordLine), Charsets.UTF_8)
            if (!rejectAuth && givenUser == user && givenPassword == password) {
                wire.write("235 2.7.0 Authentication successful\r\n")
            } else {
                wire.write("535 5.7.8 Authentication credentials invalid\r\n")
            }
            return
        }
        wire.write("504 5.5.4 Unrecognized authentication type\r\n")
    }

    private fun checkPlain(wire: Wire, decoded: String) {
        val pieces = decoded.split('\u0000')
        val givenUser = pieces.getOrNull(1).orEmpty()
        val givenPassword = pieces.getOrNull(2).orEmpty()
        if (!rejectAuth && pieces.size == 3 && givenUser == user && givenPassword == password) {
            wire.write("235 2.7.0 Authentication successful\r\n")
        } else {
            wire.write("535 5.7.8 Authentication credentials invalid\r\n")
        }
    }

    fun assertOk() {
        failure.get()?.let { throw AssertionError("Fake SMTP server failed", it) }
    }

    override fun close() {
        runCatching { listener.close() }
        assertOk()
    }
}
