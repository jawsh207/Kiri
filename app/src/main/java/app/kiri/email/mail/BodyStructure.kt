package app.kiri.email.mail

import java.io.ByteArrayOutputStream
import java.util.Locale

/** One file in a message as the server describes it: where it is, and how it is encoded. */
data class MailPart(val section: String, val encoding: String, val encodedBytes: Long, val info: Attachment)

/**
 * Reads the BODYSTRUCTURE that an IMAP server gives for a message. It names all parts, so the files
 * of a big message can be listed and loaded one by one without the rest of it.
 */
object BodyStructure {
    private const val MAX_DEPTH = 50
    private const val MAX_FILES = 200

    /**
     * The files in the answer [text], in the order they were sent. [literals] are strings the server
     * sent apart from the text, and [literalAt] is where each belongs in it. Null when it makes no sense.
     */
    fun files(text: String, literalAt: List<Int> = emptyList(), literals: List<ByteArray> = emptyList()): List<MailPart>? {
        val start = text.indexOf("BODYSTRUCTURE", ignoreCase = true)
        if (start < 0) return null
        val root = try {
            Reader(text, start + "BODYSTRUCTURE".length, literalAt, literals).value(0) as? List<*>
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        val out = Found()
        walk(root, "", out, 0)
        return out.files
    }

    private class Found {
        val files = mutableListOf<MailPart>()
        var hasText = false
    }

    private fun walk(node: List<*>, section: String, out: Found, depth: Int) {
        if (depth > MAX_DEPTH || out.files.size >= MAX_FILES || node.isEmpty()) return
        if (node.first() is List<*>) {
            val children = node.takeWhile { it is List<*> }.map { it as List<*> }
            val kind = lower(node.getOrNull(children.size))
            // The same rules as in MimeParser: nothing in an encrypted part can be read, and the
            // second part of a signed one is only the signature.
            if (kind == "encrypted") return
            for ((index, child) in children.withIndex()) {
                if (kind == "signed" && index > 0) break
                walk(child, if (section.isEmpty()) "${index + 1}" else "$section.${index + 1}", out, depth + 1)
            }
            return
        }
        val type = "${lower(node[0])}/${lower(node.getOrNull(1))}"
        // Text parts also give their lines, and attached messages their own envelope, body and lines.
        val extra = when {
            type.startsWith("text/") -> 8
            type == "message/rfc822" || type == "message/global" -> 10
            else -> 7
        }
        val disposition = node.getOrNull(extra + 1) as? List<*>
        val name = Attachments.fileName(parameters(disposition?.getOrNull(1)), parameters(node.getOrNull(2)))
        val isAttached = lower(disposition?.firstOrNull()) == "attachment"
        val isText = type == "text/plain" || type == "text/html"
        val isFile = when {
            isAttached -> true
            type == "application/pkcs7-mime" || type == "application/x-pkcs7-mime" -> false
            isText -> out.hasText && name.isNotEmpty()
            name.isNotEmpty() || type == "text/calendar" -> true
            else -> !type.startsWith("text/")
        }
        if (!isFile) {
            if (isText) out.hasText = true
            return
        }
        val encoding = lower(node.getOrNull(5))
        val encoded = (node.getOrNull(6) as? String)?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
        // A line of base64 has 76 characters and a line break for 57 bytes.
        val size = if (encoding == "base64") encoded * 57 / 78 else encoded
        out.files += MailPart(section.ifEmpty { "1" }, encoding, encoded, Attachments.create(name, type, size))
    }

    private fun lower(value: Any?): String = (value as? String)?.trim()?.lowercase(Locale.US).orEmpty()

    private fun parameters(value: Any?): Map<String, String> =
        (value as? List<*>).orEmpty().chunked(2).mapNotNull { pair ->
            val text = pair.getOrNull(1) as? String
            if (text == null) null else lower(pair[0]) to text
        }.toMap()

    /** Reads the nested lists, strings and NILs of an IMAP answer. */
    private class Reader(private val text: String, private var at: Int, private val literalAt: List<Int>, private val literals: List<ByteArray>) {
        private var nextLiteral = literalAt.count { it < at }

        fun value(depth: Int): Any? {
            require(depth <= MAX_DEPTH)
            while (at < text.length && text[at] == ' ' && literalAt.getOrNull(nextLiteral) != at) at++
            if (literalAt.getOrNull(nextLiteral) == at) return String(literals[nextLiteral++], Charsets.UTF_8)
            require(at < text.length)
            return when (text[at]) {
                '(' -> {
                    at++
                    val items = mutableListOf<Any?>()
                    while (true) {
                        while (at < text.length && text[at] == ' ' && literalAt.getOrNull(nextLiteral) != at) at++
                        if (literalAt.getOrNull(nextLiteral) != at) {
                            require(at < text.length)
                            if (text[at] == ')') break
                        }
                        items += value(depth + 1)
                    }
                    at++
                    items
                }
                '"' -> quoted()
                ')' -> throw IllegalArgumentException("Unexpected end of list")
                else -> {
                    val start = at
                    while (at < text.length && text[at] !in " ()\"") at++
                    text.substring(start, at).takeUnless { it.equals("NIL", ignoreCase = true) }
                }
            }
        }

        private fun quoted(): String {
            val out = StringBuilder()
            at++
            while (true) {
                require(at < text.length)
                when (val char = text[at++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(at < text.length)
                        out.append(text[at++])
                    }
                    else -> out.append(char)
                }
            }
        }
    }
}

/** Decodes a part of a message while it arrives, whatever the places where it is cut. */
class PartDecoder(encoding: String, private val out: (ByteArray) -> Unit) {
    private val kind = encoding.trim().lowercase(Locale.US)
    private var bits = 0
    private var count = 0
    private var rest = ByteArray(0)

