package app.kiri.email.mail

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.net.URI

/** One remote image kept as a blocked placeholder. Only https links are kept. */
data class RemoteImage(val url: String, val alt: String)

/** Cleaned HTML, whether remote content was present, and the blocked images in order. */
data class SanitizedHtml(
    val html: String,
    val remoteBlocked: Boolean,
    val images: List<RemoteImage> = emptyList(),
)

/**
 * Cleans mail HTML with a strict allowlist before it is stored. Scripts, frames, forms, event
 * attributes and styles are removed. Links keep only http, https and mailto. Remote images
 * become numbered placeholders; their https URLs are kept apart from the HTML and are fetched
 * only after the user asks. Small font hints (`<small>`, small `font-size` and `<font size>`)
 * become `<small>` tags so footers stay smaller than the body. The result is drawn by native
 * Compose text: the app has no WebView.
 */
object HtmlSanitizer {
    const val MAX_INPUT_CHARS = 2_000_000
    const val MAX_IMAGES = 12
    const val MAX_IMAGE_URL_CHARS = 2048

    private val SAFELIST: Safelist = Safelist()
        .addTags(
            "a", "p", "br", "div", "span", "b", "strong", "i", "em", "u", "s", "strike",
            "del", "ins", "sub", "sup", "blockquote", "pre", "code", "ul", "ol", "li",
            "h1", "h2", "h3", "h4", "h5", "h6", "hr", "table", "thead", "tbody", "tfoot",
            "tr", "th", "td", "caption", "dl", "dt", "dd", "small", "center", "kiri-img",
        )
        .addAttributes("a", "href", "title")
        .addProtocols("a", "href", "http", "https", "mailto")
        .addAttributes("kiri-img", "data-index")
        .addAttributes("td", "colspan", "rowspan")
        .addAttributes("th", "colspan", "rowspan")
        .addAttributes("ol", "start")
        .addEnforcedAttribute("a", "rel", "noopener noreferrer nofollow")

    private val REMOTE_TAGS = "img, picture, source, video, audio, iframe, frame, frameset, object, embed, applet, link, base, form, input, button, select, textarea, svg, canvas, meta"
    private val REMOTE_STYLE = Regex("url\\s*\\(|@import", RegexOption.IGNORE_CASE)
    private val STYLE_COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val STYLE_RULE = Regex("([^{}]+)\\{([^{}]*)\\}", RegexOption.DOT_MATCHES_ALL)
    private val SMALL_SELECTOR = Regex("^[.#][a-z0-9_-]+$|^[a-z][a-z0-9_-]*(\\.[a-z0-9_-]+)?$", RegexOption.IGNORE_CASE)
    private const val MAX_STYLE_RULES = 200
    private val FONT_SIZE = Regex("font-size\\s*:\\s*([^;!}]+)", RegexOption.IGNORE_CASE)
    private val FONT_SHORTHAND = Regex("(?:^|;)\\s*font\\s*:\\s*([^;!}]+)", RegexOption.IGNORE_CASE)
    private val FONT_SIZE_NUMBER = Regex("^([0-9]*\\.?[0-9]+)\\s*(px|pt|em|rem|%)?$", RegexOption.IGNORE_CASE)
    private val SMALL_KEYWORDS = setOf("xx-small", "x-small", "small", "smaller")
    private val SMALL_FONT_SIZES = setOf("1", "2", "-1", "-2")

    /** Returns safe HTML for storage, whether remote content was removed, and the blocked images. */
    fun sanitize(rawHtml: String): SanitizedHtml {
        val input = if (rawHtml.length > MAX_INPUT_CHARS) rawHtml.substring(0, MAX_INPUT_CHARS) else rawHtml
        if (input.isBlank()) return SanitizedHtml("", false)
        // Jsoup only parses; it never downloads images, styles or frames.
        val dirty: Document = Jsoup.parse(input)
        val remote = dirty.select(REMOTE_TAGS).isNotEmpty() || REMOTE_STYLE.containsMatchIn(input)
        dirty.select("kiri-img").remove()
        val images = collectImages(dirty)
        keepSmallText(dirty)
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
        return SanitizedHtml(clean.body().html(), remote, images)
    }

