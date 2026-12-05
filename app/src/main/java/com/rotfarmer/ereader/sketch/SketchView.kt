package com.rotfarmer.ereader.sketch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.PointerIcon
import android.graphics.RenderNode
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.rotfarmer.ereader.data.Settings
import com.rotfarmer.ereader.ink.Anchor
import com.rotfarmer.ereader.ink.InkPainter
import com.rotfarmer.ereader.ink.InkStroke
import com.rotfarmer.ereader.ink.StrokeGeometry
import com.rotfarmer.ereader.ink.Tools
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * One sketchbook page. The S Pen draws (hold its button to erase); a finger swipes to turn the
 * page, and two fingers zoom and move it. A hand resting on the screen while the pen is near is
 * ignored. Strokes are stored in page units (the page is 1 wide), so they look the same on any
 * screen and any device.
 */
@SuppressLint("ViewConstructor")
class SketchView(context: Context, private val settings: Settings) : View(context) {
    interface Listener {
        fun onStrokeAdded(stroke: InkStroke)
        fun onStrokesErased(strokes: List<InkStroke>)
        fun onTurn(step: Int)
        /** A finger long-pressed a picture (or tapped away from the selected one: null). */
        fun onItemSelected(item: SketchItem?)
        /** The selected picture was moved or resized. */
        fun onItemChanged(before: SketchItem, after: SketchItem)
        /**
         * A finger long-pressed an empty spot on the page ([x], [y] in page units; [screenX], [screenY]
         * in pixels). [document] is the document page under it, if any.
         */
        fun onLongPressEmpty(x: Float, y: Float, screenX: Float, screenY: Float, document: SketchItem?)
        /** A finger tapped a text box (to edit it). */
        fun onTextTapped(item: SketchItem)
        /** The page was touched while text is being typed (finish typing). */
        fun onTouchWhileEditing()
    }

    var listener: Listener? = null
    var page = 0; private set
    var paper = SketchStore.BLANK
        set(v) { field = v; contentChanged() }
    var dark = false
        set(v) { field = v; contentChanged() }
    /** Space kept clear around the page (top bar, pen toolbar), in pixels. */
    var insetLeft = 0; var insetTop = 0; var insetRight = 0; var insetBottom = 0

    private var strokes = ArrayList<InkStroke>()
    val pageStrokes: List<InkStroke> get() = strokes

    // Pictures and document pages placed under the drawing.
    private var items: List<SketchItem> = emptyList()
    val pageItems: List<SketchItem> get() = items
    private val bitmaps = HashMap<Long, android.graphics.Bitmap>()
    /** Words of the text boxes, by their stored file name, and the font they're drawn in. */
    private var texts: Map<String, String> = emptyMap()
    var textFace: android.graphics.Typeface? = null
    var selected: SketchItem? = null; private set
    /** 1 move, 2 corner (pictures and text scale), 3 right side, 4 left side (text: width only). */
    private var dragMode = 0
    private var dragStart: SketchItem? = null
    private var pressCandidate: SketchItem? = null
    private var pressDocument: SketchItem? = null
    private var pressConsumed = false
    private val longPress = Runnable {
        // Only a deliberate, still finger: not a palm (pen near), not a pinch, not while the pen draws.
        if (!fActive || fIgnore || fMulti || (penPointer != -1 && !penIsFinger) || palmLikely()) return@Runnable
        if (penIsFinger) resetPen() // with finger drawing on, the held finger was not a stroke
        pressConsumed = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        val it = pressCandidate
        if (it == null) {
            // An empty spot: offer to paste or type text there.
            listener?.onLongPressEmpty((fDownX - originX) / scale, (fDownY - originY) / scale, fDownX, fDownY, pressDocument)
            return@Runnable
        }
        select(it)
        listener?.onItemSelected(it)
        // Pictures and text can be dragged straight away; document pages stay put (they're the page's background).
        if (it.kind != SketchItem.DOCUMENT) { dragMode = 1; dragStart = it }
    }
    /** Page width in pixels at normal zoom (for loading pictures at the right size). */
    val pageWidthPx: Float get() = if (fitW > 1f) fitW else resources.displayMetrics.widthPixels * 0.8f
    private val painter = InkPainter()
    private val livePainter = InkPainter()
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // Page placement: at zoom 1 the page fits the free area; zoom and pan move it from there.
    private var fitLeft = 0f; private var fitTop = 0f; private var fitW = 1f
    private var zoom = 1f; private var panX = 0f; private var panY = 0f
    private val originX get() = fitLeft + panX
    private val originY get() = fitTop + panY + shiftY
    /** Moves the page up while typing, so the keyboard doesn't cover the text. */
    var shiftY = 0f
        set(v) { field = v; invalidate() }
    /** Screen position of a point on the page, and pixels per page width (for the typing box). */
    fun screenX(x: Float) = originX + x * scale
    fun screenY(y: Float) = originY + y * scale
    val pixelsPerUnit: Float get() = scale
    /** Called after each redraw, so a typing box can follow zooming and moving. */
    var onTransform: (() -> Unit)? = null
    /** While typing: the text box being typed in is drawn by the typing box, not the page. */
    var editing = false
    var hiddenId: Long? = null
        set(v) { field = v; contentChanged() }
    private var swallowFinger = false
    private var fDownTime = 0L
    private val scale get() = fitW * zoom

