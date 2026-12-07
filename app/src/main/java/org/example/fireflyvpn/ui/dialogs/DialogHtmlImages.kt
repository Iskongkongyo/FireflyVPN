package org.example.fireflyvpn.ui.dialogs

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ImageSpan
import android.util.Base64
import android.util.TypedValue
import android.widget.TextView
import okhttp3.OkHttpClient
import okhttp3.Request
import org.example.fireflyvpn.network.NetworkClient
import java.util.concurrent.Executors
import kotlin.math.roundToInt

internal class DialogHtmlTextView(context: Context) : TextView(context) {
    private var renderedHtml: String? = null
    private var renderedOptions: DialogHtmlOptions? = null
    @Volatile private var generation = 0

    init {
        movementMethod = LinkMovementMethod.getInstance()
        linksClickable = true
        setTextIsSelectable(false)
        setLineSpacing(0f, 1.2f)
        addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                val spans = (text as? Spanned)?.getSpans(0, text.length, ImageSpan::class.java).orEmpty()
                var changed = false
                spans.forEach { span ->
                    if ((span.drawable as? DialogImageDrawable)?.resize(availableImageWidth()) == true) changed = true
                }
                if (changed) text = text
            }
        }
    }

    fun renderHtml(html: String, options: DialogHtmlOptions) {
        if (renderedHtml == html && renderedOptions == options) return
        generation++
        val renderGeneration = generation
        renderedHtml = html
        renderedOptions = options
        text = parseDialogHtml(html, HtmlImageGetter(this) { generation == renderGeneration }, options)
    }

    private fun availableImageWidth(): Int = dialogImageAvailableWidth(this)
}

internal fun dialogHtmlImageSize(image: DialogHtmlImage, availableWidth: Int, density: Float,
    intrinsicWidth: Int? = null, intrinsicHeight: Int? = null): Pair<Int, Int> {
    val viewport = availableWidth.coerceAtLeast(1)
    val scaleDensity = density.coerceAtLeast(0.1f)
    fun DialogHtmlLength?.pixels(): Float? = this?.pixels(viewport, scaleDensity)?.takeIf { it.isFinite() && it > 0f }
    val maximum = minOf(viewport.toFloat(), image.maxWidth.pixels() ?: viewport.toFloat()).coerceAtLeast(1f)
    val hasIntrinsic = intrinsicWidth != null && intrinsicWidth > 0 && intrinsicHeight != null && intrinsicHeight > 0
    val ratio = if (hasIntrinsic) intrinsicHeight!!.toFloat() / intrinsicWidth!! else null
    val requestedWidth = image.width.pixels()
    val requestedHeight = image.height.pixels()
    val width = requestedWidth ?: if (requestedHeight != null && ratio != null) requestedHeight / ratio
        else intrinsicWidth?.takeIf { it > 0 }?.toFloat() ?: maximum
    val height = requestedHeight ?: ratio?.let { width * it } ?: (64f * scaleDensity)
    val shrink = minOf(1f, maximum / width.coerceAtLeast(1f))
    return (width * shrink).roundToInt().coerceIn(1, viewport) to
        (height * shrink).roundToInt().coerceAtLeast(1)
}

private fun dialogImageAvailableWidth(view: TextView): Int =
    (view.width - view.paddingLeft - view.paddingRight).takeIf { it > 0 }
        ?: (view.resources.displayMetrics.widthPixels * 0.72f).roundToInt().coerceAtLeast(1)

private val htmlImageExecutor = Executors.newFixedThreadPool(4)
private val htmlImageClient: OkHttpClient by lazy { NetworkClient.withUserAgent(OkHttpClient.Builder()).build() }

private class HtmlImageGetter(private val textView: TextView, private val isCurrent: () -> Boolean) : DialogHtmlImageGetter {
    override fun getDrawable(image: DialogHtmlImage): Drawable {
        val drawable = DialogImageDrawable(textView, image)
        drawable.resize(dialogImageAvailableWidth(textView))
        if (image.source.isBlank()) { drawable.markFailed(); return drawable }
        htmlImageExecutor.execute {
            if (!isCurrent()) return@execute
            val loaded = runCatching { loadDrawable(image.source) }.getOrNull()
            textView.post {
                if (!isCurrent()) return@post
                if (loaded == null) drawable.markFailed() else drawable.show(loaded)
                drawable.resize(dialogImageAvailableWidth(textView))
                textView.text = textView.text
                textView.invalidate()
            }
        }
        return drawable
    }