    /** Plain text from already-cleaned HTML, used for previews and quoted replies. */
    fun toPlainText(sanitizedHtml: String): String {
        if (sanitizedHtml.isBlank()) return ""
        return Jsoup.parse(sanitizedHtml).text()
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

    private fun collectImages(dirty: Document): List<RemoteImage> {
        val images = mutableListOf<RemoteImage>()
        for (img in dirty.select("img").toList()) {
            val src = img.attr("src").trim().ifEmpty { img.attr("data-src").trim() }
            val alt = img.attr("alt")
                .filter { it == '\t' || it.code >= 0x20 }
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(200)
            if (images.size < MAX_IMAGES && isSafeImageUrl(src)) {
                val index = images.size
                images += RemoteImage(src, alt)
                img.replaceWith(Element("kiri-img").attr("data-index", index.toString()))
            } else {
                img.remove()
            }
        }
        return images
    }

    /** Turns small font hints into `<small>` before the cleaner strips styles and `<font>`. */
    private fun keepSmallText(dirty: Document) {
        val small = linkedSetOf<Element>()
        for (element in dirty.select("[style]").toList()) {
            if (element.normalName().equals("small", ignoreCase = true)) continue
            if (hasSmallFontSize(element.attr("style"))) small.add(element)
        }
        for (font in dirty.select("font[size]").toList()) {
            if (font.attr("size").trim() in SMALL_FONT_SIZES) small.add(font)
        }
        for (selectors in smallStyleSelectors(dirty)) {
            for (selector in selectors) {
                val elements = try {
                    dirty.select(selector)
                } catch (_: Exception) {
                    emptyList()
                }
                for (element in elements) {
                    if (!element.normalName().equals("small", ignoreCase = true)) small.add(element)
                }
            }
        }
        for (element in small) wrapChildren(element, "small")
    }

    /** Simple class, id or tag rules with a small font size from embedded `<style>` blocks. */
    private fun smallStyleSelectors(dirty: Document): List<List<String>> {
        val out = mutableListOf<List<String>>()
        for (style in dirty.select("style")) {
            if (out.size >= MAX_STYLE_RULES) break
            val css = style.data().replace(STYLE_COMMENT, " ")
            for (match in STYLE_RULE.findAll(css)) {
                if (out.size >= MAX_STYLE_RULES) break
                if (!hasSmallFontSize(match.groupValues[2])) continue
                val selectors = match.groupValues[1].split(',')
                    .map { it.trim().lowercase() }
                    .filter { it.length <= 80 && SMALL_SELECTOR.matches(it) }
                if (selectors.isNotEmpty()) out += selectors
            }
        }
        return out
    }

    private fun hasSmallFontSize(style: String): Boolean {
        val value = fontSizeValue(style) ?: return false
        if (value in SMALL_KEYWORDS) return true
        val number = FONT_SIZE_NUMBER.matchEntire(value) ?: return false
        val amount = number.groupValues[1].toDoubleOrNull() ?: return false
        return when (number.groupValues[2]) {
            "px" -> amount <= 13.5
            "pt" -> amount <= 10.0
            "em", "rem" -> amount <= 0.9
            "%" -> amount <= 90.0
            else -> false
        }
    }

    private fun fontSizeValue(style: String): String? {
        FONT_SIZE.find(style)?.let { return it.groupValues[1].trim().lowercase() }
        val shorthand = FONT_SHORTHAND.find(style)?.groupValues?.get(1) ?: return null
        return shorthand.split('/', ' ', '\t', '\n', '\r')
            .map { it.trim().lowercase() }
            .firstOrNull { it in SMALL_KEYWORDS || FONT_SIZE_NUMBER.matches(it) }
    }

    private fun wrapChildren(element: Element, tag: String) {
        val wrapper = Element(tag)
        for (child in element.childNodes().toList()) wrapper.appendChild(child)
        element.appendChild(wrapper)
    }
}

/** Plain-text storage for the blocked image list. URLs and alt text contain no newlines. */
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
