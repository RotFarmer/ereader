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
