package app.kiri.email.mail

/** One mailbox: an address and, when the header had one, a display name. */
data class MailAddress(val name: String, val address: String) {
    /** "Name <address>", or just the address when there is no name. Special names are quoted. */
    fun format(): String {
        if (name.isBlank()) return address
        val needsQuote = name.contains("=?") || name.any { it in "()<>[]:;@\\,.\"" }
        if (!needsQuote) return "$name <$address>"
        val quoted = name.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$quoted\" <$address>"
    }
}

/** Reads, checks and writes email addresses for headers and the compose fields. */
object Addresses {
    private val EMAIL = Regex("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$")

    /** True when [value] is one plain address that is safe to put in a header. */
    fun isValid(value: String): Boolean {
        val address = value.trim()
        if (address.length !in 3..254) return false
        if (address.any { it.code < 0x20 || it.code == 0x7f || it == ' ' }) return false
        val at = address.lastIndexOf('@')
        if (at <= 0 || at != address.indexOf('@')) return false
        val local = address.substring(0, at)
        if (local.length > 64 || local.startsWith('.') || local.endsWith('.') || local.contains("..")) return false
        return EMAIL.matches(address)
    }

    /**
     * Parses a header such as `"Doe, Jane" <jane@example.com>, bob@example.com`.
     * Group syntax (`Team: a@b, c@d;`) is accepted. Bad items are skipped, but addresses that
     * exist and that Kiri cannot send to, such as `root@server` or `jörg@example.de`, are kept.
     */
    fun parseList(value: String): List<MailAddress> {
        if (value.isBlank()) return emptyList()
        val items = splitTopLevel(value, separators = ",;", dropGroupLabels = true)
        val out = mutableListOf<MailAddress>()
        for (item in items) parseItem(item, ::isReadable)?.let(out::add)
        return out
    }

    /**
     * Parses what the user typed in a To, Cc or Bcc field. Blank means no recipients.
     * Returns null if any non-blank item is not a valid address, so the UI can ask again.
     */
    fun parseUserList(value: String): List<MailAddress>? {
        if (value.isBlank()) return emptyList()
        val items = splitTopLevel(value, separators = ",;", dropGroupLabels = false)
        val out = mutableListOf<MailAddress>()
        for (item in items) {
            if (item.isBlank()) continue
            val parsed = parseItem(item, ::isValid) ?: return null
            out += parsed
        }
        return out
    }

    /** Formats addresses for storage and the compose fields. */
    fun formatList(list: List<MailAddress>): String = list.joinToString(", ") { it.format() }

    /** Plain addresses only, with duplicates removed in order. */
    fun plainList(list: List<MailAddress>): List<String> = list.map { it.address }.distinct()

    private fun isReadable(address: String): Boolean {
        val at = address.lastIndexOf('@')
        return at > 0 && at < address.lastIndex && address.length <= 254 &&
            address.none { it.isWhitespace() || it.isISOControl() || it in "<>\"" || MimeParser.isHiddenFormat(it) }
    }

    private fun parseItem(raw: String, accept: (String) -> Boolean): MailAddress? {
        var item = stripComments(raw).trim()
        if (item.isEmpty()) return null
        // "Name" <address> or Name <address>
        val angle = item.lastIndexOf('<')
        if (angle >= 0 && item.endsWith(">")) {
            var name = item.substring(0, angle).trim()
            if (name.length >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
                name = unquote(name.substring(1, name.length - 1))
            }
            val address = item.substring(angle + 1, item.length - 1).trim()
            if (!accept(address)) return null
            return MailAddress(cleanName(name), address)
        }
        // A bare address, possibly wrapped in quotes or angle brackets.
        if (item.length >= 2 && item.startsWith("\"") && item.endsWith("\"")) item = item.substring(1, item.length - 1)
        if (item.startsWith("<") && item.endsWith(">")) item = item.substring(1, item.length - 1).trim()
        if (!accept(item)) return null
        return MailAddress("", item)
    }

    private fun cleanName(name: String): String =
        name.replace(Regex("\\p{Cc}"), " ").filterNot(MimeParser::isHiddenFormat).replace(Regex("\\s+"), " ").trim().take(200)

    private fun stripComments(text: String): String {
        val out = StringBuilder()
        var depth = 0
        var quoted = false
        var escaped = false
        for (ch in text) {
            when {
                escaped -> { if (depth == 0) out.append(ch); escaped = false }
                ch == '\\' && (quoted || depth > 0) -> { if (depth == 0) out.append(ch); escaped = true }
                ch == '"' && depth == 0 -> { quoted = !quoted; out.append(ch) }
                !quoted && ch == '(' -> { if (depth == 0) out.append(' '); depth++ }
                !quoted && ch == ')' && depth > 0 -> depth--
                depth == 0 -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun splitTopLevel(text: String, separators: String, dropGroupLabels: Boolean): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var quoted = false
        var escaped = false
        var angle = 0
        var paren = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            // Keep an RFC 2047 encoded word whole, so separators inside it do not split the list.
            if (!quoted && paren == 0 && ch == '=') {
                val end = MimeParser.encodedWordEnd(text, i)
                if (end != null) {
                    current.append(text, i, end)
                    i = end
                    continue
                }
            }
            when {
                escaped -> { current.append(ch); escaped = false }
                ch == '\\' && (quoted || paren > 0) -> { current.append(ch); escaped = true }
                ch == '"' && paren == 0 && angle == 0 -> { quoted = !quoted; current.append(ch) }
                !quoted && paren == 0 && ch == '<' -> { angle++; current.append(ch) }
                !quoted && paren == 0 && ch == '>' -> { if (angle > 0) angle--; current.append(ch) }
                !quoted && angle == 0 && ch == '(' -> { paren++; current.append(ch) }
                !quoted && angle == 0 && ch == ')' -> { if (paren > 0) paren--; current.append(ch) }
                !quoted && angle == 0 && paren == 0 && ch == ':' && dropGroupLabels -> {
                    // Drop the group label before the colon: "Team: a@b, c@d;".
                    current.clear()
                }
                !quoted && angle == 0 && paren == 0 && separators.indexOf(ch) >= 0 -> {
                    out += current.toString()
                    current.clear()
                }
                else -> current.append(ch)
            }
            i++
        }
        out += current.toString()
        return out
    }

    private fun unquote(value: String): String {
        val out = StringBuilder()
        var escaped = false
        for (ch in value) {
            if (escaped) { out.append(ch); escaped = false }
            else if (ch == '\\') escaped = true
            else out.append(ch)
        }
        return out.toString()
    }
}
