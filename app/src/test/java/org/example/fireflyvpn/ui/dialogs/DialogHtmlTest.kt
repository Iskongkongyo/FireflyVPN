package org.example.fireflyvpn.ui.dialogs

import android.app.Application
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.Html
import android.text.Spanned
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.BulletSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.URLSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.widget.TextView
import androidx.core.text.HtmlCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35], manifest = Config.NONE, application = Application::class)
class DialogHtmlTest {
    @Test
    fun `legacy mode reproduces the extra blank lines even with zero CSS margin`() {
        val source = "<p style=\"margin:0\">one</p><p style=\"margin:0\">two</p>"
        assertEquals("one\n\ntwo\n\n", HtmlCompat.fromHtml(source, HtmlCompat.FROM_HTML_MODE_LEGACY).toString())
        assertEquals("one\ntwo", parseDialogHtml(source).toString())
    }

    @Test
    fun `nested paragraphs and divs share a single separator`() {
        assertEquals("one\ntwo\nthree",
            parseDialogHtml("<div><p>one</p><p>two</p></div><div>three</div>").toString())
    }

    @Test
    fun `heading font size and weight remain while block spacing becomes compact`() {
        val parsed = parseDialogHtml("<h1>Title</h1><p>Body</p><h2>Next</h2>")
        assertEquals("Title\nBody\nNext", parsed.toString())
        assertEquals(2, parsed.spans<RelativeSizeSpan>().size)
        assertTrue(parsed.spans<StyleSpan>().all { it.style == Typeface.BOLD })
    }

    @Test
    fun `unordered list bullets and compact line separation remain`() {
        val parsed = parseDialogHtml("<ul><li>one</li><li>two</li></ul>")
        assertEquals("one\ntwo", parsed.toString())
        assertEquals(2, parsed.spans<BulletSpan>().size)
    }

    @Test
    fun `blockquote keeps its quote span and compact boundary`() {
        val parsed = parseDialogHtml("<blockquote>Quote</blockquote><p>Body</p>")
        assertEquals("Quote\nBody", parsed.toString())
        assertEquals(1, parsed.spans<QuoteSpan>().size)
    }

    @Test
    fun `explicit br and empty paragraph spacing are preserved`() {
        assertEquals("one\n\ntwo", parseDialogHtml("one<br><br/>two").toString())
        assertEquals("one\n\ntwo", parseDialogHtml("<p>one</p><p><br></p><p>two</p>").toString())
        assertEquals("one\n\n", parseDialogHtml("<p>one<br><br/></p>").toString())
        assertEquals("one\n", parseDialogHtml("<p>one<br class=\"keep\" /></p>").toString())
        assertEquals("one\n", parseDialogHtml("one\n").toString())
    }

    @Test
    fun `plain text LF CRLF CR and consecutive blank lines survive escaping`() {
        assertEquals("one\n\ntwo\nthree\nfour < 5 & done",
            parseDialogHtml("one\n\ntwo\r\nthree\rfour < 5 & done").toString())
    }

    @Test
    fun `old escape order reproduces lost plain text line breaks`() {
        val oldNormalized = Html.escapeHtml("one\ntwo").replace("\n", "<br/>")
        assertEquals("onetwo", HtmlCompat.fromHtml(oldNormalized, HtmlCompat.FROM_HTML_MODE_LEGACY).toString())
        assertEquals("one\ntwo", parseDialogHtml("one\ntwo").toString())
    }

    @Test
    fun `newlines used to format HTML source do not become extra br elements`() {
        assertEquals("one\ntwo", parseDialogHtml("<p>one</p>\r\n  <p>two</p>").toString())
    }

    @Test
    fun `inline emphasis underline strike and script positions remain`() {
        val parsed = parseDialogHtml("<b>B</b><em>I</em><u>U</u><del>S</del><sup>2</sup><sub>3</sub>")
        assertEquals("BIUS23", parsed.toString())
        assertEquals(setOf(Typeface.BOLD, Typeface.ITALIC), parsed.spans<StyleSpan>().map { it.style }.toSet())
        assertEquals(1, parsed.spans<UnderlineSpan>().size)
        assertEquals(1, parsed.spans<StrikethroughSpan>().size)
        assertEquals(1, parsed.spans<SuperscriptSpan>().size)
        assertEquals(1, parsed.spans<SubscriptSpan>().size)
    }

