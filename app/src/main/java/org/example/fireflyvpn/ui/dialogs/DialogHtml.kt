package org.example.fireflyvpn.ui.dialogs

import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Html
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.style.*
import androidx.core.graphics.ColorUtils
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Locale

internal fun parseDialogHtml(raw: String, imageGetter: Html.ImageGetter? = null,
    options: DialogHtmlOptions = DialogHtmlOptions()): Spanned =
    DialogHtmlRenderer(options, imageGetter).render(normalizeDialogHtml(raw))

internal fun normalizeDialogHtml(raw: String): String {
    if (raw.isBlank()) return ""
    val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
    if (HTML_TAG.containsMatchIn(normalized)) return normalized
    return normalized.split('\n').joinToString("<br/>") { Html.escapeHtml(it) }
}

private data class HtmlTextStyle(
    val sizeSp: Float,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean? = null,
    val strike: Boolean = false,
    val foreground: Int? = null,
    val background: Int? = null,
    val family: String? = null,
    val script: Int = 0
)

/** HTML fragments stay native text; each text run receives its resolved inherited style. */
private class DialogHtmlRenderer(private val options: DialogHtmlOptions, private val images: Html.ImageGetter?) {
    private val output = SpannableStringBuilder()
    private var automaticLastBreak = false
    private var listDepth = 0
    private val listParagraphs = hashSetOf<Int>()
    private val paragraphDecorations = mutableListOf<Triple<Any, Int, Int>>()

    fun render(html: String): Spanned {
        val body = Jsoup.parseBodyFragment(html, options.baseUrl).body()
        val style = HtmlTextStyle(options.baseTextSizeSp)
        body.childNodes().forEach { renderNode(it, style) }
        if (automaticLastBreak && output.endsWith('\n')) output.delete(output.length - 1, output.length)
        // SPAN_PARAGRAPH at the current buffer end expands when text is appended. Attach it only
        // after rendering, otherwise list indentation and rules leak into following paragraphs.
        paragraphDecorations.forEach { (span, start, end) ->
            val finalEnd = end.coerceAtMost(output.length)
            if (finalEnd > start) output.setSpan(span, start, finalEnd, Spanned.SPAN_PARAGRAPH)
        }
        return SpannedString(output)
    }

    private fun renderNode(node: Node, parent: HtmlTextStyle, mergeFirstBlock: Boolean = false) {
        when (node) {
            is TextNode -> appendText(node.wholeText, parent)
            is Element -> renderElement(node, parent, mergeFirstBlock)
        }
    }

    private fun renderElement(element: Element, parent: HtmlTextStyle, mergeFirstBlock: Boolean) {
        val tag = element.normalName()
        if (tag in HIDDEN || element.hasAttr("hidden")) return
        val css = dialogHtmlCss(element.attr("style"))
        if (css["display"].equals("none", true) || css["visibility"].equals("hidden", true)) return
        val style = styleFor(element, parent, css)
        when (tag) {
            "br" -> { output.append('\n'); automaticLastBreak = false; return }
            "hr" -> {
                blockBreak()
                val start = output.length
                output.append('\u200B')
                automaticLastBreak = false
                blockBreak()
                paragraphSpan(DialogHorizontalRuleSpan(ColorUtils.setAlphaComponent(options.textColor, 90),
                    options.density.coerceAtLeast(1f)), start, output.length)
                return
            }
            "img" -> { renderImage(element, style, css); return }
            "ol", "ul" -> { renderList(element, style); return }
        }
        val block = tag in BLOCKS
        if (block && !mergeFirstBlock) blockBreak()
        val start = output.length
        element.childNodes().forEach { renderNode(it, style) }
        val contentEnd = output.length
        if (block) blockBreak()
        if (tag == "a" && contentEnd > start) {
            resolveDialogHtmlUrl(element.attr("href"), options.baseUrl)?.let {
                // Apply link defaults before the text runs' explicit colors/decorations.
                output.setSpan(URLSpan(it), start, contentEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE or (1 shl Spanned.SPAN_PRIORITY_SHIFT))
            }
        }
        if (block && output.length > start) {
            if (tag == "blockquote") paragraphSpan(QuoteSpan(), paragraphStart(start), output.length)
            val alignment = (css["text-align"] ?: element.attr("align")).lowercase(Locale.ROOT)
            when (alignment) {
                "center" -> Layout.Alignment.ALIGN_CENTER
                "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                "left", "start" -> Layout.Alignment.ALIGN_NORMAL
                else -> null
            }?.let { paragraphSpan(AlignmentSpan.Standard(it), paragraphStart(start), output.length) }
        }
    }

