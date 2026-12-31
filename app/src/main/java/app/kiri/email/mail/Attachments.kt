package app.kiri.email.mail

import java.io.ByteArrayOutputStream

/**
 * A file sent with a message. For received mail only this is stored; the file stays on the server.
 * [inText] marks a picture that the message shows in its text.
 */
data class Attachment(val name: String, val type: String, val sizeBytes: Long, val inText: Boolean = false)

/**
 * A file to send. [read] hands over its bytes in order, in pieces whose length is a multiple of 57
 * except the last. That is one line of base64, so each piece can be encoded by itself.
 */
class OutgoingFile(val info: Attachment, val read: ((ByteArray) -> Unit) -> Unit)

/** Reads attachment names safely and keeps the list as text for the database. */
object Attachments {
    private const val MAX_NAME_CHARS = 120

    /** Follows the type of a picture shown in the text. No type can hold it. */
    private const val IN_TEXT = ";shown"

    /** The most that the files of one message can be together. Base64 makes it 25 MB, a common limit. */
    const val MAX_TOTAL_BYTES = 18_000_000L
    const val MAX_FILES = 20

    /** How much of a message is not files: its text, the headers and some room to spare. */
    private const val TEXT_ROOM_BYTES = 200_000L

    /** How big the files of one message can be when the mail server takes messages up to [serverLimit]. */
    fun roomFor(serverLimit: Long?): Long =
        if (serverLimit == null) MAX_TOTAL_BYTES else ((serverLimit - TEXT_ROOM_BYTES) / 78 * 57).coerceIn(0, MAX_TOTAL_BYTES)

    /** Bytes per stored piece of a file: a multiple of 57, and small enough for one database row. */
    const val PIECE_BYTES = 57 * 4_000
    private val TYPE = Regex("^[a-z0-9][a-z0-9.+-]{0,60}/[a-z0-9][a-z0-9.+-]{0,80}$")
    private val UNSAFE = Regex("[\\\\/:*?\"<>|]")

    /** Makes an entry with a name that is safe to save and a type that is safe to hand to Android. */
    fun create(name: String, type: String, sizeBytes: Long): Attachment {
        val safeType = type.takeIf { TYPE.matches(it) } ?: "application/octet-stream"
        val fallback = when (safeType) {
            "text/calendar" -> "invite.ics"
            "message/rfc822" -> "message.eml"
            else -> "attachment"
        }
        return Attachment(safeName(name).ifEmpty { fallback }, safeType, maxOf(0L, sizeBytes))
    }

    /**
     * Removes everything that could make a name point elsewhere or look like another file type:
     * folder separators, leading dots, control characters and direction overrides.
     */
    fun safeName(name: String): String {
        val clean = MimeParser.cleanHeaderText(name).replace(UNSAFE, "_").trim().trimStart('.').trimEnd('.', ' ')
        if (clean.length <= MAX_NAME_CHARS) return clean
        val ending = clean.substringAfterLast('.', "").takeIf { it.length in 1..10 }?.let { ".$it" }.orEmpty()
        return clean.take(MAX_NAME_CHARS - ending.length) + ending
    }

    /** The file name from Content-Disposition or Content-Type, in any of the forms RFC 2231 allows. */
    fun fileName(disposition: Map<String, String>, contentType: Map<String, String>): String =
        parameter(disposition, "filename").ifEmpty { parameter(contentType, "name") }

    private fun parameter(params: Map<String, String>, key: String): String {
        params["$key*"]?.let { return decodeExtended(it) }
        params[key]?.let { return it }
        // A long name can be cut into numbered pieces: name*0, name*1* and so on.
        val pieces = generateSequence(0) { it + 1 }.take(64)
            .map { params["$key*$it*"] ?: params["$key*$it"] }.takeWhile { it != null }.joinToString("")
        return if (params.containsKey("$key*0*")) decodeExtended(pieces) else pieces
    }

    /** Decodes `charset'language'text%20with%20escapes`. */
    private fun decodeExtended(value: String): String {
        val parts = value.split('\'', limit = 3)
        val text = if (parts.size == 3) parts[2] else value
        val out = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            val code = if (text[i] == '%' && i + 2 < text.length) text.substring(i + 1, i + 3).toIntOrNull(16) else null
            if (code != null) {
                out.write(code)
                i += 3
            } else {
                out.write(text[i].toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return String(out.toByteArray(), MimeParser.charsetFor(parts.first().takeIf { parts.size == 3 }))
    }

    /** One line per file. The name comes last and cannot hold a line break. */
    fun encode(list: List<Attachment>): String = list.joinToString("\n") { "${it.sizeBytes}|${it.type}${if (it.inText) IN_TEXT else ""}|${it.name}" }

    fun decode(text: String): List<Attachment> = text.split('\n').mapNotNull { line ->
        val parts = line.split('|', limit = 3)
        val size = parts[0].toLongOrNull()
        if (parts.size < 3 || size == null) null else Attachment(parts[2], parts[1].removeSuffix(IN_TEXT), size, inText = parts[1].endsWith(IN_TEXT))
    }
}
