package org.example.fireflyvpn.ui.dialogs

import android.app.Application
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Looper
import android.text.Spanned
import android.text.TextPaint
import android.view.View
import android.text.style.*
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35], manifest = Config.NONE, application = Application::class)
class DialogHtmlElementsTest {
    private val options = DialogHtmlOptions(baseUrl = "https://example.com/updates/")

    @Test
    fun `numbered lists support start value nested lists and paragraph wrappers`() {
        val parsed = parseDialogHtml("<ol start='3'><li><p>one</p><ol start='8'><li>two</li></ol><p>tail</p></li>" +
            "<li value='9'>three</li><li>four</li></ol>", options = options)
        assertEquals("3. one\n8. two\ntail\n9. three\n10. four", parsed.toString())
        assertEquals(0, parsed.spans<BulletSpan>().size)
        val margins = parsed.spans<LeadingMarginSpan.Standard>()
        val first = margins.single { parsed.getSpanStart(it) == 0 }
        assertTrue(first.getLeadingMargin(false) > first.getLeadingMargin(true))
        val nested = margins.single { parsed.getSpanStart(it) == parsed.indexOf("8. two") }
        assertTrue(nested.getLeadingMargin(true) > first.getLeadingMargin(true))
        assertTrue(parsed.spans<LeadingMarginSpan>().all { parsed.getSpanStart(it) == 0 || parsed[parsed.getSpanStart(it) - 1] == '\n' })
    }

    @Test
    fun `reversed lists and omitted closing li tags keep correct counters`() {
        assertEquals("3. one\n2. two\n1. three", parseDialogHtml("<ol reversed><li>one<li>two<li>three</ol>").toString())
        assertEquals("5. one\n9. two\n8. three",
            parseDialogHtml("<ol reversed start='5'><li>one</li><li value='9'>two</li><li>three</li></ol>").toString())
        assertEquals("2. one\n1. two", parseDialogHtml("<ol reversed><li hidden>hidden</li><li>one</li><li>two</li></ol>").toString())
    }

    @Test
    fun `mixed list nesting keeps bullets only on unordered items`() {
        val parsed = parseDialogHtml("<ul><li>one<ol><li>two</li></ol></li><li>three</li></ul>")
        assertEquals("one\n1. two\nthree", parsed.toString())
        assertEquals(2, parsed.spans<BulletSpan>().size)
    }

    @Test
    fun `horizontal rule occupies its own compact paragraph`() {
        val parsed = parseDialogHtml("<p>one</p><hr><p>two</p>", options = options)
        assertEquals("one\n\u200B\ntwo", parsed.toString())
        val rule = parsed.spans<DialogHorizontalRuleSpan>().single()
        assertEquals(4, parsed.getSpanStart(rule))
        assertEquals(6, parsed.getSpanEnd(rule))
        assertEquals(ColorUtils.setAlphaComponent(options.textColor, 90), rule.color)
    }

