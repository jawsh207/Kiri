package app.kiri.email.mail

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Base64
import java.util.Locale

/** The headers Kiri uses from a message. */
data class ParsedHeaders(
    val subject: String,
    val fromName: String,
    val fromAddress: String,
    val to: String,
    val cc: String,
    val messageId: String,
    val inReplyTo: String,
    val references: String,
    val dateMillis: Long?,
    val replyTo: String = "",
    /** True for a draft just as Kiri uploaded it. See [OutgoingMail.COPY_HEADER]. */
    val ownCopy: Boolean = false,
)

/** The cleaned content of a message. */
data class ParsedContent(
    val text: String,
    val html: String,
    val preview: String,
    val images: List<RemoteImage> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
)

data class ParsedMessage(val headers: ParsedHeaders, val content: ParsedContent)

/**
 * A small, defensive MIME reader. It handles the parts mail actually uses: headers, address
 * lists, encoded words, multipart trees, base64 and quoted-printable, and text/plain or
 * text/html bodies. Attachments are listed and read only on request; HTML is cleaned with
 * [HtmlSanitizer]. Every size has a limit so a hostile message cannot exhaust memory.
 */
object MimeParser {
    const val MAX_HEADER_BYTES = 256 * 1024
    const val MAX_HEADERS = 500
    const val MAX_DEPTH = 8
    const val MAX_PARTS = 64
    const val MAX_PART_BYTES = 4 * 1024 * 1024
    const val MAX_PICTURE_BYTES = 1024 * 1024
    const val MAX_TEXT_CHARS = 1_000_000
    const val MAX_PREVIEW_CHARS = 160
    const val UNREADABLE_NOTICE = "Kiri could not read this message."
    const val ENCRYPTED_NOTICE = "This message is encrypted. Kiri cannot read it yet."

    private const val MAX_ID_CHARS = 2000
    private const val EARLIEST_DATE = 631_152_000_000L // 1990
    private const val MOVED_AFTER_MS = 7L * 24 * 60 * 60 * 1000
    private val ASCII_NAMES = setOf("us-ascii", "ascii")
    private val META_CHARSET = Regex("<meta[^>]{0,200}charset\\s*=\\s*[\"']?([A-Za-z0-9_.:-]{1,40})", RegexOption.IGNORE_CASE)
    private val WINDOWS_1252: Charset = charsetOrNull("windows-1252") ?: Charsets.ISO_8859_1
    private val CONTROL = Regex("[\\p{Cc}]")
    private val SPACES = Regex("\\s+")
    private val COMMENT = Regex("\\([^()]*\\)")
    private val HEADER_DATE = DateTimeFormatter.RFC_1123_DATE_TIME
    private val INTERNAL_DATE = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d-MMM-yyyy HH:mm:ss Z")
        .toFormatter(Locale.US)

    /** Parses just the header block. Used for the inbox list, where bodies are not fetched. */
    fun parseHeaders(headerBytes: ByteArray): ParsedHeaders {
        val split = splitHeaderBody(headerBytes)
        return headersFrom(parseHeaderMap(split.headerBytes))
    }

    /** Parses a complete message: headers plus the best text and cleaned HTML body. */
    fun parse(raw: ByteArray): ParsedMessage {
        val split = splitHeaderBody(raw)
        val headers = headersFrom(parseHeaderMap(split.headerBytes))
        val acc = Accumulator()
        if (split.bodyBytes.isNotEmpty()) walk(raw, acc, 0)
        joinForms(acc)
        var text = sanitizePlainText(joinPlain(acc)).trim()
        val clean = HtmlSanitizer.sanitize(joinHtml(acc), acc.pictures)
        val html = clean.html
        if (text.isEmpty() && html.isNotEmpty()) text = HtmlSanitizer.toPlainText(html).take(MAX_TEXT_CHARS)
        if (text.isEmpty() && html.isEmpty()) text = acc.unsupported.orEmpty()
        val preview = collapse(text).take(MAX_PREVIEW_CHARS)
        return ParsedMessage(headers, ParsedContent(text, html, preview, clean.images, acc.attachments + acc.shown.map { it.first }))
    }

    /** The decoded bytes of the attachment at [index] in the list that [parse] gives, or null. */
    fun attachmentBytes(raw: ByteArray, index: Int): ByteArray? {
        val acc = Accumulator(wanted = index)
        walk(raw, acc, 0)
        return acc.wantedBytes ?: acc.shown.getOrNull(index - acc.attachments.size)?.second
    }

