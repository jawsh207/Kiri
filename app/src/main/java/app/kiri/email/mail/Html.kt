package app.kiri.email.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeVisitor
import java.net.URI

/** One remote image kept for the Show remote images button. Only https links are kept. */
data class RemoteImage(val url: String, val alt: String)

/** HTML ready for the WebView, and its remote images in order. */
data class SanitizedHtml(
    val html: String,
    val images: List<RemoteImage> = emptyList(),
)

/**
 * Keeps mail HTML and styles so the message keeps its formatting. Scripts, frames, forms,
 * event attributes and unsafe links are removed. Known trackers and tracking pixels are
 * removed; other remote images stay in the HTML but are blocked by the WebView until the user
 * taps Show remote images. The result is drawn in a locked WebView with JavaScript off.
 */
object HtmlSanitizer {
    /** Picture types that can be shown inside a message. SVG can hold code and is left out. */
    val PICTURE_TYPES = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
    const val MAX_INPUT_CHARS = 2_000_000
    const val MAX_IMAGES = 100
    const val MAX_IMAGE_URL_CHARS = 2048

    private const val REMOVED_TAGS =
        "script, iframe, frame, frameset, object, embed, applet, input, button, select, " +
            "textarea, meta, base, link, svg, canvas, video, audio, source, track, template"
    private val EVENT_ATTR = Regex("^on", RegexOption.IGNORE_CASE)
    private val UNSAFE_SCHEME = Regex("^\\s*(javascript|vbscript|data|file|content|blob|about|intent):", RegexOption.IGNORE_CASE)
    // Mail can hold anything, so no pattern here may try the same run of characters in many ways. The + after
    // a repeat stops that: what it took is never given back.
    private val CSS_IMPORT = Regex("@import[^;]*(;|$)", RegexOption.IGNORE_CASE)
    private val CSS_URL = Regex("url\\(\\s*+(?:\"([^\"]*+)\"|'([^']*+)'|([^()\\s'\"]*+))\\s*+\\)", RegexOption.IGNORE_CASE)
    private val CSS_DANGEROUS = Regex("expression\\s*\\(|javascript\\s*:|behavior\\s*:|-moz-binding", RegexOption.IGNORE_CASE)
    private val STYLE_DIM = Regex(
        "(?:^|;)\\s*+(width|height)\\s*+:\\s*+([0-9]{1,20}(?:\\.[0-9]{0,20})?|\\.[0-9]{1,20})\\s*+(px|em|rem|%|pt|vw|vh)?+\\s*+(?:!important\\s*+)?+(?:;|$)",
        RegexOption.IGNORE_CASE,
    )
    private val DIMENSION = Regex("^([0-9]{1,20}(?:\\.[0-9]{0,20})?|\\.[0-9]{1,20})(px)?$", RegexOption.IGNORE_CASE)
    private val WHITESPACE = Regex("\\s+")
    private val BLANK_LINES = Regex("\n{3,}")
    private val HIDDEN_STYLE = Regex("(?:^|;)(?:display:none|visibility:hidden)(?:;|!|\\z)")
    private val ZERO_OPACITY = Regex("(?:^|;)opacity:0(?:\\.0+)?(?:;|!|\\z)")

    private val TRACKER_HOSTS = setOf(
        "google-analytics.com", "googletagmanager.com", "doubleclick.net", "googlesyndication.com",
        "scorecardresearch.com", "quantserve.com", "chartbeat.net", "chartbeat.com", "hs-analytics.net",
        "bat.bing.com", "ads.linkedin.com", "px.ads.linkedin.com", "static.ads-twitter.com",
        "analytics.twitter.com", "pixel.wp.com", "stats.wordpress.com", "cdn.mxpnl.com",
        "api.mixpanel.com", "amazon-adsystem.com", "ib.adnxs.com", "pixel.facebook.com",
        "connect.facebook.net", "trk.klclick.com", "pixel.quantserve.com", "mailtrack.io",
        "yesware.com", "streak.com", "hubspotlinks.com", "mktoresp.com",
    )