    @Test
    fun `paragraph decorations stop before following ordinary text`() {
        val parsed = parseDialogHtml("<blockquote>quote</blockquote><ol><li>one</li><li>two</li></ol><p>footer</p>")
        val footer = parsed.indexOf("footer")
        assertTrue(parsed.spans<QuoteSpan>().all { parsed.getSpanEnd(it) <= parsed.indexOf("1. one") })
        assertTrue(parsed.spans<LeadingMarginSpan.Standard>().all { parsed.getSpanEnd(it) <= footer })
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `wrapped list bodies hang after the marker and following paragraphs stay flush`() {
        val view = TextView(RuntimeEnvironment.getApplication()).apply { textSize = 15f }
        val density = view.resources.displayMetrics.density
        val renderOptions = options.copy(density = density, scaledDensity = view.textSize / 15f)
        view.text = parseDialogHtml("<ol><li>one two three four five six seven eight nine ten eleven</li></ol><p>footer</p>", options = renderOptions)
        val width = view.paint.measureText("1. one two").toInt().coerceAtLeast(12)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val footerLine = view.layout.getLineForOffset(view.text.indexOf("footer"))
        assertTrue("Expected a soft wrap with width=$width, lines=${view.lineCount}", footerLine > 1)
        assertTrue(view.layout.getPrimaryHorizontal(view.layout.getLineStart(1)) >
            view.layout.getPrimaryHorizontal(view.layout.getLineStart(0)))
        assertEquals(0f, view.layout.getPrimaryHorizontal(view.layout.getLineStart(footerLine)), 0.01f)
    }

    @Test
    fun `inline CSS handles compact declarations font weight size and decorations`() {
        val parsed = parseDialogHtml("<span style='font-size:1000px;font-weight:700;font-style:italic;" +
            "text-decoration:underline line-through;color:rgba(100%,0%,0%,0.5);background-color:#abc'>one</span>")
        assertEquals(Typeface.BOLD_ITALIC, parsed.spans<StyleSpan>().single().style)
        assertEquals(28f / 15f, parsed.spans<RelativeSizeSpan>().single().sizeChange, 0.0001f)
        assertEquals(1, parsed.spans<UnderlineSpan>().size)
        assertEquals(1, parsed.spans<StrikethroughSpan>().size)
        assertEquals(0x80ff0000.toInt(), parsed.spans<ForegroundColorSpan>().single().foregroundColor)
        assertEquals(0xffaabbcc.toInt(), parsed.spans<BackgroundColorSpan>().single().backgroundColor)
    }

    @Test
    fun `relative sizes inherit and explicit normal weight overrides a bold parent`() {
        val parsed = parseDialogHtml("<b style='font-size:20px'>Bold<span style='font-weight:normal;font-size:50%'>Normal</span></b>")
        assertEquals("BoldNormal", parsed.toString())
        assertTrue(parsed.getSpans(4, 10, StyleSpan::class.java).none { parsed.getSpanStart(it) < 10 && parsed.getSpanEnd(it) > 4 })
        val normalSize = parsed.getSpans(4, 10, RelativeSizeSpan::class.java).single()
        assertEquals(10f / 15f, normalSize.sizeChange, 0.0001f)
        val malformed = parseDialogHtml("<span style='font-size:NaNpx;color:wrong;font-weight:wat'>one</span>")
        assertEquals("one", malformed.toString())
        assertEquals(0, malformed.spans<RelativeSizeSpan>().size)
        assertEquals(0, malformed.spans<ForegroundColorSpan>().size)
    }

    @Test
    fun `important inline declarations survive later ordinary declarations`() {
        val parsed = parseDialogHtml("<span style='color:red !important;color:blue;font-size:20px'>one</span>")
        assertEquals(Color.RED, parsed.spans<ForegroundColorSpan>().single().foregroundColor)
    }

    @Test
    fun `mark defaults remain readable in light and dark themes`() {
        listOf(false, true).forEach { dark ->
            val theme = options.copy(darkTheme = dark)
            val parsed = parseDialogHtml("<mark>Important</mark>", options = theme)
            val background = parsed.spans<BackgroundColorSpan>().single().backgroundColor
            val foreground = parsed.spans<ForegroundColorSpan>().single().foregroundColor
            assertEquals(theme.highlightBackground, background)
            assertEquals(theme.highlightForeground, foreground)
            assertTrue(ColorUtils.calculateContrast(foreground, background) >= 4.5)
        }
    }

    @Test
    fun `relative links protocol relative URLs and mailto resolve correctly`() {
        val parsed = parseDialogHtml("<a href='../releases?x=1&amp;y=2'>one</a>" +
            "<a href='//cdn.example.com/help'>two</a><a href='mailto:help@example.com'>three</a>" +
            "<a href='javascript:alert(1)'>four</a>", options = options)
        assertEquals(listOf("https://example.com/releases?x=1&y=2", "https://cdn.example.com/help", "mailto:help@example.com"),
            parsed.spans<URLSpan>().map { it.url })
        assertTrue(parsed.toString().endsWith("four"))
    }

    @Test
    fun `explicit link color and no underline override default link drawing`() {
        val parsed = parseDialogHtml("<a href='/help' style='color:red;text-decoration:none'>one</a>", options = options)
        val paint = TextPaint().apply { linkColor = Color.BLUE }
        parsed.spans<CharacterStyle>().forEach { it.updateDrawState(paint) }
        assertEquals(Color.RED, paint.color)
        assertFalse(paint.isUnderlineText)
    }

    @Test
    fun `image metadata includes resolved URL alt and CSS dimensions overriding attributes`() {
        val received = mutableListOf<DialogHtmlImage>()
        val getter = object : DialogHtmlImageGetter {
            override fun getDrawable(image: DialogHtmlImage) = ColorDrawable(Color.BLUE).apply {
                received += image
                setBounds(0, 0, 24, 12)
            }
        }
        val parsed = parseDialogHtml("<img src='../images/test.png' alt='Product logo' width='30' height='999' " +
            "style='width:50%;height:20px;max-width:100%'>", getter, options)
        val image = received.single()
        assertEquals("https://example.com/images/test.png", image.source)
        assertEquals("Product logo", image.alt)
        assertEquals(DialogHtmlLength(50f, true), image.width)
        assertEquals(DialogHtmlLength(20f), image.height)
        assertEquals(DialogHtmlLength(100f, true), image.maxWidth)
        if (Build.VERSION.SDK_INT >= 30) assertEquals("Product logo", parsed.spans<ImageSpan>().single().contentDescription)
    }

    @Test
    fun `image sizing preserves aspect ratio and fits the actual viewport`() {
        val image = DialogHtmlImage("https://example.com/image.png", width = DialogHtmlLength(50f, true))
        assertEquals(150 to 75, dialogHtmlImageSize(image, 300, 2f, 1000, 500))
        assertEquals(150 to 75, dialogHtmlImageSize(image.copy(width = DialogHtmlLength(100f)), 150, 2f, 1000, 500))
        assertEquals(180 to 90, dialogHtmlImageSize(image.copy(width = null, maxWidth = DialogHtmlLength(60f, true)), 300, 2f, 1000, 500))
        assertEquals(400 to 200, dialogHtmlImageSize(image.copy(width = null, height = DialogHtmlLength(100f)), 500, 2f, 1000, 500))
        assertEquals(300 to 60, dialogHtmlImageSize(image.copy(width = DialogHtmlLength(500f), height = DialogHtmlLength(100f)), 300, 2f, 1000, 500))
    }

    @Test
    fun `failed images show alt text and resize after layout changes`() {
        val view = DialogHtmlTextView(RuntimeEnvironment.getApplication())
        view.renderHtml("<img alt='Product logo' style='width:100%'>", options)
        val image = (view.text as Spanned).spans<ImageSpan>().single().drawable as DialogImageDrawable
        assertEquals("Product logo", image.fallbackText)
        view.layout(0, 0, 300, 200)
        assertEquals(300, image.bounds.width())
        view.layout(0, 0, 180, 200)
        assertEquals(180, image.bounds.width())
        assertEquals("Product logo", parseDialogHtml("<img alt='Product logo'>").toString())
    }

    @Test
    fun `base64 images load asynchronously and adopt their intrinsic aspect ratio`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val view = DialogHtmlTextView(activity.get())
            activity.get().setContentView(view)
            val png = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAADklEQVR4nGP4z8AAQv8BD/kD/YURmXYAAAAASUVORK5CYII="
            view.renderHtml("<img src='data:image/png;BASE64,$png' alt='Two pixels' width='32'>", options)
            view.layout(0, 0, 400, 300)
            val drawable = (view.text as Spanned).spans<ImageSpan>().single().drawable
            val deadline = System.nanoTime() + 5_000_000_000L
            while (drawable.bounds.width() != drawable.bounds.height() * 2 && System.nanoTime() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(drawable.bounds.width(), drawable.bounds.height() * 2)
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test
    fun `recomposition keeps the same parsed text but theme changes recolor marks`() {
        val view = DialogHtmlTextView(RuntimeEnvironment.getApplication())
        view.renderHtml("<mark>one</mark>", options)
        val first = view.text
        view.renderHtml("<mark>one</mark>", options)
        assertSame(first, view.text)
        view.renderHtml("<mark>one</mark>", options.copy(darkTheme = true))
        assertEquals(options.copy(darkTheme = true).highlightBackground,
            (view.text as Spanned).spans<BackgroundColorSpan>().single().backgroundColor)
    }

    @Test
    fun `style script and hidden content do not leak into visible text`() {
        val parsed = parseDialogHtml("<style>p{color:red}</style><script>alert(1)</script>" +
            "<p>one<span hidden>secret</span><span style='display:none'>hidden</span></p>")
        assertEquals("one", parsed.toString())
    }

    private inline fun <reified T> Spanned.spans(): Array<T> = getSpans(0, length, T::class.java)
}