    private fun renderList(element: Element, style: HtmlTextStyle) {
        blockBreak()
        val ordered = element.normalName() == "ol"
        val reversed = ordered && element.hasAttr("reversed")
        val children = element.childNodes().filterNot {
            it is Element && (it.hasAttr("hidden") || dialogHtmlCss(it.attr("style"))["display"].equals("none", true))
        }
        val step = if (reversed) -1 else 1
        var number = element.attr("start").toLongOrNull()
            ?: if (reversed) children.count { it is Element && it.normalName() == "li" }.toLong() else 1L
        listDepth++
        children.forEach { child ->
            if (child is Element && child.normalName() == "li") {
                val css = dialogHtmlCss(child.attr("style"))
                if (child.hasAttr("hidden") || css["display"].equals("none", true)) return@forEach
                child.attr("value").toLongOrNull()?.let { number = it }
                val itemStyle = styleFor(child, style, css)
                renderListItem(child, itemStyle, if (ordered) "$number. " else null)
                if ((step > 0 && number < Long.MAX_VALUE) || (step < 0 && number > Long.MIN_VALUE)) number += step
            } else renderNode(child, style)
        }
        listDepth--
        blockBreak()
    }

    private fun renderListItem(element: Element, style: HtmlTextStyle, prefix: String?) {
        blockBreak()
        val start = output.length
        if (prefix != null) appendStyled(prefix, style)
        var firstContent = true
        element.childNodes().forEach { child ->
            if (child is TextNode && child.isBlank) return@forEach
            renderNode(child, style, mergeFirstBlock = firstContent && child is Element && child.normalName() in BLOCKS)
            firstContent = false
        }
        if (output.length == start) output.append('\u200B')
        blockBreak()
        val indent = ((listDepth - 1) * 18f * options.density).toInt()
        val bullet = BulletSpan((8 * options.density).toInt())
        val prefixWidth = if (prefix == null) bullet.getLeadingMargin(true) else Paint().apply {
            textSize = style.sizeSp * options.scaledDensity
            typeface = Typeface.create(style.family ?: "sans-serif", if (style.bold) Typeface.BOLD else Typeface.NORMAL)
        }.measureText(prefix).toInt() + (2 * options.density).toInt()
        var paragraph = start
        while (paragraph < output.length) {
            val next = output.indexOf('\n', paragraph).let { if (it < 0) output.length else it + 1 }
            if (listParagraphs.add(paragraph)) {
                if (prefix == null && paragraph == start) paragraphSpan(bullet, paragraph, next)
                val leading = if (paragraph == start) indent else indent + prefixWidth
                val continuation = if (prefix == null && paragraph == start) indent else indent + prefixWidth
                if (leading > 0 || continuation > 0) paragraphSpan(
                    LeadingMarginSpan.Standard(leading, continuation), paragraph, next)
            }
            paragraph = next
        }
    }

