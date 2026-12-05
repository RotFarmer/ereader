package com.rotfarmer.ereader.sketch

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import com.rotfarmer.ereader.ink.InkColors
import com.rotfarmer.ereader.render.Fonts
import kotlin.math.floor

/**
 * Text on a sketchbook page, in the reader's font. Text sizes itself to its box: as large as fits,
 * within comfortable limits. Sizes are fractions of the page width, so text looks the same on
 * every screen and device, and stays sharp when zoomed or exported.
 */
object SketchText {
    /** Page margin used when text is laid across the page. */
    const val MARGIN = 0.08f
    /** Smallest text drawn (about 7 pt on A4). */
    const val MIN_SIZE = 0.012f
    /** Text placed automatically is never bigger than this (about 18 pt). */
    const val AUTO_MAX = 0.03f
    /** Long text that has to continue on further pages is set at this comfortable size (about 11 pt). */
    const val FLOW_SIZE = 0.019f
    /** A box enlarged by hand can make text up to this big (a heading). */
    const val MAX_SIZE = 0.15f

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

    /**
     * The largest size, up to [max], at which [text] fits a box [w] by [h] (page units), rounded
     * down to the thousandths the size is stored in. [MIN_SIZE] if it doesn't fit even then.
     */
    fun fit(text: String, face: Typeface, w: Float, h: Float, max: Float): Float {
        if (height(text, face, max, w) <= h) return floor(max * 1000f) / 1000f
        var lo = MIN_SIZE
        var hi = max
        repeat(10) {
            val mid = (lo + hi) / 2
            if (height(text, face, mid, w) <= h) lo = mid else hi = mid
        }
        return floor(lo * 1000f).coerceAtLeast(MIN_SIZE * 1000f) / 1000f
    }

    /**
     * Splits [text] into what fits a box [w] by [h] at [size] (whole lines) and what's left over,
     * for text that continues on the next page. At least one line goes in the first part.
     */
    fun split(text: String, face: Typeface, size: Float, w: Float, h: Float): Pair<String, String> {
        val l = layout(text, face, size * REF, (w * REF).toInt(), INK)
        var last = 0
        while (last + 1 < l.lineCount && l.getLineBottom(last + 1) <= h * REF) last++
        val end = l.getLineEnd(last)
        if (end >= text.length) return text to ""
        return text.substring(0, end).trimEnd() to text.substring(end).trimStart()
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
