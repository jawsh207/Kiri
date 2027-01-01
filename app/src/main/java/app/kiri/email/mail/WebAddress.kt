package app.kiri.email.mail

import java.net.IDN
import java.net.URI
import java.util.Locale

/**
 * Reads web addresses the way a browser does. Mail is full of addresses that break the written rules,
 * with a space, a `|` or a loose `%` in them, and browsers open them all the same. Kiri writes them out
 * properly, so that every check looks at the same address that opens later.
 */
class WebAddress private constructor(
    val scheme: String,
    val userInfo: String?,
    /** In small letters and in the form for DNS, so `bücher.de` is `xn--bcher-kva.de`. */
    val host: String,
    val port: Int?,
    /** The path, the query and the part after `#`, or nothing. */
    val rest: String,
) {
    /** The path alone, with `.` and `..` worked out. Double slashes stay: some hold a second address. */
    val path: String get() = withoutDots(rest.takeWhile { it !in "?#" })

    /** The query with its `?`, or nothing. */
    val query: String get() = rest.substringBefore('#').let { if ('?' in it) "?" + it.substringAfter('?') else "" }

    override fun toString(): String =
        scheme + "://" + (userInfo?.let { "$it@" } ?: "") + host + (port?.let { ":$it" } ?: "") + rest

    companion object {
        /** Links in newsletters and for signing in can be far longer than the 2,048 often named as the limit. */
        const val MAX_CHARS = 16_384
        private const val MAX_NAME = 255
        private val START = Regex("^(https?)://(?=[^/?#])", RegexOption.IGNORE_CASE)
        private val USER_INFO = Regex("(?:[A-Za-z0-9._~!$&'()*+,;=:-]|%[0-9A-Fa-f]{2})*+")
        private val HOST = Regex("[a-z0-9_-]{1,63}(?:\\.[a-z0-9_-]{1,63})*\\.?")
        private val HOST_V6 = Regex("\\[[0-9a-f:.]{2,45}]")
        private val ESCAPED_DOT = Regex("%2e", RegexOption.IGNORE_CASE)

        /** These mean one site by the old rules for names and another by the new ones. */
        private const val TWO_MEANINGS = "\u00df\u03c2\u200c\u200d"
        private const val PLAIN = "-._~!$&'()*+,;=:@/?[]"
        private const val HEX = "0123456789ABCDEF"

        /** The address in [raw], or null when it is no http or https address, or made to mislead. */
        fun parse(raw: String): WebAddress? {
            val url = tidy(raw) ?: return null
            val start = START.find(url) ?: return null
            val afterScheme = url.substring(start.range.last + 1)
            val authority = afterScheme.takeWhile { it !in "/?#" }
            val at = authority.lastIndexOf('@')
            val userInfo = if (at < 0) null else authority.substring(0, at)
            if (userInfo != null && (userInfo.length > MAX_NAME || !USER_INFO.matches(userInfo))) return null
            val place = authority.substring(at + 1)
            val portAt = place.indexOf(':', place.indexOf(']') + 1)
            val host = readHost(if (portAt < 0) place else place.substring(0, portAt)) ?: return null
            val digits = if (portAt < 0) "" else place.substring(portAt + 1)
            val port = if (digits.isEmpty()) null else digits.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return WebAddress(start.groupValues[1].lowercase(Locale.ROOT), userInfo, host, port, escape(afterScheme.substring(authority.length), keepMark = true))
        }

        /** The `mailto:` link in [raw] with everything escaped that has to be, or null. */
        fun mailto(raw: String): String? {
            val url = tidy(raw)?.takeIf { it.startsWith("mailto:", ignoreCase = true) } ?: return null
            val fixed = "mailto:" + escape(url.substring("mailto:".length), keepMark = false)
            val address = runCatching { URI(fixed).schemeSpecificPart.substringBefore('?') }.getOrNull() ?: return null
            return fixed.takeIf { '@' in address }
        }

        /** Without the line ends and tabs that browsers leave out. A `\` counts as `/` there, which hides the real site. */
        private fun tidy(raw: String): String? {
            val url = raw.trim().filter { it != '\t' && it != '\r' && it != '\n' }
            return url.takeIf { it.length in 1..MAX_CHARS && it.none { c -> c == '\\' || c.code < 0x20 || c.code == 0x7f } }
        }

        private fun readHost(name: String): String? {
            if (name.length > MAX_NAME) return null
            val ascii = when {
                name.all { it.code < 0x80 } -> name
                name.any { it in TWO_MEANINGS } -> return null
                else -> runCatching { IDN.toASCII(name) }.getOrNull() ?: return null
            }.lowercase(Locale.ROOT)
            return ascii.takeIf { HOST.matches(it) || HOST_V6.matches(it) }
        }

        /** Escapes what may not stand in an address. With [keepMark] the first `#` keeps its meaning. */
        private fun escape(text: String, keepMark: Boolean): String {
            val out = StringBuilder(text.length)
            var mark = !keepMark
            var inPath = true
            fun isHex(index: Int) = index < text.length && Character.digit(text[index], 16) >= 0 && text[index].code < 0x80
            var i = 0
            while (i < text.length) {
                val char = text[i]
                if (char == '?' || char == '#') inPath = false
                when {
                    // Only the query may have these.
                    inPath && (char == '[' || char == ']') -> out.append(if (char == '[') "%5B" else "%5D")
                    char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in PLAIN -> out.append(char)
                    char == '%' && isHex(i + 1) && isHex(i + 2) -> out.append(char)
                    char == '#' && !mark -> { mark = true; out.append(char) }
                    else -> {
                        // Both halves of a character such as an emoji belong together.
                        val code = text.codePointAt(i)
                        for (byte in String(Character.toChars(code)).toByteArray(Charsets.UTF_8)) {
                            out.append('%').append(HEX[(byte.toInt() shr 4) and 15]).append(HEX[byte.toInt() and 15])
                        }
                        i += Character.charCount(code) - 1
                    }
                }
                i++
            }
            return out.toString()
        }

        private fun withoutDots(path: String): String {
            val out = ArrayList<String>()
            val parts = path.removePrefix("/").split('/')
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                when (ESCAPED_DOT.replace(part, ".")) {
                    "." -> if (last) out += ""
                    ".." -> {
                        out.removeLastOrNull()
                        if (last) out += ""
                    }
                    else -> out += part
                }
            }
            return "/" + out.joinToString("/")
        }
    }
}
