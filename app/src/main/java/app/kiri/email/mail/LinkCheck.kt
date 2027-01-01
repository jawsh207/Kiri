package app.kiri.email.mail

import java.net.IDN
import java.net.URI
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
        val target = hostOf(url) ?: return null
        val links = Jsoup.parse(html).select("a[href]").take(MAX_LINKS).filter { hostOf(it.attr("href")) == target }
        // The web view can write an address a little differently. Then every link to that site counts.
        val tapped = links.filter { same(it.attr("href"), url) }.ifEmpty { links }
        return tapped.firstNotNullOfOrNull { link ->
            val shown = link.text().trim().take(MAX_TEXT_CHARS)
            val named = namedHost(shown)
            shown.takeIf { named != null && !sameSite(named, target) }
        }
    }

    /** The host that [text] names, when the whole text is an address. */
    private fun namedHost(text: String): String? {
        val match = ADDRESS.find(text) ?: return null
        val host = ascii(match.groupValues[2]) ?: return null
        val clear = match.groupValues[1].isNotEmpty() || host.startsWith("www.") || host.substringAfterLast('.') in USUAL_ENDINGS
        return host.takeIf { clear }
    }

    private fun sameSite(one: String, other: String): Boolean {
        val a = one.removePrefix("www.")
        val b = other.removePrefix("www.")
        return a == b || a.endsWith(".$b") || b.endsWith(".$a")
    }

    private fun same(one: String, other: String): Boolean = one.trim().trimEnd('/').equals(other.trim().trimEnd('/'), ignoreCase = true)

    private fun hostOf(url: String): String? {
        if (!url.trim().startsWith("http", ignoreCase = true)) return null
        val host = runCatching { URI(url.trim()).host }.getOrNull()
            ?: url.substringAfter("://", "").takeWhile { it !in "/?#" }.substringAfterLast('@').substringBefore(':')
        return ascii(host)
    }

    private fun ascii(host: String): String? = runCatching { IDN.toASCII(host).lowercase(Locale.ROOT) }.getOrNull()?.ifEmpty { null }
}