    private const val FIT_STYLE =
        "body{overflow-wrap:break-word}img{max-width:100%!important;height:auto!important}table{max-width:100%!important}"

    /**
     * Returns safe HTML for display and its remote image list. [pictures] holds the pictures that
     * came with the message, as data addresses by Content-ID.
     */
    fun sanitize(rawHtml: String, pictures: Map<String, String> = emptyMap()): SanitizedHtml {
        val input = if (rawHtml.length > MAX_INPUT_CHARS) rawHtml.substring(0, MAX_INPUT_CHARS) else rawHtml
        if (input.isBlank()) return SanitizedHtml("")
        // Jsoup only parses; it never downloads images, styles or frames.
        val dirty: Document = Jsoup.parse(input)
        val images = mutableListOf<RemoteImage>()

        for (name in REMOVED_TAGS.split(',')) dirty.select(name.trim()).remove()
        // A form can wrap the whole message, so only the form itself goes and its text stays.
        dirty.select("form").unwrap()

        for (style in dirty.select("style").toList()) {
            val clean = cleanCss(style.data(), images)
            if (clean.isBlank()) {
                style.remove()
            } else {
                style.empty()
                style.appendChild(DataNode(clean))
            }
        }

        for (element in dirty.allElements.toList()) {
            for (attr in element.attributes().toList()) {
                val key = attr.key.lowercase()
                if (EVENT_ATTR.containsMatchIn(key) || key == "srcdoc" || key == "formaction" || key == "ping") {
                    element.removeAttr(attr.key)
                }
            }
            element.removeAttr("srcset")
            element.removeAttr("sizes")
            if (element.hasAttr("style")) {
                val clean = cleanCss(element.attr("style"), images)
                if (clean.isBlank()) element.removeAttr("style") else element.attr("style", clean)
            }
            if (element.hasAttr("background")) {
                val url = keepImage(images, element.attr("background"), "")
                if (url != null) element.attr("background", url) else element.removeAttr("background")
            }
            if (element.hasAttr("href")) {
                val href = element.attr("href").trim()
                if (element.normalName().equals("a", ignoreCase = true) && isSafeLink(href)) {
                    element.attr("href", href)
                    element.attr("rel", "noopener noreferrer nofollow")
                } else {
                    element.removeAttr("href")
                }
            }
            for (name in listOf("action", "cite", "longdesc", "usemap", "poster", "data")) {
                if (element.hasAttr(name) && UNSAFE_SCHEME.containsMatchIn(element.attr(name))) {
                    element.removeAttr(name)
                }
            }
        }

        for (img in dirty.select("img").toList()) {
            val alt = cleanAlt(img.attr("alt"))
            val address = img.attr("src").trim()
            val src = when {
                isTrackingPixel(img) -> null
                address.startsWith("cid:", ignoreCase = true) -> pictures[address.substring(4)]
                else -> keepImage(images, address, alt)
            }
            if (src == null) {
                img.remove()
            } else {
                img.attr("src", src)
            }
        }

        val head = dirty.head()
        head.prependElement("meta").attr("name", "viewport").attr("content", "width=device-width, initial-scale=1")
        head.appendElement("style").appendText(FIT_STYLE)
        dirty.outputSettings().prettyPrint(false).charset("UTF-8")
        return SanitizedHtml("<!DOCTYPE html>\n" + dirty.html(), images)
    }

