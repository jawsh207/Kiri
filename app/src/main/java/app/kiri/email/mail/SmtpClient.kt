package app.kiri.email.mail

import app.kiri.email.data.Account
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.OutgoingDraft
import app.kiri.email.data.TlsMode
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * A small SMTP client. It only talks over TLS (implicit TLS or STARTTLS), logs in with
 * AUTH PLAIN or AUTH LOGIN, and sends one message with envelope recipients separate from the
 * headers (so Bcc stays private). Passwords are never sent before TLS is active.
 */
class SmtpClient(
    private val account: Account,
    private val password: String,
    private val sockets: TlsSockets = SecureSocket,
    private val answerTimeoutMs: Int = ANSWER_TIMEOUT_MS,
) : Closeable {
    private lateinit var socket: Socket

    /** The TCP connection under [socket]. */
    private var tcp: Socket? = null
    private lateinit var input: BufferedInputStream
    private lateinit var output: OutputStream
    private val capabilities = mutableListOf<String>()

    /** The biggest message the server says it takes, or null when it does not say. Known after [connect]. */
    val sizeLimit: Long?
        get() = capabilities.firstNotNullOfOrNull { SIZE.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull() }?.takeIf { it > 0 }

    fun connect() {
        networkCall {
            val target = when (account.smtpTls) {
                TlsMode.Implicit -> sockets.connectTls(account.smtpHost, account.smtpPort) { tcp = it }
                TlsMode.StartTls -> sockets.openTcp(account.smtpHost, account.smtpPort) { tcp = it }
            }
            attach(target)
            expect(readReply(), 220)
            hello()
            if (account.smtpTls == TlsMode.StartTls) {
                if (capabilities.none { it.startsWith("STARTTLS") }) throw MailException(MailErrorKind.Protocol)
                send("STARTTLS")
                expect(readReply(), 220)
                val upgraded = sockets.upgrade(socket, account.smtpHost, account.smtpPort)
                attach(upgraded)
                hello()
            }
            authenticate()
        }
    }

    /**
     * Sends [message] to [recipients]. Refuses addresses that could inject an SMTP command.
     * [onLastStep] runs just before the end of the message is sent, from when on the server may have
     * it. [onAccepted] runs as soon as the server has taken the message, before anything else is asked
     * of it. If the answer to the whole message never comes, the error is
     * [MailErrorKind.Unconfirmed]: the message may have arrived.
     */
    fun sendMessage(message: ByteArray, fromAddress: String, recipients: List<String>, onLastStep: () -> Unit = {}, onAccepted: () -> Unit = {}) {
        if (recipients.isEmpty()) throw MailException(MailErrorKind.NotConfigured)
        if (!Addresses.isValid(fromAddress) || recipients.any { !Addresses.isValid(it) }) {
            throw MailException(MailErrorKind.NotConfigured)
        }
        val limit = sizeLimit
        if (message.size > MAX_MESSAGE_BYTES || (limit != null && message.size > limit)) throw MailException(MailErrorKind.TooLargeToSend)
        networkCall {
            try {
                send("MAIL FROM:<$fromAddress>")
                expect(readReply(), 250, MailErrorKind.MessageRefused)
                for (recipient in recipients) {
                    send("RCPT TO:<$recipient>")
                    val reply = readReply()
                    if (reply.code != 250 && reply.code != 251) {
                        throw MailException(refusalKind(reply.code, MailErrorKind.RecipientRefused))
                    }
                }
                send("DATA")
                expect(readReply(), 354)
                watchedWrite(tcp, output) { writeStuffed(it, message) }
                // DATA ends with CRLF then a dot then CRLF; do not add a blank line if the message already ends with CRLF.
                if (message.isEmpty() || message.last() != '\n'.code.toByte()) output.write(CRLF)
                output.flush()
                onLastStep()
                val reply = try {
                    output.write(DOT_CRLF)
                    output.flush()
                    // Servers check a message for spam and viruses before they answer. RFC 5321
                    // asks clients to wait ten minutes for it.
                    socket.soTimeout = answerTimeoutMs
                    readReply()
                } catch (_: IOException) {
                    throw MailException(MailErrorKind.Unconfirmed)
                } catch (_: MailException) {
                    // The connection ended, or the answer made no sense.
                    throw MailException(MailErrorKind.Unconfirmed)
                }
                expect(reply, 250, if (reply.code == 552) MailErrorKind.TooLargeToSend else MailErrorKind.MessageRefused)
                onAccepted()
                runCatching {
                    socket.soTimeout = QUIT_TIMEOUT_MS
                    send("QUIT")
                    readReply()
                }
            } catch (error: Throwable) {
                runCatching { send("RSET") }
                throw error
            }
        }
    }

    override fun close() {
        if (::socket.isInitialized) runCatching { socket.close() }
    }

    private fun hello() {
        send("EHLO [127.0.0.1]")
        val reply = readReply()
        if (reply.code == 250) {
            capabilities.clear()
            capabilities += reply.lines.drop(1).map { it.drop(4).trim().uppercase(Locale.US) }
            return
        }
        capabilities.clear()
        send("HELO [127.0.0.1]")
        expect(readReply(), 250)
    }

    private fun authenticate() {
        val authLine = capabilities.firstOrNull { it.startsWith("AUTH ") || it.startsWith("AUTH=") }.orEmpty()
        val mechanisms = authLine.substringAfter("AUTH", "").replace('=', ' ').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val plain = "PLAIN" in mechanisms
        val login = "LOGIN" in mechanisms
        if (!plain && !login) throw MailException(MailErrorKind.Protocol)
        val token = Base64.getEncoder().encodeToString("\u0000${account.signInName}\u0000$password".toByteArray(Charsets.UTF_8))
        if (plain) {
            send("AUTH PLAIN $token")
            var reply = readReply()
            if (reply.code == 334) {
                send(token)
                reply = readReply()
            }
            if (reply.code == 235) return
            if (reply.code != 500 && reply.code != 502 && reply.code != 504) {
                throw MailException(if (isTemporary(reply.code)) MailErrorKind.TryLater else MailErrorKind.Auth)
            }
        }
        if (!login) throw MailException(MailErrorKind.Protocol)
        send("AUTH LOGIN")
        expectAuthStep(readReply())
        send(Base64.getEncoder().encodeToString(account.signInName.toByteArray(Charsets.UTF_8)))
        expectAuthStep(readReply())
        send(Base64.getEncoder().encodeToString(password.toByteArray(Charsets.UTF_8)))
        val reply = readReply()
        if (reply.code == 235) return
        throw MailException(authErrorKind(reply.code))
    }

    /** AUTH steps expect 334; an auth refusal is an Auth error, not a protocol error. */
    private fun expectAuthStep(reply: Reply) {
        if (reply.code == 334) return
        throw MailException(authErrorKind(reply.code))
    }

    private fun authErrorKind(code: Int): MailErrorKind =
        if (code == 530 || code == 534 || code == 535) MailErrorKind.Auth else refusalKind(code)

    /** SMTP codes from 400 to 499 mean "not now"; the same message may be accepted later. */
    private fun isTemporary(code: Int): Boolean = code in 400..499

    private fun refusalKind(code: Int, final: MailErrorKind = MailErrorKind.Protocol): MailErrorKind =
        if (isTemporary(code)) MailErrorKind.TryLater else final

    private fun attach(target: Socket) {
        socket = target
        input = BufferedInputStream(target.getInputStream(), 8 * 1024)
        output = target.getOutputStream()
    }

    private fun send(line: String) {
        output.write(line.toByteArray(Charsets.UTF_8))
        output.write(CRLF)
        output.flush()
    }

    private class Reply(val code: Int, val lines: List<String>)

    private fun expect(reply: Reply, code: Int, final: MailErrorKind = MailErrorKind.Protocol) {
        if (reply.code != code) throw MailException(refusalKind(reply.code, final))
    }

    private fun readReply(): Reply {
        val lines = mutableListOf<String>()
        var code = -1
        while (true) {
            if (lines.size > MAX_REPLY_LINES) throw MailException(MailErrorKind.Protocol)
            val line = readLine()
            if (line.length < 3) throw MailException(MailErrorKind.Protocol)
            val current = line.substring(0, 3).toIntOrNull() ?: throw MailException(MailErrorKind.Protocol)
            if (code == -1) code = current else if (code != current) throw MailException(MailErrorKind.Protocol)
            lines += line
            if (line.length == 3 || line[3] != '-') break
        }
        return Reply(code, lines)
    }

    private fun readLine(): String {
        val bytes = ByteArrayOutputStream(64)
        while (true) {
            val value = input.read()
            if (value < 0) throw MailException(MailErrorKind.Network)
            if (value == '\n'.code) break
            if (value != '\r'.code) {
                if (bytes.size() >= MAX_LINE_BYTES) throw MailException(MailErrorKind.Protocol)
                bytes.write(value)
            }
        }
        return String(bytes.toByteArray(), Charsets.ISO_8859_1)
    }

    companion object {
        const val ANSWER_TIMEOUT_MS = 10 * 60 * 1000
        private const val QUIT_TIMEOUT_MS = 5_000
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_REPLY_LINES = 200
        private const val MAX_MESSAGE_BYTES = 26 * 1024 * 1024
        private val SIZE = Regex("SIZE\\s+(\\d{1,18})")
        private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)
        private val DOT_CRLF = ".\r\n".toByteArray(Charsets.US_ASCII)

        /** Writes [message] with a second dot before every line that starts with one, as SMTP needs. */
        internal fun writeStuffed(out: OutputStream, message: ByteArray) {
            var from = 0
            var lineStart = true
            for ((index, byte) in message.withIndex()) {
                if (lineStart && byte == '.'.code.toByte()) {
                    out.write(message, from, index - from)
                    out.write('.'.code)
                    from = index
                }
                lineStart = byte == '\n'.code.toByte()
            }
            out.write(message, from, message.size - from)
        }
    }
}