    /** One encoded word: its charset, encoding letter, payload and the index just past it. */
    private class EncodedWord(val charset: String, val encoding: Char, val payload: String, val end: Int)

    /**
     * Reads the encoded word (`=?charset?encoding?payload?=`) at [start], or null if it is not
     * one. The two inner question marks are found first: a Q payload often starts with `=`, so
     * the first `?=` in the text can be the start of the payload instead of the end of the word.
     */
    private fun encodedWordAt(value: String, start: Int): EncodedWord? {
        if (!value.startsWith("=?", start)) return null
        val charsetEnd = value.indexOf('?', start + 2)
        if (charsetEnd <= start + 2 || charsetEnd - start > 80) return null
        if (charsetEnd + 2 >= value.length || value[charsetEnd + 2] != '?') return null
        val payloadStart = charsetEnd + 3
        val payloadEnd = value.indexOf("?=", payloadStart)
        if (payloadEnd < 0) return null
        val charset = value.substring(start + 2, charsetEnd)
        if (charset.any { it.isWhitespace() }) return null
        return EncodedWord(charset, value[charsetEnd + 1], value.substring(payloadStart, payloadEnd), payloadEnd + 2)
    }

    /** The index just past the encoded word at [start], or null if there is none. */
    fun encodedWordEnd(value: String, start: Int): Int? = encodedWordAt(value, start)?.end

    /**
     * Decodes RFC 2047 encoded words (`=?UTF-8?B?...?=`) in a header value. Neighbouring words
     * with one charset are joined as bytes first, because some senders split a character
     * between two words.
     */
    fun decodeWords(value: String): String {
        if (!value.contains("=?")) return value
        val out = StringBuilder()
        val pending = ByteArrayOutputStream()
        var pendingCharset: Charset? = null
        fun flush() {
            pendingCharset?.let { out.append(String(pending.toByteArray(), it)) }
            pending.reset()
            pendingCharset = null
        }
        var i = 0
        while (i < value.length) {
            val start = value.indexOf("=?", i)
            if (start < 0) break
            val word = encodedWordAt(value, start)
            val bytes = word?.let { decodeWordPart(it.encoding, it.payload) }
            if (word == null || bytes == null) {
                // Not an encoded word: keep the text as it is.
                flush()
                val next = word?.end ?: (start + 2)
                out.append(value, i, next)
                i = next
                continue
            }
            val gap = value.substring(i, start)
            // Space between two encoded words only separates them and is not shown.
            if (pendingCharset == null || gap.isNotBlank()) {
                flush()
                out.append(gap)
            }
            val charset = charsetFor(word.charset)
            if (pendingCharset != charset) flush()
            pendingCharset = charset
            pending.write(bytes, 0, bytes.size)
            i = word.end
        }
        flush()
        out.append(value, i, value.length)
        return out.toString()
    }

    /** Decoded header text with control characters and line breaks flattened to spaces. */
    fun cleanHeaderText(value: String): String =
        decodeWords(value)
            .filter { it == '\t' || (it.code >= 0x20 && it.code !in 0x7f..0x9f && !isHiddenFormat(it)) }
            .replace(SPACES, " ")
            .trim()