    fun write(bytes: ByteArray) {
        val decoded = when (kind) {
            "base64" -> base64(bytes)
            "quoted-printable" -> quotedPrintable(rest + bytes, last = false)
            else -> bytes
        }
        if (decoded.isNotEmpty()) out(decoded)
    }

    fun finish() {
        val decoded = when (kind) {
            "base64" -> ByteArrayOutputStream().also(::endGroup).toByteArray()
            "quoted-printable" -> quotedPrintable(rest, last = true)
            else -> return
        }
        if (decoded.isNotEmpty()) out(decoded)
    }

    private fun base64(bytes: ByteArray): ByteArray {
        val decoded = ByteArrayOutputStream(bytes.size / 4 * 3 + 3)
        for (byte in bytes) {
            val value = when (val char = byte.toInt().toChar()) {
                in 'A'..'Z' -> char - 'A'
                in 'a'..'z' -> char - 'a' + 26
                in '0'..'9' -> char - '0' + 52
                '+' -> 62
                '/' -> 63
                '=' -> {
                    endGroup(decoded)
                    continue
                }
                else -> continue
            }
            bits = (bits shl 6) or value
            if (++count == 4) {
                decoded.write(bits shr 16)
                decoded.write(bits shr 8)
                decoded.write(bits)
                bits = 0
                count = 0
            }
        }
        return decoded.toByteArray()
    }

    /** Writes what an incomplete group of four characters holds. */
    private fun endGroup(decoded: ByteArrayOutputStream) {
        if (count == 2) decoded.write(bits shr 4)
        if (count == 3) {
            decoded.write(bits shr 10)
            decoded.write(bits shr 2)
        }
        bits = 0
        count = 0
    }

    private fun quotedPrintable(bytes: ByteArray, last: Boolean): ByteArray {
        val decoded = ByteArrayOutputStream(bytes.size)
        var i = 0
        rest = ByteArray(0)
        while (i < bytes.size) {
            if (bytes[i] != '='.code.toByte()) {
                decoded.write(bytes[i++].toInt())
                continue
            }
            if (i + 2 >= bytes.size && !last && !(i + 1 < bytes.size && bytes[i + 1] == '\n'.code.toByte())) {
                rest = bytes.copyOfRange(i, bytes.size)
                break
            }
            val first = bytes.getOrNull(i + 1)?.toInt()?.toChar()
            val second = bytes.getOrNull(i + 2)?.toInt()?.toChar()
            val high = first?.digitToIntOrNull(16)
            val low = second?.digitToIntOrNull(16)
            when {
                // A line that goes on in the next one.
                first == null -> i++
                first == '\n' -> i += 2
                first == '\r' -> i += if (second == '\n') 3 else 2
                high != null && low != null -> {
                    decoded.write(high * 16 + low)
                    i += 3
                }
                else -> decoded.write(bytes[i++].toInt())
            }
        }
        return decoded.toByteArray()
    }
}
