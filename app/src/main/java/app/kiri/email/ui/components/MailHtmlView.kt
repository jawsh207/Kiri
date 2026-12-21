package app.kiri.email.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kiri.email.R
import app.kiri.email.mail.HtmlSanitizer
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Draws cleaned mail HTML with native Compose text. There is no WebView and no JavaScript.
 * Headings, lists, quotes, tables, bold, italics, underline, strike-through, code, small text
 * and links are kept. Blocked images show a small placeholder until the user loads them; loaded
 * images are drawn inline with [InlineTextContent]. Links are clickable only after a tap and go
 * through [onOpenLink], which checks the scheme again. The HTML must already have passed
 * [HtmlSanitizer].
 */
@Composable
fun MailHtmlView(
    html: String,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    images: Map<Int, ImageBitmap> = emptyMap(),
    imageAlts: List<String> = emptyList(),
) {
    val scheme = MaterialTheme.colorScheme
    val latestOnOpen = rememberUpdatedState(onOpenLink)
    val placeholder = stringResource(R.string.remote_image_placeholder)
    val density = LocalDensity.current
    val annotated = remember(html, scheme.primary, scheme.onSurfaceVariant, scheme.surfaceContainerHighest, images, imageAlts, placeholder) {
        renderMailHtml(
            html = html,
            linkColor = scheme.primary,
            quoteColor = scheme.onSurfaceVariant,
            codeBackground = scheme.surfaceContainerHighest,
            loadedImages = images.keys,
            imageAlts = imageAlts,
            placeholder = placeholder,
            onOpenLink = { url -> latestOnOpen.value(url) },
        )
    }
    BoxWithConstraints(modifier) {
        val widthLimit = maxWidth.value.takeIf { it.isFinite() }?.let { minOf(it, 320f) } ?: 320f
        val inlineContent = images.mapValues { (index, bitmap) ->
            val width = bitmap.width.coerceAtLeast(1).toFloat()
            val height = bitmap.height.coerceAtLeast(1).toFloat()
            var shownWidth = widthLimit
            var shownHeight = shownWidth * height / width
            if (shownHeight > 480f) {
                shownHeight = 480f
                shownWidth = shownHeight * width / height
            }
            InlineTextContent(
                Placeholder(
                    width = with(density) { shownWidth.dp.toSp() },
                    height = with(density) { shownHeight.dp.toSp() },
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                ),
            ) {
                Image(
                    bitmap = bitmap,
                    contentDescription = imageAlts.getOrNull(index).orEmpty().ifBlank { placeholder },
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
            }
        }.mapKeys { "kiri-img-${it.key}" }
        SelectionContainer {
            Text(
                annotated,
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurface,
                modifier = Modifier.fillMaxWidth(),
                inlineContent = inlineContent,
            )
        }
    }
}

private data class InlineStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
    val heading: Int = 0,
    val quote: Boolean = false,
    val pre: Boolean = false,
    val small: Boolean = false,
)

private class RenderContext(
    val linkColor: Color,
    val quoteColor: Color,
    val codeBackground: Color,
    val loadedImages: Set<Int>,
    val imageAlts: List<String>,
    val placeholder: String,
    val onOpenLink: (String) -> Unit,
) {
    var last: Char? = null
    var trailingNewlines: Int = 0
    var trailingSpace: Boolean = false
}

internal fun renderMailHtml(
    html: String,
    linkColor: Color,
    quoteColor: Color,
    codeBackground: Color,
    loadedImages: Set<Int>,
    imageAlts: List<String>,
    placeholder: String,
    onOpenLink: (String) -> Unit,
): AnnotatedString {
    val document = Jsoup.parseBodyFragment(html).outputSettings(org.jsoup.nodes.Document.OutputSettings().prettyPrint(false).charset("UTF-8"))
    val ctx = RenderContext(linkColor, quoteColor, codeBackground, loadedImages, imageAlts, placeholder, onOpenLink)
    return buildAnnotatedString {
        renderMailChildren(this, document.body(), InlineStyle(), ctx, listDepth = 0)
    }
}

