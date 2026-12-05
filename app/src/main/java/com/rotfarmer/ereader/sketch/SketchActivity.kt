package com.rotfarmer.ereader.sketch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.rotfarmer.ereader.App
import com.rotfarmer.ereader.ink.Anchor
import com.rotfarmer.ereader.ink.InkStroke
import com.rotfarmer.ereader.ink.Tools
import com.rotfarmer.ereader.ui.IconButton
import com.rotfarmer.ereader.ui.Icons
import com.rotfarmer.ereader.ui.Overlay
import com.rotfarmer.ereader.ui.PenToolbar
import com.rotfarmer.ereader.ui.Segmented
import com.rotfarmer.ereader.ui.TextButton
import com.rotfarmer.ereader.ui.ToolOptions
import com.rotfarmer.ereader.ui.UiColors
import com.rotfarmer.ereader.ui.card
import com.rotfarmer.ereader.ui.dialog
import com.rotfarmer.ereader.ui.dp
import com.rotfarmer.ereader.ui.label
import com.rotfarmer.ereader.ui.panelBg
import com.rotfarmer.ereader.ui.sectionTitle
import com.rotfarmer.ereader.ui.slider
import com.rotfarmer.ereader.ui.toggleRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * A sketchbook: a page to draw on with the S Pen, the reader's pen toolbar, and a top bar with
 * the pages and sharing. Every stroke is saved as soon as it is drawn.
 */
