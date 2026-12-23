package app.kiri.email.mail

import app.kiri.email.data.Account
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.FullMessage
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Builds the starting fields for a reply. Quoted text is plain text, never HTML. */
object Reply {
    private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.getDefault())
    private const val MAX_QUOTE_CHARS = 12_000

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