private fun renderMailChildren(
    builder: AnnotatedString.Builder,
    parent: Node,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    for (child in parent.childNodes()) renderMailNode(builder, child, style, ctx, listDepth)
}

private fun renderMailNode(
    builder: AnnotatedString.Builder,
    node: Node,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    when (node) {
        is TextNode -> appendNodeText(builder, node.wholeText, style, ctx, preserve = style.pre)
        is Element -> renderMailElement(builder, node, style, ctx, listDepth)
        else -> renderMailChildren(builder, node, style, ctx, listDepth)
    }
}

private fun renderMailElement(
    builder: AnnotatedString.Builder,
    element: Element,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    when (element.normalName().lowercase()) {
        "br" -> appendLineBreak(builder, ctx)
        "hr" -> {
            ensureBreaks(builder, ctx, 2)
            rawStyled(builder, "────────", SpanStyle(color = ctx.quoteColor), ctx)
            ensureBreaks(builder, ctx, 2)
        }
        "p", "div", "section", "article", "header", "footer", "main", "aside", "center", "caption",
        "figure", "figcaption", "address", "dl", "dt", "dd" -> {
            ensureBreaks(builder, ctx, 2)
            renderMailChildren(builder, element, style, ctx, listDepth)
            ensureBreaks(builder, ctx, 2)
        }
        "h1", "h2", "h3", "h4", "h5", "h6" -> {
            val level = element.normalName()[1].digitToIntOrNull() ?: 3
            ensureBreaks(builder, ctx, 2)
            renderMailChildren(builder, element, style.copy(heading = level), ctx, listDepth)
            ensureBreaks(builder, ctx, 2)
        }
        "blockquote" -> {
            ensureBreaks(builder, ctx, 2)
            rawStyled(builder, "│ ", SpanStyle(color = ctx.quoteColor), ctx)
            renderMailChildren(builder, element, style.copy(quote = true), ctx, listDepth)
            ensureBreaks(builder, ctx, 2)
        }
        "ul" -> renderMailList(builder, element, ordered = false, start = 1, style, ctx, listDepth)
        "ol" -> renderMailList(builder, element, ordered = true, start = element.attr("start").toIntOrNull()?.coerceIn(0, 9999) ?: 1, style, ctx, listDepth)
        "li" -> {
            ensureBreaks(builder, ctx, 1)
            rawStyled(builder, "• ", SpanStyle(color = ctx.quoteColor), ctx)
            renderMailChildren(builder, element, style, ctx, listDepth)
            ensureBreaks(builder, ctx, 1)
        }
        "pre" -> {
            ensureBreaks(builder, ctx, 2)
            renderMailChildren(builder, element, style.copy(pre = true, code = true), ctx, listDepth)
            ensureBreaks(builder, ctx, 2)
        }
        "code", "kbd", "samp", "tt" -> renderMailChildren(builder, element, style.copy(code = true), ctx, listDepth)
        "b", "strong" -> renderMailChildren(builder, element, style.copy(bold = true), ctx, listDepth)
        "i", "em", "cite", "var" -> renderMailChildren(builder, element, style.copy(italic = true), ctx, listDepth)
        "u", "ins" -> renderMailChildren(builder, element, style.copy(underline = true), ctx, listDepth)
        "s", "strike", "del" -> renderMailChildren(builder, element, style.copy(strike = true), ctx, listDepth)
        "small" -> renderMailChildren(builder, element, style.copy(small = true), ctx, listDepth)
        "kiri-img", "img" -> appendMailImage(builder, element, ctx)
        "a" -> {
            val href = element.attr("href").trim()
            val next = if (HtmlSanitizer.isSafeLink(href)) style.copy(link = href) else style
            renderMailChildren(builder, element, next, ctx, listDepth)
        }
        "table" -> {
            ensureBreaks(builder, ctx, 2)
            renderMailTable(builder, element, style, ctx, listDepth)
            ensureBreaks(builder, ctx, 2)
        }
        else -> renderMailChildren(builder, element, style, ctx, listDepth)
    }
}

