package app.kiri.email.mail

import java.net.IDN
import java.text.Normalizer
import java.util.Locale
import org.jsoup.Jsoup

/** Finds links whose text names another address than the one they open, as in most phishing mail. */
object LinkCheck {
    private const val MAX_LINKS = 3_000
    private const val MAX_TEXT_CHARS = 300

    /** Endings that make a bare word like `example.com` an address. Others, like `node.js`, are only names. */
    private val USUAL_ENDINGS = setOf(
        "com", "org", "net", "edu", "gov", "mil", "int", "info", "biz", "io", "co", "app", "dev", "me", "eu", "us", "uk", "ca", "au", "nz", "ie",
        "de", "at", "ch", "fr", "be", "nl", "es", "pt", "it", "se", "no", "dk", "fi", "pl", "cz", "gr", "ru", "ua", "tr", "in", "cn", "jp", "kr", "br", "mx",
    )
    private val ADDRESS = Regex("^(https?://)?([\\p{L}\\p{N}-]{1,63}(?:\\.[\\p{L}\\p{N}-]{1,63}){1,8})(?::\\d{1,5})?(?:[/?#]\\S*)?$", RegexOption.IGNORE_CASE)

    /**
     * The address that the text of the tapped link names when [url] goes somewhere else, or null. [html] is
     * the message. A link to another part of the same site is fine.
     */
    fun otherAddressShown(html: String, url: String): String? {
        val target = WebAddress.parse(url) ?: return null
        val links = Jsoup.parse(html).select("a[href]").take(MAX_LINKS)
            .mapNotNull { link -> WebAddress.parse(link.attr("href"))?.takeIf { it.host == target.host }?.let { link to it } }
        // The web view can write an address a little differently. Then every link to that site counts.
        val tapped = links.filter { (_, address) -> same(address, target) }.ifEmpty { links }
        return tapped.firstNotNullOfOrNull { (link, _) ->
            val shown = visible(link.text()).take(MAX_TEXT_CHARS)
            val named = namedHost(shown)
            shown.takeIf { named != null && !sameSite(named, target.host.trimEnd('.')) }
        }
    }

    /**
     * The host that [text] names. Marks and brackets around the address do not count. With more words after
     * it, only an address that is clearly one is taken: many names, like Booking.com, look like one too.
     */
    private fun namedHost(text: String): String? {
        val start = text.indexOfFirst { it.isLetterOrDigit() }
        if (start < 0 || '@' in text.substring(0, start)) return null
        val word = text.substring(start).takeWhile { !it.isWhitespace() }
        val alone = text.substring(start + word.length).none { it.isLetterOrDigit() }
        val match = ADDRESS.find(word.dropLastWhile { !it.isLetterOrDigit() }) ?: return null
        val host = ascii(match.groupValues[2]) ?: return null
        val written = match.groupValues[1].isNotEmpty() || host.startsWith("www.")
        return host.takeIf { written || (alone && host.substringAfterLast('.') in USUAL_ENDINGS) }
    }

    /** What the reader sees of [text]: without invisible marks, and with every kind of dot as a dot. */
    private fun visible(text: String): String =
        Normalizer.normalize(text.filter { it.category != CharCategory.FORMAT && it.category != CharCategory.CONTROL }, Normalizer.Form.NFKC)
            .replace('\u3002', '.').trim()

    private fun sameSite(one: String, other: String): Boolean {
        val a = one.removePrefix("www.")
        val b = other.removePrefix("www.")
        return a == b || a.endsWith(".$b") || b.endsWith(".$a")
    }

    private fun same(one: WebAddress, other: WebAddress): Boolean = one.toString().trimEnd('/') == other.toString().trimEnd('/')

    private fun ascii(host: String): String? = runCatching { IDN.toASCII(host).lowercase(Locale.ROOT) }.getOrNull()?.ifEmpty { null }
}