    @Test
    fun `link target and image getter survive rich text parsing`() {
        val sources = mutableListOf<String?>()
        val parsed = parseDialogHtml("<a href=\"https://example.com/page\">Link</a><img src=\"/images/test.png\">",
            Html.ImageGetter { source ->
                sources += source
                ColorDrawable(Color.BLUE).apply { setBounds(0, 0, 24, 12) }
            }, DialogHtmlOptions(baseUrl = "https://example.com/"))
        assertEquals("https://example.com/page", parsed.spans<URLSpan>().single().url)
        assertEquals(listOf("https://example.com/images/test.png"), sources)
        assertEquals(1, parsed.spans<ImageSpan>().size)
        assertTrue(parsed.toString().contains('\uFFFC'))
    }

    @Test
    fun `existing colors backgrounds and block alignment are preserved`() {
        val parsed = parseDialogHtml("<p style=\"text-align: center\"><span style=\"color: green; background-color: #ffeecc\">Text</span></p>")
        assertEquals(Color.GREEN, parsed.spans<ForegroundColorSpan>().single().foregroundColor)
        assertEquals(0xffffeecc.toInt(), parsed.spans<BackgroundColorSpan>().single().backgroundColor)
        assertEquals(1, parsed.spans<AlignmentSpan>().size)
    }

    @Test
    fun `HTML entities and Unicode remain readable`() {
        assertEquals("<>&\"'\u00a0中文😀", parseDialogHtml("<span>&lt;&gt;&amp;&quot;&#39;&nbsp;中文😀</span>").toString())
        assertEquals("", parseDialogHtml("  \r\n\t").toString())
    }

    @Test
    fun `removing the automatic last line preserves spans in nested document blocks`() {
        val parsed = parseDialogHtml("<html><body><blockquote><p><b>Text</b></p></blockquote></body></html>")
        assertEquals("Text", parsed.toString())
        val quote = parsed.spans<QuoteSpan>().single()
        assertEquals(0, parsed.getSpanStart(quote))
        assertEquals(4, parsed.getSpanEnd(quote))
        assertEquals(Typeface.BOLD, parsed.spans<StyleSpan>().single().style)
    }

    @Test
    fun `two paragraphs measure as two lines instead of five legacy lines`() {
        fun measured(text: CharSequence) = TextView(RuntimeEnvironment.getApplication()).apply {
            textSize = 15f
            setLineSpacing(0f, 1.2f)
            this.text = text
            measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        }
        val html = "<p>one</p><p>two</p>"
        val legacy = measured(HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY))
        val compact = measured(parseDialogHtml(html))
        assertEquals(5, legacy.lineCount)
        assertEquals(2, compact.lineCount)
        assertTrue(compact.measuredHeight < legacy.measuredHeight)
        println("HTML_HEIGHT_AUDIT legacyLines=${legacy.lineCount} compactLines=${compact.lineCount} legacyHeight=${legacy.measuredHeight} compactHeight=${compact.measuredHeight}")
    }

    @Test
    fun `additional element audit retains content and reports actual framework spans`() {
        val cases = linkedMapOf(
            "ordered-list" to "<ol><li>one</li><li>two</li></ol>",
            "pre-code" to "<pre><code>one\n  two</code></pre>",
            "horizontal-rule" to "one<hr>two",
            "table" to "<table><tr><th>one</th><th>two</th></tr><tr><td>three</td><td>four</td></tr></table>",
            "inline-css-font" to "<span style=\"font-size:30px;font-weight:bold\">one</span>",
            "compact-css-colors" to "<span style=\"color:green;background-color:#ffeecc\">one</span>",
            "font-size-face" to "<font size=\"6\" face=\"monospace\" color=\"red\">one</font>",
            "script-block" to "<script>const value = 1;</script><p>one</p>",
            "style-block" to "<style>p { margin: 0; }</style><p>one</p>"
        )
        cases.forEach { (name, html) ->
            val parsed = parseDialogHtml(html)
            assertTrue("Content disappeared for $name", parsed.contains("one"))
            val text = parsed.toString().replace("\n", "\\n").replace("\r", "\\r")
            val spans = parsed.getSpans(0, parsed.length, Any::class.java).map { it.javaClass.simpleName }.sorted()
            println("HTML_ELEMENT_AUDIT $name text=[$text] spans=$spans")
        }
    }

    private inline fun <reified T> Spanned.spans(): Array<T> = getSpans(0, length, T::class.java)
}
