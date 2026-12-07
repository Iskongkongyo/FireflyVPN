package org.example.fireflyvpn.ui.dialogs

import android.graphics.Canvas
import android.graphics.Paint
import android.text.style.LineBackgroundSpan
import android.text.TextPaint
import android.text.style.CharacterStyle

internal class DialogNoUnderlineSpan : CharacterStyle() {
    override fun updateDrawState(paint: TextPaint) { paint.isUnderlineText = false }
}

/** Uses the actual laid-out paragraph width, including after a dialog resize. */
internal class DialogHorizontalRuleSpan(val color: Int, private val thickness: Float) : LineBackgroundSpan {
    override fun drawBackground(canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int,
        baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, lineNumber: Int) {
        val originalColor = paint.color
        val originalWidth = paint.strokeWidth
        paint.color = color
        paint.strokeWidth = thickness
        val y = (top + bottom) / 2f
        canvas.drawLine(left.toFloat(), y, right.toFloat(), y, paint)
        paint.color = originalColor
        paint.strokeWidth = originalWidth
    }
}