    /** Parses an RFC 5322 Date header into epoch milliseconds, or null. */
    fun parseHeaderDate(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val clean = COMMENT.replace(value, " ").trim()
        return try {
            ZonedDateTime.parse(clean, HEADER_DATE).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    /** Parses an IMAP INTERNALDATE such as `17-Jul-2025 02:44:25 +0000`. */
    fun parseInternalDate(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            ZonedDateTime.parse(value.trim(), INTERNAL_DATE).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The date to show for a message. That is when the server got it, because the sender can write any
     * date. Mail that was moved from another provider got there much later than it was written, though.
     */
    fun messageDate(received: Long?, written: Long?): Long? =
        if (received != null && written != null && written in EARLIEST_DATE..(received - MOVED_AFTER_MS)) written else received ?: written

    fun collapse(text: String): String = text.replace(SPACES, " ").trim()

    // ---- Headers -------------------------------------------------------------------------

    private data class Split(val headerBytes: ByteArray, val bodyBytes: ByteArray)

    private fun splitHeaderBody(raw: ByteArray): Split {
        // A part may have no headers at all: it then starts with the blank line itself.
        if (raw.isNotEmpty() && raw[0] == 10.toByte()) return Split(ByteArray(0), raw.copyOfRange(1, raw.size))
        if (raw.size >= 2 && raw[0] == 13.toByte() && raw[1] == 10.toByte()) {
            return Split(ByteArray(0), raw.copyOfRange(2, raw.size))
        }
        val limit = minOf(raw.size, MAX_HEADER_BYTES)
        var i = 0
        while (i < limit) {
            if (i + 3 < raw.size && raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                return Split(raw.copyOfRange(0, i), raw.copyOfRange(i + 4, raw.size))
            }
            if (i + 1 < raw.size && raw[i] == 10.toByte() && raw[i + 1] == 10.toByte()) {
                return Split(raw.copyOfRange(0, i), raw.copyOfRange(i + 2, raw.size))
            }
            i++
        }
        return Split(raw.copyOfRange(0, limit), ByteArray(0))
    }

    private fun decodeHeaderBytes(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, WINDOWS_1252)
        }
    }

    private fun parseHeaderMap(headerBytes: ByteArray): Map<String, List<String>> {
        if (headerBytes.isEmpty()) return emptyMap()
        // Decode each header line on its own so one Latin-1 byte does not garble UTF-8 lines.
        val lines = headerBytes.toString(Charsets.ISO_8859_1).split('\n').map { raw ->
            decodeHeaderBytes(raw.trimEnd('\r').toByteArray(Charsets.ISO_8859_1))
        }
        val map = LinkedHashMap<String, MutableList<String>>()
        var currentName: String? = null
        var currentValue = StringBuilder()
        fun commit() {
            val name = currentName ?: return
            if (map.size < MAX_HEADERS) {
                val value = currentValue.toString().trim()
                map.getOrPut(name) { mutableListOf() }.apply { if (size < 8) add(value.take(32 * 1024)) }
            }
            currentName = null
            currentValue = StringBuilder()
        }
        for (line in lines) {
            if (line.isEmpty()) break
            if ((line.startsWith(" ") || line.startsWith("\t")) && currentName != null) {
                if (currentValue.length < 32 * 1024) currentValue.append(' ').append(line.trim())
                continue
            }
            commit()
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            currentName = line.substring(0, colon).trim().lowercase(Locale.US)
            currentValue.append(line.substring(colon + 1).trim())
        }
        commit()
        return map
    }

    private fun headersFrom(map: Map<String, List<String>>): ParsedHeaders {
        fun first(name: String): String = map[name]?.firstOrNull().orEmpty()
        val fromList = parseAddressHeader(first("from"))
        val from = fromList.firstOrNull()
        val to = parseAddressHeader(first("to"))
        val cc = parseAddressHeader(first("cc"))
        val date = parseHeaderDate(first("date"))
        return ParsedHeaders(
            subject = cleanHeaderText(first("subject")),
            // A From that is no address at all is still better than "Unknown sender".
            fromName = if (from != null) from.name else cleanHeaderText(first("from")).take(200),
            fromAddress = from?.address.orEmpty(),
            to = Addresses.formatList(to),
            cc = Addresses.formatList(cc),
            messageId = cleanMessageId(first("message-id")),
            inReplyTo = cleanMessageId(first("in-reply-to")),
            references = cleanReferences(first("references")),
            dateMillis = date,
            replyTo = Addresses.formatList(parseAddressHeader(first("reply-to"))),
            ownCopy = date != null && first(OutgoingMail.COPY_HEADER.lowercase(Locale.US)).toLongOrNull() == Math.floorDiv(date, 1000L),
        )
    }

    private fun parseAddressHeader(value: String): List<MailAddress> =
        Addresses.parseList(value).map { address ->
            address.copy(name = cleanHeaderText(address.name))
        }

    fun cleanMessageId(value: String): String {
        if (value.isBlank()) return ""
        val match = Regex("<[^<>\\s]{1,900}>").find(value)
        val candidate = match?.value ?: value.trim()
        return candidate.filter { it.code in 0x21..0x7e }.take(1000)
    }

    private fun cleanReferences(value: String): String {
        if (value.isBlank()) return ""
        val ids = Regex("<[^<>\\s]{1,900}>").findAll(value).map { it.value }.toList()
        return if (ids.isNotEmpty()) joinIds(ids, MAX_ID_CHARS) else cleanMessageId(value)
    }

    /**
     * Joins whole message ids up to [limit] characters, so no id is cut in the middle. When they
     * do not all fit, the first id (the start of the thread) and the newest ones are kept.
     */
    fun joinIds(ids: List<String>, limit: Int): String {
        val first = ids.firstOrNull()?.takeIf { it.length <= limit } ?: return ""
        var length = first.length
        val newest = ArrayDeque<String>()
        for (id in ids.drop(1).asReversed()) {
            if (length + 1 + id.length > limit) break
            length += 1 + id.length
            newest.addFirst(id)
        }
        return (listOf(first) + newest).joinToString(" ")
    }

    // ---- Bodies --------------------------------------------------------------------------

    /** One piece of the text, in the forms it was sent in. A form that was not sent is empty. */
    private class Section {
        val plain = StringBuilder()
        val html = StringBuilder()
    }

    private fun textOf(section: Section): String = HtmlSanitizer.toPlainText(section.html.toString())

    /**
     * Some senders put the plain and HTML forms of one text side by side without saying that they
     * are alternatives. Such a pair becomes one section, or the text would show twice.
     */
    private fun joinForms(acc: Accumulator) {
        val plainOnly = acc.sections.filter { it.plain.isNotBlank() && it.html.isBlank() }
        if (plainOnly.isEmpty()) return
        for (section in acc.sections.filter { it.html.isNotBlank() && it.plain.isBlank() }) {
            val html = textOf(section).filter { it.isLetterOrDigit() }
            for (other in plainOnly) {
                val plain = other.plain.filter { it.isLetterOrDigit() }.toString()
                if (plain.isEmpty() || other !in acc.sections || !html.contains(plain.take(200))) continue
                if (plain.length * 2 >= html.length) section.plain.append(other.plain)
                else if (!html.contains(plain)) continue
                acc.sections -= other
                break
            }
        }
    }

    /** The plain text of all sections in order. Empty when the message has only HTML. */
    private fun joinPlain(acc: Accumulator): String {
        if (acc.sections.none { it.plain.isNotBlank() }) return ""
        return acc.sections.map { section ->
            if (section.plain.isNotBlank()) section.plain.toString() else textOf(section)
        }.filter { it.isNotBlank() }.joinToString("\n") { it.trimEnd('\r', '\n') }.take(MAX_TEXT_CHARS)
    }

    /** The HTML of all sections in order. A section that is only plain text is put in between as text. */
    private fun joinHtml(acc: Accumulator): String {
        if (acc.sections.none { it.html.isNotBlank() }) return ""
        return acc.sections.joinToString("\n") { section ->
            if (section.html.isNotBlank()) section.html.toString() else HtmlSanitizer.fromPlainText(section.plain.toString())
        }
    }

    private class Accumulator(val wanted: Int = -1) {
        val attachments = mutableListOf<Attachment>()
        var wantedBytes: ByteArray? = null
        /**
         * The text, in the order it was sent. Mail with a picture or a list footer in the middle has
         * several sections. The HTML in them is cleaned last, when the pictures it shows are known.
         */
        val sections = mutableListOf<Section>()
        var textChars = 0
        var unsupported: String? = null
        var parts: Int = 0
        /** Pictures sent with the message and shown in its HTML: Content-ID to data address. */
        val pictures = mutableMapOf<String, String>()
        var pictureBytes = 0

        /** The same pictures as files. They come after all others in the list. */
        val shown = mutableListOf<Pair<Attachment, ByteArray>>()
    }

    private data class ContentType(val type: String, val params: Map<String, String>)

    private fun parseContentType(value: String?): ContentType {
        if (value.isNullOrBlank()) return ContentType("text/plain", emptyMap())
        val pieces = splitParameters(value)
        val type = pieces.firstOrNull()?.trim()?.lowercase(Locale.US).orEmpty().ifEmpty { "text/plain" }
        val params = LinkedHashMap<String, String>()
        for (piece in pieces.drop(1)) {
            val eq = piece.indexOf('=')
            if (eq <= 0) continue
            val key = piece.substring(0, eq).trim().lowercase(Locale.US)
            val raw = piece.substring(eq + 1).trim()
            params[key] = if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            } else {
                raw
            }
        }
        return ContentType(type, params)
    }

