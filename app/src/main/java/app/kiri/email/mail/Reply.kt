package app.kiri.email.mail

import app.kiri.email.data.Account
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.ForwardSource
import app.kiri.email.data.FullMessage
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Builds the starting fields for a reply or a forward. Quoted text is plain text, never HTML. */
object Reply {
    private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.getDefault())
    private const val MAX_QUOTE_CHARS = 12_000
    private const val MAX_FORWARD_CHARS = 200_000
    private const val LONG_FORWARD_CHARS = 10_000

    fun seed(message: FullMessage, account: Account, all: Boolean): ComposeSeed {
        val summary = message.summary
        val me = account.email.lowercase(Locale.US)
        val sentByMe = summary.folder == Folder.Sent
        val toList = Addresses.parseList(summary.to)
        val ccList = Addresses.parseList(summary.cc)
        // The sender can ask for replies at another address, as contact forms, ticket systems
        // and some lists do. An address of your own there is no use, so From is used instead.
        val replyTo = Addresses.parseList(summary.replyTo).filter { it.address.lowercase(Locale.US) != me }
        // A reply to your own Sent copy goes to its recipients, not back to you.
        val sender = if (sentByMe) {
            toList.ifEmpty { ccList }
        } else if (replyTo.isNotEmpty()) {
            replyTo.distinctBy { it.address.lowercase(Locale.US) }
        } else {
            if (summary.fromAddress.isNotBlank()) listOf(MailAddress(summary.fromName, summary.fromAddress)) else emptyList()
        }
        val primaryKeys = sender.map { it.address.lowercase(Locale.US) }.toSet()
        val cc = if (!all) emptyList() else {
            val pool = if (sentByMe) ccList else toList + ccList
            pool
                // An address Kiri cannot send to would block the whole reply.
                .filter { Addresses.isValid(it.address) && it.address.lowercase(Locale.US) != me && it.address.lowercase(Locale.US) !in primaryKeys }
                .distinctBy { it.address.lowercase(Locale.US) }
        }
        val subject = if (summary.subject.startsWith("Re:", ignoreCase = true)) summary.subject else "Re: ${summary.subject}".trim()
        val from = summary.fromName.ifBlank { summary.fromAddress.ifBlank { "someone" } }
        val whenText = if (summary.dateMillis > 0) DATE.format(Instant.ofEpochMilli(summary.dateMillis).atZone(ZoneId.systemDefault())) else "an earlier date"
        val quoteBody = message.bodyText.trimEnd().take(MAX_QUOTE_CHARS)
        val quoted = quoteBody.lines().joinToString("\n") { line -> if (line.isEmpty()) ">" else "> $line" }
        val body = "\n\nOn $whenText, $from wrote:\n$quoted\n"
        val references = listOf(summary.references, summary.messageId).filter { it.isNotBlank() }.joinToString(" ")
        return ComposeSeed(
            to = Addresses.formatList(sender),
            cc = Addresses.formatList(cc),
            subject = subject,
            body = body,
            inReplyTo = summary.messageId,
            references = references,
        )
    }

    /**
     * The text of a message to pass on to someone else. With [withFiles] the compose screen adds its
     * files. Without, they are only named.
     */
    fun forward(message: FullMessage, withFiles: Boolean): ComposeSeed {
        val summary = message.summary
        val subject = if (Regex("^fwd?:", RegexOption.IGNORE_CASE).containsMatchIn(summary.subject)) summary.subject else "Fwd: ${summary.subject}".trim()
        val from = MailAddress(summary.fromName, summary.fromAddress).takeIf { it.address.isNotBlank() }?.format() ?: summary.fromName
        val body = buildString {
            append("\n\n---------- Forwarded message ----------\n")
            append("From: ").append(from).append('\n')
            if (summary.dateMillis > 0) append("Date: ").append(DATE.format(Instant.ofEpochMilli(summary.dateMillis).atZone(ZoneId.systemDefault()))).append('\n')
            append("Subject: ").append(summary.subject).append('\n')
            if (summary.to.isNotBlank()) append("To: ").append(summary.to).append('\n')
            if (summary.cc.isNotBlank()) append("Cc: ").append(summary.cc).append('\n')
            if (message.attachments.isNotEmpty() && !withFiles) append("Files not included: ").append(message.attachments.joinToString(", ") { it.name }).append('\n')
            append('\n').append(message.bodyText.trimEnd().take(MAX_FORWARD_CHARS)).append('\n')
        }
        // A text field works through all it holds at every key press, so a long text is kept beside it.
        val long = body.length > LONG_FORWARD_CHARS
        return ComposeSeed(subject = subject, body = if (long) "" else body, quote = if (long) body else "", filesOf = ForwardSource(summary.id, summary.accountId, summary.messageId).encode()
            .takeIf { withFiles && message.attachments.isNotEmpty() })
    }
}

