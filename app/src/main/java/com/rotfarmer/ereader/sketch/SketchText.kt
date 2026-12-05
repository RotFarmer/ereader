package com.rotfarmer.ereader.sketch

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import com.rotfarmer.ereader.ink.InkColors
import com.rotfarmer.ereader.render.Fonts

/**
 * Text boxes on a sketchbook page, in the reader's font. Sizes are fractions of the page width, so
 * text looks the same on every screen and device, and stays sharp when zoomed or exported.
 */
object SketchText {
    /** Sizes offered, in thousandths of the page width (about 9, 12, 16 and 24 pt on A4). */
    val SIZES = intArrayOf(16, 21, 28, 42)
    val SIZE_NAMES = listOf("Small", "Medium", "Large", "Title")
    const val DEFAULT_SIZE = 21
    private const val INK = 0xFF1A1A1A.toInt()
    /** Measuring happens at this many pixels per page width; layout scales linearly from there. */
    private const val REF = 1000f

    fun face(context: Context): Typeface = Fonts.get(context, "literata")

    private fun paint(face: Typeface, sizePx: Float, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = face; textSize = sizePx; this.color = color
    }

    private fun layout(text: String, face: Typeface, sizePx: Float, widthPx: Int, color: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint(face, sizePx, color), widthPx.coerceAtLeast(1))
            .setLineSpacing(0f, 1.18f).setIncludePad(false).build()

    /** Height, in page units, of [text] at [size] in a box [w] wide. */
    fun height(text: String, face: Typeface, size: Float, w: Float): Float =
        layout(text, face, size * REF, (w * REF).toInt(), INK).height / REF

    /** Width, in page units, of the longest line: short notes get a box that fits them. */
    fun naturalWidth(text: String, face: Typeface, size: Float): Float {
        val p = paint(face, size * REF, INK)
        return (text.lines().maxOfOrNull { p.measureText(it) } ?: 0f) / REF
    }

    /** Draws a text item on a page [w] pixels wide (dark ink, light in dark mode like pen ink). */
    fun draw(c: Canvas, item: SketchItem, text: String, face: Typeface, w: Float, dark: Boolean) {
        val l = layout(text, face, item.textSize * w, (item.w * w).toInt(), InkColors.display(INK, dark))
        c.save()
        c.translate(item.x * w, item.y * w)
        l.draw(c)
        c.restore()
    }
}