    // Paper and finished strokes are recorded once and redrawn cheaply every frame.
    private val node = RenderNode("sketch-page")
    private var nodeDirty = true
    private var nodeWidth = 0f

    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    // Pen state
    private var penPointer = -1
    private var penIsFinger = false
    private var penErasing = false
    private var live = FloatArray(600)
    private var liveCount = 0
    private val erasedNow = ArrayList<InkStroke>()
    private var lastStylusTime = 0L
    private var hovering = false
    private var hoverX = 0f; private var hoverY = 0f; private var hoverButton = false
    private var eraseX = 0f; private var eraseY = 0f

    // Finger state
    private var fActive = false; private var fIgnore = false; private var fMulti = false; private var pinched = false
    private var fDownX = 0f; private var fDownY = 0f; private var fLastX = 0f; private var fLastY = 0f
    private var pinchDist = 1f; private var pinchZoom = 1f; private var pinchPageX = 0f; private var pinchPageY = 0f
    private val slop = dp(8f)

    fun setPage(index: Int, list: List<InkStroke>) {
        resetPen()
        page = index
        strokes = ArrayList(list)
        items = emptyList(); bitmaps.clear(); selected = null; dragMode = 0
        zoom = 1f; panX = 0f; panY = 0f
        contentChanged()
    }

    /** Replaces this page's strokes (after undo, or changes from another device), keeping the view. */
    fun setStrokes(list: List<InkStroke>) {
        strokes = ArrayList(list)
        contentChanged()
    }

    /** Replaces what's placed on this page, keeping pictures already loaded. */
    fun setItems(list: List<SketchItem>) {
        items = list
        val ids = list.mapTo(HashSet()) { it.id }
        bitmaps.keys.retainAll(ids)
        selected = selected?.let { s -> list.firstOrNull { it.id == s.id } }
        if (dragMode != 0 && selected == null) dragMode = 0
        contentChanged()
    }

    fun setTexts(map: Map<String, String>) {
        texts = map
        contentChanged()
    }

    fun setItemBitmap(id: Long, bmp: android.graphics.Bitmap) {
        if (items.none { it.id == id }) return
        bitmaps[id] = bmp
        contentChanged()
    }

    fun select(item: SketchItem?) { selected = item; invalidate() }

    fun refreshPen() {
        livePainter.sensitivity = settings.pressure
        strokes.forEach { it.shape = null }
        contentChanged()
    }