private fun renderMailList(
    builder: AnnotatedString.Builder,
    element: Element,
    ordered: Boolean,
    start: Int,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    ensureBreaks(builder, ctx, 2)
    if (listDepth > 6) return
    val indent = "   ".repeat(listDepth.coerceAtMost(3))
    var number = start
    for (child in element.children()) {
        if (child.normalName().equals("li", ignoreCase = true)) {
            ensureBreaks(builder, ctx, 1)
            rawStyled(builder, indent + if (ordered) "${number++}. " else "• ", SpanStyle(color = ctx.quoteColor), ctx)
            for (inner in child.childNodes()) {
                if (inner is Element && (inner.normalName() == "ul" || inner.normalName() == "ol")) {
                    renderMailList(
                        builder, inner, inner.normalName() == "ol",
                        inner.attr("start").toIntOrNull()?.coerceIn(0, 9999) ?: 1,
                        style, ctx, listDepth + 1,
                    )
                } else {
                    renderMailNode(builder, inner, style, ctx, listDepth)
                }
            }
        } else {
            renderMailNode(builder, child, style, ctx, listDepth)
        }
    }
    ensureBreaks(builder, ctx, 2)
}

private fun renderMailTable(
    builder: AnnotatedString.Builder,
    element: Element,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    for (row in element.select("tr")) {
        ensureBreaks(builder, ctx, 1)
        val cells = row.children().filter { it.normalName() == "td" || it.normalName() == "th" }
        for ((index, cell) in cells.withIndex()) {
            if (index > 0) rawStyled(builder, "  |  ", SpanStyle(color = ctx.quoteColor), ctx)
            val cellStyle = if (cell.normalName() == "th") style.copy(bold = true) else style
            // Cell content is usually inline. Use the inline renderer so cells stay on one line.
            renderCellChildren(builder, cell, cellStyle, ctx, listDepth)
        }
    }
}

private fun renderCellChildren(
    builder: AnnotatedString.Builder,
    cell: Element,
    style: InlineStyle,
    ctx: RenderContext,
    listDepth: Int,
) {
    for (child in cell.childNodes()) {
        when {
            child is TextNode -> appendNodeText(builder, child.wholeText, style, ctx, preserve = false)
            child is Element && child.normalName().equals("br", ignoreCase = true) -> appendRaw(builder, " ", ctx)
            child is Element && child.normalName().equals("kiri-img", ignoreCase = true) -> appendMailImage(builder, child, ctx)
            child is Element -> {
                val tag = child.normalName().lowercase()
                val next = when (tag) {
                    "b", "strong", "th" -> style.copy(bold = true)
                    "i", "em" -> style.copy(italic = true)
                    "u" -> style.copy(underline = true)
                    "s", "strike", "del" -> style.copy(strike = true)
                    "code" -> style.copy(code = true)
                    "small" -> style.copy(small = true)
                    "a" -> child.attr("href").trim().takeIf { HtmlSanitizer.isSafeLink(it) }?.let { style.copy(link = it) } ?: style
                    else -> style
                }
                renderCellChildren(builder, child, next, ctx, listDepth)
            }
            else -> Unit
        }
    }
}

private fun appendMailImage(
    builder: AnnotatedString.Builder,
    element: Element,
    ctx: RenderContext,
) {
    val index = element.attr("data-index").toIntOrNull() ?: return
    if (index in ctx.loadedImages) {
        val alt = ctx.imageAlts.getOrNull(index).orEmpty().ifBlank { ctx.placeholder }
        builder.appendInlineContent(id = "kiri-img-$index", alternateText = alt)
        ctx.last = ']'
        ctx.trailingSpace = false
        ctx.trailingNewlines = 0
    } else {
        val text = ctx.placeholder
        builder.withStyle(SpanStyle(color = ctx.quoteColor, fontSize = 13.sp)) { append(text) }
        ctx.last = text.lastOrNull()
        ctx.trailingSpace = false
        ctx.trailingNewlines = 0
    }
}