    private fun splitParameters(value: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var escaped = false
        for (ch in value) {
            when {
                escaped -> { current.append(ch); escaped = false }
                ch == '\\' && quoted -> { current.append(ch); escaped = true }
                ch == '"' -> { quoted = !quoted; current.append(ch) }
                ch == ';' && !quoted -> { out += current.toString(); current.clear() }
                else -> current.append(ch)
            }
        }
        out += current.toString()
        return out
    }

    /**
     * Reads one part and the parts in it. Inside multipart/alternative, [section] is what all forms
     * of the same text go into, and [oneForm] is set for its direct parts, where a second part of
     * the same type is only another version.
     */
    private fun walk(bytes: ByteArray, acc: Accumulator, depth: Int, section: Section? = null, oneForm: Boolean = false) {
        if (depth > MAX_DEPTH || acc.parts >= MAX_PARTS) return
        val split = splitHeaderBody(bytes)
        val headers = parseHeaderMap(split.headerBytes)
        val contentType = parseContentType(headers["content-type"]?.firstOrNull())
        val disposition = headers["content-disposition"]?.firstOrNull().orEmpty()
        val placement = parseContentType(disposition)
        val fileName = Attachments.fileName(placement.params, contentType.params)
        if (placement.type == "attachment") {
            addAttachment(acc, fileName, contentType.type, headers, split.bodyBytes)
            return
        }
        if (contentType.type == "multipart/encrypted" ||
            contentType.type == "application/pkcs7-mime" ||
            contentType.type == "application/x-pkcs7-mime"
        ) {
            if (acc.unsupported == null) acc.unsupported = ENCRYPTED_NOTICE
            return
        }
        if (contentType.type.startsWith("multipart/")) {
            val boundary = contentType.params["boundary"]
            if (boundary.isNullOrBlank() || boundary.length > 200) return
            val parts = splitMultipart(split.bodyBytes, boundary)
            val alternative = contentType.type == "multipart/alternative"
            val inner = if (alternative) section ?: Section().also { acc.sections += it } else section
            for ((index, part) in parts.withIndex()) {
                if (acc.parts >= MAX_PARTS) break
                if (contentType.type == "multipart/signed" && index > 0) break
                acc.parts++
                walk(part, acc, depth + 1, inner, alternative)
            }
            return
        }
        val isText = contentType.type == "text/plain" || contentType.type == "text/html"
        val hasText = acc.sections.any { it.plain.isNotBlank() || it.html.isNotBlank() }
        if (addPicture(acc, fileName, contentType.type, headers, split.bodyBytes)) return
        val isFile = when {
            isText -> hasText && fileName.isNotEmpty()
            fileName.isNotEmpty() || contentType.type == "text/calendar" -> true
            // Other nameless text is another form of the message, such as the AMP version.
            else -> !contentType.type.startsWith("text/")
        }
        if (isFile) {
            addAttachment(acc, fileName, contentType.type, headers, split.bodyBytes)
            return
        }
        if (split.bodyBytes.size > MAX_PART_BYTES) return
        val charset = contentType.params["charset"] ?: contentType.params["charset*"]
        when (contentType.type) {
            "text/plain" -> {
                val text = decodeBody(split.bodyBytes, headers, charset)
                if (text.contains("-----BEGIN PGP MESSAGE-----")) {
                    if (acc.unsupported == null) acc.unsupported = ENCRYPTED_NOTICE
                    return
                }
                val flowed = contentType.params["format"].equals("flowed", ignoreCase = true)
                val delSp = contentType.params["delsp"].equals("yes", ignoreCase = true)
                keepText(acc, section, oneForm, if (flowed) joinFlowed(text, delSp) else text) { it.plain }
            }
            "text/html" -> keepText(acc, section, oneForm, decodeBody(split.bodyBytes, headers, charset)) { it.html }
            else -> Unit
        }
    }