    private fun renderImage(element: Element, style: HtmlTextStyle, css: Map<String, String>) {
        val alt = element.attr("alt")
        val source = resolveDialogHtmlUrl(element.attr("src"), options.baseUrl, image = true)
        val image = DialogHtmlImage(source.orEmpty(), alt,
            dialogHtmlLength(css["width"] ?: element.attr("width")),
            dialogHtmlLength(css["height"] ?: element.attr("height"))?.takeUnless { it.percent },
            css["max-width"]?.let(::dialogHtmlLength))
        if (images == null) {
            if (alt.isNotBlank()) appendStyled(alt, style)
            return
        }
        val drawable = if (images is DialogHtmlImageGetter) images.getDrawable(image) else images.getDrawable(image.source)
        if (drawable == null) { if (alt.isNotBlank()) appendStyled(alt, style); return }
        val start = output.length
        output.append('\uFFFC')
        automaticLastBreak = false
        val span = ImageSpan(drawable, image.source)
        if (Build.VERSION.SDK_INT >= 30 && alt.isNotBlank()) span.contentDescription = alt
        output.setSpan(span, start, output.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun appendText(text: String, style: HtmlTextStyle) {
        val collapsed = buildString {
            text.forEach { c ->
                if (c in " \n\r\t\u000C") {
                    val previous = lastOrNull() ?: output.lastOrNull()
                    if (previous != null && previous != ' ' && previous != '\n') append(' ')
                } else append(c)
            }
        }
        if (collapsed.isNotEmpty()) appendStyled(collapsed, style)
    }

    private fun appendStyled(text: String, style: HtmlTextStyle) {
        val start = output.length
        output.append(text)
        automaticLastBreak = false
        fun span(value: Any) { output.setSpan(value, start, output.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE) }
        if (style.bold || style.italic) span(StyleSpan((if (style.bold) Typeface.BOLD else 0) or (if (style.italic) Typeface.ITALIC else 0)))
        if (style.underline == true) span(UnderlineSpan()) else if (style.underline == false) span(DialogNoUnderlineSpan())
        if (style.strike) span(StrikethroughSpan())
        if (style.sizeSp != options.baseTextSizeSp) span(RelativeSizeSpan(style.sizeSp / options.baseTextSizeSp))
        style.foreground?.let { span(ForegroundColorSpan(it)) }
        style.background?.let { span(BackgroundColorSpan(it)) }
        style.family?.let { span(TypefaceSpan(it)) }
        if (style.script > 0) span(SuperscriptSpan()) else if (style.script < 0) span(SubscriptSpan())
    }

    private fun styleFor(element: Element, parent: HtmlTextStyle, css: Map<String, String>): HtmlTextStyle {
        var style = parent
        when (val tag = element.normalName()) {
            "b", "strong" -> style = style.copy(bold = true)
            "i", "em", "cite", "dfn" -> style = style.copy(italic = true)
            "u" -> style = style.copy(underline = true)
            "s", "del", "strike" -> style = style.copy(strike = true)
            "sup" -> style = style.copy(script = 1)
            "sub" -> style = style.copy(script = -1)
            "tt" -> style = style.copy(family = "monospace")
            "small" -> style = style.copy(sizeSp = (parent.sizeSp * 0.8f).coerceAtLeast(10f))
            "big" -> style = style.copy(sizeSp = (parent.sizeSp * 1.25f).coerceAtMost(28f))
            "mark" -> style = style.copy(background = options.highlightBackground, foreground = options.highlightForeground)
            "font" -> style = style.copy(foreground = dialogHtmlColor(element.attr("color")) ?: style.foreground,
                family = element.attr("face").takeIf { it in FAMILIES } ?: style.family)
            in HEADINGS -> style = style.copy(bold = true,
                sizeSp = (options.baseTextSizeSp * HEADING_SIZES[tag.last() - '1']).coerceIn(10f, 28f))
        }
        css["font-size"]?.let { value -> dialogHtmlFontSize(value, parent.sizeSp, options.baseTextSizeSp)?.let { style = style.copy(sizeSp = it) } }
        css["font-weight"]?.lowercase(Locale.ROOT)?.let { value ->
            val bold = when (value) { "normal" -> false; "bold", "bolder" -> true; else -> value.toIntOrNull()?.let { it >= 600 } }
            if (bold != null) style = style.copy(bold = bold)
        }
        css["font-style"]?.lowercase(Locale.ROOT)?.let { if (it in setOf("normal", "italic", "oblique")) style = style.copy(italic = it != "normal") }
        css["text-decoration"]?.lowercase(Locale.ROOT)?.let { style = style.copy(underline = "underline" in it, strike = "line-through" in it) }
        css["color"]?.let(::dialogHtmlColor)?.let { style = style.copy(foreground = it) }
        (css["background-color"] ?: css["background"])?.let(::dialogHtmlColor)?.let { style = style.copy(background = it) }
        css["font-family"]?.substringBefore(',')?.trim()?.trim('\'', '"')?.lowercase(Locale.ROOT)
            ?.takeIf { it in FAMILIES }?.let { style = style.copy(family = it) }
        return style
    }

    private fun blockBreak() {
        if (output.isNotEmpty() && !output.endsWith('\n')) { output.append('\n'); automaticLastBreak = true }
    }

    private fun paragraphStart(position: Int): Int = output.lastIndexOf('\n', position - 1) + 1
    private fun paragraphSpan(span: Any, start: Int, end: Int) {
        if (end > start) paragraphDecorations += Triple(span, start, end)
    }
}

private val HTML_TAG = Regex("""<\s*/?\s*[a-zA-Z][^>]*>""")
private val HIDDEN = setOf("head", "title", "script", "style", "template")
private val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
private val BLOCKS = setOf("p", "div", "blockquote", "li", "section", "article", "header", "footer") + HEADINGS
private val FAMILIES = setOf("monospace", "serif", "sans-serif")
private val HEADING_SIZES = floatArrayOf(1.5f, 1.4f, 1.3f, 1.2f, 1.1f, 1f)
