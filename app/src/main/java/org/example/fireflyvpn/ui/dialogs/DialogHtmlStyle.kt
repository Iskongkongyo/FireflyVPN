package org.example.fireflyvpn.ui.dialogs

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.text.Html
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.example.fireflyvpn.AppConfig
import java.util.Locale
import kotlin.math.roundToInt

internal data class DialogHtmlOptions(
    val baseUrl: String = AppConfig.API_BASE_URL + "/",
    val baseTextSizeSp: Float = 15f,
    val density: Float = 1f,
    val scaledDensity: Float = density,
    val darkTheme: Boolean = false,
    val textColor: Int = Color.DKGRAY
) {
    val highlightBackground: Int get() = if (darkTheme) 0xff675500.toInt() else 0xffffeb3b.toInt()
    val highlightForeground: Int get() = if (darkTheme) 0xfffff2b3.toInt() else 0xff332b00.toInt()
}

internal data class DialogHtmlLength(val value: Float, val percent: Boolean = false) {
    fun pixels(availableWidth: Int, density: Float): Float =
        if (percent) availableWidth * value / 100f else value * density
}

internal data class DialogHtmlImage(
    val source: String,
    val alt: String = "",
    val width: DialogHtmlLength? = null,
    val height: DialogHtmlLength? = null,
    val maxWidth: DialogHtmlLength? = null
)

internal interface DialogHtmlImageGetter : Html.ImageGetter {
    fun getDrawable(image: DialogHtmlImage): Drawable
    override fun getDrawable(source: String?): Drawable = getDrawable(DialogHtmlImage(source.orEmpty()))
}

internal fun resolveDialogHtmlUrl(value: String, baseUrl: String, image: Boolean = false): String? {
    val trimmed = value.trim()
    if (image && trimmed.startsWith("data:image/", ignoreCase = true)) return trimmed
    if (trimmed.isEmpty()) return null
    val scheme = trimmed.substringBefore(':', "").lowercase(Locale.ROOT)
    if (!image && scheme in setOf("mailto", "tel")) return trimmed
    return baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()
        ?: trimmed.toHttpUrlOrNull()?.toString()
}

/** Split only top-level declarations; quoted values and functions can contain semicolons. */
internal fun dialogHtmlCss(raw: String): Map<String, String> {
    val declarations = mutableListOf<String>()
    var quote: Char? = null
    var parentheses = 0
    var escaped = false
    var start = 0
    raw.forEachIndexed { index, c ->
        when {
            escaped -> escaped = false
            c == '\\' -> escaped = true
            quote != null -> if (c == quote) quote = null
            c == '\'' || c == '"' -> quote = c
            c == '(' -> parentheses++
            c == ')' -> parentheses = (parentheses - 1).coerceAtLeast(0)
            c == ';' && parentheses == 0 -> { declarations += raw.substring(start, index); start = index + 1 }
        }
    }
    declarations += raw.substring(start)
    return buildMap {
        val importantProperties = hashSetOf<String>()
        declarations.forEach { declaration ->
            val colon = declaration.indexOf(':')
            if (colon > 0) {
                val property = declaration.substring(0, colon).trim().lowercase(Locale.ROOT)
                val rawValue = declaration.substring(colon + 1).trim()
                val important = IMPORTANT.containsMatchIn(rawValue)
                if (property !in importantProperties || important) {
                    put(property, rawValue.replace(IMPORTANT, "").trim())
                    if (important) importantProperties += property
                }
            }
        }
    }
}

internal fun dialogHtmlLength(raw: String): DialogHtmlLength? {
    val match = LENGTH.matchEntire(raw.trim().lowercase(Locale.ROOT)) ?: return null
    val value = match.groupValues[1].toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return null
    return DialogHtmlLength(value.coerceAtMost(16384f), match.groupValues[2] == "%")
}

internal fun dialogHtmlFontSize(raw: String, parent: Float, base: Float): Float? {
    val value = raw.trim().lowercase(Locale.ROOT)
    val result = when {
        value.endsWith("rem") -> value.dropLast(3).toFloatOrNull()?.times(base)
        value.endsWith("em") -> value.dropLast(2).toFloatOrNull()?.times(parent)
        value.endsWith('%') -> value.dropLast(1).toFloatOrNull()?.times(parent / 100f)
        value.endsWith("px") || value.endsWith("sp") -> value.dropLast(2).toFloatOrNull()
        value.endsWith("pt") -> value.dropLast(2).toFloatOrNull()?.times(4f / 3f)
        value == "small" -> parent * 0.8f
        value == "large" -> parent * 1.25f
        else -> value.toFloatOrNull()
    }
    return result?.takeIf { it.isFinite() && it > 0f }?.coerceIn(10f, 28f)
}

internal fun dialogHtmlColor(raw: String): Int? {
    val value = raw.trim().lowercase(Locale.ROOT)
    if (value == "transparent") return Color.TRANSPARENT
    val expanded = if (Regex("#[0-9a-f]{3}").matches(value))
        "#" + value.drop(1).flatMap { listOf(it, it) }.joinToString("") else value
    if (value.startsWith("rgb(") || value.startsWith("rgba(")) {
        val values = value.substringAfter('(').substringBeforeLast(')').split(',').map { it.trim() }
        if (values.size !in 3..4) return null
        val channels = values.take(3).map { channel ->
            val number = channel.removeSuffix("%").toFloatOrNull() ?: return null
            if (!number.isFinite()) return null
            (if (channel.endsWith('%')) number * 255f / 100f else number).roundToInt().coerceIn(0, 255)
        }
        val alpha = if (values.size == 4) {
            val number = values[3].removeSuffix("%").toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            ((if (values[3].endsWith('%')) number / 100f else number).coerceIn(0f, 1f) * 255).roundToInt()
        } else 255
        return Color.argb(alpha, channels[0], channels[1], channels[2])
    }
    return runCatching { Color.parseColor(expanded) }.getOrNull()
}

private val IMPORTANT = Regex("!\\s*important\\s*$", RegexOption.IGNORE_CASE)
private val LENGTH = Regex("([0-9]+(?:\\.[0-9]+)?)(px|dp|%)?")