    fun resetZoom() { zoom = 1f; panX = 0f; panY = 0f; invalidate() }

    private fun contentChanged() { nodeDirty = true; invalidate() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { layoutPage(); contentChanged() }

    fun layoutPage() {
        val m = dp(14f)
        val availW = width - insetLeft - insetRight - 2 * m
        val availH = height - insetTop - insetBottom - 2 * m
        if (availW <= 0 || availH <= 0) return
        fitW = min(availW, availH / SketchFile.ASPECT)
        fitLeft = insetLeft + m + (availW - fitW) / 2
        fitTop = insetTop + m + (availH - fitW * SketchFile.ASPECT) / 2
        nodeDirty = true
        invalidate()
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(c: Canvas) {
        c.drawColor(SketchRender.deskColor(dark))
        val w = fitW
        val h = w * SketchFile.ASPECT
        if (nodeDirty || !node.hasDisplayList() || nodeWidth != w) {
            nodeWidth = w
            node.setPosition(0, 0, ceil(w).toInt(), ceil(h).toInt())
            val rc = node.beginRecording()
            val shown = if (hiddenId == null) items else items.filter { it.id != hiddenId }
            try { SketchRender.drawPage(rc, w, paper, strokes, dark, settings.pressure, painter, max(1f, density * 0.6f), shown, { texts[it.asset] }, textFace) { bitmaps[it.id] } }
            finally { node.endRecording() }
            nodeDirty = false
        }
        c.save()
        c.translate(originX, originY)
        c.scale(zoom, zoom)
        // A soft edge so the sheet sits on the desk.
        shadow.color = if (dark) 0x55000000 else 0x22000000
        val o = dp(1.2f) / zoom
        for (k in 1..3) c.drawRect(-o * k * 0.4f, o * k * 0.5f, w + o * k * 0.4f, h + o * k, shadow)
        if (c.isHardwareAccelerated) c.drawRenderNode(node)
        else SketchRender.drawPage(c, w, paper, strokes, dark, settings.pressure, painter, max(1f, density * 0.6f), items, { texts[it.asset] }, textFace) { bitmaps[it.id] }
        outline.color = if (dark) 0xFF2E2E2E.toInt() else 0xFFCFCAC0.toInt()
        outline.strokeWidth = dp(1f) / zoom
        c.drawRect(0f, 0f, w, h, outline)
        c.restore()
        selected?.let { drawSelection(c, it) }
        onTransform?.invoke()

        if (liveCount > 0 && !penErasing) {
            c.save()
            c.clipRect(originX, originY, originX + scale, originY + scale * SketchFile.ASPECT)
            livePainter.dark = dark
            livePainter.sensitivity = settings.pressure
            val tool = settings.tool
            livePainter.drawLive(c, live, liveCount, tool, settings.toolColor(tool), dp(settings.toolWidth(tool)))
            c.restore()
        }
        outline.color = if (dark) 0xFFBBBBBB.toInt() else 0xFF555555.toInt()
        outline.strokeWidth = dp(1.2f)
        if (penErasing && penPointer != -1) {
            c.drawCircle(eraseX, eraseY, dp(settings.toolWidth(Tools.ERASER)) / 2, outline)
        } else if (hovering && penPointer == -1) {
            if (hoverButton || settings.tool == Tools.ERASER) c.drawCircle(hoverX, hoverY, dp(settings.toolWidth(Tools.ERASER)) / 2, outline)
            else {
                // Where the pen will touch down.
                val tool = settings.tool
                shadow.color = com.rotfarmer.ereader.ink.InkColors.display(settings.toolColor(tool), dark)
                c.drawCircle(hoverX, hoverY, max(dp(2f), dp(settings.toolWidth(tool)) / 2), shadow)
            }
        }
    }

    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    private fun itemRect(it: SketchItem) = android.graphics.RectF(
        originX + it.x * scale, originY + it.y * scale, originX + (it.x + it.w) * scale, originY + (it.y + it.h) * scale)

    /** Where a finger counts as touching an item: text boxes get a margin, since a line of text is thin. */
    private fun hitRect(it: SketchItem) = itemRect(it).apply { if (it.kind == SketchItem.TEXT) inset(-dp(12f), -dp(12f)) }

    private fun drawSelection(c: Canvas, it: SketchItem) {
        val r = itemRect(it)
        val accent = if (dark) 0xFF8FB8FF.toInt() else 0xFF2F5DB8.toInt()
        selectPaint.color = accent
        selectPaint.strokeWidth = dp(2f)
        selectPaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
        selectPaint.style = Paint.Style.STROKE
        if (it.kind == SketchItem.TEXT) r.inset(-dp(6f), -dp(6f))
        c.drawRect(r, selectPaint)
        selectPaint.pathEffect = null
        if (it.kind == SketchItem.DOCUMENT) return
        selectPaint.style = Paint.Style.FILL
        // Corner: make the whole thing bigger or smaller.
        c.drawCircle(r.right, r.bottom, dp(10f), selectPaint)
        selectPaint.color = SketchRender.paperColor(dark)
        c.drawCircle(r.right, r.bottom, dp(4.5f), selectPaint)
        if (it.kind == SketchItem.TEXT) {
            // Sides: make a text box wider or narrower (the words re-wrap).
            val cy = r.centerY()
            for (x in floatArrayOf(r.left, r.right)) {
                selectPaint.color = accent
                c.drawRoundRect(x - dp(5f), cy - dp(14f), x + dp(5f), cy + dp(14f), dp(5f), dp(5f), selectPaint)
                selectPaint.color = SketchRender.paperColor(dark)
                c.drawRoundRect(x - dp(1.5f), cy - dp(8f), x + dp(1.5f), cy + dp(8f), dp(1.5f), dp(1.5f), selectPaint)
            }
        }
    }

    private fun selectionRect(it: SketchItem) = itemRect(it).apply { if (it.kind == SketchItem.TEXT) inset(-dp(6f), -dp(6f)) }

    private fun onHandle(it: SketchItem, x: Float, y: Float): Boolean {
        val r = selectionRect(it)
        return hypot(x - r.right, y - r.bottom) < dp(28f)
    }

    /** -1 or +1 when touching a text box's left or right side handle, else 0. */
    private fun onSide(it: SketchItem, x: Float, y: Float): Int {
        if (it.kind != SketchItem.TEXT) return 0
        val r = selectionRect(it)
        if (abs(y - r.centerY()) > max(dp(28f), r.height() / 2)) return 0
        return when {
            abs(x - r.left) < dp(22f) -> -1
            abs(x - r.right) < dp(22f) -> 1
            else -> 0
        }
    }

    /** Moves or resizes the selected item with the finger, live. */
    private fun dragTo(x: Float, y: Float) {
        val start = dragStart ?: return
        val dx = (x - fDownX) / scale; val dy = (y - fDownY) / scale
        val text = if (start.kind == SketchItem.TEXT) texts[start.asset] else null
        val face = textFace
        val next = if (dragMode == 2 && text != null && face != null) {
            // Corner: the whole block scales, words and box together, but never past the bottom of the page.
            val k = ((start.w + dx) / start.w).coerceIn(SketchText.MIN_FIT / start.textSize, SketchText.MAX_SIZE / start.textSize)
            val w = (start.w * k).coerceIn(0.05f, 1.5f)
            val size = SketchText.fit(text, face, w, SketchText.room(start.y), start.textSize * k)
            start.copy(w = w, sourcePage = Math.round(size * 1000), h = SketchText.height(text, face, size, w))
        } else if ((dragMode == 3 || dragMode == 4) && text != null && face != null) {
            // Side: wider or narrower; the words re-wrap, shrinking only if they'd run off the page.
            val (x, w) = if (dragMode == 3) start.x to (start.w + dx).coerceIn(0.08f, 1.5f)
                else (start.x + dx).coerceAtMost(start.x + start.w - 0.08f).let { nx -> nx to (start.x + start.w - nx) }
            val size = SketchText.fit(text, face, w, SketchText.room(start.y), start.textSize)
            start.copy(x = x, w = w, sourcePage = Math.round(size * 1000), h = SketchText.height(text, face, size, w))
        } else if (dragMode == 1 && start.kind == SketchItem.TEXT) {
            // Text stays on the page.
            val maxY = (SketchFile.ASPECT - 0.01f - start.h).coerceAtLeast(0f)
            start.copy(x = (start.x + dx).coerceIn(-start.w + 0.05f, 0.95f), y = (start.y + dy).coerceIn(0f, maxY))
        } else if (dragMode == 2) {
            val w = (start.w + dx).coerceIn(0.05f, 3f)
            start.copy(w = w, h = w * start.h / start.w)
        } else {
            start.copy(x = (start.x + dx).coerceIn(-start.w + 0.05f, 0.95f), y = (start.y + dy).coerceIn(-start.h + 0.05f, SketchFile.ASPECT - 0.05f))
        }
        items = items.map { if (it.id == next.id) next else it }
        selected = next
        contentChanged()
    }

    private fun endDrag(commit: Boolean) {
        val start = dragStart
        val now = selected
        if (start != null && now != null && dragMode != 0) {
            if (commit && now != start) listener?.onItemChanged(start, now)
            else if (!commit) { items = items.map { if (it.id == start.id) start else it }; selected = start; contentChanged() }
        }
        dragMode = 0; dragStart = null
    }

    // ------------------------------------------------------------------ input

    override fun onHoverEvent(e: MotionEvent): Boolean {
        val tt = e.getToolType(0)
        if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) {
            lastStylusTime = SystemClock.uptimeMillis()
            removeCallbacks(longPress)
            hoverX = e.x; hoverY = e.y
            hoverButton = (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 || tt == MotionEvent.TOOL_TYPE_ERASER
            hovering = e.actionMasked != MotionEvent.ACTION_HOVER_EXIT
            invalidate()
            return true
        }
        return super.onHoverEvent(e)
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? {
        val tt = event.getToolType(pointerIndex)
        if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) return PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        return super.onResolvePointerIcon(event, pointerIndex)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val raw = e.action
        // Older Samsung firmware reports S Pen events with the side button held as actions 211-213.
        val samsung = raw == 211 || raw == 212 || raw == 213
        val act = when (raw) {
            211 -> MotionEvent.ACTION_DOWN
            212 -> MotionEvent.ACTION_UP
            213 -> MotionEvent.ACTION_MOVE
            else -> e.actionMasked
        }
        val idx = if (samsung) 0 else e.actionIndex
        val tt = e.getToolType(idx)
        val stylus = samsung || tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
        if (act == MotionEvent.ACTION_DOWN && editing) {
            listener?.onTouchWhileEditing()
            // A finger tap just finishes typing; the pen goes on to draw.
            if (!stylus) { swallowFinger = true; return true }
        }
        if (swallowFinger) {
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) swallowFinger = false
            return true
        }
        when (act) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (stylus && penPointer == -1) {
                    cancelFinger()
                    startPen(e, idx, samsung, finger = false)
                    return true
                }
                if (penPointer != -1) {
                    if (penIsFinger && stylus) {
                        // A finger stroke was probably a resting hand: drop it, the pen draws.
                        resetPen()
                        cancelFinger()
                        startPen(e, idx, samsung, finger = false)
                        return true
                    }
                    if (penIsFinger && !stylus) {
                        // A second finger while finger-drawing: a gesture, not a stroke.
                        cancelPen()
                        startPinch(e)
                    }
                    return true
                }
                return finger(e, act)
            }
            MotionEvent.ACTION_MOVE -> {
                if (penPointer != -1) { movePen(e, samsung); return true }
                return finger(e, act)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (penPointer != -1) {
                    if (act == MotionEvent.ACTION_UP || e.getPointerId(idx) == penPointer) endPen()
                    return true
                }
                return finger(e, act)
            }
            MotionEvent.ACTION_CANCEL -> {
                if (penPointer != -1) cancelPen()
                cancelFinger()
                return true
            }
        }
        return true
    }

    private fun palmLikely() = SystemClock.uptimeMillis() - lastStylusTime < 450 || hovering

    private fun finger(e: MotionEvent, act: Int): Boolean {
        when (act) {
            MotionEvent.ACTION_DOWN -> {
                fActive = true; fMulti = false; pinched = false; pressConsumed = false; fDownTime = e.eventTime
                fDownX = e.x; fDownY = e.y; fLastX = e.x; fLastY = e.y
                fIgnore = palmLikely()
                if (fIgnore) return true
                val sel = selected
                if (sel != null) {
                    // Drag the selected item, its corner or (text) its sides; touching elsewhere lets it go.
                    val side = onSide(sel, e.x, e.y)
                    when {
                        sel.kind != SketchItem.DOCUMENT && onHandle(sel, e.x, e.y) -> { dragMode = 2; dragStart = sel; pressConsumed = true; return true }
                        side != 0 -> { dragMode = if (side > 0) 3 else 4; dragStart = sel; pressConsumed = true; return true }
                        sel.kind != SketchItem.DOCUMENT && hitRect(sel).contains(e.x, e.y) -> { dragMode = 1; dragStart = sel; pressConsumed = true; return true }
                        else -> { select(null); listener?.onItemSelected(null) }
                    }
                }
                // Long-press a picture or text to select it; anywhere else on the page (a document page
                // included) offers to paste or type text, and to select the document page.
                pressCandidate = items.lastOrNull { it.kind != SketchItem.DOCUMENT && hitRect(it).contains(e.x, e.y) }
                pressDocument = items.lastOrNull { it.kind == SketchItem.DOCUMENT && itemRect(it).contains(e.x, e.y) }
                val onPage = e.x in originX..(originX + scale) && e.y in originY..(originY + scale * SketchFile.ASPECT)
                // An empty spot needs a longer, deliberate hold, never while finger-drawing or just after the pen was used.
                val emptyOk = onPage && !settings.fingerDraw && SystemClock.uptimeMillis() - lastStylusTime > 2000
                if (pressCandidate != null) postDelayed(longPress, 450L) else if (emptyOk) postDelayed(longPress, 650L)
                if (settings.fingerDraw) { startPen(e, 0, false, finger = true); return true }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPress)
                if (dragMode != 0) endDrag(commit = false)
                if (fActive && !fIgnore && e.pointerCount >= 2) startPinch(e)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!fActive || fIgnore) return true
                if (dragMode != 0) { dragTo(e.x, e.y); return true }
                if (hypot(e.x - fDownX, e.y - fDownY) > (if (zoom > 1.01f) dp(3f) else slop)) removeCallbacks(longPress)
                if (fMulti && e.pointerCount >= 2) {
                    val d = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)).coerceAtLeast(1f)
                    val cx = (e.getX(0) + e.getX(1)) / 2; val cy = (e.getY(0) + e.getY(1)) / 2
                    zoom = (pinchZoom * d / pinchDist).coerceIn(1f, 5f)
                    // Keep the point between the fingers under the fingers.
                    panX = cx - pinchPageX * fitW * zoom - fitLeft
                    panY = cy - pinchPageY * fitW * zoom - fitTop
                    clampPan(); invalidate()
                } else if (!fMulti && zoom > 1.01f) {
                    panX += e.x - fLastX; panY += e.y - fLastY
                    clampPan(); invalidate()
                }
                fLastX = e.x; fLastY = e.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // Keep panning with the finger that stays down, without a jump.
                if (fMulti && e.pointerCount == 2) {
                    val keep = if (e.actionIndex == 0) 1 else 0
                    fLastX = e.getX(keep); fLastY = e.getY(keep)
                    fMulti = false; pinched = true
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val tap = hypot(e.x - fDownX, e.y - fDownY) < slop && e.eventTime - fDownTime < 350
                if (dragMode != 0) {
                    val sel = selected
                    // A tap (not a drag) on selected text: type in it.
                    if (tap && dragMode == 1 && sel != null && sel.kind == SketchItem.TEXT) { endDrag(commit = false); fActive = false; listener?.onTextTapped(sel); return true }
                    endDrag(commit = true); fActive = false; return true
                }
                if (fActive && !fIgnore && !fMulti && !pinched && !pressConsumed && tap) {
                    // A tap on a picture or text box selects it.
                    val hit = items.lastOrNull { it.kind != SketchItem.DOCUMENT && hitRect(it).contains(e.x, e.y) }
                    if (hit != null) { fActive = false; select(hit); listener?.onItemSelected(hit); return true }
                }
                if (fActive && !fIgnore && !fMulti && !pinched && !pressConsumed && zoom <= 1.01f) {
                    val dx = e.x - fDownX; val dy = e.y - fDownY
                    if (abs(dx) > max(dp(60f), width * 0.1f) && abs(dx) > abs(dy) * 1.4f) listener?.onTurn(if (dx < 0) 1 else -1)
                }
                if (zoom <= 1.01f) { zoom = 1f; panX = 0f; panY = 0f; invalidate() }
                fActive = false
            }
        }
        return true
    }

    private fun startPinch(e: MotionEvent) {
        if (e.pointerCount < 2) return
        fActive = true; fMulti = true; fIgnore = false; pinched = true
        pinchDist = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)).coerceAtLeast(1f)
        pinchZoom = zoom
        val cx = (e.getX(0) + e.getX(1)) / 2; val cy = (e.getY(0) + e.getY(1)) / 2
        pinchPageX = (cx - originX) / scale; pinchPageY = (cy - originY) / scale
    }

    private fun clampPan() {
        // Keep at least a third of the page on screen.
        val w = scale; val h = scale * SketchFile.ASPECT
        val minX = -fitLeft - w * 2 / 3; val maxX = width - fitLeft - w / 3
        val minY = -fitTop - h * 2 / 3; val maxY = height - fitTop - h / 3
        panX = panX.coerceIn(minX, maxX); panY = panY.coerceIn(minY, maxY)
    }

    private fun cancelFinger() {
        removeCallbacks(longPress)
        if (dragMode != 0) endDrag(commit = false)
        fActive = false; fMulti = false
    }

    // ------------------------------------------------------------------ pen

    private fun startPen(e: MotionEvent, idx: Int, samsungButton: Boolean, finger: Boolean) {
        penPointer = e.getPointerId(idx)
        penIsFinger = finger
        if (!finger) {
            removeCallbacks(longPress)
            lastStylusTime = SystemClock.uptimeMillis()
            hovering = false
            requestUnbufferedDispatch(e)
        }
        liveCount = 0
        erasedNow.clear()
        val tt = e.getToolType(idx)
        penErasing = settings.tool == Tools.ERASER || tt == MotionEvent.TOOL_TYPE_ERASER || samsungButton ||
            (e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0
        addPoint(e.getX(idx), e.getY(idx), pressure(e, idx))
        if (penErasing) eraseAt(e.getX(idx), e.getY(idx))
        invalidate()
    }

    private fun pressure(e: MotionEvent, i: Int): Float = if (penIsFinger) 0.6f else e.getPressure(i).coerceIn(0.05f, 1f)

    private fun movePen(e: MotionEvent, samsungButton: Boolean) {
        val i = e.findPointerIndex(penPointer)
        if (i < 0) return
        if (!penIsFinger) lastStylusTime = SystemClock.uptimeMillis()
        else if (hypot(e.getX(i) - fDownX, e.getY(i) - fDownY) > slop) removeCallbacks(longPress)
        if (!penErasing && !penIsFinger && liveCount <= 3 && (samsungButton || (e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0)) penErasing = true
        for (h in 0 until e.historySize) {
            val x = e.getHistoricalX(i, h); val y = e.getHistoricalY(i, h)
            if (penErasing) eraseAt(x, y) else addPoint(x, y, if (penIsFinger) 0.6f else e.getHistoricalPressure(i, h).coerceIn(0.05f, 1f))
        }
        if (penErasing) eraseAt(e.getX(i), e.getY(i)) else addPoint(e.getX(i), e.getY(i), pressure(e, i))
        invalidate()
    }

    private fun addPoint(x: Float, y: Float, p: Float) {
        if (liveCount > 0) {
            val j = (liveCount - 1) * 3
            if (abs(live[j] - x) < 0.6f && abs(live[j + 1] - y) < 0.6f) { live[j + 2] = max(live[j + 2], p); return }
        }
        if ((liveCount + 1) * 3 > live.size) live = live.copyOf(live.size * 2)
        val j = liveCount * 3
        live[j] = x; live[j + 1] = y; live[j + 2] = p
        liveCount++
    }

    private fun endPen() {
        removeCallbacks(longPress)
        when {
            penErasing -> if (erasedNow.isNotEmpty()) listener?.onStrokesErased(ArrayList(erasedNow))
            liveCount > 0 -> commitStroke()
        }
        resetPen()
    }

    private fun cancelPen() {
        if (penErasing && erasedNow.isNotEmpty()) listener?.onStrokesErased(ArrayList(erasedNow))
        resetPen()
    }

    private fun resetPen() {
        if (penPointer != -1 && !penIsFinger) lastStylusTime = SystemClock.uptimeMillis()
        penPointer = -1; penErasing = false; penIsFinger = false; liveCount = 0
        invalidate()
    }

    private fun commitStroke() {
        val n = liveCount
        val s = scale
        // Ignore strokes that never touch the page (a slip on the desk around it).
        var onPage = false
        val pts = FloatArray(n * 3)
        for (k in 0 until n) {
            val x = (live[k * 3] - originX) / s
            val y = (live[k * 3 + 1] - originY) / s
            if (x in 0f..1f && y in 0f..SketchFile.ASPECT) onPage = true
            pts[k * 3] = x; pts[k * 3 + 1] = y; pts[k * 3 + 2] = live[k * 3 + 2]
        }
        if (!onPage) return
        val tool = settings.tool
        val stroke = InkStroke(SketchStore.newStrokeId(), 0L, Anchor(Anchor.PDF, page.toLong(), 0), tool, settings.toolColor(tool),
            dp(settings.toolWidth(tool)) / s, pts, System.currentTimeMillis())
        strokes.add(stroke)
        contentChanged()
        listener?.onStrokeAdded(stroke)
    }

    private fun eraseAt(sx: Float, sy: Float) {
        eraseX = sx; eraseY = sy
        val s = scale
        val x = (sx - originX) / s
        val y = (sy - originY) / s
        val r = dp(settings.toolWidth(Tools.ERASER)) / 2 / s
        var hit = false
        val it = strokes.iterator()
        while (it.hasNext()) {
            val st = it.next()
            val b = st.bounds
            if (x < b.left - r - st.width || x > b.right + r + st.width || y < b.top - r - st.width || y > b.bottom + r + st.width) continue
            if (StrokeGeometry.distanceTo(st, x, y) <= r + st.width / 2) { it.remove(); erasedNow += st; hit = true }
        }
        if (hit) contentChanged()
    }
}