    private fun loadDrawable(source: String): Drawable? {
        val bytes = if (source.startsWith("data:image/", true)) {
            val separator = source.indexOf(',')
            if (separator < 0 || !source.substring(0, separator).endsWith(";base64", true)) return null
            Base64.decode(source.substring(separator + 1), Base64.DEFAULT)
        } else {
            val request = Request.Builder().url(source).build()
            htmlImageClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.bytes() ?: return null
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options()
        val maxWidth = dialogImageAvailableWidth(textView)
        while (bounds.outWidth / (options.inSampleSize.coerceAtLeast(1) * 2) >= maxWidth) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return BitmapDrawable(textView.resources, bitmap)
    }
}

internal class DialogImageDrawable(private val textView: TextView, val image: DialogHtmlImage) : Drawable() {
    private var wrapped: Drawable? = null
    private var failed = false
    private var animationScheduled = false
    private val density = textView.resources.displayMetrics.density
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, textView.resources.displayMetrics)
    }
    val fallbackText: String get() = if (failed) image.alt.ifBlank { "图片加载失败" } else "图片加载中……"

    fun show(drawable: Drawable) { wrapped = drawable; failed = false; invalidateSelf() }
    fun markFailed() { wrapped = null; failed = true; invalidateSelf() }

    fun resize(availableWidth: Int): Boolean {
        val size = dialogHtmlImageSize(image, availableWidth, density, wrapped?.intrinsicWidth, wrapped?.intrinsicHeight)
        if (bounds.width() == size.first && bounds.height() == size.second) return false
        setBounds(0, 0, size.first, size.second)
        wrapped?.setBounds(0, 0, size.first, size.second)
        return true
    }

    override fun draw(canvas: Canvas) {
        wrapped?.let { it.setBounds(0, 0, bounds.width(), bounds.height()); it.draw(canvas); return }
        backgroundPaint.color = textView.currentTextColor
        backgroundPaint.alpha = 14
        canvas.drawRoundRect(RectF(bounds), 10f * density, 10f * density, backgroundPaint)
        textPaint.color = textView.currentTextColor
        textPaint.alpha = if (failed) 180 else 210
        val progressSize = if (failed) 0f else minOf(18f * density, bounds.height().toFloat(),
            (bounds.width() - 4 * density).coerceAtLeast(0f))
        val gap = if (failed) 0f else 9f * density
        val label = TextUtils.ellipsize(fallbackText, textPaint,
            (bounds.width() - progressSize - gap - 12 * density).coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
        val textWidth = textPaint.measureText(label)
        val baseline = bounds.exactCenterY() - (textPaint.ascent() + textPaint.descent()) / 2f
        val startX = bounds.exactCenterX() - (progressSize + gap + textWidth) / 2f
        if (!failed) {
            progressPaint.color = textView.linkTextColors.defaultColor
            val progress = RectF(startX, bounds.exactCenterY() - progressSize / 2,
                startX + progressSize, bounds.exactCenterY() + progressSize / 2)
            canvas.drawArc(progress, (SystemClock.uptimeMillis() % 900L) * 360f / 900L, 270f, false, progressPaint)
            scheduleNextFrame()
        }
        canvas.drawText(label, startX + progressSize + gap, baseline, textPaint)
    }

    override fun setAlpha(alpha: Int) { wrapped?.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { wrapped?.colorFilter = filter }
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    override fun getIntrinsicWidth(): Int = bounds.width().coerceAtLeast(1)
    override fun getIntrinsicHeight(): Int = bounds.height().coerceAtLeast(1)

    private fun scheduleNextFrame() {
        if (animationScheduled || !textView.isAttachedToWindow) return
        animationScheduled = true
        textView.postDelayed({
            animationScheduled = false
            if (wrapped == null && !failed && textView.isAttachedToWindow) textView.invalidate()
        }, 40L)
    }
}
