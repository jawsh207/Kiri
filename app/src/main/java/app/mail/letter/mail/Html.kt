package app.mail.letter.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.net.URI

/** Cleaned HTML plus whether the original asked for anything remote (images, styles, frames). */
data class SanitizedHtml(val html: String, val remoteBlocked: Boolean)

/**
 * Cleans mail HTML with a strict allowlist before it is stored. Images, styles, scripts,
 * frames, forms and event attributes are removed. Links keep only http, https and mailto.
 * The result is drawn by native Compose text: the app has no WebView.
 */
object HtmlSanitizer {
    const val MAX_INPUT_CHARS = 2_000_000

    private val SAFELIST: Safelist = Safelist()
        .addTags(
            "a", "p", "br", "div", "span", "b", "strong", "i", "em", "u", "s", "strike",
            "del", "ins", "sub", "sup", "blockquote", "pre", "code", "ul", "ol", "li",
            "h1", "h2", "h3", "h4", "h5", "h6", "hr", "table", "thead", "tbody", "tfoot",
            "tr", "th", "td", "caption", "dl", "dt", "dd", "small", "center",
        )
        .addAttributes("a", "href", "title")
        .addProtocols("a", "href", "http", "https", "mailto")
        .addAttributes("td", "colspan", "rowspan")
        .addAttributes("th", "colspan", "rowspan")
        .addAttributes("ol", "start")
        .addEnforcedAttribute("a", "rel", "noopener noreferrer nofollow")

    private val REMOTE_TAGS = "img, picture, source, video, audio, iframe, frame, frameset, object, embed, applet, link, base, form, input, button, select, textarea, svg, canvas, style, meta"
    private val REMOTE_STYLE = Regex("url\\s*\\(|@import", RegexOption.IGNORE_CASE)

    /** Returns safe HTML for storage and whether remote content was present and removed. */
    fun sanitize(rawHtml: String): SanitizedHtml {
        val input = if (rawHtml.length > MAX_INPUT_CHARS) rawHtml.substring(0, MAX_INPUT_CHARS) else rawHtml
        if (input.isBlank()) return SanitizedHtml("", false)
        // Jsoup only parses; it never downloads images, styles or frames.
        val dirty: Document = Jsoup.parse(input)
        val remote = dirty.select(REMOTE_TAGS).isNotEmpty() || REMOTE_STYLE.containsMatchIn(input)
        val clean = Cleaner(SAFELIST).clean(dirty)
        for (link in clean.select("a[href]")) {
            val href = link.attr("href").trim()
            if (!isSafeLink(href)) {
                link.unwrap()
            } else {
                link.attr("href", href)
            }
        }
        clean.outputSettings().prettyPrint(false)
        return SanitizedHtml(clean.body().html(), remote)
    }

    /** Plain text from already-cleaned HTML, used for previews and quoted replies. */
    fun toPlainText(sanitizedHtml: String): String {
        if (sanitizedHtml.isBlank()) return ""
        return Jsoup.parse(sanitizedHtml).text()
    }

    /** True only for absolute http(s) links and mailto links without control characters. */
    fun isSafeLink(raw: String): Boolean {
        val url = raw.trim()
        if (url.isEmpty() || url.length > 2048) return false
        if (url.any { it.code <= 0x20 || it.code == 0x7f }) return false
        val lower = url.lowercase()
        if (!(lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:"))) return false
        return try {
            val uri = URI(url)
            when (uri.scheme?.lowercase()) {
                "http", "https" -> !uri.host.isNullOrBlank()
                "mailto" -> {
                    val addressPart = uri.schemeSpecificPart.substringBefore('?')
                    addressPart.isNotBlank() && addressPart.contains('@')
                }
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }
}
