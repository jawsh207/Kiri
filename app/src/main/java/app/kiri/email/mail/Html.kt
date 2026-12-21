package app.kiri.email.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI

/** One remote image kept for the Show remote images button. Only https links are kept. */
data class RemoteImage(val url: String, val alt: String)

/** HTML ready for the WebView, whether remote images exist, and those images in order. */
data class SanitizedHtml(
    val html: String,
    val remoteBlocked: Boolean,
    val images: List<RemoteImage> = emptyList(),
)

/**
 * Keeps mail HTML and styles so the message keeps its formatting. Scripts, frames, forms,
 * event attributes and unsafe links are removed. Known trackers and tracking pixels are
 * removed; other remote images stay in the HTML but are blocked by the WebView until the user
 * taps Show remote images. The result is drawn in a locked WebView with JavaScript off.
 */
object HtmlSanitizer {
    const val MAX_INPUT_CHARS = 2_000_000
    const val MAX_IMAGES = 100
    const val MAX_IMAGE_URL_CHARS = 2048

    private const val REMOVED_TAGS =
        "script, iframe, frame, frameset, object, embed, applet, form, input, button, select, " +
            "textarea, meta, base, link, svg, canvas, video, audio, source, track, template"
    private val EVENT_ATTR = Regex("^on", RegexOption.IGNORE_CASE)
    private val UNSAFE_SCHEME = Regex("^\\s*(javascript|vbscript|data|file|content|blob|about|intent):", RegexOption.IGNORE_CASE)
    private val CSS_IMPORT = Regex("@import[^;]*(;|$)", RegexOption.IGNORE_CASE)
    private val CSS_URL = Regex("url\\(\\s*(['\"]?)([^)'\"]*)\\1\\s*\\)", RegexOption.IGNORE_CASE)
    private val CSS_DANGEROUS = Regex("expression\\s*\\(|javascript\\s*:|behavior\\s*:|-moz-binding", RegexOption.IGNORE_CASE)
    private val STYLE_DIM = Regex("(?:^|;)\\s*(width|height)\\s*:\\s*(\\d+)(?:px)?\\s*(?:;|$)", RegexOption.IGNORE_CASE)
    private val DIMENSION = Regex("^(\\d+)(px)?$", RegexOption.IGNORE_CASE)
    private val WHITESPACE = Regex("\\s+")

    private val TRACKER_HOSTS = setOf(
        "google-analytics.com", "googletagmanager.com", "doubleclick.net", "googlesyndication.com",
        "scorecardresearch.com", "quantserve.com", "chartbeat.net", "chartbeat.com", "hs-analytics.net",
        "bat.bing.com", "ads.linkedin.com", "px.ads.linkedin.com", "static.ads-twitter.com",
        "analytics.twitter.com", "pixel.wp.com", "stats.wordpress.com", "cdn.mxpnl.com",
        "api.mixpanel.com", "amazon-adsystem.com", "ib.adnxs.com", "pixel.facebook.com",
        "connect.facebook.net", "trk.klclick.com", "pixel.quantserve.com",
    )

    private const val FIT_STYLE =
        "body{overflow-wrap:break-word}img{max-width:100%!important;height:auto!important}table{max-width:100%!important}"

    /** Returns safe HTML for display, whether remote images exist, and the image list. */
    fun sanitize(rawHtml: String): SanitizedHtml {
        val input = if (rawHtml.length > MAX_INPUT_CHARS) rawHtml.substring(0, MAX_INPUT_CHARS) else rawHtml
        if (input.isBlank()) return SanitizedHtml("", false)
        // Jsoup only parses; it never downloads images, styles or frames.
        val dirty: Document = Jsoup.parse(input)
        val images = mutableListOf<RemoteImage>()

        for (name in REMOVED_TAGS.split(',')) dirty.select(name.trim()).remove()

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
                if (EVENT_ATTR.containsMatchIn(key) || key == "srcdoc" || key == "formaction") {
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
                val url = element.attr("background").trim()
                if (isSafeImageUrl(url) && !isTrackerUrl(url) && addImage(images, url, "")) {
                    element.attr("background", url)
                } else {
                    element.removeAttr("background")
                }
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
            val src = img.attr("src").trim()
            val alt = cleanAlt(img.attr("alt"))
            if (isTrackingPixel(img) || !isSafeImageUrl(src) || isTrackerUrl(src) || !addImage(images, src, alt)) {
                img.remove()
                continue
            }
            img.attr("src", src)
            img.removeAttr("srcset")
            img.removeAttr("sizes")
        }

        val head = dirty.head()
        head.prependElement("meta").attr("name", "viewport").attr("content", "width=device-width, initial-scale=1")
        head.appendElement("style").appendText(FIT_STYLE)
        dirty.outputSettings().prettyPrint(false).charset("UTF-8")
        return SanitizedHtml("<!DOCTYPE html>\n" + dirty.html(), images.isNotEmpty(), images)
    }

