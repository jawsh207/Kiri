package app.kiri.email.mail

import app.kiri.email.data.Folder

/** The metadata part of one FETCH response. */
data class FetchMeta(
    val uid: Long,
    val flags: Set<String>,
    val sizeBytes: Long,
    val internalDate: String?,
)

/** One mailbox from a LIST response. Flags are upper-case, for example `\\SENT`. */
data class MailboxInfo(val name: String, val flags: Set<String>, val delimiter: String? = null)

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
    private val HIGHEST_MODSEQ = Regex("\\[HIGHESTMODSEQ (\\d{1,19})]", RegexOption.IGNORE_CASE)
    private val UNSEEN = Regex("\\(UNSEEN (\\d+)\\)\\s*$", RegexOption.IGNORE_CASE)
    private val EXISTS = Regex("^\\* (\\d+) EXISTS", RegexOption.IGNORE_CASE)

    /**
     * Trash names on servers without special-use flags, in several languages. An unknown Trash
     * matters more than other folders: without one, Delete removes mail for good.
     */
    private val TRASH_NAMES = listOf(
        "Trash", "Bin", "Deleted", "Deleted Items", "Deleted Messages",
        "Papierkorb", "Gelöscht", "Gelöschte Objekte", "Gelöschte Elemente",
        "Corbeille", "Éléments supprimés", "Papelera", "Elementos eliminados",
        "Cestino", "Posta eliminata", "Prullenbak", "Verwijderde items",
        "Lixeira", "Itens excluídos", "Papperskorgen", "Papirkurv", "Roskakori", "Kosz",
    )

    /** The same for the folders that Kiri writes to, or that would otherwise look like the user's own. */
    private val SENT_NAMES = listOf(
        "Sent", "Sent Items", "Sent Messages", "Sent Mail",
        "Gesendet", "Gesendete Objekte", "Gesendete Elemente", "Gesendete Nachrichten",
        "Envoyés", "Messages envoyés", "Éléments envoyés", "Enviados", "Elementos enviados", "Mensajes enviados",
        "Inviata", "Posta inviata", "Inviati", "Verzonden", "Verzonden items", "Verzonden berichten",
        "Itens enviados", "Skickat", "Skickade", "Sendt", "Sendte elementer", "Lähetetyt", "Wysłane",
    )
    private val DRAFT_NAMES = listOf(
        "Drafts", "Draft", "Entwürfe", "Entwurf", "Brouillons", "Borradores", "Bozze", "Concepten",
        "Rascunhos", "Utkast", "Kladder", "Luonnokset", "Szkice", "Wersje robocze",
    )
    private val SPAM_NAMES = listOf(
        "Spam", "Junk", "Junk Email", "Junk E-mail", "Bulk Mail", "Spamverdacht", "Unerwünscht", "Junk-E-Mail",
        "Indésirables", "Courrier indésirable", "Pourriel", "Correo no deseado", "Posta indesiderata",
        "Ongewenste e-mail", "Lixo eletrônico", "Skräppost", "Søppelpost", "Uønsket mail", "Roskaposti",
    )
    private val ARCHIVE_NAMES = listOf(
        "Archive", "Archives", "All Mail", "Archiv", "Archivo", "Archivados", "Archivio", "Archief",
        "Arquivo", "Arquivo morto", "Arkiv", "Arkisto", "Archiwum",
    )

    /** Quotes one IMAP string argument. Refuses control characters that could add a command. */
    fun quote(value: String): String {
        if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) throw MailException(MailErrorKind.Protocol)
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    fun parseFlags(text: String): Set<String> =
        text.split(' ').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()

    fun parseUidValidity(lines: List<String>): Long? =
        lines.firstNotNullOfOrNull { UIDVALIDITY.find(it)?.groupValues?.get(1)?.toLongOrNull() }

    /** The number of the newest change in the mailbox, from servers that count them (CONDSTORE). */
    fun parseHighestModSeq(lines: List<String>): Long? =
        lines.firstNotNullOfOrNull { HIGHEST_MODSEQ.find(it)?.groupValues?.get(1)?.toLongOrNull() }?.takeIf { it > 0 }

    fun parseExists(lines: List<String>): Int? =
        lines.firstNotNullOfOrNull { EXISTS.find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun parseSearch(lines: List<String>): List<Long> =
        lines.filter { it.startsWith("* SEARCH", ignoreCase = true) }
            .flatMap { line -> line.substring("* SEARCH".length).trim().split(' ').mapNotNull { it.toLongOrNull() } }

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
            val rest = line.substring(close + 1).trim()
            val name = mailboxName(rest) ?: continue
            if (name.isNotBlank()) out += MailboxInfo(name, flags, delimiter(rest))
        }
        return out
    }

    /**
     * Maps standard app folders to server mailbox names. Special-use flags win. Fallback
     * names match only the exact name or an INBOX child like "INBOX.Sent", so a user folder
     * such as "Work/Archive" is not taken for the system Archive.
     */
    fun specialFolders(boxes: List<MailboxInfo>): Map<Folder, String> {
        val roleFlags = listOf("\\Sent", "\\Archive", "\\All", "\\Drafts", "\\Junk", "\\Trash")
        fun hasRoleFlag(box: MailboxInfo): Boolean =
            box.flags.any { flag -> roleFlags.any { it.equals(flag, ignoreCase = true) } }
        fun matchesName(mailbox: String, name: String): Boolean {
            val shown = decodeMailboxName(mailbox)
            if (shown.equals(name, ignoreCase = true)) return true
            val lower = shown.lowercase()
            val wanted = name.lowercase()
            return lower == "inbox.$wanted" || lower == "inbox/$wanted"
        }
        fun pick(names: List<String>, vararg flags: String): String? {
            for (flag in flags) {
                boxes.firstOrNull { box -> box.flags.any { it.equals(flag, ignoreCase = true) } }?.let { return it.name }
            }
            // In the order of the names, so the usual one wins when a server has several.
            return names.firstNotNullOfOrNull { name -> boxes.firstOrNull { !hasRoleFlag(it) && matchesName(it.name, name) } }?.name
        }
        val out = linkedMapOf<Folder, String>()
        pick(SENT_NAMES, "\\Sent")?.let { out[Folder.Sent] = it }
        pick(ARCHIVE_NAMES, "\\Archive", "\\All")?.let { out[Folder.Archive] = it }
        pick(DRAFT_NAMES, "\\Drafts")?.let { out[Folder.Drafts] = it }
        pick(SPAM_NAMES, "\\Junk")?.let { out[Folder.Spam] = it }
        pick(TRASH_NAMES, "\\Trash")?.let { out[Folder.Trash] = it }
        return out
    }

    /**
     * The readable form of a mailbox name. IMAP writes names that are not plain ASCII in
     * modified UTF-7, for example `Entw&APw-rfe` for Entwürfe. Commands still need the original
     * name, so this is only for matching and display. A name that does not decode stays as is.
     */
    fun decodeMailboxName(name: String): String {
        if ('&' !in name) return name
        val out = StringBuilder()
        var i = 0
        while (i < name.length) {
            if (name[i] != '&') {
                out.append(name[i++])
                continue
            }
            val end = name.indexOf('-', i + 1)
            if (end < 0) return name
            if (end == i + 1) {
                out.append('&')
            } else {
                val bytes = MimeParser.decodeBase64(name.substring(i + 1, end).replace(',', '/')) ?: return name
                if (bytes.size % 2 != 0) return name
                val text = String(bytes, Charsets.UTF_16BE)
                if (text.any { it.code < 0x20 || it == '\uFFFD' }) return name
                out.append(text)
            }
            i = end + 1
        }
        return out.toString()
    }

    /** The character between a folder and its subfolder, or null on a server without them. */
    private fun delimiter(rest: String): String? {
        if (!rest.startsWith("\"")) return null
        val end = endOfQuoted(rest, 0) ?: return null
        return rest.substring(1, end - 1).replace(Regex("\\\\(.)"), "$1").takeIf { it.length == 1 }
    }

    /** Reads the unread count from a STATUS response. */
    fun parseUnseen(lines: List<String>): Int? =
        lines.firstNotNullOfOrNull { UNSEEN.find(it)?.groupValues?.get(1)?.toIntOrNull() }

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
            return inner.replace(Regex("\\\\(.)"), "$1")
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
