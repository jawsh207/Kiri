package app.kiri.email.mail

/** The metadata part of one FETCH response. */
data class FetchMeta(
    val uid: Long,
    val flags: Set<String>,
    val sizeBytes: Long,
    val internalDate: String?,
)

/** One mailbox from a LIST response. Flags are upper-case, for example `\\SENT`. */
data class MailboxInfo(val name: String, val flags: Set<String>)

/**
 * Small IMAP helpers that do not touch a socket, so unit tests can check them directly.
 * Anything that could break out of an IMAP quoted string is rejected.
 */
object ImapWire {
    private val UID = Regex("\\bUID (\\d+)", RegexOption.IGNORE_CASE)
    private val FLAGS = Regex("\\bFLAGS \\(([^)]*)\\)", RegexOption.IGNORE_CASE)
    private val SIZE = Regex("\\bRFC822\\.SIZE (\\d+)", RegexOption.IGNORE_CASE)
    private val INTERNALDATE = Regex("\\bINTERNALDATE \"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val UIDVALIDITY = Regex("\\[UIDVALIDITY (\\d+)]", RegexOption.IGNORE_CASE)

    /** Quotes one IMAP string argument. Refuses control characters that could add a command. */
    fun quote(value: String): String {
        if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) throw MailException(MailErrorKind.Protocol)
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    fun parseFlags(text: String): Set<String> =
        text.split(' ').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()

    fun parseUidValidity(lines: List<String>): Long? =
        lines.firstNotNullOfOrNull { UIDVALIDITY.find(it)?.groupValues?.get(1)?.toLongOrNull() }

    fun parseExists(lines: List<String>): Int? =
        lines.firstNotNullOfOrNull { Regex("^\\* (\\d+) EXISTS", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun parseSearch(lines: List<String>): List<Long> =
        lines.filter { it.startsWith("* SEARCH", ignoreCase = true) }
            .flatMap { line -> line.substringAfter("SEARCH", "").trim().split(' ').mapNotNull { it.toLongOrNull() } }

    fun parseFetchMeta(text: String): FetchMeta? {
        val uid = UID.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val flags = FLAGS.find(text)?.groupValues?.get(1)?.let(::parseFlags).orEmpty()
        val size = SIZE.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val date = INTERNALDATE.find(text)?.groupValues?.get(1)
        return FetchMeta(uid, flags, size, date)
    }

    /** Reads mailbox names and flags from LIST responses. */
    fun parseMailboxes(lines: List<String>): List<MailboxInfo> {
        val out = mutableListOf<MailboxInfo>()
        for (line in lines) {
            if (!line.startsWith("* LIST", ignoreCase = true)) continue
            val open = line.indexOf('(')
            val close = line.indexOf(')', open + 1)
            if (open < 0 || close < 0) continue
            val flags = parseFlags(line.substring(open + 1, close))
            val name = mailboxName(line.substring(close + 1).trim()) ?: continue
            if (name.isNotBlank()) out += MailboxInfo(name, flags)
        }
        return out
    }

    /** Finds the special-use `\Sent` mailbox in LIST responses, or null when there is none. */
    fun sentFolderFromList(lines: List<String>): String? =
        parseMailboxes(lines).firstOrNull { box -> box.flags.any { it.equals("\\Sent", ignoreCase = true) } }?.name

    /**
     * Maps standard app folders to server mailbox names. Special-use flags win. Fallback
     * names match only the exact name or an INBOX child like "INBOX.Sent", so a user folder
     * such as "Work/Archive" is not taken for the system Archive.
     */
    fun specialFolders(boxes: List<MailboxInfo>): Map<app.kiri.email.data.Folder, String> {
        val roleFlags = listOf("\\Sent", "\\Archive", "\\All", "\\Drafts", "\\Junk", "\\Trash")
        fun hasRoleFlag(box: MailboxInfo): Boolean =
            box.flags.any { flag -> roleFlags.any { it.equals(flag, ignoreCase = true) } }
        fun matchesName(mailbox: String, name: String): Boolean {
            if (mailbox.equals(name, ignoreCase = true)) return true
            val lower = mailbox.lowercase()
            val wanted = name.lowercase()
            return lower == "inbox.$wanted" || lower == "inbox/$wanted"
        }
        fun pick(names: List<String>, vararg flags: String): String? {
            for (flag in flags) {
                boxes.firstOrNull { box -> box.flags.any { it.equals(flag, ignoreCase = true) } }?.let { return it.name }
            }
            return boxes.firstOrNull { box -> !hasRoleFlag(box) && names.any { matchesName(box.name, it) } }?.name
        }
        val out = linkedMapOf<app.kiri.email.data.Folder, String>()
        pick(listOf("Sent", "Sent Items", "Sent Messages"), "\\Sent")?.let { out[app.kiri.email.data.Folder.Sent] = it }
        pick(listOf("Archive", "Archives", "All Mail"), "\\Archive", "\\All")?.let { out[app.kiri.email.data.Folder.Archive] = it }
        pick(listOf("Drafts"), "\\Drafts")?.let { out[app.kiri.email.data.Folder.Drafts] = it }
        pick(listOf("Spam", "Junk", "Junk Email", "Bulk Mail"), "\\Junk")?.let { out[app.kiri.email.data.Folder.Spam] = it }
        pick(listOf("Trash", "Bin", "Deleted", "Deleted Items"), "\\Trash")?.let { out[app.kiri.email.data.Folder.Trash] = it }
        return out
    }

    /** Reads the mailbox name from `"delimiter" "name"` or `NIL name`. */
    private fun mailboxName(rest: String): String? {
        var at = 0
        // Delimiter: NIL or a quoted string.
        if (rest.startsWith("NIL", ignoreCase = true)) {
            at = 3
        } else if (rest.startsWith("\"")) {
            at = endOfQuoted(rest, 0) ?: return null
        } else {
            at = rest.indexOf(' ').takeIf { it >= 0 } ?: return null
        }
        while (at < rest.length && rest[at] == ' ') at++
        if (at >= rest.length) return null
        if (rest[at] == '"') {
            val end = endOfQuoted(rest, at) ?: return null
            val inner = rest.substring(at + 1, end - 1)
            return inner.replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return rest.substring(at).trim().ifEmpty { null }
    }

    private fun endOfQuoted(text: String, start: Int): Int? {
        var i = start + 1
        var escaped = false
        while (i < text.length) {
            val ch = text[i]
            if (escaped) escaped = false
            else if (ch == '\\') escaped = true
            else if (ch == '"') return i + 1
            i++
        }
        return null
    }
}