    /** Adds text to [section], or as a section of its own. All text together has a size limit. */
    private fun keepText(acc: Accumulator, section: Section?, oneForm: Boolean, text: String, form: (Section) -> StringBuilder) {
        val room = MAX_PART_BYTES - acc.textChars
        if (text.isBlank() || room <= 0) return
        val target = form(section ?: Section().also { acc.sections += it })
        if (oneForm && target.isNotBlank()) return
        if (target.isNotEmpty()) target.append('\n')
        target.append(text, 0, minOf(text.length, room))
        acc.textChars += minOf(text.length, room)
    }

    /**
     * Keeps a picture that the HTML shows in place, such as a pasted screenshot. False when it is
     * not one, or when it is too big to store inside the HTML; it is then listed as a file.
     */
    private fun addPicture(acc: Accumulator, name: String, type: String, headers: Map<String, List<String>>, body: ByteArray): Boolean {
        val id = headers["content-id"]?.firstOrNull()?.trim()?.trim('<', '>').orEmpty()
        if (id.isEmpty() || type !in HtmlSanitizer.PICTURE_TYPES) return false
        // The ID has to match exactly, because the HTML is given its pictures by that ID.
        val shown = Regex("(?i:src\\s*+=\\s*+[\"']?+\\s*+cid:)" + Regex.escape(id))
        if (acc.sections.none { shown.containsMatchIn(it.html) }) return false
        val bytes = decodeFile(headers, body)
        if (bytes.isEmpty() || acc.pictureBytes + bytes.size > MAX_PICTURE_BYTES) return false
        acc.pictureBytes += bytes.size
        acc.shown += Attachments.create(name.ifEmpty { "picture." + type.substringAfter('/') }, type, bytes.size.toLong()).copy(inText = true) to bytes
        acc.pictures[id] = "data:$type;base64," + Base64.getEncoder().encodeToString(bytes)
        return true
    }