/** A message made by [OutgoingMail.build], ready to send and to keep in Sent. */
class BuiltMessage(val bytes: ByteArray, val messageId: String)

/**
 * Builds a plain-text UTF-8 message, with files when there are any. The body is base64 so long lines and dots are safe.
 * Header values are cleaned and encoded so no address, subject or reference can add a header.
 */
object OutgoingMail {
    /**
     * Marks a draft that Kiri uploaded. Its value is the time in the Date header, in seconds. Another mail
     * app that changes the draft writes a new Date, so the two no longer agree.
     */
    const val COPY_HEADER = "X-Kiri-Copy"

    private val ASCII_SAFE = Regex("^[\\x20-\\x7e]*$")
    private val SPECIALS = Regex("[()<>@,;:\\\\\"\\[\\]]")
    private val CRLF = "\r\n".toByteArray(Charsets.US_ASCII)
    private val DATE = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US)

    /** [token] is the random part of the Message-ID; the Outbox passes its own to repeat it. */
    fun build(account: Account, draft: OutgoingDraft, token: String = UUID.randomUUID().toString()): BuiltMessage {
        val recipients = Addresses.plainList(draft.to + draft.cc + draft.bcc)
        if (recipients.isEmpty()) throw MailException(MailErrorKind.NotConfigured)
        for (address in recipients + account.email) {
            if (!Addresses.isValid(address)) throw MailException(MailErrorKind.NotConfigured)
        }
        val to = if (draft.to.isEmpty()) "" else addressHeader("To", draft.to)
        val cc = if (draft.cc.isEmpty()) "" else addressHeader("Cc", draft.cc)
        val messageId = messageId(account, token)
        val subject = draft.subject.ifBlank { "(No subject)" }
        return assemble(account, to + cc, subject, draft.dateMillis, messageId, draft.inReplyTo.orEmpty(), draft.references.orEmpty(), draft.body, draft.files)
    }

    /** The Message-ID of a message from [account] whose random part is [token]. */
    fun messageId(account: Account, token: String): String {
        val domain = account.email.substringAfterLast('@').lowercase(Locale.US)
            .takeIf { Regex("^[a-z0-9.-]{1,200}$").matches(it) && !it.startsWith('.') && !it.endsWith('.') } ?: "kiri.local"
        return "<$token@$domain>"
    }

    /**
     * Builds a plain-text draft for the server Drafts folder. Fields may be empty or not yet
     * valid addresses because the user is still writing. A stable [messageId] links the copy
     * to the local draft.
     */
    fun buildDraft(account: Account, seed: ComposeSeed, messageId: String, dateMillis: Long, files: List<OutgoingFile> = emptyList()): BuiltMessage {
        val addresses = listOf("To" to seed.to, "Cc" to seed.cc, "Bcc" to seed.bcc)
            .filter { it.second.isNotBlank() }.joinToString("") { (name, typed) -> draftAddressHeader(name, typed) }
        return assemble(account, "$addresses$COPY_HEADER: ${Math.floorDiv(dateMillis, 1000L)}\r\n", seed.subject, dateMillis, messageId, seed.inReplyTo, seed.references, seed.body, files)
    }

    /** The part that messages and drafts share. [ownHeaders] are complete header lines. */
    private fun assemble(
        account: Account,
        ownHeaders: String,
        subject: String,
        dateMillis: Long,
        messageId: String,
        answerTo: String,
        thread: String,
        body: String,
        files: List<OutgoingFile>,
    ): BuiltMessage {
        val inReplyTo = MimeParser.cleanMessageId(answerTo)
        val references = references(thread, inReplyTo)
        val bodyCrlf = body.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
        // All parts are base64, which has no underscore, so this line cannot be in one of them.
        val boundary = "=_kiri_" + messageId.filter { it.isLetterOrDigit() && it.code < 128 }.take(40)
        val text = buildString {
            append("From: ").append(mailbox(cleanText(account.displayName.ifBlank { account.email.substringBefore('@') }), account.email)).append("\r\n")
            append(ownHeaders)
            append("Subject: ").append(encodeUnstructured(subject)).append("\r\n")
            append("Date: ").append(DATE.format(Instant.ofEpochMilli(dateMillis).atZone(ZoneOffset.UTC))).append("\r\n")
            append("Message-ID: ").append(MimeParser.cleanMessageId(messageId)).append("\r\n")
            if (inReplyTo.isNotEmpty()) append("In-Reply-To: ").append(inReplyTo).append("\r\n")
            if (references.isNotEmpty()) append(foldedHeader("References", references.split(' '), ""))
            append("MIME-Version: 1.0\r\n")
            if (files.isNotEmpty()) {
                append("Content-Type: multipart/mixed;\r\n boundary=\"").append(boundary).append("\"\r\n\r\n")
                append("--").append(boundary).append("\r\n")
            }
            append("Content-Type: text/plain; charset=UTF-8\r\n")
            append("Content-Transfer-Encoding: base64\r\n")
            append("\r\n")
            append(Base64.getMimeEncoder(76, CRLF).encodeToString(bodyCrlf.toByteArray(Charsets.UTF_8)))
            append("\r\n")
        }
        val head = text.toByteArray(Charsets.UTF_8)
        if (files.isEmpty()) return BuiltMessage(head, messageId)
        val headers = files.map { "--$boundary\r\n${fileHeaders(it.info)}\r\n".toByteArray(Charsets.US_ASCII) }
        val end = "--$boundary--\r\n".toByteArray(Charsets.US_ASCII)
        // The exact size, because growing a buffer of this size would need twice the memory.
        val size = head.size + end.size + headers.sumOf { it.size.toLong() } + files.sumOf { encodedSize(it.info.sizeBytes) }
        if (size > Int.MAX_VALUE / 8) throw MailException(MailErrorKind.TooLargeToSend)
        val out = ByteArray(size.toInt())
        var at = 0
        fun put(bytes: ByteArray) {
            // A file that is not as long as noted cannot be sent whole.
            if (bytes.size > out.size - at) throw MailException(MailErrorKind.Protocol)
            bytes.copyInto(out, at)
            at += bytes.size
        }
        put(head)
        val encoder = Base64.getMimeEncoder(76, CRLF)
        for ((index, file) in files.withIndex()) {
            put(headers[index])
            file.read { piece ->
                if (piece.isNotEmpty()) {
                    put(encoder.encode(piece))
                    put(CRLF)
                }
            }
        }
        put(end)
        if (at != out.size) throw MailException(MailErrorKind.Protocol)
        return BuiltMessage(out, messageId)
    }

    /** How long [size] bytes are as base64 in lines of 76 characters, each with its line break. */
    private fun encodedSize(size: Long): Long = (size + 2) / 3 * 4 + (size + 56) / 57 * 2

    /**
     * The headers of one file. The name is given in the form of RFC 2231, in pieces when it is long,
     * and once more as an encoded word for older mail apps.
     */
    private fun fileHeaders(info: Attachment): String = buildString {
        // Mail and multipart types may not be base64, so such a file goes as plain bytes.
        val type = info.type.takeUnless { it.startsWith("message/") || it.startsWith("multipart/") } ?: "application/octet-stream"
        val name = cleanText(info.name)
        append("Content-Type: ").append(type)
        if (ASCII_SAFE.matches(name) && name.length <= 60 && '"' !in name && '\\' !in name) {
            append(";\r\n name=\"").append(name).append("\"\r\n")
            append("Content-Disposition: attachment;\r\n filename=\"").append(name).append("\"\r\n")
        } else {
            append(";\r\n name=\"").append(encodeUnstructured(name).takeIf { it.startsWith("=?") } ?: "attachment").append("\"\r\n")
            append("Content-Disposition: attachment")
            val escaped = name.toByteArray(Charsets.UTF_8).map { byte ->
                val char = (byte.toInt() and 0xFF).toChar()
                if (char.code < 128 && (char.isLetterOrDigit() || char in "-._")) char.toString() else "%%%02X".format(Locale.US, char.code)
            }
            escaped.chunked(18).forEachIndexed { index, piece ->
                append(";\r\n filename*").append(index).append("*=").append(if (index == 0) "UTF-8''" else "").append(piece.joinToString(""))
            }
            append("\r\n")
        }
        append("Content-Transfer-Encoding: base64\r\n")
    }

    private fun addressHeader(name: String, list: List<MailAddress>): String =
        foldedHeader(name, list.distinctBy { it.address.lowercase(Locale.US) }.map { mailbox(cleanText(it.name), it.address) }, ",")

    /** A draft may hold a half-written address. It is then kept as typed. */
    private fun draftAddressHeader(name: String, typed: String): String {
        val list = Addresses.parseUserList(typed)
        return if (list.isNullOrEmpty()) "$name: ${cleanText(typed)}\r\n" else addressHeader(name, list)
    }

    /**
     * One header line, continued on new lines so that a long list stays readable and below the
     * 998-character limit that mail servers enforce.
     */
    private fun foldedHeader(name: String, items: List<String>, separator: String): String {
        val out = StringBuilder(name).append(": ")
        var lineLength = out.length
        items.forEachIndexed { index, item ->
            val text = if (index < items.lastIndex) item + separator else item
            if (index > 0) {
                if (lineLength + 1 + text.substringBefore("\r\n").length > 76) {
                    out.append("\r\n ")
                    lineLength = 1
                } else {
                    out.append(' ')
                    lineLength++
                }
            }
            out.append(text)
            lineLength = if (text.contains("\r\n")) text.substringAfterLast("\r\n").length else lineLength + text.length
        }
        return out.append("\r\n").toString()
    }

    private fun mailbox(name: String, address: String): String {
        if (name.isBlank()) return address
        if (!ASCII_SAFE.matches(name) || name.contains("=?")) return "${encodeUnstructured(name)} <$address>"
        if (SPECIALS.containsMatchIn(name)) {
            val quoted = name.replace("\\", "\\\\").replace("\"", "\\\"")
            return "\"$quoted\" <$address>"
        }
        return "$name <$address>"
    }

    private fun encodeUnstructured(text: String): String {
        val clean = cleanText(text)
        if (clean.isEmpty()) return ""
        if (ASCII_SAFE.matches(clean) && !clean.contains("=?")) return clean
        val bytes = clean.toByteArray(Charsets.UTF_8)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < bytes.size) {
            var end = minOf(start + 45, bytes.size)
            // Do not split a UTF-8 character between two encoded words.
            while (end < bytes.size && end > start && (bytes[end].toInt() and 0xC0) == 0x80) end--
            if (end == start) end = minOf(start + 45, bytes.size)
            chunks += "=?UTF-8?B?" + Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end)) + "?="
            start = end
        }
        return chunks.joinToString("\r\n ")
    }

    private fun cleanText(value: String): String =
        value.replace(Regex("[\\r\\n\\t]+"), " ")
            .filter { it == ' ' || it.code in 0x21..0x7e || it.code >= 0xa0 }
            .trim()
            .take(900)

    private fun references(raw: String, inReplyTo: String): String {
        val ids = Regex("<[^<>\\s]{1,900}>").findAll(raw).map { it.value }.toMutableList()
        if (inReplyTo.isNotEmpty() && inReplyTo !in ids) ids += inReplyTo
        return MimeParser.joinIds(ids.distinct(), 1900)
    }
}