private fun appendNodeText(
    builder: AnnotatedString.Builder,
    raw: String,
    style: InlineStyle,
    ctx: RenderContext,
    preserve: Boolean,
) {
    if (raw.isEmpty()) return
    if (preserve) {
        appendStyledText(builder, raw, style, ctx)
        return
    }
    var text = raw.replace(WHITESPACE, " ")
    if (text.isEmpty()) return
    if (ctx.last == null || ctx.last == '\n' || ctx.trailingSpace) text = text.trimStart(' ')
    if (text.isEmpty()) return
    appendStyledText(builder, text, style, ctx)
}

private fun appendStyledText(builder: AnnotatedString.Builder, text: String, style: InlineStyle, ctx: RenderContext) {
    val span = spanStyle(style, ctx)
    val link = style.link
    if (link != null) {
        val annotation = LinkAnnotation.Url(
            url = link,
            styles = TextLinkStyles(style = SpanStyle(color = ctx.linkColor, textDecoration = TextDecoration.Underline)),
            linkInteractionListener = { ctx.onOpenLink(link) },
        )
        builder.withLink(annotation) { withStyle(span) { append(text) } }
    } else {
        builder.withStyle(span) { append(text) }
    }
    ctx.last = text.lastOrNull()
    ctx.trailingSpace = text.lastOrNull() == ' '
    val newlines = text.takeLastWhile { it == '\n' }.length
    ctx.trailingNewlines = if (newlines == text.length) ctx.trailingNewlines + newlines else newlines
}

private fun rawStyled(builder: AnnotatedString.Builder, text: String, span: SpanStyle, ctx: RenderContext) {
    builder.withStyle(span) { append(text) }
    ctx.last = text.lastOrNull()
    ctx.trailingSpace = text.lastOrNull() == ' '
    ctx.trailingNewlines = 0
}

private fun appendRaw(builder: AnnotatedString.Builder, text: String, ctx: RenderContext) {
    builder.append(text)
    ctx.last = text.lastOrNull()
    ctx.trailingSpace = text.lastOrNull() == ' '
    ctx.trailingNewlines = 0
}

private fun appendLineBreak(builder: AnnotatedString.Builder, ctx: RenderContext) {
    if (ctx.last == null) return
    builder.append('\n')
    ctx.last = '\n'
    ctx.trailingSpace = false
    ctx.trailingNewlines++
}

/** Makes sure the text ends with at least [count] line breaks (none at the very start). */
private fun ensureBreaks(builder: AnnotatedString.Builder, ctx: RenderContext, count: Int) {
    if (ctx.last == null) return
    while (ctx.trailingNewlines < count) appendLineBreak(builder, ctx)
}

private fun spanStyle(style: InlineStyle, ctx: RenderContext): SpanStyle {
    val decorations = buildList {
        if (style.underline || style.link != null) add(TextDecoration.Underline)
        if (style.strike) add(TextDecoration.LineThrough)
    }
    var span = SpanStyle()
    if (style.bold) span = span.copy(fontWeight = FontWeight.Bold)
    if (style.italic) span = span.copy(fontStyle = FontStyle.Italic)
    if (decorations.isNotEmpty()) span = span.copy(textDecoration = TextDecoration.combine(decorations))
    if (style.code) span = span.copy(fontFamily = FontFamily.Monospace, background = ctx.codeBackground)
    if (style.small) span = span.copy(fontSize = 13.sp)
    if (style.heading > 0) {
        span = span.copy(
            fontWeight = FontWeight.Bold,
            fontSize = when (style.heading) {
                1 -> 24.sp
                2 -> 21.sp
                3 -> 19.sp
                else -> 17.sp
            },
        )
    }
    if (style.quote) span = span.copy(color = ctx.quoteColor, fontStyle = FontStyle.Italic)
    if (style.link != null) span = span.copy(color = ctx.linkColor)
    return span
}

private val WHITESPACE = Regex("[\\r\\n\\t ]+")