    private fun decodeFile(headers: Map<String, List<String>>, body: ByteArray): ByteArray = when (transferEncoding(headers)) {
        "base64" -> decodeBase64Body(String(body, Charsets.ISO_8859_1))
        "quoted-printable" -> decodeQuotedPrintable(body, body.size)
        else -> body
    }

    private fun addAttachment(acc: Accumulator, name: String, type: String, headers: Map<String, List<String>>, body: ByteArray) {
        if (acc.attachments.size == acc.wanted) acc.wantedBytes = decodeFile(headers, body)
        // Every four base64 characters stand for three bytes. That is close enough to show.
        val size = if (transferEncoding(headers) == "base64") body.count { it > 32 } * 3L / 4 else body.size.toLong()
        acc.attachments += Attachments.create(name, type, size)
    }

    private fun transferEncoding(headers: Map<String, List<String>>): String =
        headers["content-transfer-encoding"]?.firstOrNull()?.trim()?.lowercase(Locale.US).orEmpty()

    /**
     * Joins the lines of a paragraph that the sender's app wrapped (RFC 3676). Such a line ends with a
     * space, and with [delSp] that space is not part of the text. Quoted lines stay quoted.
     */
    internal fun joinFlowed(text: String, delSp: Boolean): String {
        val out = StringBuilder(text.length)
        // How deep the paragraph that still goes on is quoted, or -1 when none does.
        var open = -1
        for (raw in text.replace("\r\n", "\n").split('\n')) {
            val depth = raw.indexOfFirst { it != '>' }.let { if (it < 0) raw.length else it }
            var line = raw.substring(depth)
            // A space in front only protects the line from being taken for something else.
            if (line.startsWith(" ")) line = line.substring(1)
            val goesOn = line.endsWith(" ") && line != "-- "
            if (open != depth || line == "-- ") {
                if (out.isNotEmpty()) out.append('\n')
                if (depth > 0) out.append(">".repeat(depth)).append(' ')
            }
            out.append(if (goesOn && delSp) line.dropLast(1) else line)
            open = if (goesOn) depth else -1
        }
        return out.toString()
    }

    private fun decodeBody(body: ByteArray, headers: Map<String, List<String>>, charset: String?): String {
        val decoded: ByteArray = when (transferEncoding(headers)) {
            "base64" -> decodeBase64Body(String(body, Charsets.ISO_8859_1))
            "quoted-printable" -> decodeQuotedPrintable(body)
            else -> body
        }
        val limited = if (decoded.size > MAX_PART_BYTES) decoded.copyOf(MAX_PART_BYTES) else decoded
        return decodeText(limited, charset)
    }

    /**
     * Reads text in the character set the sender names. Without a name, or with one that says plain ASCII
     * although the text is not, UTF-8 is tried and then Windows-1252, which is what such mail nearly always is.
     */
    private fun decodeText(bytes: ByteArray, name: String?): String {
        val key = name?.substringBefore('*')?.trim()?.lowercase(Locale.US).orEmpty()
        val label = key.ifEmpty { META_CHARSET.find(String(bytes, 0, minOf(bytes.size, 1024), Charsets.ISO_8859_1))?.groupValues?.get(1)?.lowercase(Locale.US).orEmpty() }
        if (label.isNotEmpty() && label !in ASCII_NAMES && charsetOrNull(label) != null) return String(bytes, charsetFor(label))
        return String(bytes, if (isUtf8(bytes)) Charsets.UTF_8 else WINDOWS_1252)
    }