/** Finds web and email addresses in plain text, so they can be tapped. */
object TextLinks {
    /** Where a link is in the text, and what it opens. */
    data class Link(val start: Int, val end: Int, val url: String)

    private const val MAX_LINKS = 500

    /** How many places that look like a link are tried, so that odd text cannot take forever. */
    private const val MAX_TRIED = 2_000
    private val PATTERN = Regex(
        "(?<![\\p{L}\\p{N}_@./-])(?:https?://[^\\s<>\"]{1,2000}|www\\.[^\\s<>\"]{1,2000}|[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\\.[A-Za-z0-9-]{1,63}){1,8})",
        RegexOption.IGNORE_CASE,
    )

    fun find(text: String): List<Link> = PATTERN.findAll(text).take(MAX_TRIED).mapNotNull { match ->
        val shown = trimEnd(match.value)
        val url = when {
            shown.startsWith("http", ignoreCase = true) && "://" in shown -> shown
            shown.startsWith("www.", ignoreCase = true) -> "https://$shown"
            else -> "mailto:$shown"
        }
        if (HtmlSanitizer.isSafeLink(url)) Link(match.range.first, match.range.first + shown.length, url) else null
    }.take(MAX_LINKS).toList()

    /** Leaves out the punctuation of the sentence around a link, but keeps brackets that belong to it. */
    private fun trimEnd(raw: String): String {
        var end = raw.length
        // How many more brackets close than open, up to [end].
        val extra = mutableMapOf(')' to 0, ']' to 0, '}' to 0)
        for (char in raw) when (char) {
            ')', ']', '}' -> extra[char] = extra.getValue(char) + 1
            '(' -> extra[')'] = extra.getValue(')') - 1
            '[' -> extra[']'] = extra.getValue(']') - 1
            '{' -> extra['}'] = extra.getValue('}') - 1
        }
        while (end > 0) {
            val last = raw[end - 1]
            val count = extra[last]
            if (if (count == null) last !in ".,;:!?'*_" else count <= 0) break
            if (count != null) extra[last] = count - 1
            end--
        }
        return raw.substring(0, end)
    }
}

/** Reads a `mailto:` link into compose fields. Unsafe or oversized links return null. */
object Mailto {
    private const val MAX_BODY = 10_000
    private const val MAX_SUBJECT = 900

    fun parse(url: String): ComposeSeed? {
        if (!HtmlSanitizer.isSafeLink(url) || !url.startsWith("mailto:", ignoreCase = true)) return null
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        // mailto is an opaque URI, so the query lives inside the scheme-specific part, not rawQuery.
        // Use the raw form so percent escapes are decoded exactly once below.
        val specific = uri.rawSchemeSpecificPart
        val to = decodeCsv(specific.substringBefore('?')).filter { Addresses.isValid(it) }
        var cc = emptyList<String>()
        var bcc = emptyList<String>()
        var subject = ""
        var body = ""
        val query = specific.substringAfter('?', "")
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val key = decode(pair.substringBefore('=')).lowercase(Locale.US)
            val value = pair.substringAfter('=', "")
            when (key) {
                "subject" -> subject = clean(decode(value)).take(MAX_SUBJECT)
                "body" -> body = decode(value).replace("\r\n", "\n").replace('\r', '\n').take(MAX_BODY)
                "cc" -> cc = decodeCsv(value).filter { Addresses.isValid(it) }
                "bcc" -> bcc = decodeCsv(value).filter { Addresses.isValid(it) }
            }
        }
        return ComposeSeed(
            to = to.joinToString(", "),
            cc = cc.joinToString(", "),
            bcc = bcc.joinToString(", "),
            subject = subject,
            body = body,
        )
    }

    private fun decodeCsv(raw: String): List<String> =
        raw.split(',').map { decode(it).trim() }.filter { it.isNotEmpty() }.distinct()

    private fun decode(value: String): String = try {
        // URLDecoder turns '+' into a space; escape it first so literal plus signs stay.
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        value
    }

    private fun clean(value: String): String =
        value.filter { it == ' ' || it.code >= 0x20 }.replace(Regex("\\s+"), " ").trim()
}