    /** Plain text from cleaned HTML with its line breaks, used for previews and quoted replies. */
    fun toPlainText(sanitizedHtml: String): String {
        if (sanitizedHtml.isBlank()) return ""
        val out = StringBuilder()
        fun breakLine() {
            if (out.isNotEmpty() && !out.endsWith("\n")) out.append('\n')
        }
        Jsoup.parse(sanitizedHtml).body().traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (node is TextNode) {
                    // Line ends in the source are only spaces. The real ones come from the tags.
                    val text = node.wholeText.replace(WHITESPACE, " ")
                    // The space between two blocks is not text, and would leave an empty line.
                    if (text.isNotBlank() || (out.isNotEmpty() && !out.endsWith("\n"))) out.append(text)
                } else if (node is Element) {
                    val name = node.normalName()
                    if (name == "br") out.append('\n') else if (node.isBlock && name != "td" && name != "th") breakLine()
                    if (name == "li") out.append("- ")
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node !is Element) return
                when (node.normalName()) {
                    "td", "th" -> if (!out.endsWith("\n")) out.append(' ')
                    "p", "h1", "h2", "h3", "h4", "h5", "h6" -> { breakLine(); out.append('\n') }
                    else -> if (node.isBlock) breakLine()
                }
            }
        })
        return out.lines().joinToString("\n") { it.replace(WHITESPACE, " ").trim() }.replace(BLANK_LINES, "\n\n").trim()
    }

    /** Plain text as HTML that looks the same, for mail that mixes both. */
    fun fromPlainText(text: String): String =
        "<div style=\"white-space:pre-wrap\">" + text.trim('\r', '\n').replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;") + "</div>"

    /** True for a picture that Kiri itself put into the HTML. It needs no network. */
    fun isOwnPicture(url: String): Boolean = PICTURE_TYPES.any { url.startsWith("data:$it;base64,") }

    /** True only for absolute http(s) links and mailto links without control characters. */
    fun isSafeLink(raw: String): Boolean {
        val uri = safeUri(raw, 2048) ?: return false
        return when (uri.scheme?.lowercase()) {
            "http", "https" -> !uri.host.isNullOrBlank()
            "mailto" -> {
                val addressPart = uri.schemeSpecificPart.substringBefore('?')
                addressPart.isNotBlank() && addressPart.contains('@')
            }
            else -> false
        }
    }

    /**
     * Canonical form of an allowed https image URL: lowercase host without a trailing dot,
     * no default :443 port, no fragment, and normalized dot segments. Returns null for unsafe URLs.
     */
    fun canonicalImageUrl(raw: String): String? {
        val uri = safeUri(raw, MAX_IMAGE_URL_CHARS) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.isOpaque) return null
        val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        if (uri.userInfo != null) return null
        val port = uri.port
        if (port != -1 && (port < 1 || port > 65535)) return null
        val normalized = uri.normalize()
        val path = normalized.rawPath?.ifEmpty { "/" } ?: "/"
        val query = normalized.rawQuery?.let { "?$it" } ?: ""
        val portPart = if (port == -1 || port == 443) "" else ":$port"
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "https://$hostPart$portPart$path$query"
    }

    /** True only for a GET to an allowed https image after the user taps Show remote images. */
    fun isAllowedImageRequest(
        method: String,
        rawUrl: String,
        imagesAllowed: Boolean,
        allowedUrls: Set<String>,
    ): Boolean {
        if (!imagesAllowed || !method.equals("GET", ignoreCase = true)) return false
        val url = canonicalImageUrl(rawUrl) ?: return false
        return allowedUrls.contains(url) && !isTrackerUrl(url)
    }

    /** True for known tracker hosts and common tracking pixel paths. */
    fun isTrackerUrl(raw: String): Boolean {
        val uri = safeUri(raw, MAX_IMAGE_URL_CHARS) ?: return false
        val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
        if (host.isNotEmpty() && TRACKER_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = uri.path.orEmpty().lowercase()
        fun domainIs(domain: String): Boolean = host == domain || host.endsWith(".$domain")
        if (domainIs("facebook.com") && path.startsWith("/tr")) return true
        if (domainIs("sendgrid.net") && path.startsWith("/wf/open")) return true
        if (domainIs("list-manage.com") && path.contains("/track")) return true
        if (domainIs("mailgun.org") && path.startsWith("/o/")) return true
        if (domainIs("mandrillapp.com") && path.contains("/track")) return true
        if (path == "/pixel" || path.startsWith("/pixel/") || path.endsWith("/pixel.gif") ||
            path.endsWith("/open.gif") || path.endsWith("/track.gif") || path.endsWith("/1x1.gif")
        ) return true
        return false
    }

    private fun safeUri(raw: String, maxChars: Int): URI? {
        val url = raw.trim()
        if (url.isEmpty() || url.length > maxChars) return null
        if (url.any { it.code <= 0x20 || it.code == 0x7f || it == '\\' || it == '"' || it == '<' || it == '>' }) return null
        return try {
            URI(url)
        } catch (_: Exception) {
            null
        }
    }

    private fun cleanCss(css: String, images: MutableList<RemoteImage>): String {
        if (css.isBlank()) return ""
        var out = css.replace(CSS_IMPORT, " ")
        out = CSS_URL.replace(out) { match ->
            val raw = match.groupValues[1].ifEmpty {
                match.groupValues[2].ifEmpty { match.groupValues[3] }
            }
            val url = keepImage(images, raw, "")
            if (url != null) "url(\"$url\")" else "none"
        }
        // A space, not nothing, so the text on both sides cannot join into something new. No
        // "</" may be left either: in a <style> block it could end the block and turn the rest
        // of the CSS into HTML that was never cleaned.
        return out.replace(CSS_DANGEROUS, " ").replace("</", "<\\/")
    }

    /** Returns the canonical URL when safe, non-tracker and within the image cap. */
    private fun keepImage(images: MutableList<RemoteImage>, rawUrl: String, alt: String): String? {
        val url = canonicalImageUrl(rawUrl) ?: return null
        if (isTrackerUrl(url)) return null
        if (images.none { it.url == url }) {
            if (images.size >= MAX_IMAGES) return null
            images += RemoteImage(url, alt)
        }
        return url
    }

    private fun isTrackingPixel(img: Element): Boolean {
        if (img.hasAttr("hidden")) return true
        val style = img.attr("style")
        val width = dimension(img.attr("width")) ?: styleDimension(style, "width")
        val height = dimension(img.attr("height")) ?: styleDimension(style, "height")
        if (width != null && width <= 1.0) return true
        if (height != null && height <= 1.0) return true
        val compact = style.lowercase().filterNot { it.isWhitespace() }
        return HIDDEN_STYLE.containsMatchIn(compact) || ZERO_OPACITY.containsMatchIn(compact)
    }

    private fun dimension(value: String): Double? =
        DIMENSION.matchEntire(value.trim())?.groupValues?.get(1)?.toDoubleOrNull()

    private fun styleDimension(style: String, name: String): Double? {
        val match = STYLE_DIM.findAll(style).firstOrNull { it.groupValues[1].equals(name, ignoreCase = true) } ?: return null
        val value = match.groupValues[2].toDoubleOrNull() ?: return null
        val unit = match.groupValues[3].lowercase()
        return when (unit) {
            "", "px" -> value
            else -> if (value <= 0.0) 0.0 else null
        }
    }

    private fun cleanAlt(raw: String): String =
        raw.filter { it == ' ' || (it.code >= 0x20 && it.code != 0x7f) }
            .replace(WHITESPACE, " ")
            .trim()
            .take(200)
}

/** Plain-text storage for the remote image list. URLs and alt text contain no newlines. */
object RemoteImages {
    fun encode(images: List<RemoteImage>): String = images.joinToString("\n") { image ->
        image.url + "\t" + image.alt.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
    }

    fun decode(text: String): List<RemoteImage> {
        if (text.isBlank()) return emptyList()
        return text.lineSequence().take(HtmlSanitizer.MAX_IMAGES).mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) return@mapNotNull null
            val url = HtmlSanitizer.canonicalImageUrl(line.substring(0, tab)) ?: return@mapNotNull null
            if (HtmlSanitizer.isTrackerUrl(url)) return@mapNotNull null
            RemoteImage(url, line.substring(tab + 1).take(200))
        }.distinctBy { it.url }.toList()
    }
}
