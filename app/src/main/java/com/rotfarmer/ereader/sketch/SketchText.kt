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
 * Text typed on a sketchbook page, in the reader's font. Sizes are fractions of the page width,
 * so text looks the same on every screen and device, and stays sharp when zoomed or exported.
 */
object SketchText {
    /** Page margin: new text runs from here to the same distance from the right edge. */
    const val MARGIN = 0.08f
    /** Sizes A− and A+ step through, as fractions of the page width (about 8 to 33 pt on A4). */
    val SIZES = floatArrayOf(0.014f, 0.017f, 0.021f, 0.026f, 0.033f, 0.042f, 0.055f)
    const val DEFAULT_SIZE = 0.021f
    /** Largest text a box can be scaled to by its corner (a big heading). */
    const val MAX_SIZE = 0.15f
    /** Text shrinks to fit the page down to this (about 6.5 pt); longer text continues on the next page. */
    const val MIN_FIT = 0.011f
    /** Space kept below text at the bottom of the page. */
    private const val BOTTOM_GAP = 0.03f

    /** Height available, in page units, to text whose box starts at [y]. */
    fun room(y: Float) = (SketchFile.ASPECT - BOTTOM_GAP - y).coerceAtLeast(0.02f)
    /** Line spacing, the same on the page and while typing. */
    const val SPACING = 1.18f

    private const val INK = 0xFF1A1A1A.toInt()
    /** Measuring happens at this many pixels per page width; layout scales linearly from there. */
    private const val REF = 1000f

    fun face(context: Context): Typeface = Fonts.get(context, "literata")

    /** Text colour: dark ink, light in dark mode like pen ink. */
    fun color(dark: Boolean) = InkColors.display(INK, dark)

    private fun layout(text: String, face: Typeface, sizePx: Float, widthPx: Int, color: Int): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = face; textSize = sizePx; this.color = color }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx.coerceAtLeast(1))
            .setLineSpacing(0f, SPACING).setIncludePad(false).build()
    }

    /** Height, in page units, of [text] at [size] in a box [w] wide. */
    fun height(text: String, face: Typeface, size: Float, w: Float): Float =
        layout(text, face, size * REF, (w * REF).toInt(), INK).height / REF

    /**
     * The largest size up to [max] at which [text] fits a box [w] wide and [h] high, but not below
     * [MIN_FIT] (rounded down to the thousandths a size is stored in).
     */
    fun fit(text: String, face: Typeface, w: Float, h: Float, max: Float): Float {
        if (height(text, face, max, w) <= h) return max
        var lo = MIN_FIT
        var hi = max
        if (height(text, face, lo, w) > h) return MIN_FIT
        repeat(10) {
            val mid = (lo + hi) / 2
            if (height(text, face, mid, w) <= h) lo = mid else hi = mid
        }
        return kotlin.math.floor(lo * 1000f) / 1000f
    }

    /** True if [text] fits a box [w] by [h] at [size]. */
    fun fits(text: String, face: Typeface, size: Float, w: Float, h: Float) = height(text, face, size, w) <= h + 0.0005f

    /**
     * Splits [text] into the whole lines that fit a box [w] by [h] at [size] and the rest, for text
     * that continues on the next page. At least one line goes in the first part.
     */
    fun split(text: String, face: Typeface, size: Float, w: Float, h: Float): Pair<String, String> {
        val l = layout(text, face, size * REF, (w * REF).toInt(), INK)
        var last = 0
        while (last + 1 < l.lineCount && l.getLineBottom(last + 1) <= h * REF) last++
        val end = l.getLineEnd(last)
        if (end >= text.length) return text to ""
        return text.substring(0, end).trimEnd() to text.substring(end).trimStart()
    }

    /** One size step up or down from [size]. */
    fun step(size: Float, up: Boolean): Float {
        val i = SIZES.indexOfFirst { it >= size - 0.0005f }.let { if (it < 0) SIZES.lastIndex else it }
        return SIZES[(if (up) i + 1 else i - 1).coerceIn(0, SIZES.lastIndex)]
    }

    /** Laid-out text by words, size, width and colour: laying out is the slow part. */
    private val cache = android.util.LruCache<String, StaticLayout>(64)

    /**
     * Draws a text item on a page [w] pixels wide. It is always laid out at the measuring size and
     * scaled, so lines break in the same places on screen, in thumbnails and in PDFs, and match the
     * height stored for the box.
     */
    fun draw(c: Canvas, item: SketchItem, text: String, face: Typeface, w: Float, dark: Boolean) {
        val color = color(dark)
        val key = "${text.hashCode()}:${text.length}:${item.sourcePage}:${(item.w * REF).toInt()}:$color:${System.identityHashCode(face)}"
        val l = cache.get(key) ?: layout(text, face, item.textSize * REF, (item.w * REF).toInt(), color).also { cache.put(key, it) }
        c.save()
        c.translate(item.x * w, item.y * w)
        c.scale(w / REF, w / REF)
        l.draw(c)
        c.restore()
    }
}