    /** True when [bytes] are UTF-8. The last character may be cut off, as in the start of a big message. */
    private fun isUtf8(bytes: ByteArray): Boolean {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        return !decoder.decode(ByteBuffer.wrap(bytes), CharBuffer.allocate(bytes.size + 1), false).isError
    }

    private fun sanitizePlainText(text: String): String = buildString(text.length) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '\r' -> { if (i + 1 < text.length && text[i + 1] == '\n') i++; append('\n') }
                ch == '\n' || ch == '\t' -> append(ch)
                ch.code < 0x20 || ch.code == 0x7f -> Unit
                isHiddenFormat(ch) -> Unit
                Character.getType(ch) == Character.CONTROL.toInt() -> append(' ')
                else -> append(ch)
            }
            i++
        }
    }

    /**
     * True for invisible characters that are dropped: soft hyphens, zero-width spaces and the
     * direction overrides that can disguise a name or address. The joiners that Persian, Indic
     * scripts and emoji need, and the plain left-to-right and right-to-left marks, are kept.
     */
    fun isHiddenFormat(ch: Char): Boolean =
        Character.getType(ch) == Character.FORMAT.toInt() && ch !in '\u200C'..'\u200F'

    internal fun charsetFor(name: String?): Charset {
        val key = name?.substringBefore('*')?.trim()?.lowercase(Locale.US).orEmpty()
        val known: Charset? = when (key) {
            "", "utf-8", "utf8" -> Charsets.UTF_8
            // Every ASCII text is also UTF-8, and some senders say ASCII for both.
            "us-ascii", "ascii" -> Charsets.UTF_8
            // Many senders say Latin-1 for Windows-1252, which has the curly quotes and the euro sign.
            "iso-8859-1", "latin1", "latin-1" -> WINDOWS_1252
            "iso-8859-2" -> charsetOrNull("ISO-8859-2")
            "iso-8859-15" -> charsetOrNull("ISO-8859-15")
            "windows-1251" -> charsetOrNull("windows-1251")
            "windows-1252" -> charsetOrNull("windows-1252")
            "koi8-r" -> charsetOrNull("KOI8-R")
            "shift_jis", "shift-jis", "sjis" -> charsetOrNull("Shift_JIS")
            "euc-jp" -> charsetOrNull("EUC-JP")
            "gb2312", "gbk" -> charsetOrNull("GBK")
            "big5" -> charsetOrNull("Big5")
            "ks_c_5601-1987", "ks_c_5601", "euc-kr" -> charsetOrNull("windows-949") ?: charsetOrNull("EUC-KR")
            "iso-8859-8-i", "iso-8859-8-e" -> charsetOrNull("ISO-8859-8")
            // Every other charset the phone knows, such as ISO-2022-JP or windows-1250.
            else -> charsetOrNull(key)
        }
        return known ?: Charsets.UTF_8
    }

    private fun charsetOrNull(name: String): Charset? = try {
        Charset.forName(name)
    } catch (_: Exception) {
        null
    }

    private fun decodeWordPart(encoding: Char, payload: String): ByteArray? = when (encoding) {
        'B', 'b' -> decodeBase64(payload)
        'Q', 'q' -> decodeQWord(payload)
        else -> null
    }

    private fun decodeQWord(text: String): ByteArray {
        val out = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '_') {
                out.write(' '.code)
                i++
            } else if (ch == '=' && i + 2 < text.length) {
                val hi = hex(text[i + 1])
                val lo = hex(text[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo)
                    i += 3
                } else {
                    out.write(ch.code)
                    i++
                }
            } else {
                out.write(ch.code and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }

    /** Base64 that tolerates missing padding and whitespace, but refuses nonsense. */
    fun decodeBase64(text: String): ByteArray? {
        val cleaned = buildString(text.length) {
            for (ch in text) {
                when (ch) {
                    ' ', '\t', '\r', '\n' -> Unit
                    in 'A'..'Z', in 'a'..'z', in '0'..'9', '+', '/', '=' -> append(ch)
                    else -> return null
                }
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)
        val body = cleaned.trimEnd('=')
        if (body.length % 4 == 1) return null
        val padded = body + "=".repeat((4 - body.length % 4) % 4)
        return try {
            Base64.getDecoder().decode(padded)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Decodes a base64 body. Some mailing lists add a plain-text footer after the base64 text;
     * decoding stops there and the footer is kept as it is. Returns nothing if the body does
     * not start with base64.
     */
    private fun decodeBase64Body(text: String): ByteArray {
        decodeBase64(text)?.let { return it }
        val encoded = StringBuilder()
        var at = 0
        while (at < text.length) {
            val lineEnd = text.indexOf('\n', at).let { if (it < 0) text.length else it }
            val line = text.substring(at, lineEnd).trim()
            val isBase64 = line.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
            // Padding ends the data, so any text after it is not base64 either.
            if (line.isNotEmpty() && (!isBase64 || encoded.endsWith("="))) break
            encoded.append(line)
            at = lineEnd + 1
        }
        val body = encoded.trimEnd('=')
        // A cut-off last character carries no whole byte.
        val decoded = decodeBase64(body.substring(0, body.length - if (body.length % 4 == 1) 1 else 0))
        if (decoded == null || decoded.isEmpty()) return ByteArray(0)
        if (at >= text.length) return decoded
        return decoded + "\n".toByteArray() + text.substring(at).toByteArray(Charsets.ISO_8859_1)
    }

    private fun decodeQuotedPrintable(body: ByteArray, limit: Int = MAX_PART_BYTES): ByteArray {
        val out = ByteArrayOutputStream(body.size)
        var i = 0
        while (i < body.size) {
            val b = body[i].toInt() and 0xFF
            if (b == '='.code) {
                if (i + 2 < body.size && body[i + 1] == 13.toByte() && body[i + 2] == 10.toByte()) {
                    i += 3
                    continue
                }
                if (i + 1 < body.size && body[i + 1] == 10.toByte()) {
                    i += 2
                    continue
                }
                if (i + 2 < body.size) {
                    val hi = hex(body[i + 1].toInt().toChar())
                    val lo = hex(body[i + 2].toInt().toChar())
                    if (hi >= 0 && lo >= 0) {
                        out.write(hi * 16 + lo)
                        i += 3
                        continue
                    }
                }
            }
            if (out.size() < limit) out.write(b)
            i++
        }
        return out.toByteArray()
    }

    private fun hex(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'A'..'F' -> ch - 'A' + 10
        in 'a'..'f' -> ch - 'a' + 10
        else -> -1
    }

    /** Splits a multipart body at lines `--boundary` and `--boundary--`, up to [MAX_PARTS]. */
    private fun splitMultipart(body: ByteArray, boundary: String): List<ByteArray> {
        val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
        val closing = "--$boundary--".toByteArray(Charsets.ISO_8859_1)
        val parts = mutableListOf<ByteArray>()
        var partStart = -1
        var pos = 0
        while (pos <= body.size) {
            var lineEnd = pos
            while (lineEnd < body.size && body[lineEnd] != 10.toByte()) lineEnd++
            val next = if (lineEnd < body.size) lineEnd + 1 else body.size
            var contentEnd = lineEnd
            if (contentEnd > pos && body[contentEnd - 1] == 13.toByte()) contentEnd--
            var trimmedEnd = contentEnd
            while (trimmedEnd > pos && (body[trimmedEnd - 1] == 32.toByte() || body[trimmedEnd - 1] == 9.toByte())) trimmedEnd--
            val length = trimmedEnd - pos
            val isDelimiter = length == delimiter.size && startsWithAt(body, pos, delimiter)
            val isClosing = length == closing.size && startsWithAt(body, pos, closing)
            if (isDelimiter || isClosing) {
                if (partStart >= 0) {
                    var end = pos
                    if (end >= partStart + 2 && body[end - 2] == 13.toByte() && body[end - 1] == 10.toByte()) {
                        end -= 2
                    } else if (end >= partStart + 1 && body[end - 1] == 10.toByte()) {
                        end -= 1
                    }
                    if (end >= partStart) {
                        parts += body.copyOfRange(partStart, end)
                        if (parts.size >= MAX_PARTS) return parts
                    }
                }
                if (isClosing) {
                    partStart = -1
                    break
                }
                partStart = next
            }
            if (lineEnd >= body.size) break
            pos = next
        }
        if (partStart in 0 until body.size && parts.size < MAX_PARTS) parts += body.copyOfRange(partStart, body.size)
        return parts
    }

    private fun startsWithAt(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset + prefix.size > data.size) return false
        for (i in prefix.indices) if (data[offset + i] != prefix[i]) return false
        return true
    }
}