class SketchActivity : Activity(), SketchView.Listener, PenToolbar.Callbacks {
    private val app by lazy { App.of(this) }
    private val settings get() = app.settings
    private val store by lazy { SketchStore.of(this) }
    // A storage error shows a message instead of closing the app.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        main.post { toast(e.message ?: "Something went wrong") }
    })

    /** Saves run in the app's scope, so leaving the screen never drops a stroke that is still queued. */
    private fun save(block: () -> Unit) {
        App.io.launch(SketchStore.io) { try { block() } catch (e: Exception) { main.post { toast(e.message ?: "Couldn't save") } } }
    }
    private val main = Handler(Looper.getMainLooper())
    private var ui = UiColors(false)

    private lateinit var bookId: String
    private var book: Sketchbook? = null
    private lateinit var root: FrameLayout
    private lateinit var view: SketchView
    private lateinit var topBar: LinearLayout
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var pageChip: TextView
    private lateinit var penBtn: IconButton
    private var toolbar: PenToolbar? = null
    private lateinit var popups: Overlay
    /** Floating bar for the selected picture, or for an import in progress. */
    private lateinit var bar: LinearLayout
    private var importing: Pair<String, () -> Unit>? = null
    private var syncing = false

    /** Undo and redo, per page, for this visit. */
    private class Op(
        val added: List<InkStroke>, val removed: List<InkStroke>,
        val itemsAdded: List<SketchItem> = emptyList(), val itemsRemoved: List<SketchItem> = emptyList(),
        /** A picture moved or resized: (before, after). */
        val moved: Pair<SketchItem, SketchItem>? = null,
    )
    private val undo = HashMap<Int, ArrayDeque<Op>>()
    private val redo = HashMap<Int, ArrayDeque<Op>>()
    /** Erased stroke id → the copy an undo brought back in its place. */
    private val restoredAs = HashMap<Long, Long>()
    private fun current(id: Long): Long { var x = id; while (true) x = restoredAs[x] ?: return x }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bookId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        ui = UiColors(settings.dark)
        setupWindow()
        build()
        scope.launch {
            val b = withContext(SketchStore.io) { store.get(bookId) }
            if (b == null) { toast("This sketchbook is no longer on this device"); finish(); return@launch }
            book = b
            view.paper = b.paper
            showPage(b.currentPage.coerceIn(0, b.pages - 1))
            updateTitle()
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        syncNow()
        main.postDelayed(poll, POLL_MS)
    }

    override fun onPause() {
        super.onPause()
        finishTyping()
        main.removeCallbacks(poll)
        main.removeCallbacks(syncSoon)
        // Pass this visit's drawing on to the shared file; finishes even after the screen closes.
        if (book?.shared == true) App.io.launch {
            withContext(SketchStore.io) {} // queued strokes first
            withContext(SketchSync.dispatcher) { SketchSync.sync(app, bookId) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        scope.cancel()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            typing != null -> finishTyping()
            popups.isShowing -> popups.dismissTop()
            else -> finish()
        }
    }

    @Suppress("DEPRECATION")
    private fun setupWindow() {
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        // The keyboard's height arrives as insets; the page is moved up by hand to keep the typing in view.
        @Suppress("DEPRECATION") window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.decorView.windowInsetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    // ------------------------------------------------------------------ layout

    private fun build() {
        root = FrameLayout(this).apply { setBackgroundColor(SketchRender.deskColor(settings.dark)) }
        root.setOnApplyWindowInsetsListener { _, ins ->
            @Suppress("DEPRECATION")
            keyboardHeight = if (Build.VERSION.SDK_INT >= 30) ins.getInsets(WindowInsets.Type.ime()).bottom else ins.systemWindowInsetBottom
            if (typing != null) root.post { keepTypingInView() }
            ins
        }
        view = SketchView(this, settings).apply { dark = settings.dark; listener = this@SketchActivity; textFace = SketchText.face(this@SketchActivity) }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.bg); setPadding(dp(6), 0, dp(6), 0)
        }
        topBar.addView(IconButton(this, Icons.BACK, ui).apply { contentDescription = "Back to library"; setOnClickListener { finish() } })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        title = label(this, "", ui, 17f, serif = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        status = label(this, "", ui, 12f, ui.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setOnClickListener { showShare(it) } }
        titles.addView(title); titles.addView(status)
        topBar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(IconButton(this, Icons.CHEV_LEFT, ui).apply { contentDescription = "Previous page"; setOnClickListener { turn(-1) } })
        pageChip = label(this, "", ui, 14f, bold = true).apply {
            gravity = Gravity.CENTER; minWidth = dp(84)
            background = panelBg(this@SketchActivity, ui, 18f, 1f, ui.soft)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            contentDescription = "Go to a page"
            setOnClickListener { showPages(it) }
        }
        topBar.addView(pageChip)
        topBar.addView(IconButton(this, Icons.CHEV_RIGHT, ui).apply { contentDescription = "Next page"; setOnClickListener { turn(1) } })
        topBar.addView(View(this).apply { setBackgroundColor(ui.hairline) }, LinearLayout.LayoutParams(dp(1), dp(26)).apply { marginStart = dp(6); marginEnd = dp(6) })
        penBtn = IconButton(this, Icons.DRAW, ui).apply {
            contentDescription = "Pen toolbar"
            active = settings.sketchToolbarVisible
            setOnClickListener { settings.sketchToolbarVisible = !settings.sketchToolbarVisible; buildToolbar() }
        }
        topBar.addView(penBtn)
        topBar.addView(IconButton(this, Icons.TEXT, ui).apply { contentDescription = "Type text"; setOnClickListener { newTextBox() } })
        topBar.addView(IconButton(this, ICON_IMPORT, ui).apply { contentDescription = "Import a picture or document"; setOnClickListener { pickImport() } })
        topBar.addView(IconButton(this, Icons.SHARE, ui).apply { contentDescription = "Share and sync"; setOnClickListener { showShare(this) } })
        topBar.addView(IconButton(this, Icons.MORE, ui).apply { contentDescription = "More"; setOnClickListener { showMore(this) } })

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // touches on the bar never reach the page
            addView(topBar, LinearLayout.LayoutParams(-1, dp(56)))
            // While something is selected, typed or imported, its controls take the top bar's place,
            // so they never cover the page.
            bar = LinearLayout(this@SketchActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(ui.bg); setPadding(dp(6), 0, dp(10), 0); visibility = View.GONE
            }
            addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
            addView(View(this@SketchActivity).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(-1, dp(1)))
            setBackgroundColor(ui.bg)
            // Stay clear of a camera cutout at the top.
            setOnApplyWindowInsetsListener { v, ins ->
                val top: Int; val left: Int; val right: Int
                if (Build.VERSION.SDK_INT >= 30) {
                    val cut = ins.getInsets(WindowInsets.Type.displayCutout()); top = cut.top; left = cut.left; right = cut.right
                } else {
                    val cut = ins.displayCutout; top = cut?.safeInsetTop ?: 0; left = cut?.safeInsetLeft ?: 0; right = cut?.safeInsetRight ?: 0
                }
                v.setPadding(left, top, right, 0)
                view.insetTop = top + dp(57); view.layoutPage()
                ins
            }
        }
        root.addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        view.insetTop = dp(57)
        setContentView(root)
        popups = Overlay(root)
        buildToolbar()
    }

    private fun buildToolbar() {
        toolbar?.let { root.removeView(it.parent as? View ?: it) }
        toolbar = null
        penBtn.active = settings.sketchToolbarVisible
        view.insetLeft = 0; view.insetRight = 0
        if (settings.sketchToolbarVisible) {
            val tb = PenToolbar(this, ui, settings, this, writingSpace = false)
            // Scrolls when the screen is too short for every button (landscape phones).
            val holder = android.widget.ScrollView(this).apply {
                isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
                addView(tb, FrameLayout.LayoutParams(-2, -2))
            }
            root.addView(holder, 1, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or if (settings.toolbarRight) Gravity.END else Gravity.START).apply {
                marginStart = dp(8); marginEnd = dp(8); topMargin = dp(60)
            })
            toolbar = tb
            if (settings.toolbarRight) view.insetRight = dp(66) else view.insetLeft = dp(66)
            updateUndo()
        }
        view.layoutPage()
    }

    private fun updateTitle() {
        val b = book ?: return
        title.text = b.title
        pageChip.text = "${view.page + 1} / ${b.pages}"
        status.text = when {
            !b.shared -> "Only on this device · tap to share"
            syncing -> "Syncing…"
            b.syncError != null -> "Sync problem · tap for details"
            b.syncedAt > 0 -> "Synced " + DateUtils.getRelativeTimeSpanString(b.syncedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
            else -> "Shared"
        }
        status.setTextColor(if (b.syncError != null) 0xFFB03A2E.toInt() else ui.muted)
    }

    // ------------------------------------------------------------------ pages

    private fun showPage(index: Int) { scope.launch { loadPage(index) } }

    private suspend fun loadPage(index: Int) {
        run {
            val (list, items) = withContext(SketchStore.io) {
                val items = store.items(bookId, index)
                readTexts(items)
                store.strokes(bookId, index) to items
            }
            view.setTexts(HashMap(texts))
            view.setPage(index, list)
            view.setItems(items)
            loadPictures(items)
            if (items.isNotEmpty()) hasImports = true
            save { store.setCurrentPage(bookId, index) }
            updateTitle(); updateUndo(); refreshBar()
        }
    }

    private fun turn(step: Int) {
        finishTyping()
        val b = book ?: return
        val next = view.page + step
        if (next < 0) return
        if (next >= b.pages) { toast("This is the last page. Add pages from the ⋮ menu."); return }
        popups.dismissAll()
        showPage(next)
    }

    override fun onTurn(step: Int) = turn(step)

    // ------------------------------------------------------------------ drawing

    override fun onStrokeAdded(stroke: InkStroke) {
        val page = view.page
        record(page, Op(listOf(stroke), emptyList()))
        save { store.addStrokes(bookId, page, listOf(stroke)) }
        syncLater()
    }

    override fun onStrokesErased(strokes: List<InkStroke>) {
        val page = view.page
        record(page, Op(emptyList(), strokes))
        save { store.eraseStrokes(bookId, strokes.map { it.id }) }
        syncLater()
    }

    private fun record(page: Int, op: Op) {
        undo.getOrPut(page) { ArrayDeque() }.addLast(op)
        redo[page]?.clear()
        updateUndo()
    }

    private fun updateUndo() {
        toolbar?.setUndoState(undo[view.page]?.isNotEmpty() == true, redo[view.page]?.isNotEmpty() == true)
    }

    /**
     * Undoes [op]: erases what it added and draws again what it erased (as new strokes, since an
     * erased stroke stays erased on every device). Returns the operation that undoes this.
     */
    private fun invert(page: Int, op: Op): Op {
        // Strokes restored by an earlier undo have new ids; follow them so older steps still apply.
        val gone = op.added.map { current(it.id) }.toSet()
        val again = op.removed.map {
            InkStroke(SketchStore.newStrokeId(), 0L, Anchor(Anchor.PDF, page.toLong(), 0), it.tool, it.color, it.width, it.pts, it.created)
                .also { copy -> restoredAs[current(it.id)] = copy.id }
        }
        if (gone.isNotEmpty() || again.isNotEmpty()) view.setStrokes(view.pageStrokes.filter { it.id !in gone } + again)
        // Pictures: the same, plus moving one back to where it was.
        val now = System.currentTimeMillis()
        val itemsGone = op.itemsAdded.map { current(it.id) }.toSet()
        val itemsAgain = op.itemsRemoved.map { it.copy(id = SketchStore.newStrokeId(), time = now, deleted = 0L).also { copy -> restoredAs[current(it.id)] = copy.id } }
        val moved = op.moved?.let { (before, after) ->
            val id = current(after.id)
            val now2 = view.pageItems.firstOrNull { it.id == id } ?: after.copy(id = id)
            val back = if (before.asset == after.asset && before.sourcePage == after.sourcePage) {
                // Only the position and size changed: put those back, keeping the current words.
                val face = view.textFace
                val words = texts[now2.asset]
                val h = if (now2.kind == SketchItem.TEXT && face != null && words != null) SketchText.height(words, face, now2.textSize, before.w) else before.h
                now2.copy(x = before.x, y = before.y, w = before.w, h = h)
            } else before.copy(id = id)
            now2 to back
        }
        if (itemsGone.isNotEmpty() || itemsAgain.isNotEmpty() || moved != null) {
            val list = view.pageItems.filter { it.id !in itemsGone }.map { if (moved != null && it.id == moved.second.id) moved.second else it } + itemsAgain
            view.setItems(list.sortedWith(compareByDescending<SketchItem> { it.kind == SketchItem.DOCUMENT }.thenBy { it.created }))
            val shown = itemsAgain + listOfNotNull(moved?.second)
            scope.launch { loadTexts(shown) }
            loadPictures(shown)
            refreshBar()
        }
        save {
            store.eraseStrokes(bookId, gone)
            store.addStrokes(bookId, page, again)
            store.removeItems(bookId, itemsGone)
            store.addItems(bookId, itemsAgain)
            moved?.let { store.moveItem(bookId, it.second) }
        }
        syncLater()
        return Op(again, op.added, itemsAgain, op.itemsAdded, moved)
    }

    override fun onUndo() {
        finishTyping()
        val page = view.page
        val op = undo[page]?.removeLastOrNull() ?: return
        redo.getOrPut(page) { ArrayDeque() }.addLast(invert(page, op))
        updateUndo()
    }

    override fun onRedo() {
        finishTyping()
        val page = view.page
        val op = redo[page]?.removeLastOrNull() ?: return
        undo.getOrPut(page) { ArrayDeque() }.addLast(invert(page, op))
        updateUndo()
    }

    // ------------------------------------------------------------------ pictures and documents

    private val pictureCache = object : android.util.LruCache<String, android.graphics.Bitmap>((Runtime.getRuntime().maxMemory() / 5).toInt()) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
    }
    private val pictureJobs = HashSet<String>()

    /** Size a placed item should be loaded at: half again its size on screen, for zooming in. */
    private fun pictureKey(it: SketchItem): Pair<String, Int> {
        val px = (((it.w * view.pageWidthPx * 1.5f).toInt() + 127) / 128 * 128).coerceIn(128, 2000)
        return "${it.asset}:${it.sourcePage}:$px" to px
    }

    private fun loadPictures(items: List<SketchItem>) {
        for (item in items) {
            if (item.kind == SketchItem.TEXT) continue
            val (key, px) = pictureKey(item)
            val cached = pictureCache.get(key)
            if (cached != null) { view.setItemBitmap(item.id, cached); continue }
            if (!pictureJobs.add(key)) continue
            scope.launch {
                val bmp = try { withContext(Dispatchers.IO) { SketchAssets.render(store, item, px) } } finally { pictureJobs.remove(key) }
                if (bmp != null) {
                    pictureCache.put(key, bmp)
                    view.pageItems.filter { pictureKey(it).first == key }.forEach { view.setItemBitmap(it.id, bmp) }
                }
            }
        }
    }

    override fun onItemSelected(item: SketchItem?) = refreshBar()

    override fun onItemChanged(before: SketchItem, after: SketchItem) {
        val page = view.page
        record(page, Op(emptyList(), emptyList(), moved = before to after))
        save { store.moveItem(bookId, after) }
        if (after.w > before.w * 1.3f) loadPictures(listOf(after))
        syncLater()
    }

    /** The floating bar: an import in progress, or what can be done with the selected picture. */
    private fun refreshBar() {
        bar.removeAllViews()
        fun done(f: () -> Unit) = bar.addView(IconButton(this, Icons.CHECK, ui).apply { contentDescription = "Done"; setOnClickListener { f() } })
        fun text(t: String, hint: String? = null) = bar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, dp(8), 0)
            addView(label(this@SketchActivity, t, ui, 16f, serif = true).apply { maxLines = 1 })
            if (hint != null) addView(label(this@SketchActivity, hint, ui, 12f, ui.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        fun action(t: String, f: () -> Unit) = bar.addView(TextButton(this, t, ui).apply { minHeight = dp(40); setOnClickListener { f() } },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        val imp = importing
        val sel = view.selected
        when {
            imp != null -> { text(imp.first); action("Cancel") { imp.second() } }
            typing != null -> {
                done { finishTyping(select = true) }
                text("Typing", "Long-press the box to paste")
                action("A−") { resizeTyping(up = false) }
                action("A+") { resizeTyping(up = true) }
            }
            sel != null && sel.kind == SketchItem.TEXT -> {
                done { view.select(null); refreshBar() }
                text("Text", "Drag to move · corner: size · sides: width")
                action("Edit") { view.selected?.let { startTyping(it) } }
                action("A−") { resizeSelected(up = false) }
                action("A+") { resizeSelected(up = true) }
                action("Remove") { view.selected?.let(::removeItem) }
            }
            sel != null && sel.kind == SketchItem.DOCUMENT -> {
                done { view.select(null); refreshBar() }
                text("Document page")
                action("Remove") { view.selected?.let(::removeItem) }
                action("Remove whole document") { view.selected?.let(::removeDocument) }
            }
            sel != null -> {
                done { view.select(null); refreshBar() }
                text("Picture", "Drag to move · corner: size")
                action("Remove") { view.selected?.let(::removeItem) }
            }
            else -> { bar.visibility = View.GONE; topBar.visibility = View.VISIBLE; return }
        }
        topBar.visibility = View.GONE
        bar.visibility = View.VISIBLE
    }

    private fun removeItem(item: SketchItem) {
        val page = view.page
        view.select(null)
        view.setItems(view.pageItems.filter { it.id != item.id })
        record(page, Op(emptyList(), emptyList(), itemsRemoved = listOf(item)))
        save { store.removeItems(bookId, listOf(item.id)) }
        syncLater(); refreshBar()
    }

    private fun removeDocument(item: SketchItem) {
        dialog(this, settings.dark).setMessage("Remove every page of this document from the sketchbook? Your drawing stays.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                view.select(null)
                scope.launch {
                    val n = withContext(SketchStore.io) {
                        val all = store.itemsWithAsset(bookId, item.asset)
                        store.removeItems(bookId, all.map { it.id }); all.size
                    }
                    view.setItems(view.pageItems.filter { it.asset != item.asset })
                    refreshBar(); syncLater()
                    toast("Removed $n ${if (n == 1) "page" else "pages"}")
                }
            }.show()
    }

    // ------------------------------------------------------------------ text

    /** Words of text boxes by their stored file name (they never change: an edit stores new words). */
    private val texts = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Reads (on the database thread) the words of any text boxes among [items] not read yet. */
    private fun readTexts(items: List<SketchItem>) {
        for (it in items) if (it.kind == SketchItem.TEXT && !texts.containsKey(it.asset)) {
            // A file still on its way from another device is simply tried again next time.
            runCatching { store.text(it.asset) }.getOrNull()?.let { words -> synchronized(texts) { texts[it.asset] = words } }
        }
    }

    private suspend fun loadTexts(items: List<SketchItem>) {
        withContext(SketchStore.io) { readTexts(items) }
        view.setTexts(synchronized(texts) { HashMap(texts) })
    }

    /**
     * Text being typed on the page: where its box is, the size chosen (A− / A+), and the size shown,
     * which is smaller while the text would otherwise run off the page.
     */
    private class Typing(val existing: SketchItem?, val page: Int, val x: Float, val y: Float, val w: Float, var chosen: Float) {
        var size = chosen
    }
    private var typing: Typing? = null
    private var editor: EditText? = null
    private var keyboardHeight = 0

    /** The T button: a text box below what's on the page, with the keyboard open. */
    private fun newTextBox() {
        finishTyping()
        val w = 1f - 2 * SketchText.MARGIN
        val top = freeTop()
        if (top != null) { startTyping(null, SketchText.MARGIN, top, w); return }
        // This page is full: the next empty one.
        scope.launch {
            val here = view.page
            val next = withContext(SketchStore.io) {
                val b = store.get(bookId) ?: return@withContext -1
                var p = here + 1
                while (p < b.pages && !store.pagesFree(bookId, p, 1)) p++
                if (p >= SketchFile.MAX_PAGES) -1 else { if (p >= b.pages) store.addPages(bookId, p + 1 - b.pages); p }
            }
            if (next < 0) { toast("This sketchbook is full"); return@launch }
            book = withContext(SketchStore.io) { store.get(bookId) }
            loadPage(next)
            startTyping(null, SketchText.MARGIN, SketchText.MARGIN, w)
        }
    }

    override fun onLongPressEmpty(x: Float, y: Float, screenX: Float, screenY: Float, document: SketchItem?) {
        val left = x.coerceIn(SketchText.MARGIN / 2, 1f - SketchText.MARGIN - 0.25f)
        val top = y.coerceIn(0.01f, SketchFile.ASPECT - 0.04f)
        val w = 1f - SketchText.MARGIN - left
        if (document == null) { startTyping(null, left, top, w); return }
        popups.dismissAll()
        val c = card(this, ui, 8)
        fun row(t: String, f: () -> Unit) = c.addView(label(this, t, ui, 15.5f).apply {
            setPadding(dp(14), dp(12), dp(24), dp(12)); setOnClickListener { popups.dismissAll(); f() }
        })
        row("Type here") { startTyping(null, left, top, w) }
        row("Select the document page") { view.select(document); refreshBar() }
        popups.show(c, RectF(screenX, screenY, screenX, screenY), below = true, maxWidthDp = 280)
    }

    override fun onTextTapped(item: SketchItem) = startTyping(item)

    override fun onTouchWhileEditing() = finishTyping()

    /** Where new text can start on this page: below whatever is on it already, or null if it's full. */
    private fun freeTop(): Float? {
        var bottom = -1f
        for (s in view.pageStrokes) bottom = maxOf(bottom, s.bounds.bottom + s.width)
        for (it in view.pageItems) bottom = maxOf(bottom, it.y + it.h)
        val top = if (bottom < 0f) SketchText.MARGIN else maxOf(SketchText.MARGIN, bottom + 0.03f)
        return if (SketchFile.ASPECT - SketchText.MARGIN - top >= 0.12f) top else null
    }

    private fun startTyping(item: SketchItem) {
        val words = texts[item.asset] ?: run { toast("This text hasn't arrived from your other device yet"); return }
        startTyping(item, item.x, item.y, item.w, item.textSize, words)
    }

    /**
     * Types straight onto the page: a box at the text's place and size, in the page's font, with
     * the keyboard open. Pasting works as anywhere else (long-press the box, or the keyboard's
     * clipboard).
     */
    private fun startTyping(existing: SketchItem?, x: Float, y: Float, w: Float, size: Float = SketchText.DEFAULT_SIZE, words: String = "") {
        finishTyping()
        popups.dismissAll()
        view.select(null)
        typing = Typing(existing, view.page, x, y, w, size)
        val ed = EditText(this).apply {
            setText(words); setSelection(words.length)
            typeface = view.textFace
            includeFontPadding = false
            setLineSpacing(0f, SketchText.SPACING)
            setPadding(0, 0, 0, 0)
            setTextColor(SketchText.color(settings.dark)); setHintTextColor(ui.muted); hint = "Type here"
            setBackgroundColor(if (settings.dark) 0x1FFFFFFF else 0x12000000)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = false
            gravity = Gravity.TOP or Gravity.START
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { post { fitTyping(); keepTypingInView() } }
            })
        }
        editor = ed
        root.addView(ed, 1, FrameLayout.LayoutParams(1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        view.hiddenId = existing?.id
        view.editing = true
        view.onTransform = { placeEditor() }
        fitTyping()
        placeEditor()
        ed.requestFocus()
        ed.post { (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(ed, 0) }
        refreshBar()
    }

    /** Keeps the typing box over its place on the page, at the page's zoom. */
    private fun placeEditor() {
        val t = typing ?: return
        val ed = editor ?: return
        val scale = view.pixelsPerUnit
        val lp = ed.layoutParams as FrameLayout.LayoutParams
        val left = view.screenX(t.x).toInt(); val top = view.screenY(t.y).toInt(); val width = (t.w * scale).toInt().coerceAtLeast(1)
        if (lp.leftMargin != left || lp.topMargin != top || lp.width != width) {
            lp.leftMargin = left; lp.topMargin = top; lp.width = width
            ed.layoutParams = lp
        }
        val px = t.size * scale
        if (kotlin.math.abs(ed.textSize - px) > 0.5f) ed.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px)
        // The box never reaches past the bottom of the page; very long text scrolls inside it.
        val maxH = (SketchText.room(t.y) * scale).toInt()
        if (ed.maxHeight != maxH) ed.maxHeight = maxH
    }

    /** Shrinks the text being typed so it stays on the page (and grows it back as words are deleted). */
    private fun fitTyping() {
        val t = typing ?: return
        val ed = editor ?: return
        val face = view.textFace ?: return
        val words = ed.text?.toString().orEmpty()
        val size = if (words.isBlank()) t.chosen else SketchText.fit(words, face, t.w, SketchText.room(t.y), t.chosen)
        if (kotlin.math.abs(size - t.size) > 0.0005f) { t.size = size; placeEditor() }
    }

    /** Moves the page up just enough that the line being typed stays above the keyboard. */
    private fun keepTypingInView() {
        val ed = editor ?: return
        if (keyboardHeight <= 0) { view.shiftY = 0f; return }
        val layout = ed.layout ?: return
        val line = layout.getLineForOffset(ed.selectionEnd.coerceAtLeast(0))
        val caretBottom = (ed.layoutParams as FrameLayout.LayoutParams).topMargin + layout.getLineBottom(line)
        val limit = root.height - keyboardHeight - dp(24)
        if (caretBottom > limit) view.shiftY -= (caretBottom - limit).toFloat()
    }

    private fun resizeTyping(up: Boolean) {
        val t = typing ?: return
        t.chosen = SketchText.step(t.chosen, up)
        t.size = t.chosen
        fitTyping()
        placeEditor()
        editor?.post { keepTypingInView() }
    }

    /** A selected text box one size step up or down, keeping its width. */
    private fun resizeSelected(up: Boolean) {
        val item = view.selected ?: return
        if (item.kind != SketchItem.TEXT) return
        val face = view.textFace ?: return
        val words = texts[item.asset] ?: return
        var size = SketchText.step(item.textSize, up)
        // Never past the bottom of the page.
        if (!SketchText.fits(words, face, size, item.w, SketchText.room(item.y))) size = SketchText.fit(words, face, item.w, SketchText.room(item.y), size)
        if (Math.round(size * 1000) == item.sourcePage) return
        val after = item.copy(sourcePage = Math.round(size * 1000), h = SketchText.height(words, face, size, item.w))
        view.setItems(view.pageItems.map { if (it.id == item.id) after else it })
        view.select(after)
        onItemChanged(item, after)
        refreshBar()
    }

    /** Puts the typed text on the page; with [select], the box stays selected to move or resize it. */
    private fun finishTyping(select: Boolean = false) {
        val t = typing ?: return
        val ed = editor
        typing = null; editor = null
        val words = (ed?.text?.toString() ?: "").replace("\r\n", "\n").replace('\r', '\n').replace("\t", "    ").trimEnd()
        if (ed != null) {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(ed.windowToken, 0)
            root.removeView(ed)
        }
        view.editing = false; view.onTransform = null; view.shiftY = 0f; view.hiddenId = null
        refreshBar()
        val face = view.textFace ?: return
        val old = t.existing
        if (words.isBlank()) { if (old != null && view.page == t.page) removeItem(old); return }
        if (old != null && texts[old.asset] == words && Math.round(old.textSize * 1000) == Math.round(t.size * 1000) && old.y + old.h <= SketchFile.ASPECT) {
            if (select && view.page == t.page) { view.pageItems.firstOrNull { it.id == old.id }?.let { view.select(it) }; refreshBar() }
            return
        }
        hasImports = true
        scope.launch {
            // Sized to the page: as large as fits below the box's top, up to the size chosen. Text
            // too long to read at the smallest size continues, at the chosen size, on the next page.
            val room = SketchText.room(t.y)
            var fitted = SketchText.fit(words, face, t.w, room, t.chosen)
            var here = words
            var rest = ""
            if (!SketchText.fits(words, face, fitted, t.w, room)) {
                fitted = t.chosen
                SketchText.split(words, face, fitted, t.w, room).let { (a, b) -> here = a; rest = b }
            }
            val asset = withContext(SketchStore.io) { SketchAssets.storeText(store, here) }
            synchronized(texts) { texts[asset] = here }
            val size = Math.round(fitted * 1000)
            val h = SketchText.height(here, face, size / 1000f, t.w)
            view.setTexts(synchronized(texts) { HashMap(texts) })
            if (old != null) {
                val after = old.copy(asset = asset, sourcePage = size, h = h)
                if (view.page == t.page) {
                    view.setItems(view.pageItems.map { if (it.id == old.id) after else it })
                    if (select) { view.select(after); refreshBar() }
                }
                record(t.page, Op(emptyList(), emptyList(), moved = old to after))
                save { store.moveItem(bookId, after) }
            } else {
                val now = System.currentTimeMillis()
                val item = SketchItem(SketchStore.newStrokeId(), t.page, SketchItem.TEXT, asset, size, t.x, t.y, t.w, h, now, now)
                if (view.page == t.page) {
                    view.setItems(view.pageItems + item)
                    if (select) { view.select(item); refreshBar() }
                }
                record(t.page, Op(emptyList(), emptyList(), itemsAdded = listOf(item)))
                save { store.addItems(bookId, listOf(item)) }
            }
            if (rest.isNotEmpty()) continueText(rest, fitted, t.page)
            syncLater()
        }
    }

    /** Puts the rest of a long text on the next empty pages, a page-width box on each. */
    private suspend fun continueText(text: String, size: Float, after: Int) {
        val face = view.textFace ?: return
        val w = 1f - 2 * SketchText.MARGIN
        val words = HashMap<String, String>()
        val placed = withContext(SketchStore.io) {
            val b = store.get(bookId) ?: return@withContext emptyList()
            var pages = b.pages
            val out = ArrayList<SketchItem>()
            var rest = text
            var page = after
            val now = System.currentTimeMillis()
            while (rest.isNotEmpty() && out.size < 500) {
                page++
                while (page < pages && !store.pagesFree(bookId, page, 1)) page++
                if (page >= SketchFile.MAX_PAGES) break
                if (page >= pages) { store.addPages(bookId, page + 1 - pages); pages = page + 1 }
                val (part, more) = SketchText.split(rest, face, size, w, SketchText.room(SketchText.MARGIN))
                val asset = SketchAssets.storeText(store, part)
                words[asset] = part
                out += SketchItem(SketchStore.newStrokeId(), page, SketchItem.TEXT, asset, Math.round(size * 1000),
                    SketchText.MARGIN, SketchText.MARGIN, w, SketchText.height(part, face, size, w), now, now)
                rest = more
            }
            store.addItems(bookId, out)
            out
        }
        if (placed.isEmpty()) { toast("This sketchbook is full, so the rest of the text didn't fit"); return }
        texts.putAll(words)
        view.setTexts(HashMap(texts))
        for (it in placed) record(it.page, Op(emptyList(), emptyList(), itemsAdded = listOf(it)))
        book = withContext(SketchStore.io) { store.get(bookId) }
        updateTitle()
        val first = placed.first().page + 1; val last = placed.last().page + 1
        toast(if (first == last) "The rest continues on page $first" else "The rest continues on pages $first–$last")
    }

    private fun pickImport() {
        finishTyping()
        pick(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
            "image/*", "application/pdf", "application/epub+zip", "application/x-mobipocket-ebook",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "text/plain", "text/html", "application/octet-stream",
        )), REQ_IMPORT)
    }

    private fun importFile(uri: android.net.Uri) {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val stop = { cancelled.set(true); importing = null; refreshBar() }
        importing = "Importing…" to stop; refreshBar()
        scope.launch {
            val prepared = try {
                withContext(Dispatchers.IO) {
                    SketchAssets.prepare(app, uri, { cancelled.get() }) { msg -> main.post { if (importing != null && !cancelled.get()) { importing = msg to stop; refreshBar() } } }
                }
            } catch (e: CancellationException) {
                if (!cancelled.get()) throw e
                null
            } catch (e: Exception) {
                if (!cancelled.get()) toast(e.message ?: "Couldn't import that file")
                null
            }
            // A newer import may have started after this one was cancelled; leave its bar alone.
            if (importing?.second === stop) importing = null
            refreshBar()
            if (cancelled.get()) return@launch
            when (prepared) {
                is SketchAssets.Prepared.Picture -> placePicture(prepared)
                is SketchAssets.Prepared.Document -> chooseDocumentPages(prepared)
                null -> {}
            }
        }
    }

    private fun placePicture(p: SketchAssets.Prepared.Picture) {
        hasImports = true
        val page = view.page
        val r = SketchAssets.fitPicture(p.width, p.height)
        val now = System.currentTimeMillis()
        val item = SketchItem(SketchStore.newStrokeId(), page, SketchItem.PICTURE, p.asset, 0, r.left, r.top, r.width(), r.height(), now, now)
        view.setItems(view.pageItems + item)
        loadPictures(listOf(item))
        record(page, Op(emptyList(), emptyList(), itemsAdded = listOf(item)))
        save { store.addItems(bookId, listOf(item)) }
        syncLater()
        view.select(item); refreshBar()
    }

    private fun chooseDocumentPages(d: SketchAssets.Prepared.Document) {
        popups.dismissAll()
        val n = d.pageSizes.size
        val c = card(this, ui)
        c.addView(label(this, d.title, ui, 19f, bold = true, serif = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        c.addView(label(this, "$n ${if (n == 1) "page" else "pages"}. Each one becomes a sketchbook page you can draw on.", ui, 13.5f, ui.muted))
        val input = EditText(this).apply {
            setSingleLine(); textSize = 16f; setText(if (n == 1) "1" else "1-${minOf(n, 100)}"); hint = "e.g. 1-5, 8"
            setTextColor(ui.fg); setHintTextColor(ui.muted)
            background = panelBg(this@SketchActivity, ui, 8f, 1f, ui.soft); setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        if (n > 1) {
            c.addView(sectionTitle(this, "Pages to import", ui))
            c.addView(input)
        }
        c.addView(label(this, "They go on empty pages, starting here if there's room, so nothing you've drawn moves.", ui, 12.5f, ui.muted).apply { setPadding(0, dp(8), 0, 0) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END; setPadding(0, dp(12), 0, 0) }
        row.addView(TextButton(this, "Cancel", ui).apply { setOnClickListener { popups.dismissAll() } }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        row.addView(TextButton(this, "Import", ui, filled = true).apply {
            setOnClickListener {
                val pages = try { parsePages(input.text.toString(), n) } catch (e: IllegalArgumentException) { toast(e.message ?: "Check the page numbers"); return@setOnClickListener }
                popups.dismissAll()
                placeDocument(d, pages)
            }
        })
        c.addView(row)
        popups.show(c, null, maxWidthDp = 440)
    }

    /** "1-5, 8" → zero-based page numbers, in order. "all" means every page. */
    private fun parsePages(text: String, count: Int): List<Int> {
        if (text.trim().equals("all", ignoreCase = true)) return (0 until count).toList()
        val out = sortedSetOf<Int>()
        for (part in text.split(',')) {
            val t = part.trim()
            if (t.isEmpty()) continue
            val ends = t.split('-', limit = 2).map { it.trim().toIntOrNull() ?: throw IllegalArgumentException("Use page numbers like 1-5, 8") }
            val a = ends[0]; val b = ends.getOrElse(1) { a }
            if (a < 1 || b > count || a > b) throw IllegalArgumentException("Choose pages from 1 to $count")
            for (i in a..b) out += i - 1
        }
        if (out.isEmpty()) throw IllegalArgumentException("Enter the pages to import")
        return out.toList()
    }

    private fun placeDocument(d: SketchAssets.Prepared.Document, pages: List<Int>) {
        hasImports = true
        val here = view.page
        scope.launch {
            val start = withContext(SketchStore.io) {
                val b = store.get(bookId) ?: return@withContext null
                val k = pages.size
                var s = here
                if (s + k > b.pages || !store.pagesFree(bookId, s, k)) s = maxOf(here, (store.usedPages(bookId).maxOrNull() ?: -1) + 1)
                if (s + k > SketchFile.MAX_PAGES) return@withContext -1
                if (s + k > b.pages) store.addPages(bookId, s + k - b.pages)
                val now = System.currentTimeMillis()
                store.addItems(bookId, pages.mapIndexed { j, src ->
                    val r = SketchAssets.fitPage(d.pageSizes[src])
                    SketchItem(SketchStore.newStrokeId(), s + j, SketchItem.DOCUMENT, d.asset, src, r.left, r.top, r.width(), r.height(), now + j, now)
                })
                s
            } ?: return@launch
            if (start < 0) { toast("Not enough room: a sketchbook holds up to ${SketchFile.MAX_PAGES} pages"); return@launch }
            book = withContext(SketchStore.io) { store.get(bookId) }
            showPage(start)
            syncLater()
            val k = pages.size
            toast(if (k == 1) "Placed on page ${start + 1}" else "Placed on pages ${start + 1}–${start + k}")
        }
    }

    private fun clearPage() {
        val all = view.pageStrokes.toList()
        if (all.isEmpty()) return
        view.setStrokes(emptyList())
        onStrokesErased(all)
        toast("Ink erased. Undo brings it back.")
    }

    override fun onToolChanged() { view.invalidate() }

    override fun onToolOptions(anchor: View) {
        popups.dismissAll()
        val tool = settings.tool
        val opts = ToolOptions(this, ui, settings, tool, onChanged = {
            toolbar?.refresh()
            view.refreshPen()
        }, onClearPage = if (tool == Tools.ERASER) ({ popups.dismissAll(); clearPage() }) else null)
        val r = anchorOf(anchor)
        val side = if (settings.toolbarRight) RectF(r.left - dp(8), r.top, r.left - dp(8), r.bottom) else RectF(r.right + dp(8), r.top, r.right + dp(8), r.bottom)
        popups.show(opts, side, below = true, maxWidthDp = 320, alignRight = settings.toolbarRight)
    }

    override fun onInsertSpace(armed: Boolean) {}
    override fun onSideChanged() = buildToolbar()
    override fun onExpandedChanged() = updateUndo()
    override fun onHide() { settings.sketchToolbarVisible = false; buildToolbar() }

    // ------------------------------------------------------------------ sync

    private val syncSoon = Runnable { syncNow() }
    private val poll = object : Runnable {
        override fun run() {
            if (book?.shared == true && !syncing) scope.launch {
                val due = withContext(SketchSync.dispatcher) { SketchSync.due(app, bookId) }
                if (due) syncNow()
            }
            main.postDelayed(this, POLL_MS)
        }
    }

    /** Sync a few seconds after drawing stops, rather than after every stroke. */
    private fun syncLater() {
        if (book?.shared != true) return
        main.removeCallbacks(syncSoon)
        // Imported pictures and documents travel in the shared file, so wait longer between saves.
        main.postDelayed(syncSoon, if (hasImports) 20_000L else 4000L)
    }

    private var hasImports = false

    private fun syncNow(force: Boolean = false) {
        val b = book
        if (b != null && !b.shared) return
        scope.launch {
            // Let strokes still being saved reach the database first.
            if (withContext(SketchStore.io) { store.get(bookId)?.shared } != true) return@launch
            syncing = true; updateTitle()
            val result = try { withContext(SketchSync.dispatcher) { SketchSync.sync(app, bookId, force) } } finally { syncing = false }
            afterChanges(result?.changedPages.orEmpty(), result?.metaChanged == true)
        }
    }

    /** Shows what arrived from another device. */
    private suspend fun afterChanges(changedPages: Set<Int>, metaChanged: Boolean) {
        val b = withContext(SketchStore.io) { store.get(bookId) } ?: return
        book = b
        if (metaChanged) view.paper = b.paper
        if (view.page in changedPages) {
            val page = view.page
            val since = System.currentTimeMillis()
            val list = withContext(SketchStore.io) { store.strokes(bookId, page) }
            val items = withContext(SketchStore.io) { store.items(bookId, page) }
            loadTexts(items)
            if (view.page == page) {
                // Keep strokes drawn while the page was loading; they are saved right after.
                val ids = list.mapTo(HashSet()) { it.id }
                view.setStrokes(list + view.pageStrokes.filter { it.created >= since && it.id !in ids })
                if (view.selected == null) { view.setItems(items); loadPictures(items) }
            }
        }
        updateTitle()
    }

    // ------------------------------------------------------------------ popups

    private fun anchorOf(v: View): RectF {
        val loc = IntArray(2); v.getLocationInWindow(loc)
        return RectF(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + v.width).toFloat(), (loc[1] + v.height).toFloat())
    }

    private fun showPages(anchor: View) {
        finishTyping()
        popups.dismissAll()
        val b = book ?: return
        val c = card(this, ui)
        c.addView(label(this, "Pages", ui, 19f, bold = true, serif = true))
        c.addView(sectionTitle(this, "Go to page", ui))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(); hint = "1 – ${b.pages}"; textSize = 16f
            setTextColor(ui.fg); setHintTextColor(ui.muted)
            background = panelBg(this@SketchActivity, ui, 8f, 1f, ui.soft); setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        row.addView(TextButton(this, "Go", ui, filled = true).apply {
            setOnClickListener {
                val n = input.text.toString().toIntOrNull()
                if (n == null || n !in 1..b.pages) toast("Choose a page from 1 to ${b.pages}") else { popups.dismissAll(); showPage(n - 1) }
            }
        })
        c.addView(row)
        c.addView(sectionTitle(this, "Pages with drawings", ui))
        val grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT; columnWidth = dp(56); stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(6); verticalSpacing = dp(6)
            selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        }
        val empty = label(this, "None yet.", ui, 14f, ui.muted)
        c.addView(empty)
        c.addView(grid, LinearLayout.LayoutParams(-1, dp(180)))
        grid.visibility = View.GONE
        popups.show(c, anchorOf(anchor), below = true, maxWidthDp = 380)
        scope.launch {
            val used = withContext(SketchStore.io) { store.usedPages(bookId) }
            if (used.isEmpty()) return@launch
            empty.visibility = View.GONE; grid.visibility = View.VISIBLE
            grid.adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = used.size
                override fun getItem(position: Int) = used[position]
                override fun getItemId(position: Int) = used[position].toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                    TextButton(this@SketchActivity, "${used[position] + 1}", ui).apply {
                        active = used[position] == view.page
                        isClickable = false; isFocusable = false
                    }
            }
            grid.setOnItemClickListener { _, _, pos, _ -> popups.dismissAll(); showPage(used[pos]) }
        }
    }

    private fun showMore(anchor: View) {
        finishTyping()
        popups.dismissAll()
        val b = book ?: return
        val c = card(this, ui)
        c.addView(label(this, "Sketchbook", ui, 19f, bold = true, serif = true))
        c.addView(sectionTitle(this, "Paper", ui))
        c.addView(Segmented(this, listOf("Blank", "Lined", "Grid", "Dots"), b.paper, ui) { p ->
            view.paper = p
            scope.launch {
                withContext(SketchStore.io) { store.setPaper(bookId, p) }
                book = withContext(SketchStore.io) { store.get(bookId) }; syncLater()
            }
        })
        c.addView(sectionTitle(this, "Pages", ui))
        val pagesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pagesRow.addView(TextButton(this, "Add 50 pages", ui).apply {
            setOnClickListener {
                if (b.pages >= SketchFile.MAX_PAGES) { toast("This sketchbook is full"); return@setOnClickListener }
                scope.launch {
                    withContext(SketchStore.io) { store.addPages(bookId, 50) }
                    book = withContext(SketchStore.io) { store.get(bookId) }; updateTitle(); syncLater()
                    toast("Added 50 pages")
                }
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        pagesRow.addView(TextButton(this, "Erase all ink", ui).apply { setOnClickListener { popups.dismissAll(); clearPage() } }, LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(pagesRow)
        c.addView(sectionTitle(this, "Pen & touch", ui))
        c.addView(toggleRow(this, "Draw with finger", "Two fingers zoom and move the page", settings.fingerDraw, ui) { settings.fingerDraw = it })
        c.addView(label(this, "S Pen pressure", ui, 15f).apply { setPadding(0, dp(6), 0, 0) })
        c.addView(slider(this, 100, (settings.pressure * 100).toInt(), ui) { v, done ->
            if (done) { settings.pressure = v / 100f; view.refreshPen(); toolbar?.refresh() }
        })
        c.addView(TextButton(this, "Rename sketchbook…", ui).apply { setOnClickListener { popups.dismissAll(); rename() } },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        c.addView(label(this, "The S Pen draws; hold its button to erase. Swipe with a finger to turn the page, pinch to zoom.", ui, 12.5f, ui.muted).apply { setPadding(0, dp(10), 0, 0) })
        popups.show(c, anchorOf(anchor), below = true, maxWidthDp = 400, alignRight = true)
    }

    private fun rename() {
        val b = book ?: return
        val input = EditText(this).apply { setText(b.title); setSingleLine(); selectAll(); setTextColor(ui.fg) }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        dialog(this, settings.dark).setTitle("Rename sketchbook").setView(box).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) scope.launch {
                    withContext(SketchStore.io) { store.rename(bookId, name) }
                    book = withContext(SketchStore.io) { store.get(bookId) }; updateTitle(); syncLater()
                }
            }.show()
    }

    // ------------------------------------------------------------------ sharing

    private fun showShare(anchor: View) {
        finishTyping()
        popups.dismissAll()
        val b = book ?: return
        val c = card(this, ui)
        c.addView(label(this, "Share", ui, 19f, bold = true, serif = true))
        c.addView(sectionTitle(this, "Keep in sync on your other devices", ui))
        if (!b.shared) {
            c.addView(label(this, "Save this sketchbook as a file in Google Drive (or another cloud folder). On your other device, open E-Reader → Library → Sketchbooks → + → Open shared sketchbook, and pick the same file. Drawing on either device then shows up on both.", ui, 13.5f, ui.muted))
            c.addView(TextButton(this, "Save to a shared folder…", ui, filled = true).apply {
                setOnClickListener {
                    popups.dismissAll()
                    pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_TITLE, "${SketchSync.safeName(b.title)}.sketchbook"), REQ_LINK)
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        } else {
            c.addView(label(this, "Synced with “${b.syncName ?: "shared file"}”.", ui, 14.5f))
            if (b.syncError != null) c.addView(label(this, b.syncError, ui, 13f, 0xFFB03A2E.toInt()).apply { setPadding(0, dp(4), 0, 0) })
            else c.addView(label(this, "Changes are saved there a few seconds after you stop drawing, and changes from your other devices appear here.", ui, 13f, ui.muted).apply { setPadding(0, dp(4), 0, 0) })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
            row.addView(TextButton(this, "Sync now", ui, filled = true).apply { setOnClickListener { popups.dismissAll(); syncNow(force = true) } },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
            row.addView(TextButton(this, "Stop syncing", ui).apply {
                setOnClickListener {
                    popups.dismissAll()
                    scope.launch {
                        withContext(SketchStore.io) { store.unlink(bookId) }
                        book = withContext(SketchStore.io) { store.get(bookId) }; updateTitle()
                        toast("This device stopped syncing. The shared file is still there.")
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            c.addView(row)
        }
        c.addView(sectionTitle(this, "Send a copy", ui))
        c.addView(label(this, "For Quick Share, email or messages. Opening the copy in E-Reader on another device adds the sketchbook there, or merges it into the one already there.", ui, 13.5f, ui.muted))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        row.addView(TextButton(this, "Send sketchbook", ui).apply { setOnClickListener { popups.dismissAll(); sendCopy() } },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        row.addView(TextButton(this, "Send this page", ui).apply { setOnClickListener { popups.dismissAll(); sendPage() } },
            LinearLayout.LayoutParams(0, -2, 1f))
        c.addView(row)
        c.addView(TextButton(this, "Save as PDF…", ui).apply {
            setOnClickListener {
                popups.dismissAll()
                pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
                    .putExtra(Intent.EXTRA_TITLE, "${SketchSync.safeName(b.title)}.pdf"), REQ_PDF)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        popups.show(c, anchorOf(anchor), below = true, maxWidthDp = 440, alignRight = true)
    }

    private fun sendCopy() {
        val b = book ?: return
        scope.launch {
            try {
                val f = withContext(SketchStore.io) { SketchSync.exportCopy(app, bookId) }
                startActivity(SketchSync.shareIntent(this@SketchActivity, f, "application/zip", b.title))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { toast(e.message ?: "Couldn't make a copy") }
        }
    }

    private fun sendPage() {
        val b = book ?: return
        val strokes = view.pageStrokes.toList()
        val items = view.pageItems.toList()
        val page = view.page
        scope.launch {
            try {
                val f = withContext(Dispatchers.Default) {
                    val bmp = SketchRender.bitmap(1600, b.paper, strokes, false, settings.pressure, items, store, SketchText.face(app))
                    val file = File(SharedFiles.dir(app), "${SketchSync.safeName(b.title)} p${page + 1}.png")
                    try { file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } } finally { bmp.recycle() }
                    file
                }
                startActivity(SketchSync.shareIntent(this@SketchActivity, f, "image/png", "${b.title}, page ${page + 1}"))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { toast(e.message ?: "Couldn't make a picture") }
        }
    }

    private fun pick(intent: Intent, request: Int) {
        try {
            @Suppress("DEPRECATION") startActivityForResult(intent, request)
        } catch (e: Exception) { toast("No file picker available") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_LINK -> scope.launch {
                syncing = true; updateTitle()
                try {
                    withContext(SketchStore.io) {} // pending strokes first
                    withContext(SketchSync.dispatcher) { SketchSync.linkNewFile(app, bookId, uri) }
                } catch (e: CancellationException) { throw e } catch (e: Exception) { toast(e.message ?: "Couldn't use that file") }
                finally { syncing = false }
                afterChanges(emptySet(), false)
                if (book?.syncError == null) toast("Saved. Open the same file on your other device to share this sketchbook.")
            }
            REQ_IMPORT -> importFile(uri)
            REQ_PDF -> scope.launch {
                try {
                    toast("Saving the PDF…")
                    // Off the database thread: drawing stays responsive while a long export runs.
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri, "w")?.use { SketchRender.pdf(store, bookId, it, settings.pressure, SketchText.face(app)) } ?: error("Couldn't write the file")
                    }
                    toast("PDF saved")
                } catch (e: CancellationException) { throw e } catch (e: Exception) { toast(e.message ?: "Couldn't save the PDF") }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val EXTRA_ID = "sketchbook"
        private const val REQ_LINK = 61
        private const val REQ_PDF = 62
        private const val REQ_IMPORT = 63
        private const val ICON_IMPORT = "\ue43e" // add_photo_alternate
        private const val POLL_MS = 20_000L

        fun intent(context: Context, id: String) = Intent(context, SketchActivity::class.java).putExtra(EXTRA_ID, id)
    }
}