    /** Plain text from cleaned HTML, used for previews and quoted replies. */
    fun toPlainText(sanitizedHtml: String): String {
        if (sanitizedHtml.isBlank()) return ""
        return Jsoup.parse(sanitizedHtml).body().text()
    }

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

    /** True only for absolute https image links without credentials or control characters. */
    fun isSafeImageUrl(raw: String): Boolean {
        val uri = safeUri(raw, MAX_IMAGE_URL_CHARS) ?: return false
        return uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null
    }

    /** True for known tracker hosts and common tracking pixel paths. */
    fun isTrackerUrl(raw: String): Boolean {
        val uri = safeUri(raw, MAX_IMAGE_URL_CHARS) ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isNotEmpty() && TRACKER_HOSTS.any { host == it || host.endsWith(".$it") }) return true
        val path = uri.path.orEmpty().lowercase()
        if (host.endsWith("facebook.com") && path.startsWith("/tr")) return true
        if (host.endsWith("sendgrid.net") && path.startsWith("/wf/open")) return true
        if (host.endsWith("list-manage.com") && path.contains("/track")) return true
        if (host.endsWith("mailgun.org") && path.startsWith("/o/")) return true
        if (host.endsWith("mandrillapp.com") && path.contains("/track")) return true
        if (path == "/pixel" || path.startsWith("/pixel/") || path.endsWith("/pixel.gif") ||
            path.endsWith("/open.gif") || path.endsWith("/track.gif") || path.endsWith("/1x1.gif")
        ) return true
        return false
    }

    private fun safeUri(raw: String, maxChars: Int): URI? {
        val url = raw.trim()
        if (url.isEmpty() || url.length > maxChars) return null
        if (url.any { it.code <= 0x20 || it.code == 0x7f }) return null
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
            val url = match.groupValues[2].trim()
            if (isSafeImageUrl(url) && !isTrackerUrl(url) && addImage(images, url, "")) match.value else "none"
        }
        return out.replace(CSS_DANGEROUS, "")
    }

    private fun addImage(images: MutableList<RemoteImage>, url: String, alt: String): Boolean {
        if (images.none { it.url == url }) {
            if (images.size >= MAX_IMAGES) return false
            images += RemoteImage(url, alt)
        }
        return true
    }

    private fun isTrackingPixel(img: Element): Boolean {
        val width = dimension(img.attr("width")) ?: styleDimension(img.attr("style"), "width")
        val height = dimension(img.attr("height")) ?: styleDimension(img.attr("style"), "height")
        if (width != null && width <= 1) return true
        if (height != null && height <= 1) return true
        val style = img.attr("style").lowercase().filterNot { it.isWhitespace() }
        if (style.contains("display:none") || style.contains("visibility:hidden") || style.contains("opacity:0")) return true
        val src = img.attr("src").trim()
        return src.isEmpty() || isTrackerUrl(src)
    }

    private fun dimension(value: String): Int? =
        DIMENSION.matchEntire(value.trim())?.groupValues?.get(1)?.toIntOrNull()

    private fun styleDimension(style: String, name: String): Int? =
        STYLE_DIM.findAll(style)
            .firstOrNull { it.groupValues[1].equals(name, ignoreCase = true) }
            ?.groupValues?.get(2)?.toIntOrNull()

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
            val url = line.substring(0, tab)
            if (!HtmlSanitizer.isSafeImageUrl(url)) return@mapNotNull null
            RemoteImage(url, line.substring(tab + 1).take(200))
        }.toList()
    }
}
