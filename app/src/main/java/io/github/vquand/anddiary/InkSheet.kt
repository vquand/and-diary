package io.github.vquand.anddiary

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.geometry.AffineTransform
import androidx.ink.geometry.ImmutableParallelogram
import androidx.ink.geometry.ImmutableSegment
import androidx.ink.geometry.ImmutableVec
import androidx.ink.geometry.Intersection.intersects
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor") // The GPUI host supplies the selected date programmatically.
class InkSheet(context: Context, date: LocalDate) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private var currentDate: LocalDate = date
    val selectedDate: LocalDate get() = currentDate
    private var palette = DiarySettings.palette(context)
    private var toolbarMode = DiarySettings.toolbarMode(context)
    private var pluginsMask = DiarySettings.pluginsMask(context)
    private val brushes = DiaryBrushes(context, density)
    private val washiPrefs = WashiTapePrefs(context)
    private var entry = InkEntry(context, date, brushes)
    private var itemsStore = PaperItemsStore(context, date)
    private var isSwitchingDate = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var clearDialog: AlertDialog? = null
    private var stickerDialog: Dialog? = null
    private var hanziDialog: Dialog? = null
    private var contourDialog: Dialog? = null
    private var songDialog: Dialog? = null
    private var brushBankDialog: Dialog? = null
    private var exportDialog: Dialog? = null

    private val penButton = ToolChip(context, R.string.pen, DiaryTool.PEN, ToolIconKind.PEN)
    private val brushButton = ToolChip(context, R.string.brush, DiaryTool.BRUSH, ToolIconKind.BRUSH)
    private val bankButton = ToolChip(context, brushes.bankBrush.nameRes, DiaryTool.BANK, brushes.bankBrush.icon)
    private val eraserButton = ToolChip(context, R.string.eraser, DiaryTool.ERASER, ToolIconKind.ERASER)
    private val selectButton = ActionChip(context, R.string.select, ToolIconKind.SELECT)
    private val settingsChip = SettingsChip(context)
    private val stickerButton = ActionChip(context, R.string.sticker, ToolIconKind.STICKER)
    private val mediaButton = ActionChip(context, R.string.media, ToolIconKind.MEDIA)
    private val hanziButton = ActionChip(context, R.string.hanzi_button, ToolIconKind.HANZI).apply {
        contentDescription = context.getString(R.string.hanzi_description)
    }
    private val contourButton = ActionChip(context, R.string.contour_button, ToolIconKind.CONTOUR).apply {
        contentDescription = context.getString(R.string.contour_description)
    }
    private val songButton = ActionChip(context, R.string.song_button, ToolIconKind.SONG).apply {
        contentDescription = context.getString(R.string.song_description)
    }
    private val washiButton = ActionChip(context, R.string.washi_button, ToolIconKind.WASHI_TAPE).apply {
        contentDescription = context.getString(R.string.washi_description)
    }
    private val fingerButton = ActionChip(context, R.string.finger_ink, ToolIconKind.FINGER)
    private val undoButton = ActionChip(context, R.string.undo, ToolIconKind.UNDO)
    private val redoButton = ActionChip(context, R.string.redo, ToolIconKind.REDO)
    private val moreButton = ActionChip(
        context,
        R.string.more_symbol,
        ToolIconKind.MORE,
        showLabelInExtended = false,
    ).apply {
        contentDescription = context.getString(R.string.more_options)
    }

    private val popoverScrim = View(context).apply {
        visibility = GONE
        isClickable = true
        setOnClickListener { hidePopovers() }
    }
    private val popover = ToolboxPopover(
        context = context,
        brushes = brushes,
        onChanged = { updateToolbar() },
        onOpenBrushBank = { openBrushBankDialog() },
    ).apply {
        visibility = GONE
    }
    private val mediaPopover = MediaPickerPopover(context) { kind ->
        hidePopovers()
        pickMedia(kind)
    }.apply {
        visibility = GONE
    }
    private val washiPopover = WashiTapePopover(
        context = context,
        storeProvider = { itemsStore },
        prefs = washiPrefs,
        onSelectRoll = {
            hidePopovers()
            paper.activeTool = DiaryTool.WASHI_TAPE
            paper.clearSelection()
            updateToolbar()
        },
    ).apply {
        visibility = GONE
    }
    private val saveSelectionItem = TextView(context).apply {
        setText(R.string.export_selection)
        setTextColor(palette.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = true
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(44)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        visibility = GONE
        setOnClickListener {
            hidePopovers()
            openExportSelectionDialog()
        }
    }
    // Zoom and rotate need two fingers; this gets a single-pointer or TalkBack user back to 1×, 0°.
    private val resetViewItem = TextView(context).apply {
        setText(R.string.reset_page_view)
        setTextColor(palette.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = true
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(44)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        visibility = GONE
        setOnClickListener {
            hidePopovers()
            paper.resetView()
        }
    }
    private val moreMenuDivider = View(context).apply {
        setBackgroundColor(palette.rule)
        visibility = GONE
    }
    private val deleteDiaryItem = TextView(context).apply {
        setText(R.string.delete_diary)
        setTextColor(palette.danger)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(44)
        setPadding(dp(14), 0, dp(14), 0)
        isClickable = true
        setOnClickListener {
            hidePopovers()
            confirmClearDay()
        }
    }
    private val moreMenu = LinearLayout(context).apply {
        orientation = VERTICAL
        isClickable = true
        visibility = GONE
        elevation = 8f * density
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = GradientDrawable().apply {
            setColor(palette.paper)
            setStroke(dp(1), palette.rule)
            cornerRadius = 10f * density
        }
        addView(resetViewItem, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(saveSelectionItem, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(moreMenuDivider, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply {
            setMargins(dp(10), dp(2), dp(10), dp(2))
        })
        addView(deleteDiaryItem, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }
    private lateinit var toolbarScroll: HorizontalScrollView
    private lateinit var toolbarRule: View
    private val paper = Paper()
    private val mediaPlayback = MediaPlayback(context) { paper.invalidate() }

    init {
        orientation = VERTICAL

        penButton.setOnClickListener { selectTool(DiaryTool.PEN) }
        brushButton.setOnClickListener { selectTool(DiaryTool.BRUSH) }
        bankButton.setOnClickListener { selectTool(DiaryTool.BANK) }
        eraserButton.setOnClickListener { selectTool(DiaryTool.ERASER) }
        selectButton.setOnClickListener { selectTool(DiaryTool.SELECT) }
        settingsChip.setOnClickListener { togglePopover(popover) }
        stickerButton.setOnClickListener { openStickerDialog() }
        mediaButton.setOnClickListener { togglePopover(mediaPopover) }
        hanziButton.setOnClickListener {
            if (isSwitchingDate) return@setOnClickListener
            hidePopovers()
            paper.addDailyHanzi()
        }
        contourButton.setOnClickListener {
            openContourEditor(existingItem = null)
        }
        songButton.setOnClickListener { openSongPractice(existingItem = null) }
        washiButton.setOnClickListener {
            if (isSwitchingDate) return@setOnClickListener
            paper.cancelGesture()
            if (paper.activeTool == DiaryTool.WASHI_TAPE) {
                washiPopover.refresh()
                togglePopover(washiPopover)
            } else {
                paper.activeTool = DiaryTool.WASHI_TAPE
                paper.clearSelection()
                hidePopovers()
                updateToolbar()
            }
        }

        fingerButton.setOnClickListener {
            if (isSwitchingDate) return@setOnClickListener
            paper.cancelGesture()
            paper.fingerInk = !paper.fingerInk
            updateToolbar()
        }
        undoButton.setOnClickListener {
            if (isSwitchingDate) return@setOnClickListener
            hidePopovers()
            paper.undo()
        }
        redoButton.setOnClickListener {
            if (isSwitchingDate) return@setOnClickListener
            hidePopovers()
            paper.redo()
        }
        moreButton.setOnClickListener { togglePopover(moreMenu) }

        val barContent = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            minimumHeight = dp(52)

            addView(penButton, chipParams(marginEndDp = 6))
            addView(brushButton, chipParams(marginEndDp = 6))
            addView(bankButton, chipParams(marginEndDp = 6))
            addView(eraserButton, chipParams(marginEndDp = 6))
            addView(selectButton, chipParams(marginEndDp = 6))
            addView(settingsChip, chipParams(marginEndDp = 8))
            addView(stickerButton, chipParams(marginEndDp = 6))
            addView(mediaButton, chipParams(marginEndDp = 6))
            addView(hanziButton, chipParams(marginEndDp = 6))
            addView(contourButton, chipParams(marginEndDp = 6))
            addView(songButton, chipParams(marginEndDp = 6))
            addView(washiButton, chipParams(marginEndDp = 10))
            addView(View(context), LayoutParams(0, 1, 1f))
            addView(fingerButton, chipParams(marginEndDp = 8))
            addView(undoButton, chipParams(marginEndDp = 6))
            addView(redoButton, chipParams(marginEndDp = 6))
            addView(moreButton, chipParams(marginEndDp = 0))
        }

        toolbarScroll = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(palette.wash)
            addView(barContent, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }

        toolbarRule = View(context).apply { setBackgroundColor(palette.rule) }

        val contentArea = FrameLayout(context).apply {
            addView(paper, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(popoverScrim, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(
                popover,
                FrameLayout.LayoutParams(dp(280), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(10), dp(8), dp(10), dp(10))
                },
            )
            addView(
                mediaPopover,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(10), dp(8), dp(10), dp(10))
                },
            )
            addView(
                washiPopover,
                FrameLayout.LayoutParams(dp(320), LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                    setMargins(dp(10), dp(8), dp(10), dp(10))
                },
            )
            addView(
                moreMenu,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    setMargins(dp(10), dp(8), dp(10), dp(10))
                },
            )
        }

        addView(toolbarScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(toolbarRule, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
        addView(contentArea, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        updateToolbar()
        updateHistoryButtons()
        preloadBrushTexturesAsync()
    }

    fun cancelGesture() {
        paper.cancelGesture()
    }

    fun refreshAppearance() {
        palette = DiarySettings.palette(context)
        toolbarMode = DiarySettings.toolbarMode(context)
        pluginsMask = DiarySettings.pluginsMask(context)
        toolbarScroll.setBackgroundColor(palette.wash)
        toolbarRule.setBackgroundColor(palette.rule)
        saveSelectionItem.setTextColor(palette.text)
        resetViewItem.setTextColor(palette.text)
        moreMenuDivider.setBackgroundColor(palette.rule)
        deleteDiaryItem.setTextColor(palette.danger)
        moreMenu.background = GradientDrawable().apply {
            setColor(palette.paper)
            setStroke(dp(1), palette.rule)
            cornerRadius = 10f * density
        }
        popover.applyPalette(palette)
        paper.invalidate() // the desk around a zoomed page uses palette.wash
        mediaPopover.applyPalette(palette)
        washiPopover.applyPalette(palette)
        val washiEnabled = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.WASHI_TAPE)
        if (washiEnabled) preloadWashiTexturesAsync()
        updateToolbar()
        updateHistoryButtons()
    }

    fun switchDate(targetDate: LocalDate, animate: Boolean = true, notifyHost: Boolean = true) {
        if (targetDate == currentDate) {
            paper.animate().cancel()
            isSwitchingDate = false
            paper.animate().translationX(0f).alpha(1f).setDuration(140L).start()
            return
        }
        hidePopovers()
        mediaPlayback.release()
        stickerDialog?.dismiss()
        hanziDialog?.dismiss()
        contourDialog?.dismiss()
        songDialog?.dismiss()
        brushBankDialog?.dismiss()
        exportDialog?.dismiss()
        clearDialog?.dismiss()
        paper.cancelGesture()

        val forward = targetDate.isAfter(currentDate)
        val applyNewDate = {
            paper.cancelGesture()
            val oldStore = itemsStore
            val retained = paper.currentMediaRefs()
            paper.flushPendingBackgroundCommitsOffSheet()
            pruneUnusedMediaAsync(oldStore, retained)
            syncFrozen = false
            currentDate = targetDate
            entry = InkEntry(context, targetDate, brushes)
            itemsStore = PaperItemsStore(context, targetDate)
            CloudflareSyncManager.setActiveOpenDate(targetDate)
            CloudflareSyncManager.scheduleDebouncedSync(context)
            paper.reloadForCurrentDate()
            if (notifyHost) DiaryActivity.notifyDateSelected(targetDate)
        }

        val travel = width.toFloat().coerceAtLeast(320f * density)
        if (!animate || isSwitchingDate) {
            paper.animate().cancel()
            isSwitchingDate = false
            paper.translationX = 0f
            paper.alpha = 1f
            applyNewDate()
            return
        }

        isSwitchingDate = true
        val exitX = if (forward) -travel else travel
        val enterX = -exitX
        paper.animate().cancel()
        paper.animate()
            .translationX(exitX)
            .alpha(0.25f)
            .setDuration(145L)
            .setInterpolator(AccelerateInterpolator(1.3f))
            .withEndAction {
                applyNewDate()
                paper.translationX = enterX
                paper.alpha = 0.25f
                paper.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(210L)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .withEndAction { isSwitchingDate = false }
                    .start()
            }
            .start()
    }

    fun confirmClearDay() {
        if (isSwitchingDate) return
        hidePopovers()
        if (clearDialog != null) return
        if (!paper.hasContent && paper.isReadable) {
            Toast.makeText(context, R.string.ink_empty, Toast.LENGTH_SHORT).show()
            return
        }
        clearDialog = AlertDialog.Builder(context)
            .setTitle(R.string.delete_diary)
            .setMessage(R.string.clear_day_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete_diary) { _, _ -> paper.clearDay() }
            .create().also { dialog ->
                dialog.setOnDismissListener { clearDialog = null }
                dialog.show()
            }
    }

    /** Set while sync writes this day; touches are dropped until the page reloads. */
    private var syncFrozen = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (syncFrozen) return true
        // Toolbar, popovers and page alike: any touch may start an edit, so sync stops replacing this day.
        paper.touchedSinceLoad = true
        return super.dispatchTouchEvent(event)
    }

    private fun settledForSync(): Boolean =
        isAttachedToWindow && !isSwitchingDate && paper.settledForSync() &&
            listOf(clearDialog, stickerDialog, hanziDialog, contourDialog, songDialog, brushBankDialog, exportDialog).all { it == null } &&
            !mediaPlayback.isActive &&
            DayState.of(currentDate).let { it.inFlightSaves.get() == 0 && it.protectedSnapshot().isEmpty() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachedSheets.add(this)
        CloudflareSyncManager.setActiveOpenDate(currentDate)
        paper.syncDiskItemUpdatesIfNeeded()
    }

    override fun onDetachedFromWindow() {
        syncFrozen = false
        attachedSheets.remove(this)
        if (attachedSheets.isEmpty()) {
            CloudflareSyncManager.setActiveOpenDate(null)
            CloudflareSyncManager.scheduleDebouncedSync(context)
        }
        paper.cancelGesture()
        paper.cancelPendingHanziPick()
        paper.animate().cancel()
        paper.translationX = 0f
        paper.alpha = 1f
        isSwitchingDate = false
        paper.flushPendingBackgroundCommitsOffSheet()
        pruneUnusedMediaAsync(itemsStore, paper.retainedMediaRefs())
        mediaPlayback.release()
        stickerDialog?.dismiss()
        stickerDialog = null
        hanziDialog?.dismiss()
        hanziDialog = null
        contourDialog?.dismiss()
        contourDialog = null
        songDialog?.dismiss()
        songDialog = null
        brushBankDialog?.dismiss()
        brushBankDialog = null
        exportDialog?.dismiss()
        exportDialog = null
        clearDialog?.dismiss()
        super.onDetachedFromWindow()
    }

    private fun pruneUnusedMediaAsync(store: PaperItemsStore, retained: Set<String>) {
        entryWriteExecutor.execute {
            try {
                store.pruneUnusedMediaFromDisk(retained)
            } catch (error: Exception) {
                Log.e("DiaryMedia", "Could not prune unused media", error)
            }
        }
    }

    private fun preloadBrushTexturesAsync() {
        val store = brushes.textureStore
        val washiStore = itemsStore
        val preloadWashi = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.WASHI_TAPE)
        ioExecutor.execute {
            for (spec in BrushBank.all) {
                spec.textureId?.let { id -> runCatching { store[id] } }
            }
            if (preloadWashi) {
                for (spec in washiStore.washiCatalog.tapes) {
                    runCatching { washiStore.loadWashiBitmap(spec.id) }
                }
            }
        }
    }

    private fun preloadWashiTexturesAsync() {
        val washiStore = itemsStore
        ioExecutor.execute {
            for (spec in washiStore.washiCatalog.tapes) {
                runCatching { washiStore.loadWashiBitmap(spec.id) }
            }
        }
    }

    private var hanziOpenSeq = 0L
    private var songOpenSeq = 0L

    // Last init, below every field of this class, so the first load sees a fully built sheet and page.
    init {
        paper.startLoad()
    }

    private fun openHanziPractice(item: PaperItem) {
        if (isSwitchingDate) return
        val listed = itemsStore.hanziCatalog.find(item.ref) ?: return
        hidePopovers()
        paper.cancelGesture()
        hanziDialog?.dismiss()
        val date = currentDate
        val seq = ++hanziOpenSeq
        val gen = DayState.of(date).clearGen.get()
        ioExecutor.execute {
            // The bank's medians pair with the filled outlines; words.json strokes stay the fallback.
            val chars = setOf(listed.char)
            val outlines = runCatching { HanziOutlines.load(context, chars)[listed.char] }.getOrNull()
            val medians = runCatching { HanziStrokeBank.load(context, chars)[listed.char] }.getOrNull()
            val parts = runCatching { HanziParts.load(context, chars)[listed.char] }.getOrNull()
            val paired = outlines != null && medians != null && outlines.size == medians.size
            mainHandler.post {
                // A later tap wins, whichever load finishes last.
                if (seq != hanziOpenSeq || !isAttachedToWindow || isSwitchingDate || currentDate != date) return@post
                if (DayState.of(date).clearGen.get() != gen || !paper.hasItem(item.id)) return@post
                hanziDialog?.dismiss()
                var shown: Dialog? = null
                shown = HanziPracticeDialog.show(
                    context = context,
                    word = if (paired) listed.copy(strokes = medians!!) else listed,
                    onCompleted = { score -> paper.markHanziCompleted(item.id, score) },
                    onDismiss = {
                        if (hanziDialog === shown) hanziDialog = null
                        updateToolbar()
                    },
                    outlines = if (paired) outlines else null,
                    parts = parts,
                    brushFamily = brushes.calligraphyFamily,
                    brushColor = brushes.brushColor,
                )
                hanziDialog = shown
                updateToolbar()
            }
        }
    }

    private fun openSongPractice(existingItem: PaperItem?) {
        if (isSwitchingDate) return
        hidePopovers()
        paper.cancelGesture()
        if (existingItem == null) {
            if (!ensureCanQueueInsert()) return
            showSongDialog(null, currentDate, itemsStore, UUID.randomUUID().toString(), null)
            return
        }
        val date = currentDate
        val store = itemsStore
        val seq = ++songOpenSeq
        val gen = DayState.of(date).clearGen.get()
        // A save still in flight holds a newer document than the file on disk; it is dropped when that
        // save finishes (the card then points at the new file), fails, or is cancelled.
        (contourRegistry.pendingDoc(date to existingItem.id) as? PendingSong)?.let {
            showSongDialog(it.doc.copy(), date, store, existingItem.id, existingItem.ref)
            return
        }
        ioExecutor.execute {
            val doc = store.readSong(existingItem)
            mainHandler.post {
                // A later tap wins; a cleared day or a deleted card opens nothing.
                if (seq != songOpenSeq || !isAttachedToWindow || isSwitchingDate || currentDate != date) return@post
                if (DayState.of(date).clearGen.get() != gen || !paper.hasItem(existingItem.id)) return@post
                if (doc == null) {
                    // Never open a blank song over an existing one: saving it would drop the practice.
                    Toast.makeText(context, R.string.ink_load_failed, Toast.LENGTH_LONG).show()
                    return@post
                }
                showSongDialog(doc, date, store, existingItem.id, existingItem.ref)
            }
        }
    }

    /** [baseRef] is the card's file when opened; null for a new song. */
    private fun showSongDialog(
        initial: SongDocument?,
        targetDate: LocalDate,
        targetStore: PaperItemsStore,
        itemId: String,
        baseRef: String?,
    ) {
        songDialog?.dismiss()
        var exists = baseRef != null
        var shown: Dialog? = null
        shown = SongPracticeDialog.show(
            context = context,
            initial = initial,
            brushFamily = brushes.calligraphyFamily,
            brushColor = brushes.brushColor,
            onSave = { doc ->
                saveSongAsync(targetDate, targetStore, itemId, exists, doc)
                exists = true
            },
            onDismiss = {
                // A replaced dialog's dismiss arrives late; keep the newer one.
                if (songDialog === shown) songDialog = null
                updateToolbar()
            },
        )
        songDialog = shown
        updateToolbar()
    }

    private fun saveSongAsync(
        targetDate: LocalDate,
        targetStore: PaperItemsStore,
        itemId: String,
        exists: Boolean,
        document: SongDocument,
    ) {
        val (centerX, centerY) = paper.viewportCenter()
        val maxWidth = paper.maxNewItemWidth()
        val onSheet = paper.sheetClamp()
        enqueueBackgroundItemSave(
            targetDate = targetDate,
            targetStore = targetStore,
            startGen = DayState.of(targetDate).clearGen.get(),
            existingItemId = itemId.takeIf { exists },
            failureLogTag = "DiarySong",
            failureLogMessage = "Could not save song practice",
            failureToastRes = R.string.song_save_failed,
            songDocument = document.takeIf { exists },
        ) { registerCreated ->
            // For an existing card only ref, label, count, and score are merged into it.
            val item = onSheet(targetStore.createSong(document, itemId, centerX, centerY, maxWidth, density))
            registerCreated(item)
            item to null
        }
    }

    private fun openContourEditor(existingItem: PaperItem?) {
        if (isSwitchingDate) return
        hidePopovers()
        paper.cancelGesture()
        if (existingItem == null && !ensureCanQueueInsert()) return
        contourDialog?.dismiss()
        val initialDoc = if (existingItem == null) {
            ContourDocument()
        } else {
            (contourRegistry.pendingDoc(currentDate to existingItem.id) as? PendingContour)?.document
                ?: itemsStore.readContour(existingItem)
                ?: run {
                    // Never open a blank editor over an existing contour: saving it would overwrite the original.
                    Toast.makeText(context, R.string.ink_load_failed, Toast.LENGTH_LONG).show()
                    return
                }
        }
        contourDialog = ContourEditorDialog.show(
            context = context,
            palette = palette,
            initialDocument = initialDoc,
            onConfirm = { doc -> saveContourAsync(existingItem, doc) },
            onDismiss = {
                contourDialog = null
                updateToolbar()
            },
        )
        updateToolbar()
    }

    private fun saveContourAsync(
        existingItem: PaperItem?,
        document: ContourDocument,
        precomputedHeightmap: ContourHeightmap? = null,
        precomputedVoxels: VoxelHeightmap? = null,
    ) {
        val targetDate = currentDate
        val targetStore = itemsStore
        val startGen = DayState.of(targetDate).clearGen.get()
        val (centerX, centerY) = paper.viewportCenter()
        val maxWidth = paper.maxNewItemWidth()
        val onSheet = paper.sheetClamp()
        val existingId = existingItem?.id
        enqueueBackgroundItemSave(
            targetDate = targetDate,
            targetStore = targetStore,
            startGen = startGen,
            existingItemId = existingId,
            failureLogTag = "DiaryContour",
            failureLogMessage = "Could not save contour terrain",
            failureToastRes = R.string.contour_save_failed,
            contourDocument = document,
            contourHeightmap = precomputedHeightmap,
            contourVoxels = precomputedVoxels,
        ) { registerCreated ->
            val item = if (existingItem != null) {
                targetStore.updateContour(existingItem, document)
            } else {
                onSheet(targetStore.createContour(document, centerX, centerY, maxWidth, density))
            }
            registerCreated(item)
            val hm = precomputedHeightmap ?: ContourTerrainEngine.buildHeightmap(document.strokes)
            val vox = precomputedVoxels ?: if (document.style == ContourRenderStyle.BLOCK) {
                ContourTerrainEngine.quantizeForBlocks(hm)
            } else {
                null
            }
            val rendered = Contour3DRenderer.render(
                document = document,
                widthPx = 800,
                heightPx = 600,
                heightmap = hm,
                voxels = vox,
            )
            targetStore.cacheBitmap(item, rendered)
            item to PreloadedContour(document, hm, vox)
        }
    }

    /** Drops the preview of a contour item on every sheet showing [date] (and this one, even if detached). */
    private fun clearContourPreviewEverywhere(date: LocalDate, itemId: String) {
        paper.clearFinalizingContourPreview(itemId)
        for (sheet in attachedSheets) {
            if (sheet.currentDate == date) sheet.paper.clearFinalizingContourPreview(itemId)
        }
    }

    private fun discardObsoleteCommit(
        targetStore: PaperItemsStore,
        startGen: Int,
        existingItemId: String?,
        item: PaperItem,
        tokenKey: Pair<LocalDate, String>?,
        saveToken: Long?,
    ) {
        val tokenActive = finishContourToken(tokenKey, saveToken)
        if (existingItemId != null && tokenActive && DayState.of(targetStore.date).clearGen.get() != startGen) {
            clearContourPreviewEverywhere(targetStore.date, existingItemId)
        }
        ioExecutor.execute {
            deleteMediaFileIfBacked(targetStore, item)
            targetStore.clearPendingImport(item.ref)
        }
    }

    private fun enqueueBackgroundItemSave(
        targetDate: LocalDate,
        targetStore: PaperItemsStore,
        startGen: Int,
        existingItemId: String?,
        failureLogTag: String,
        failureLogMessage: String,
        failureToastRes: Int,
        contourDocument: ContourDocument? = null,
        contourHeightmap: ContourHeightmap? = null,
        contourVoxels: VoxelHeightmap? = null,
        songDocument: SongDocument? = null,
        work: (registerCreated: (PaperItem) -> Unit) -> Pair<PaperItem, PreloadedContour?>,
    ) {
        val tokenKey = existingItemId?.let { targetDate to it }
        val saveToken = tokenKey?.let { key ->
            val token = nextContourToken.getAndIncrement()
            contourRegistry.begin(
                key,
                token,
                contourDocument?.let { PendingContour(token, it, contourHeightmap, contourVoxels) }
                    ?: songDocument?.let(::PendingSong),
            )
            token
        }
        val state = DayState.of(targetDate)
        state.inFlightSaves.incrementAndGet()
        ioExecutor.execute {
            var createdItem: PaperItem? = null
            try {
                val (item, preloaded) = work { createdItem = it }
                createdItem = item
                if (!BackgroundItemSaveLogic.isSaveStillValid(
                        startClearGen = startGen,
                        currentClearGen = state.clearGen.get(),
                        expectedToken = saveToken,
                        activeToken = if (contourRegistry.isActive(tokenKey, saveToken)) saveToken else null,
                    )
                ) {
                    deleteMediaFileIfBacked(targetStore, item)
                    targetStore.clearPendingImport(item.ref)
                    mainHandler.post {
                        finishContourToken(tokenKey, saveToken)
                        if (existingItemId != null && state.clearGen.get() != startGen) {
                            clearContourPreviewEverywhere(targetDate, existingItemId)
                        }
                    }
                    return@execute
                }
                mainHandler.post {
                    val liveSheet = attachedSheets.firstOrNull {
                        it.isAttachedToWindow && it.currentDate == targetDate
                    }
                    val route = DayRouting.routeCommit(
                        genValid = state.clearGen.get() == startGen,
                        tokenValid = contourRegistry.isActive(tokenKey, saveToken),
                        sheetShowsDate = liveSheet != null,
                        sheetLoading = liveSheet?.paper?.loading == true,
                        sheetReadable = liveSheet?.paper?.isReadable == true,
                    )
                    when (route) {
                        CommitRoute.DISCARD -> {
                            // A newer token owns the preview; only drop ours when the whole day was cleared.
                            discardObsoleteCommit(
                                targetStore = targetStore,
                                startGen = startGen,
                                existingItemId = existingItemId,
                                item = item,
                                tokenKey = tokenKey,
                                saveToken = saveToken,
                            )
                        }
                        CommitRoute.APPLY, CommitRoute.QUEUE_UNTIL_LOADED -> {
                            liveSheet!!.paper.enqueueOrApplyBackgroundCommit(
                                targetStore = targetStore,
                                startGen = startGen,
                                existingItemId = existingItemId,
                                item = item,
                                preloaded = preloaded,
                                tokenKey = tokenKey,
                                saveToken = saveToken,
                            )
                        }
                        CommitRoute.ERROR_UNREADABLE -> {
                            finishContourToken(tokenKey, saveToken)
                            if (existingItemId != null) clearContourPreviewEverywhere(targetDate, existingItemId)
                            Toast.makeText(context, failureToastRes, Toast.LENGTH_LONG).show()
                            // Keep the file on disk (prune skips an unreadable day) but drop the
                            // in-memory protection so it doesn't leak for the life of the process.
                            targetStore.clearPendingImport(item.ref)
                        }
                        CommitRoute.DISK -> {
                            enqueueDiskItemWrite(
                                targetDate = targetDate,
                                targetStore = targetStore,
                                startGen = startGen,
                                existingItemId = existingItemId,
                                item = item,
                                tokenKey = tokenKey,
                                saveToken = saveToken,
                                failureLogTag = failureLogTag,
                                failureLogMessage = failureLogMessage,
                                failureToastRes = failureToastRes,
                            )
                        }
                    }
                }
            } catch (error: Exception) {
                createdItem?.let {
                    val stillValid = BackgroundItemSaveLogic.isSaveStillValid(
                        startClearGen = startGen,
                        currentClearGen = state.clearGen.get(),
                        expectedToken = saveToken,
                        activeToken = if (contourRegistry.isActive(tokenKey, saveToken)) saveToken else null,
                    )
                    if (!stillValid) {
                        deleteMediaFileIfBacked(targetStore, it)
                    }
                    targetStore.clearPendingImport(it.ref)
                }
                Log.e(failureLogTag, failureLogMessage, error)
                mainHandler.post {
                    val tokenActive = if (tokenKey != null && saveToken != null) {
                        finishContourToken(tokenKey, saveToken).also { removed ->
                            if (removed) existingItemId?.let { clearContourPreviewEverywhere(targetDate, it) }
                        }
                    } else {
                        true
                    }
                    if (tokenActive && BackgroundItemSaveLogic.isSaveStillValid(startGen, state.clearGen.get())) {
                        Toast.makeText(context, failureToastRes, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                // Posted after the commit's own post, so the sheet holds the commit before the count drops.
                mainHandler.post { state.inFlightSaves.decrementAndGet() }
            }
        }
    }

    /**
     * Merges a finished background item into a date's .items on the single disk queue, under the date lock.
     * Used only when no loaded sheet shows that date; the disk revision bump makes any sheet that loads
     * (or already loaded) that date reload.
     */
    private fun enqueueDiskItemWrite(
        targetDate: LocalDate,
        targetStore: PaperItemsStore,
        startGen: Int,
        existingItemId: String?,
        item: PaperItem,
        tokenKey: Pair<LocalDate, String>?,
        saveToken: Long?,
        failureLogTag: String,
        failureLogMessage: String,
        failureToastRes: Int,
    ) {
        val state = DayState.of(targetDate)
        entryWriteExecutor.execute {
            var saveFailed = false
            try {
                val outcome = DayRouting.mergeItemToDiskUnderLock(
                    state = state,
                    startGen = startGen,
                    isTokenStillActive = {
                        contourRegistry.isActive(tokenKey, saveToken)
                    },
                    existingItemId = existingItemId,
                    newItem = item,
                    readItems = { targetStore.read() },
                    writeItems = { targetStore.write(it) },
                )
                when (outcome) {
                    DiskMergeOutcome.MERGED -> {
                        CloudflareSyncManager.markDayDirty(context, targetDate, deleted = false)
                        mainHandler.post {
                            notifyAttachedSheetsDiskChanged(targetDate)
                            DiaryActivity.notifyDayWritten()
                        }
                    }
                    DiskMergeOutcome.DISCARDED -> deleteMediaFileIfBacked(targetStore, item)
                }
            } catch (error: Exception) {
                saveFailed = true
                Log.e(failureLogTag, failureLogMessage, error)
            } finally {
                targetStore.clearPendingImport(item.ref)
                mainHandler.post {
                    val tokenActive = if (tokenKey != null && saveToken != null) {
                        finishContourToken(tokenKey, saveToken).also { active ->
                            if (active && existingItemId != null) {
                                clearContourPreviewEverywhere(targetDate, existingItemId)
                            }
                        }
                    } else {
                        true
                    }
                    if (saveFailed && tokenActive && state.clearGen.get() == startGen) {
                        Toast.makeText(context, failureToastRes, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun openExportSelectionDialog(copyMode: Boolean = false) {
        // Posted from the copy handle; the sheet may have closed since.
        val activity = context as? Activity
        if (isSwitchingDate || !isAttachedToWindow || activity?.isFinishing == true || activity?.isDestroyed == true) return
        hidePopovers()
        paper.cancelGesture()
        if (exportDialog?.isShowing == true) return
        val wholeDiary = !copyMode && !paper.hasSelection
        val snapshot = (if (wholeDiary) paper.diaryExportSnapshot() else paper.selectionExportSnapshot()) ?: return
        exportDialog = SelectionExporter.showDialog(
            context = context,
            date = currentDate,
            palette = palette,
            titleRes = when {
                copyMode -> R.string.copy_selection
                wholeDiary -> R.string.export_diary
                else -> R.string.export_selection
            },
            onConfirm = { request ->
                exportSelectionAsync(snapshot, request, copyMode)
            },
            onDismiss = { exportDialog = null },
            copyMode = copyMode,
            requestPreview = if (wholeDiary) paper.viewportExportSnapshot()?.let { view -> { bg, show -> renderPreviewAsync(view, bg, show) } } else null,
        )
    }

    private fun renderPreviewAsync(snapshot: SelectionExportSnapshot, background: ExportBackground, show: (Bitmap) -> Unit) {
        val targetStore = itemsStore
        ioExecutor.execute {
            try {
                val bitmap = SelectionExporter.renderSelection(
                    snapshot = snapshot,
                    request = ExportRequest("", ExportFormat.PNG, background),
                    itemsStore = targetStore,
                    density = density,
                    paperPalette = DiaryPalette.LIGHT,
                    textureStore = brushes.textureStore,
                    maxDim = 720,
                )
                mainHandler.post { show(bitmap) }
            } catch (error: Exception) {
                Log.e("DiaryExport", "Could not render export preview", error)
            }
        }
    }

    /** Gallery export, or with [copyMode] a PNG on the clipboard (no storage permission needed). */
    private fun exportSelectionAsync(snapshot: SelectionExportSnapshot, request: ExportRequest, copyMode: Boolean = false) {
        val targetStore = itemsStore
        val runExport = {
            // Keep the exported items' files safe from a prune until the export has read them.
            val protectedRefs = snapshot.items.map { it.ref }
            protectedRefs.forEach { targetStore.state.protect(it) }
            val releaseRefs = { protectedRefs.forEach { targetStore.state.release(it) } }
            try {
                ioExecutor.execute {
                    try {
                        val message = if (copyMode) {
                            SelectionExporter.copyToClipboard(
                                context, snapshot, request, targetStore, density, DiaryPalette.LIGHT, brushes.textureStore,
                            )
                            // Android 13+ shows its own clipboard confirmation.
                            if (Build.VERSION.SDK_INT < 33) context.getString(R.string.export_copied) else null
                        } else {
                            val savedName = SelectionExporter.exportToGallery(
                                context, snapshot, request, targetStore, density, DiaryPalette.LIGHT, brushes.textureStore,
                            )
                            context.getString(R.string.export_saved, savedName)
                        }
                        if (message != null) {
                            mainHandler.post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
                        }
                    } catch (error: Exception) {
                        Log.e("DiaryExport", "Could not export selection", error)
                        mainHandler.post {
                            Toast.makeText(
                                context,
                                if (copyMode) R.string.export_copy_failed else R.string.export_failed,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    } finally {
                        releaseRefs()
                    }
                }
            } catch (error: Exception) {
                releaseRefs()
                throw error
            }
        }
        if (!copyMode && Build.VERSION.SDK_INT < 29) {
            val activity = context as? DiaryActivity
            if (activity != null) {
                activity.requestLegacyStoragePermission { granted ->
                    if (granted) {
                        runExport()
                    } else {
                        Toast.makeText(context, R.string.export_permission_denied, Toast.LENGTH_LONG).show()
                    }
                }
                return
            }
        }
        runExport()
    }

    private fun ensureReadableForInsert(): Boolean {
        if (paper.isReadable) return true
        val messageRes = if (paper.loading) R.string.day_still_loading else R.string.ink_load_failed
        Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
        return false
    }

    private fun ensureCanQueueInsert(): Boolean {
        if (DayRouting.canQueueOrInsert(paper.loading, paper.isReadable)) return true
        Toast.makeText(context, R.string.ink_load_failed, Toast.LENGTH_SHORT).show()
        return false
    }

    private fun openStickerDialog() {
        if (isSwitchingDate) return
        hidePopovers()
        paper.cancelGesture()
        if (!ensureReadableForInsert()) return
        if (stickerDialog?.isShowing == true) return
        val picker = StickerPickerPopover(context, itemsStore) { spec ->
            stickerDialog?.dismiss()
            paper.addSticker(spec)
        }
        stickerDialog = Dialog(context).apply {
            setContentView(picker, ViewGroup.LayoutParams(dp(330), ViewGroup.LayoutParams.WRAP_CONTENT))
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            setCanceledOnTouchOutside(true)
            setOnDismissListener {
                picker.hideKeyboard()
                stickerDialog = null
                updateToolbar()
            }
            show()
        }
        updateToolbar()
    }

    private fun openBrushBankDialog() {
        paper.cancelGesture()
        if (brushBankDialog?.isShowing == true) return
        val picker = BrushBankPopover(
            context = context,
            brushes = brushes,
            onSelect = {
                updateToolbar()
                if (popover.visibility == VISIBLE) {
                    popover.refresh()
                }
            },
            onClose = { brushBankDialog?.dismiss() },
        )
        brushBankDialog = Dialog(context).apply {
            setContentView(picker, ViewGroup.LayoutParams(picker.preferredDialogWidthPx(), ViewGroup.LayoutParams.WRAP_CONTENT))
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            setCanceledOnTouchOutside(true)
            setOnDismissListener {
                brushBankDialog = null
                updateToolbar()
            }
            show()
        }
    }

    private fun pickMedia(kind: PaperItemKind) {
        if (!ensureCanQueueInsert()) return
        val activity = context as? DiaryActivity ?: return
        val mime = when (kind) {
            PaperItemKind.PHOTO -> "image/*"
            PaperItemKind.VIDEO -> "video/*"
            PaperItemKind.AUDIO -> "audio/*"
            PaperItemKind.STICKER, PaperItemKind.HANZI, PaperItemKind.CONTOUR, PaperItemKind.WASHI_TAPE, PaperItemKind.SONG, PaperItemKind.TEXT -> return
        }
        activity.launchMediaPicker(mime) { uri ->
            if (uri != null) importMediaAsync(uri, kind)
        }
    }

    private fun importMediaAsync(uri: Uri, kind: PaperItemKind) {
        val targetDate = currentDate
        val targetStore = itemsStore
        val startGen = DayState.of(targetDate).clearGen.get()
        val (centerX, centerY) = paper.viewportCenter()
        val maxWidth = paper.maxNewItemWidth()
        val onSheet = paper.sheetClamp()
        enqueueBackgroundItemSave(
            targetDate = targetDate,
            targetStore = targetStore,
            startGen = startGen,
            existingItemId = null,
            failureLogTag = "DiaryMedia",
            failureLogMessage = "Could not import media",
            failureToastRes = R.string.media_import_failed,
        ) { registerCreated ->
            val item = onSheet(targetStore.importMedia(uri, kind, centerX, centerY, maxWidth, density))
            registerCreated(item)
            targetStore.loadBitmap(item)
            item to null
        }
    }

    private fun playVideo(item: PaperItem) =
        mediaPlayback.playVideo(item.label, itemsStore.mediaFile(item))

    private fun toggleAudio(item: PaperItem) =
        mediaPlayback.toggleAudio(item.id, itemsStore.mediaFile(item))

    private fun stopAudio() = mediaPlayback.stopAudio()

    private fun selectTool(tool: DiaryTool) {
        if (isSwitchingDate) return
        paper.cancelGesture()
        if (paper.activeTool == tool) {
            if (tool != DiaryTool.SELECT) togglePopover(popover) else hidePopovers()
            return
        }
        paper.activeTool = tool
        if (tool != DiaryTool.SELECT && tool != DiaryTool.WASHI_TAPE) paper.clearSelection()
        if (popover.visibility == VISIBLE) {
            if (tool == DiaryTool.SELECT || tool == DiaryTool.WASHI_TAPE) hidePopovers() else popover.bind(tool)
        } else {
            hidePopovers()
        }
        updateToolbar()
    }

    private fun togglePopover(target: View) {
        if (isSwitchingDate) return
        if (target.visibility == VISIBLE) {
            hidePopovers()
            return
        }
        paper.cancelGesture()
        popover.visibility = GONE
        mediaPopover.visibility = GONE
        washiPopover.visibility = GONE
        moreMenu.visibility = GONE

        if (target === popover) {
            if (paper.activeTool == DiaryTool.SELECT || paper.activeTool == DiaryTool.WASHI_TAPE) {
                paper.activeTool = DiaryTool.PEN
                paper.clearSelection()
            }
            popover.bind(paper.activeTool)
        } else if (target === moreMenu) {
            val showExport = paper.hasSelection || paper.hasContent
            saveSelectionItem.setText(if (paper.hasSelection) R.string.export_selection else R.string.export_diary)
            val showReset = paper.isPageTransformed()
            saveSelectionItem.visibility = if (showExport) VISIBLE else GONE
            resetViewItem.visibility = if (showReset) VISIBLE else GONE
            moreMenuDivider.visibility = if (showExport || showReset) VISIBLE else GONE
        }
        // Leave the scrim off so a pull can start directly on the page while the popover is open; ACTION_DOWN hides it.
        popoverScrim.visibility = if (target === washiPopover) GONE else VISIBLE
        target.visibility = VISIBLE
        updateToolbar()
    }

    private fun hidePopovers() {
        val anyOpen = popover.visibility == VISIBLE ||
            mediaPopover.visibility == VISIBLE ||
            washiPopover.visibility == VISIBLE ||
            moreMenu.visibility == VISIBLE
        if (!anyOpen) return
        popover.visibility = GONE
        mediaPopover.visibility = GONE
        washiPopover.visibility = GONE
        moreMenu.visibility = GONE
        popoverScrim.visibility = GONE
        updateToolbar()
    }

    private fun updateToolbar() {
        val washiEnabled = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.WASHI_TAPE)
        if (!washiEnabled && paper.activeTool == DiaryTool.WASHI_TAPE) {
            paper.activeTool = DiaryTool.PEN
            if (washiPopover.visibility == VISIBLE) {
                washiPopover.visibility = GONE
                if (popover.visibility != VISIBLE && mediaPopover.visibility != VISIBLE && moreMenu.visibility != VISIBLE) {
                    popoverScrim.visibility = GONE
                }
            }
        }
        val active = paper.activeTool
        penButton.update(selected = active == DiaryTool.PEN, indicatorColor = brushes.penColor, palette = palette, toolbarMode = toolbarMode)
        brushButton.update(selected = active == DiaryTool.BRUSH, indicatorColor = brushes.brushColor, palette = palette, toolbarMode = toolbarMode)
        bankButton.setBrushDisplay(brushes.bankBrush.nameRes, brushes.bankBrush.icon)
        bankButton.update(selected = active == DiaryTool.BANK, indicatorColor = brushes.bankColor, palette = palette, toolbarMode = toolbarMode)
        eraserButton.update(selected = active == DiaryTool.ERASER, indicatorColor = palette.muted, palette = palette, toolbarMode = toolbarMode)
        selectButton.update(active = active == DiaryTool.SELECT, enabled = true, palette = palette, toolbarMode = toolbarMode)
        settingsChip.visibility = if (active == DiaryTool.SELECT || active == DiaryTool.WASHI_TAPE) GONE else VISIBLE
        if (active != DiaryTool.SELECT && active != DiaryTool.WASHI_TAPE) {
            settingsChip.update(
                tool = active,
                color = if (active == DiaryTool.ERASER) palette.muted else brushes.colorFor(active),
                sizeText = ToolboxPopover.formatSize(brushes.sizeDpFor(active)),
                expanded = popover.visibility == VISIBLE,
                palette = palette,
                toolbarMode = toolbarMode,
                bankIcon = brushes.bankBrush.icon,
            )
        }
        stickerButton.update(active = stickerDialog?.isShowing == true, enabled = true, palette = palette, toolbarMode = toolbarMode)
        mediaButton.update(active = mediaPopover.visibility == VISIBLE, enabled = true, palette = palette, toolbarMode = toolbarMode)
        val hanziEnabled = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.HANZI)
        hanziButton.visibility = if (hanziEnabled) VISIBLE else GONE
        if (hanziEnabled) {
            hanziButton.update(active = hanziDialog?.isShowing == true, enabled = true, palette = palette, toolbarMode = toolbarMode)
        }
        val songEnabled = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.SONG)
        songButton.visibility = if (songEnabled) VISIBLE else GONE
        if (songEnabled) {
            songButton.update(active = songDialog?.isShowing == true, enabled = true, palette = palette, toolbarMode = toolbarMode)
        }
        val contourEnabled = DiarySettings.isPluginEnabled(pluginsMask, DiaryPlugin.CONTOUR_3D)
        contourButton.visibility = if (contourEnabled) VISIBLE else GONE
        if (contourEnabled) {
            contourButton.update(active = contourDialog?.isShowing == true, enabled = true, palette = palette, toolbarMode = toolbarMode)
        }
        washiButton.visibility = if (washiEnabled) VISIBLE else GONE
        if (washiEnabled) {
            washiButton.update(
                active = active == DiaryTool.WASHI_TAPE || washiPopover.visibility == VISIBLE,
                enabled = true,
                palette = palette,
                toolbarMode = toolbarMode,
            )
        }
        fingerButton.update(active = paper.fingerInk, enabled = true, palette = palette, toolbarMode = toolbarMode)
        moreButton.update(active = moreMenu.visibility == VISIBLE, enabled = true, palette = palette, toolbarMode = toolbarMode)
    }

    private fun updateHistoryButtons() {
        undoButton.update(active = false, enabled = paper.canUndo, palette = palette, toolbarMode = toolbarMode)
        redoButton.update(active = false, enabled = paper.canRedo, palette = palette, toolbarMode = toolbarMode)
    }

    private fun chipParams(marginEndDp: Int) = LayoutParams(LayoutParams.WRAP_CONTENT, dp(38)).apply {
        marginEnd = dp(marginEndDp)
    }

    private fun dp(value: Int) = (value * density).roundToInt()

    private data class HistorySnapshot(val strokes: List<Stroke>, val items: List<PaperItem>)

    private data class Drawing(val pointerId: Int, val strokeId: InProgressStrokeId)
    private data class WashiPulling(
        val pointerId: Int,
        val itemId: String,
        val spec: WashiTapeSpec,
        val edgeStyle: WashiEdgeStyle,
        val thicknessPx: Float,
        val seed: Long,
        val startX: Float,
        val startY: Float,
        var endX: Float,
        var endY: Float,
        var dragged: Boolean = false,
    )
    /** [songId] set: the finger scrolls that 4-row song card's lyrics, not the page. */
    private data class Scrolling(
        val pointerId: Int,
        val downX: Float,
        val downY: Float,
        val startOffset: Float,
        val songId: String? = null,
        val songStart: Float = 0f,
    )
    private data class PageGesture(
        val pointer1Id: Int,
        val pointer2Id: Int,
        val anchorX: Float,
        val anchorY: Float,
        val startAngleRad: Double,
        val startDist: Float,
        val startScale: Float,
        val startRotation: Float,
    )
    private data class Erasing(
        val pointerId: Int,
        var lastX: Float,
        var lastY: Float,
        val preEraseStrokes: List<Stroke>,
        var erasedAny: Boolean = false,
    )
    private enum class DragMode { MOVE, RESIZE }
    private enum class TopHandleAction { CLOSE, DELETE, COPY, CONFIRM_OK, CONFIRM_NOT_OK }
    private enum class HistoryAction { UNDO, REDO }
    private data class ItemDrag(
        val pointerId: Int,
        val itemId: String,
        val mode: DragMode,
        val downX: Float,
        val downY: Float,
        val startItem: PaperItem,
        val preItems: List<PaperItem>,
        // Taken at drag start: the dragged item feeds pageWidth(), so reading it live lets the item grow the sheet.
        val sheetW: Float,
        var moved: Boolean = false,
    )
    private data class PreloadedContour(
        val document: ContourDocument,
        val heightmap: ContourHeightmap,
        val voxels: VoxelHeightmap?,
    )
    /** Newest unsaved document of a card whose background save is in flight. */
    private sealed interface PendingDoc

    private class PendingSong(val doc: SongDocument) : PendingDoc

    private data class PendingContour(
        val token: Long,
        val document: ContourDocument,
        val heightmap: ContourHeightmap?,
        val voxels: VoxelHeightmap?,
    ) : PendingDoc
    private data class PendingBackgroundCommit(
        val targetStore: PaperItemsStore,
        val startGen: Int,
        val existingItemId: String?,
        val item: PaperItem,
        val preloaded: PreloadedContour?,
        val tokenKey: Pair<LocalDate, String>?,
        val saveToken: Long?,
    )
    private data class FinishingStroke(val entry: InkEntry, val clearGen: Int)
    private data class ContourOrbit(
        val pointerId: Int,
        val itemId: String,
        val startItem: PaperItem,
        val downRawX: Float,
        val downRawY: Float,
        val startYaw: Float,
        val startPitch: Float,
        var currentYaw: Float,
        var currentPitch: Float,
        val document: ContourDocument,
        val heightmap: ContourHeightmap,
        val voxels: VoxelHeightmap?,
        val previewBitmap: Bitmap,
        val previewCanvas: Canvas,
        var dirty: Boolean = false,
        var framePending: Boolean = false,
    )
    private data class MediaTap(val pointerId: Int, val item: PaperItem, val downX: Float, val downY: Float)
    private data class Lassoing(val pointerId: Int, val points: MutableList<Pair<Float, Float>>)
    private data class AreaDrag(
        val pointerId: Int,
        val mode: DragMode,
        val downX: Float,
        val downY: Float,
        val startBounds: RectF,
        val preStrokes: List<Stroke>,
        val preItems: List<PaperItem>,
        var moved: Boolean = false,
    )
    private data class TwoFingerTransform(
        val pointer1Id: Int,
        val pointer2Id: Int,
        val startMidX: Float,
        val startMidY: Float,
        val startAngleRad: Double,
        val startDist: Float,
        val pivotX: Float,
        val pivotY: Float,
        val allowScale: Boolean,
        val allowRotate: Boolean,
        val preStrokes: List<Stroke>,
        val preItems: List<PaperItem>,
        var moved: Boolean = false,
    )
    private data class SelectionTransform(
        val pivotX: Float,
        val pivotY: Float,
        val translateX: Float,
        val translateY: Float,
        val scale: Float,
        val rotationDeg: Float,
    ) {
        fun fillMatrix(out: Matrix) {
            out.reset()
            out.postTranslate(-pivotX, -pivotY)
            out.postScale(scale, scale)
            out.postRotate(rotationDeg)
            out.postTranslate(pivotX + translateX, pivotY + translateY)
        }
    }

    private inner class Paper : FrameLayout(context) {
        private val palmGuard = PalmGuard(density)
        /** Pointers rejected as a resting palm; they must not count toward two-finger gestures. */
        private val palmPointers = HashSet<Int>()
        var fingerInk = false
        var activeTool = DiaryTool.PEN
            set(value) {
                field = value
                if (value != DiaryTool.SELECT) cancelMousePolygon()
            }

        /** Corners of a lasso a mouse is clicking out, in paper coordinates; null when none. */
        private var mousePolygon: MutableList<Pair<Float, Float>>? = null
        private var mouseHover: Pair<Float, Float>? = null
        private var lastMouseClickMs = 0L

        private fun cancelMousePolygon() {
            if (mousePolygon == null) return
            mousePolygon = null
            mouseHover = null
            invalidate()
        }

        /** True when the click was taken by the mouse lasso. */
        private fun handleMouseSelectDown(pointer: Int, paperX: Float, paperY: Float, wasFlinging: Boolean): Boolean {
            val now = android.os.SystemClock.uptimeMillis()
            val since = now - lastMouseClickMs
            lastMouseClickMs = now
            val polygon = mousePolygon
            if (polygon == null) {
                // Handles and items keep working with a mouse: drag to move, corner to resize.
                if (!wasFlinging && handleSelectDown(pointer, paperX, paperY)) return true
                if (hasSelection) clearSelection()
                mousePolygon = mutableListOf(paperX to paperY)
                mouseHover = paperX to paperY
            } else if (LassoGeometry.closesMousePolygon(polygon, paperX, paperY, 10f * density / pageScale, since)) {
                mousePolygon = null
                mouseHover = null
                finishLassoSelection(polygon)
            } else {
                polygon.add(paperX to paperY)
            }
            invalidate()
            return true
        }
        private val ink = InProgressStrokesView(context).apply {
            textureBitmapStore = brushes.textureStore
        }
        private val renderer = CanvasStrokeRenderer.create(brushes.textureStore)
        private val identity = Matrix()
        private val liveMatrix = Matrix()
        private val viewToPaper = Matrix()
        private var strokes = emptyList<Stroke>()
        private var items = emptyList<PaperItem>()
        private var persistedStrokes = emptyList<Stroke>()
        private var persistedItems = emptyList<PaperItem>()
        private var loadedDiskItemRevision = 0L

        /** Any touch on the sheet or save since the last load; sync then leaves this day alone. */
        var touchedSinceLoad = false

        /** Nothing in memory or in flight that is not on disk yet, so sync may replace the day and reload. */
        fun settledForSync(): Boolean =
            readable && !loading && !touchedSinceLoad && drawing == null && erasing == null && washiPulling == null &&
                finishing.isEmpty() && pendingBackgroundCommits.isEmpty() && !hanziPickInFlight
        private var selectedItemIds: Set<String> = emptySet()
        private var selectedStrokeIndices: Set<Int> = emptySet()
        private var selectionBounds: RectF? = null
        private var liveTransform: SelectionTransform? = null
        private var confirmingDelete = false
        private var pendingHistoryAction: HistoryAction? = null
        private val undoStack = ArrayDeque<HistorySnapshot>()
        private val redoStack = ArrayDeque<HistorySnapshot>()
        private val finishing = mutableMapOf<InProgressStrokeId, FinishingStroke>()
        var loadSeq = 0L
            private set
        private var hanziPickSeq = 0L
        private var hanziPickInFlight = false
        var loading = false
            private set
        val hasContent: Boolean
            get() = strokes.isNotEmpty() ||
                finishing.values.any { it.entry.date == entry.date && it.clearGen == DayState.of(entry.date).clearGen.get() } ||
                items.isNotEmpty()
        val hasSelection: Boolean get() = selectedItemIds.isNotEmpty() || selectedStrokeIndices.isNotEmpty()
        val canUndo: Boolean get() = undoStack.isNotEmpty()
        val canRedo: Boolean get() = redoStack.isNotEmpty()
        private var readable = false
        val isReadable: Boolean get() = readable

        private val paperPalette = DiaryPalette.LIGHT
        private val guide = Paint().apply { color = paperPalette.rule }
        private val itemRenderer = PaperItemRenderer(density, paperPalette)
        private val eraserFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paperPalette.eraserFill
            style = Paint.Style.FILL
        }
        private val eraserRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paperPalette.muted
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val loadingBitmaps = mutableSetOf<String>()

        private var drawing: Drawing? = null
        private var washiPulling: WashiPulling? = null
        private var erasing: Erasing? = null
        private var scrolling: Scrolling? = null
        private var itemDrag: ItemDrag? = null
        private var contourOrbit: ContourOrbit? = null
        private var pendingOrbitRunnable: Runnable? = null
        private val preloadedContours = mutableMapOf<String, PreloadedContour>()
        private val finalizingContourPreviews = mutableMapOf<String, Bitmap>()
        private val preloadWaiters = mutableMapOf<PreloadKey, MutableList<(PreloadedContour) -> Unit>>()
        private val pendingPreloadedContours = mutableMapOf<PreloadKey, PreloadedContour>()
        private val pendingBackgroundCommits = mutableListOf<PendingBackgroundCommit>()
        private val previewRect = RectF()
        private val hasActiveGesture: Boolean
            get() = contourOrbit != null ||
                itemDrag != null ||
                areaDrag != null ||
                twoFinger != null ||
                pageGesture != null ||
                drawing != null ||
                washiPulling != null ||
                erasing != null ||
                lassoing != null ||
                scrolling != null
        private var areaDrag: AreaDrag? = null
        private var lassoing: Lassoing? = null
        private var twoFinger: TwoFingerTransform? = null
        private var pageGesture: PageGesture? = null
        // Page view: zoom, rotation and pan applied on top of the vertical scroll offset.
        private var pageScale = 1f
        private var pageRotation = 0f
        private var pagePanX = 0f
        private var pagePanY = 0f
        private val pageMatrix = Matrix()
        private val pageInverse = Matrix()
        private val mapBuf = FloatArray(2)
        private val visibleRect = RectF()
        private var downViewX = 0f
        private var downViewY = 0f
        private val pageFill = Paint().apply { color = paperPalette.paper }
        private var mediaTap: MediaTap? = null
        private var pendingDeselectPointerId: Int? = null
        private var offset = 0f
        private var sheetHeight = 0f
        private var extentStrokes: List<Stroke>? = null
        private var extentItems: List<PaperItem>? = null
        private var extentWidth = -1
        private var extentHeight = -1
        private val extent = FloatArray(2)
        private val viewConfig = ViewConfiguration.get(context)
        private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity.toFloat()
        private val maxFlingVelocity = viewConfig.scaledMaximumFlingVelocity.toFloat()
        private var velocityTracker: VelocityTracker? = null
        private var lastScrollMoveEventTimeMs = 0L
        private var activeFling: KineticScroller.FlingSpec? = null
        private val flingFrameCallback = Choreographer.FrameCallback { frameTimeNanos ->
            stepFling(frameTimeNanos)
        }

        init {
            setWillNotDraw(false)
            setBackgroundColor(paperPalette.paper)
            contentDescription = context.getString(R.string.writing_paper)
            addView(ink, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            ink.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
                override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                    val currentCompleted = mutableListOf<Stroke>()
                    val byPreviousEntry = mutableMapOf<FinishingStroke, MutableList<Stroke>>()
                    for ((id, stroke) in strokes) {
                        val owner = finishing.remove(id) ?: continue
                        if (owner.clearGen != DayState.of(owner.entry.date).clearGen.get()) continue
                        if (owner.entry.date == entry.date && isAttachedToWindow && readable) {
                            currentCompleted.add(stroke)
                        } else {
                            // Other day, detached sheet, or the day is still loading: append on the disk queue
                            // (a detached sheet must never save() over a newer .ink; the disk revision bump
                            // makes a loading/re-attached sheet reload).
                            byPreviousEntry.getOrPut(owner) { mutableListOf() }.add(stroke)
                        }
                    }
                    var commitOk = true
                    if (currentCompleted.isNotEmpty()) {
                        val previous = HistorySnapshot(this@Paper.strokes, items)
                        commitOk = commitChange(previous, this@Paper.strokes + currentCompleted, items)
                    }
                    for ((owner, oldStrokes) in byPreviousEntry) {
                        val oldEntry = owner.entry
                        val startGen = owner.clearGen
                        val state = DayState.of(oldEntry.date)
                        state.inFlightSaves.incrementAndGet()
                        entryWriteExecutor.execute {
                            try {
                                var appended = false
                                state.lock.withLock {
                                    if (state.clearGen.get() != startGen) return@execute
                                    oldEntry.write(oldEntry.read() + oldStrokes)
                                    state.diskRev.incrementAndGet()
                                    appended = true
                                }
                                if (appended) {
                                    CloudflareSyncManager.markDayDirty(context, oldEntry.date, deleted = false)
                                    mainHandler.post {
                                        notifyAttachedSheetsDiskChanged(oldEntry.date)
                                        DiaryActivity.notifyDayWritten()
                                    }
                                }
                            } catch (error: Exception) {
                                Log.e("DiaryInk", "Could not append strokes for ${oldEntry.date}", error)
                                mainHandler.post {
                                    if (state.clearGen.get() == startGen) {
                                        Toast.makeText(context, R.string.ink_save_failed, Toast.LENGTH_LONG).show()
                                    }
                                }
                            } finally {
                                mainHandler.post { state.inFlightSaves.decrementAndGet() }
                            }
                        }
                    }
                    ink.removeFinishedStrokes(strokes.keys)
                    if (isAttachedToWindow && readable && finishing.values.none { it.entry.date == entry.date }) {
                        val pendingAction = pendingHistoryAction
                        pendingHistoryAction = null
                        if (commitOk) {
                            when (pendingAction) {
                                HistoryAction.UNDO -> undo()
                                HistoryAction.REDO -> redo()
                                null -> Unit
                            }
                        }
                    }
                }
            })
        }

        fun startLoad() {
            val seq = ++loadSeq
            cancelPendingHanziPick()
            // Reset when the load starts, so a touch while it loads (a popover, the media picker) still counts.
            touchedSinceLoad = false
            loading = true
            readable = false
            pendingHistoryAction = null
            cancelGesture()
            // Not in cancelGesture: every mouse click starts with it, and the polygon spans clicks.
            cancelMousePolygon()
            loadingBitmaps.clear()
            preloadWaiters.clear()
            pendingPreloadedContours.clear()
            preloadedContours.clear()
            finalizingContourPreviews.clear()
            selectedItemIds = emptySet()
            selectedStrokeIndices = emptySet()
            selectionBounds = null
            liveTransform = null
            confirmingDelete = false
            undoStack.clear()
            redoStack.clear()
            strokes = emptyList()
            items = emptyList()
            persistedStrokes = emptyList()
            persistedItems = emptyList()
            offset = 0f
            sheetHeight = height * 2f
            resetPageView()
            updateHistoryButtons()
            invalidate()
            val capturedEntry = entry
            val capturedStore = itemsStore
            val state = DayState.of(capturedEntry.date)
            entryWriteExecutor.execute {
                try {
                    val loadedStrokes: List<Stroke>
                    val loadedItems: List<PaperItem>
                    val rev: Long
                    state.lock.withLock {
                        rev = state.diskRev.get()
                        loadedStrokes = capturedEntry.read()
                        loadedItems = capturedStore.read()
                    }
                    mainHandler.post {
                        val decision = DayRouting.acceptLoadResult(
                            resultSeq = seq,
                            currentSeq = loadSeq,
                            sameDateAndStore = entry === capturedEntry && itemsStore === capturedStore,
                            loadedRev = rev,
                            currentRev = state.diskRev.get(),
                        )
                        when (decision) {
                            LoadDecision.IGNORE -> { /* stale, do nothing */ }
                            LoadDecision.RELOAD -> startLoad()
                            LoadDecision.APPLY -> {
                                strokes = loadedStrokes
                                items = loadedItems
                                persistedStrokes = loadedStrokes
                                persistedItems = loadedItems
                                loadedDiskItemRevision = rev
                                readable = true
                                loading = false
                                preloadMediaBitmaps()
                                updateHistoryButtons()
                                invalidate()
                                drainPendingBackgroundCommits()
                            }
                        }
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (loadSeq == seq && entry === capturedEntry && itemsStore === capturedStore) {
                            strokes = emptyList()
                            items = emptyList()
                            persistedStrokes = emptyList()
                            persistedItems = emptyList()
                            loadedDiskItemRevision = state.diskRev.get()
                            readable = false
                            loading = false
                            showEntryError(R.string.ink_load_failed, error)
                            discardPendingBackgroundCommits()
                        }
                    }
                }
            }
        }

        fun reloadForCurrentDate() {
            startLoad()
        }

        fun syncDiskItemUpdatesIfNeeded() {
            val state = DayState.of(entry.date)
            if (DayRouting.shouldReloadOnDiskSync(readable, loadedDiskItemRevision, state.diskRev.get())) {
                startLoad()
            }
        }

        private fun collectMediaRefs(itemList: List<PaperItem>, out: MutableSet<String>) {
            for (item in itemList) {
                if (item.kind.isMediaBacked) {
                    out.add(item.ref)
                }
            }
        }

        fun currentMediaRefs(): Set<String> = mutableSetOf<String>().also { collectMediaRefs(items, it) }

        fun retainedMediaRefs(): Set<String> {
            val refs = mutableSetOf<String>()
            collectMediaRefs(items, refs)
            for (snapshot in undoStack) collectMediaRefs(snapshot.items, refs)
            for (snapshot in redoStack) collectMediaRefs(snapshot.items, refs)
            return refs
        }

        fun flushPendingBackgroundCommitsOffSheet() {
            if (pendingBackgroundCommits.isEmpty()) return
            val queued = pendingBackgroundCommits.toList()
            pendingBackgroundCommits.clear()
            for (commit in queued) {
                flushCommitToDisk(commit)
            }
        }

        private fun flushCommitToDisk(commit: PendingBackgroundCommit) {
            val date = commit.targetStore.date
            enqueueDiskItemWrite(
                targetDate = date,
                targetStore = commit.targetStore,
                startGen = commit.startGen,
                existingItemId = commit.existingItemId,
                item = commit.item,
                tokenKey = commit.tokenKey,
                saveToken = commit.saveToken,
                failureLogTag = "DiaryContour",
                failureLogMessage = "Could not save item (flushed off-sheet)",
                failureToastRes = failureToastForCommit(commit.existingItemId, commit.item),
            )
        }

        /** Load failed: queued commits can never be applied, so report and discard them without deleting files. */
        private fun discardPendingBackgroundCommits() {
            if (pendingBackgroundCommits.isEmpty()) return
            val queued = pendingBackgroundCommits.toList()
            pendingBackgroundCommits.clear()
            for (commit in queued) {
                val state = DayState.of(commit.targetStore.date)
                val genValid = state.clearGen.get() == commit.startGen
                val tokenActive = contourRegistry.isActive(commit.tokenKey, commit.saveToken)
                if (!genValid || !tokenActive) {
                    discardObsoleteCommit(commit)
                    continue
                }
                notifyCommitFailure(commit)
            }
        }

        private fun preloadMediaBitmaps() {
            val store = itemsStore
            val pending = items.filter {
                (it.kind == PaperItemKind.PHOTO ||
                    it.kind == PaperItemKind.VIDEO ||
                    it.kind == PaperItemKind.STICKER ||
                    it.kind == PaperItemKind.CONTOUR ||
                    it.kind == PaperItemKind.WASHI_TAPE) &&
                    !store.hasBitmapEntry(it)
            }
            for (item in pending) {
                requestItemBitmap(item, store)
            }
        }

        // Decoded bitmaps are capped, so only load what is near the viewport; scrolling requests the rest from onDraw.
        private fun isNearViewport(item: PaperItem): Boolean {
            // Not laid out yet: onDraw requests what it shows once it is.
            if (height <= 0) return false
            val margin = height.toFloat()
            val visible = visiblePaperRect()
            return item.y + item.height >= visible.top - margin && item.y <= visible.bottom + margin
        }

        private fun requestItemBitmap(item: PaperItem, store: PaperItemsStore) {
            if (!isNearViewport(item)) return
            val key = "${item.kind.wire}:${item.ref}"
            if (!loadingBitmaps.add(key)) return
            ioExecutor.execute {
                store.loadBitmap(item)
                post {
                    loadingBitmaps.remove(key)
                    if (itemsStore === store) invalidate()
                }
            }
        }

        // Zoomed out and panned, the screen center can sit on the desk; new items still land on the sheet.
        fun viewportCenter(): Pair<Float, Float> {
            val (x, y) = toPaper((width / 2f).coerceAtLeast(120f * density), (height / 2f).coerceAtLeast(160f * density))
            return x.coerceIn(0f, pageWidth()) to y.coerceIn(0f, sheetHeight)
        }
        fun maxNewItemWidth(): Float = (width * 0.58f).coerceAtLeast(160f * density)

        fun clearFinalizingContourPreview(itemId: String) {
            if (finalizingContourPreviews.remove(itemId) != null) {
                invalidate()
            }
        }

        private fun orbitBitmapFor(itemId: String): Bitmap? =
            contourOrbit?.takeIf { it.itemId == itemId }?.previewBitmap
                ?: finalizingContourPreviews[itemId]

        fun clearSelection() {
            if (hasSelection || liveTransform != null || confirmingDelete) {
                selectedItemIds = emptySet()
                selectedStrokeIndices = emptySet()
                selectionBounds = null
                liveTransform = null
                confirmingDelete = false
                invalidate()
            }
        }

        fun selectionExportSnapshot(): SelectionExportSnapshot? {
            if (!hasSelection) return null
            recomputeSelectionBounds()
            val bounds = selectionBounds ?: return null
            val selectedItems = items.filter { it.id in selectedItemIds }
            val selectedStrokes = strokes.filterIndexed { idx, _ -> idx in selectedStrokeIndices }
            if (selectedItems.isEmpty() && selectedStrokes.isEmpty()) return null
            return SelectionExportSnapshot(
                date = currentDate,
                bounds = RectF(bounds),
                strokes = selectedStrokes,
                items = selectedItems,
            )
        }

        /**
         * Right edge (plus 12dp when past the view) and lowest point of all content, cached per strokes/items list and width.
         * Content written in landscape can sit past a portrait view's right edge; keep it.
         */
        private fun contentExtent(): FloatArray {
            if (extentStrokes === strokes && extentItems === items && extentWidth == width && extentHeight == height) return extent
            var maxX = 0f
            var maxY = 0f
            for (item in items) {
                val b = LassoGeometry.rotatedRectBounds(item.x, item.y, item.width, item.height, item.rotation)
                maxX = maxOf(maxX, b[2])
                maxY = maxOf(maxY, b[3])
            }
            for (stroke in strokes) {
                stroke.shape.computeBoundingBox()?.let {
                    maxX = maxOf(maxX, it.xMax)
                    maxY = maxOf(maxY, it.yMax)
                }
            }
            extent[0] = if (maxX > width) maxX + 12f * density else maxX
            extent[1] = maxY
            // The sheet grows to keep a screen of empty paper below the lowest content. It never shrinks
            // while the day is open, so erasing near the bottom does not pull the page out from under you.
            sheetHeight = maxOf(sheetHeight, maxY + height)
            extentStrokes = strokes
            extentItems = items
            extentWidth = width
            extentHeight = height
            return extent
        }

        private fun pageWidth(): Float = maxOf(width.toFloat(), contentExtent()[0])

        /** Whole page: view width (or wider content), from the top down to the lowest content plus three 32dp ruled lines. */
        fun diaryExportSnapshot(): SelectionExportSnapshot? {
            if (strokes.isEmpty() && items.isEmpty()) return null
            val extent = contentExtent()
            return SelectionExportSnapshot(
                date = currentDate,
                bounds = RectF(0f, 0f, maxOf(width.toFloat(), extent[0]), extent[1] + 3 * 32f * density),
                strokes = strokes,
                items = items,
                cropPad = 0f,
            )
        }

        /** What is on screen now, for the Export diary preview. */
        fun viewportExportSnapshot(): SelectionExportSnapshot? {
            if (strokes.isEmpty() && items.isEmpty()) return null
            return SelectionExportSnapshot(
                date = currentDate,
                bounds = RectF(visiblePaperRect()).apply {
                    if (!intersect(0f, 0f, pageWidth(), sheetHeight)) set(0f, offset, width.toFloat(), offset + height)
                },
                strokes = strokes,
                items = items,
                cropPad = 0f,
            )
        }

        private fun singleSelectedItem(): PaperItem? =
            if (selectedStrokeIndices.isEmpty() && selectedItemIds.size == 1) {
                items.firstOrNull { it.id == selectedItemIds.first() }
            } else {
                null
            }

        private fun selectionAllowsResize(): Boolean =
            selectedStrokeIndices.isNotEmpty() ||
                // Audio and song cards draw fixed-size contents.
                items.any { it.id in selectedItemIds && !it.kind.isFixedSize }

        private fun selectionAllowsRotate(): Boolean =
            items.none { it.id in selectedItemIds && it.kind == PaperItemKind.CONTOUR }

        private fun recomputeSelectionBounds() {
            if (!hasSelection) {
                selectionBounds = null
                return
            }
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (item in items) {
                if (item.id !in selectedItemIds) continue
                val b = LassoGeometry.rotatedRectBounds(item.x, item.y, item.width, item.height, item.rotation)
                if (b[0] < minX) minX = b[0]
                if (b[1] < minY) minY = b[1]
                if (b[2] > maxX) maxX = b[2]
                if (b[3] > maxY) maxY = b[3]
            }
            for (idx in selectedStrokeIndices) {
                val stroke = strokes.getOrNull(idx) ?: continue
                val box = stroke.shape.computeBoundingBox() ?: continue
                if (box.xMin < minX) minX = box.xMin
                if (box.yMin < minY) minY = box.yMin
                if (box.xMax > maxX) maxX = box.xMax
                if (box.yMax > maxY) maxY = box.yMax
            }
            selectionBounds = if (minX.isFinite() && minY.isFinite() && maxX.isFinite() && maxY.isFinite()) {
                RectF(minX, minY, maxX, maxY)
            } else {
                selectedItemIds = emptySet()
                selectedStrokeIndices = emptySet()
                confirmingDelete = false
                null
            }
        }

        fun addSticker(spec: StickerSpec) {
            val (centerX, centerY) = viewportCenter()
            // The viewport center can sit at the sheet edge when zoomed out; pull the whole item onto the sheet.
            val item = keepOnSheet(itemsStore.createSticker(spec, centerX, centerY, density))
            if (!readable) {
                if (loading) {
                    enqueueOrApplyBackgroundCommit(
                        targetStore = itemsStore,
                        startGen = DayState.of(itemsStore.date).clearGen.get(),
                        existingItemId = null,
                        item = item,
                        preloaded = null,
                        tokenKey = null,
                        saveToken = null,
                    )
                } else {
                    Toast.makeText(context, R.string.ink_load_failed, Toast.LENGTH_SHORT).show()
                }
                return
            }
            addImportedItem(item)
        }

        private fun pullPlacement(pull: WashiPulling): WashiTapeGeometry.StripPlacement {
            val raw = WashiTapeGeometry.placementFromDrag(
                startX = pull.startX,
                startY = pull.startY,
                endX = pull.endX,
                endY = pull.endY,
                thicknessPx = pull.thicknessPx,
                minLengthPx = 0f,
            )
            return WashiTapeGeometry.clampToSheet(raw, pageWidth(), sheetHeight)
        }

        private fun commitWashiStrip(pull: WashiPulling) {
            if (!readable || !pull.dragged) {
                invalidate()
                return
            }
            val placement = pullPlacement(pull)
            insertWashiStrip(itemsStore.createWashiTape(pull.spec, placement, pull.edgeStyle, id = pull.itemId))
        }

        private fun insertWashiStrip(item: PaperItem) {
            val previous = HistorySnapshot(strokes, items)
            if (commitChange(previous, strokes, items + keepOnSheet(item))) {
                invalidate()
            }
        }

        fun cancelPendingHanziPick() {
            hanziPickSeq++
            hanziPickInFlight = false
        }

        fun addDailyHanzi() {
            if (!ensureReadableForInsert() || hanziPickInFlight) return
            val capturedStore = itemsStore
            val capturedDate = currentDate
            val capturedLoadSeq = loadSeq
            val capturedClearGen = DayState.of(capturedDate).clearGen.get()
            val pickSeq = ++hanziPickSeq
            hanziPickInFlight = true
            entryWriteExecutor.execute {
                val words = capturedStore.hanziCatalog.words
                val history = if (words.isEmpty()) {
                    HanziHistory()
                } else {
                    capturedStore.scanOtherDaysHanziHistory()
                }
                mainHandler.post {
                    if (hanziPickSeq == pickSeq) {
                        hanziPickInFlight = false
                    }
                    if (!isAttachedToWindow ||
                        isSwitchingDate ||
                        !readable ||
                        loading ||
                        itemsStore !== capturedStore ||
                        loadSeq != capturedLoadSeq ||
                        DayState.of(capturedDate).clearGen.get() != capturedClearGen
                    ) {
                        return@post
                    }
                    val nextWord = HanziWordSelector.pickNextWord(words, items, history) ?: return@post
                    val (centerX, centerY) = viewportCenter()
                    val item = keepOnSheet(capturedStore.createHanzi(nextWord, centerX, centerY, maxNewItemWidth(), density))
                    if (hasActiveGesture) {
                        enqueueOrApplyBackgroundCommit(
                            targetStore = capturedStore,
                            startGen = capturedClearGen,
                            existingItemId = null,
                            item = item,
                            preloaded = null,
                            tokenKey = null,
                            saveToken = null,
                        )
                    } else {
                        addImportedItem(item)
                    }
                }
            }
        }

        fun markHanziCompleted(itemId: String, score: Int) {
            val updated = items.map { item ->
                if (item.id == itemId) item.copy(score = maxOf(item.score, score.coerceIn(1, 100))) else item
            }
            if (updated != items) {
                if (save(strokes, updated)) {
                    // Keep the practiced score in history so Undo/Redo of unrelated edits cannot revert it.
                    val best = updated.firstOrNull { it.id == itemId }?.score ?: return
                    fun raise(snapshot: HistorySnapshot) = snapshot.copy(
                        items = snapshot.items.map {
                            if (it.id == itemId && it.score < best) it.copy(score = best) else it
                        },
                    )
                    val undo = undoStack.map(::raise)
                    val redo = redoStack.map(::raise)
                    undoStack.clear(); undoStack.addAll(undo)
                    redoStack.clear(); redoStack.addAll(redo)
                }
            }
        }

        /** Contour items whose ref changes or disappears between two item lists. */
        private fun cancelContourSavesFor(from: List<PaperItem>, to: List<PaperItem>) {
            val next = to.associateBy { it.id }
            for (item in from) {
                if (item.kind != PaperItemKind.CONTOUR && item.kind != PaperItemKind.SONG) continue
                if (next[item.id]?.ref != item.ref) {
                    cancelContourSave(currentDate, item.id)
                    clearFinalizingContourPreview(item.id)
                }
            }
            val prev = from.mapTo(mutableSetOf()) { it.id }
            for (item in to) {
                if ((item.kind == PaperItemKind.CONTOUR || item.kind == PaperItemKind.SONG) && item.id !in prev) {
                    cancelContourSave(currentDate, item.id)
                    clearFinalizingContourPreview(item.id)
                }
            }
        }

        fun addImportedItem(
            item: PaperItem,
            preloaded: PreloadedContour? = null,
            showError: Boolean = true,
        ): Boolean {
            val previous = HistorySnapshot(strokes, items)
            if (!commitChange(previous, strokes, items + item, showError = showError)) return false
            selectedItemIds = setOf(item.id)
            selectedStrokeIndices = emptySet()
            confirmingDelete = false
            recomputeSelectionBounds()
            activeTool = DiaryTool.SELECT
            updateToolbar()
            if (item.kind == PaperItemKind.CONTOUR) {
                if (preloaded != null) {
                    preloadedContours[item.ref] = preloaded
                } else {
                    preloadContourAsync(item)
                }
            }
            invalidate()
            return true
        }

        fun replaceContourContent(
            itemId: String,
            ref: String,
            label: String,
            durationMs: Long,
            preloaded: PreloadedContour? = null,
            showError: Boolean = true,
            score: Int = 0,
        ): Boolean {
            val current = items.firstOrNull { it.id == itemId } ?: return false
            val updatedItem = current.copy(ref = ref, label = label, durationMs = durationMs, score = score)
            val previous = HistorySnapshot(strokes, items)
            val updated = items.map { if (it.id == itemId) updatedItem else it }
            if (current.kind == PaperItemKind.SONG) {
                // Song progress is not a page edit: no undo step, and history keeps pointing at the newest file.
                if (!save(strokes, updated, showError = showError)) return false
                fun repoint(snapshot: HistorySnapshot) = snapshot.copy(
                    items = snapshot.items.map { if (it.id == itemId) it.copy(ref = ref, label = label, durationMs = durationMs, score = score) else it },
                )
                val undo = undoStack.map(::repoint)
                val redo = redoStack.map(::repoint)
                undoStack.clear(); undoStack.addAll(undo)
                redoStack.clear(); redoStack.addAll(redo)
                recomputeSelectionBounds()
                invalidate()
                return true
            }
            if (!commitChange(previous, strokes, updated, showError = showError)) return false
            preloadedContours.remove(current.ref)
            pendingPreloadedContours.keys.removeAll { it.idOrRef == itemId }
            if (preloaded != null) {
                preloadedContours[ref] = preloaded
            }
            recomputeSelectionBounds()
            invalidate()
            return true
        }

        fun enqueueOrApplyBackgroundCommit(
            targetStore: PaperItemsStore,
            startGen: Int,
            existingItemId: String?,
            item: PaperItem,
            preloaded: PreloadedContour?,
            tokenKey: Pair<LocalDate, String>?,
            saveToken: Long?,
        ) {
            val pending = PendingBackgroundCommit(targetStore, startGen, existingItemId, item, preloaded, tokenKey, saveToken)
            if (hasActiveGesture || loading) {
                pendingBackgroundCommits.add(pending)
            } else {
                applyBackgroundCommit(pending)
            }
        }

        private fun drainPendingBackgroundCommits() {
            if (!DayRouting.shouldDrainPendingCommits(hasActiveGesture, loading, readable, pendingBackgroundCommits.size)) {
                return
            }
            val queued = pendingBackgroundCommits.toList()
            pendingBackgroundCommits.clear()
            for (commit in queued) {
                applyBackgroundCommit(commit)
            }
        }

        private fun discardObsoleteCommit(commit: PendingBackgroundCommit) {
            this@InkSheet.discardObsoleteCommit(
                targetStore = commit.targetStore,
                startGen = commit.startGen,
                existingItemId = commit.existingItemId,
                item = commit.item,
                tokenKey = commit.tokenKey,
                saveToken = commit.saveToken,
            )
        }

        private fun notifyCommitFailure(commit: PendingBackgroundCommit) {
            if (commit.tokenKey == null || commit.saveToken == null ||
                finishContourToken(commit.tokenKey, commit.saveToken)
            ) {
                commit.existingItemId?.let { clearFinalizingContourPreview(it) }
                Toast.makeText(
                    context,
                    failureToastForCommit(commit.existingItemId, commit.item),
                    Toast.LENGTH_LONG,
                ).show()
            }
            commit.targetStore.clearPendingImport(commit.item.ref)
        }

        private fun applyBackgroundCommit(commit: PendingBackgroundCommit) {
            val state = DayState.of(commit.targetStore.date)
            if (state.clearGen.get() != commit.startGen) {
                discardObsoleteCommit(commit)
                return
            }
            if (commit.targetStore.date != entry.date) {
                flushCommitToDisk(commit)
                return
            }
            if (commit.tokenKey != null && commit.saveToken != null &&
                !contourRegistry.isActive(commit.tokenKey, commit.saveToken)
            ) {
                discardObsoleteCommit(commit)
                return
            }
            if (loading) {
                pendingBackgroundCommits.add(commit)
                return
            }
            if (!readable) {
                notifyCommitFailure(commit)
                return
            }
            // A song card whose first insert failed is re-added by its next save (the token is still live,
            // so the card was never deleted); without this every later line save of the session is lost.
            val upsertSong = commit.item.kind == PaperItemKind.SONG && commit.existingItemId != null &&
                items.none { it.id == commit.existingItemId }
            val applied = if (commit.existingItemId != null && !upsertSong) {
                replaceContourContent(
                    commit.existingItemId,
                    commit.item.ref,
                    commit.item.label,
                    commit.item.durationMs,
                    commit.preloaded,
                    showError = false,
                    score = commit.item.score,
                )
            } else {
                addImportedItem(commit.item, commit.preloaded, showError = false)
            }
            if (applied) {
                if (commit.tokenKey != null && commit.saveToken != null) {
                    finishContourToken(commit.tokenKey, commit.saveToken)
                }
                commit.existingItemId?.let { clearFinalizingContourPreview(it) }
                commit.targetStore.clearPendingImport(commit.item.ref)
            } else {
                val disposition = DayRouting.onCommitSaveFailed(
                    genValid = state.clearGen.get() == commit.startGen,
                    tokenValid = commit.tokenKey == null || commit.saveToken == null ||
                        contourRegistry.isActive(commit.tokenKey, commit.saveToken),
                    missingExistingItem = commit.existingItemId != null && items.none { it.id == commit.existingItemId },
                )
                when (disposition) {
                    FailedSaveDisposition.DELETE_OBSOLETE -> discardObsoleteCommit(commit)
                    FailedSaveDisposition.KEEP_FILE_NOTIFY_FAILURE -> notifyCommitFailure(commit)
                    FailedSaveDisposition.KEEP_FILE_FLUSH_TO_DISK -> {
                        // Save failed: keep the imported/contour file and offload to the disk queue.
                        flushCommitToDisk(commit)
                    }
                }
            }
        }

        override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
            super.onSizeChanged(width, height, oldWidth, oldHeight)
            stopFling()
            sheetHeight = maxOf(sheetHeight, height * 2f)
            // Moving the pan moves the bounds (panAlongPage), so settle the pan, clamp, then settle again.
            keepPageOnScreen()
            offset = offset.coerceIn(minOffset(), maxOffset())
            keepPageOnScreen()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val visible = visiblePaperRect()
            val restore = canvas.save()
            if (isPageTransformed()) {
                canvas.drawColor(palette.wash)
                canvas.concat(pageMatrix)
                canvas.drawRect(0f, 0f, pageWidth(), sheetHeight, pageFill)
            } else {
                canvas.concat(pageMatrix)
            }
            val spacing = 32f * density
            var y = maxOf(spacing, ceil(visible.top / spacing) * spacing)
            val guideBottom = minOf(visible.bottom, sheetHeight)
            while (y < guideBottom) {
                canvas.drawLine(0f, y, pageWidth(), y, guide)
                y += spacing
            }

            val strokeMargin = 32f * density
            val visibleTop = visible.top - strokeMargin
            val visibleBottom = visible.bottom + strokeMargin
            fun drawVisibleStroke(stroke: Stroke) {
                val box = stroke.shape.computeBoundingBox()
                if (box == null || (box.yMax >= visibleTop && box.yMin <= visibleBottom)) {
                    renderer.draw(canvas, stroke, identity)
                }
            }
            val transform = liveTransform
            if (transform != null && hasSelection) {
                for (item in items) {
                    if (item.id !in selectedItemIds) {
                        itemRenderer.drawItem(canvas, item, itemsStore, mediaPlayback.playingAudioId, orbitBitmapFor(item.id), ::requestItemBitmap)
                    }
                }
                for (i in strokes.indices) {
                    if (i !in selectedStrokeIndices) {
                        drawVisibleStroke(strokes[i])
                    }
                }
                // Same group clamp as commitSelectionTransform, so the preview doesn't snap back on release.
                val minW = 44f * density
                val maxItemW = maxItemWidth(minW)
                val clampedScale = if (transform.scale == 1f) {
                    1f
                } else {
                    LassoGeometry.clampGroupScale(
                        transform.scale,
                        items.filter { it.id in selectedItemIds && !it.kind.isFixedSize }.map { it.width },
                        minW,
                        maxItemW,
                    )
                }
                transform.copy(scale = clampedScale).fillMatrix(liveMatrix)
                val selRestore = canvas.save()
                canvas.concat(liveMatrix)
                val hasScale = clampedScale != 1f
                for (item in items) {
                    val fixedThickness = item.kind.isFixedSize || item.kind == PaperItemKind.WASHI_TAPE
                    if (item.id in selectedItemIds && (!hasScale || !fixedThickness)) {
                        itemRenderer.drawItem(canvas, item, itemsStore, mediaPlayback.playingAudioId, orbitBitmapFor(item.id), ::requestItemBitmap)
                    }
                }
                for (i in strokes.indices) {
                    if (i in selectedStrokeIndices) {
                        renderer.draw(canvas, strokes[i], identity)
                    }
                }
                val single = singleSelectedItem()
                val singleIsFixedThickness = single != null && (single.kind.isFixedSize || single.kind == PaperItemKind.WASHI_TAPE)
                if (!hasScale || !singleIsFixedThickness) {
                    single?.let { itemRenderer.drawSelectionHandles(canvas, it, showCornerHandles = contourOrbit?.itemId != it.id) }
                        ?: selectionBounds?.let { itemRenderer.drawAreaSelectionHandles(canvas, it, selectionAllowsResize()) }
                }
                canvas.restoreToCount(selRestore)
                // Draw AUDIO (fixed size) and WASHI_TAPE (fixed thickness) without uniform scaling so live preview matches commit.
                if (hasScale) {
                    val pt = FloatArray(2)
                    for (item in items) {
                        if (item.id !in selectedItemIds) continue
                        if (!item.kind.isFixedSize && item.kind != PaperItemKind.WASHI_TAPE) continue
                        pt[0] = item.x + item.width / 2f
                        pt[1] = item.y + item.height / 2f
                        liveMatrix.mapPoints(pt)
                        val newW = if (item.kind == PaperItemKind.WASHI_TAPE) {
                            (item.width * clampedScale).coerceIn(minW, maxItemW)
                        } else {
                            item.width
                        }
                        val previewItem = item.copy(
                            x = pt[0] - newW / 2f,
                            y = pt[1] - item.height / 2f,
                            width = newW,
                            rotation = LassoGeometry.normalizeAngle(item.rotation + transform.rotationDeg),
                        )
                        itemRenderer.drawItem(canvas, previewItem, itemsStore, mediaPlayback.playingAudioId, null, ::requestItemBitmap)
                        if (single?.id == item.id) {
                            itemRenderer.drawSelectionHandles(canvas, previewItem, showCornerHandles = contourOrbit?.itemId != item.id)
                        }
                    }
                }
            } else {
                for (item in items) {
                    itemRenderer.drawItem(canvas, item, itemsStore, mediaPlayback.playingAudioId, orbitBitmapFor(item.id), ::requestItemBitmap)
                }
                washiPulling?.takeIf { it.dragged }?.let { pull ->
                    val placement = pullPlacement(pull)
                    val bmp = itemsStore.cachedWashiBitmap(pull.spec.id)
                    val save = canvas.save()
                    val cx = placement.x + placement.width / 2f
                    val cy = placement.y + placement.height / 2f
                    if (placement.rotationDeg != 0f) {
                        canvas.rotate(placement.rotationDeg, cx, cy)
                    }
                    previewRect.set(placement.x, placement.y, placement.x + placement.width, placement.y + placement.height)
                    if (bmp != null) {
                        itemRenderer.drawWashiPreview(
                            canvas = canvas,
                            bounds = previewRect,
                            tapeId = pull.spec.id,
                            bitmap = bmp,
                            edgeStyle = pull.edgeStyle,
                            seed = pull.seed,
                            fillAlpha = PaperItemRenderer.fillAlpha(pull.spec.hasTransparency),
                        )
                    } else {
                        itemRenderer.drawWashiPlaceholder(canvas, previewRect)
                        itemsStore.loadWashiBitmapAsync(pull.spec.id) { loaded ->
                            if (loaded != null && washiPulling != null) invalidate()
                        }
                    }
                    canvas.restoreToCount(save)
                }
                for (stroke in strokes) drawVisibleStroke(stroke)
                singleSelectedItem()?.let {
                    itemRenderer.drawSelectionHandles(
                        canvas,
                        it,
                        showCornerHandles = contourOrbit?.itemId != it.id,
                        confirmingDelete = confirmingDelete,
                        viewportOffset = handleViewportTop(),
                        viewportLeft = handleViewportLeft(),
                    )
                } ?: selectionBounds?.let {
                    itemRenderer.drawAreaSelectionHandles(
                        canvas,
                        it,
                        selectionAllowsResize(),
                        confirmingDelete = confirmingDelete,
                        viewportOffset = handleViewportTop(),
                        viewportLeft = handleViewportLeft(),
                    )
                }
            }
            lassoing?.let { active ->
                itemRenderer.drawLassoPath(canvas, active.points)
            }
            mousePolygon?.let { corners ->
                itemRenderer.drawLassoPath(canvas, mouseHover?.let { corners + it } ?: corners)
            }
            erasing?.let { active ->
                val radius = brushes.eraserRadiusPx
                canvas.drawCircle(active.lastX, active.lastY, radius, eraserFill)
                canvas.drawCircle(active.lastX, active.lastY, radius, eraserRing)
            }
            canvas.restoreToCount(restore)
        }

        fun isPageTransformed() = pageScale != 1f || pageRotation != 0f || pagePanX != 0f || pagePanY != 0f

        /** Rebuilds paper-to-view [pageMatrix] and its inverse; scale and rotation pivot on the view center. */
        private fun updatePageMatrix() {
            val cx = width / 2f
            val cy = height / 2f
            pageMatrix.setTranslate(0f, -offset)
            pageMatrix.postScale(pageScale, pageScale, cx, cy)
            pageMatrix.postRotate(pageRotation, cx, cy)
            pageMatrix.postTranslate(pagePanX, pagePanY)
            pageMatrix.invert(pageInverse)
        }

        private fun toPaper(viewX: Float, viewY: Float): Pair<Float, Float> {
            updatePageMatrix()
            mapBuf[0] = viewX
            mapBuf[1] = viewY
            pageInverse.mapPoints(mapBuf)
            return mapBuf[0] to mapBuf[1]
        }

        /** Paper-space bounds of what is on screen. */
        private fun visiblePaperRect(): RectF {
            updatePageMatrix()
            visibleRect.set(0f, 0f, width.toFloat(), height.toFloat())
            pageInverse.mapRect(visibleRect)
            return visibleRect
        }

        // Selection handles stay below the screen top; that clamp means nothing on a rotated page.
        private fun handleViewportTop(): Float =
            if (pageRotation == 0f) visiblePaperRect().top else Float.NEGATIVE_INFINITY

        private fun handleViewportLeft(): Float =
            if (pageRotation == 0f) visiblePaperRect().left else Float.NEGATIVE_INFINITY

        fun resetView() {
            cancelMousePolygon()
            resetPageView()
            invalidate()
        }

        private fun resetPageView() {
            pageGesture = null
            pageScale = 1f
            pageRotation = 0f
            pagePanX = 0f
            pagePanY = 0f
            // Untransformed, the zoomed slack is gone; an offset left in it would show a blank band.
            offset = offset.coerceIn(minOffset(), maxOffset())
        }

        private fun startPageGesture(event: MotionEvent) {
            drawing?.let { ink.cancelStroke(it.strokeId, event) }
            drawing = null
            lassoing = null
            scrolling = null
            recycleVelocityTracker()
            stopFling()
            mediaTap = null
            pendingDeselectPointerId = null
            val x1 = event.getX(0)
            val y1 = event.getY(0)
            val x2 = event.getX(1)
            val y2 = event.getY(1)
            val (anchorX, anchorY) = toPaper((x1 + x2) / 2f, (y1 + y2) / 2f)
            pageGesture = PageGesture(
                pointer1Id = event.getPointerId(0),
                pointer2Id = event.getPointerId(1),
                anchorX = anchorX,
                anchorY = anchorY,
                startAngleRad = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble()),
                startDist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat().coerceAtLeast(1f),
                startScale = pageScale,
                startRotation = pageRotation,
            )
            invalidate()
        }

        private fun updatePageGesture(gesture: PageGesture, event: MotionEvent) {
            val i1 = event.findPointerIndex(gesture.pointer1Id)
            val i2 = event.findPointerIndex(gesture.pointer2Id)
            if (i1 == -1 || i2 == -1) return
            val x1 = event.getX(i1)
            val y1 = event.getY(i1)
            val x2 = event.getX(i2)
            val y2 = event.getY(i2)
            val dist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
            pageRotation = LassoGeometry.snapPageRotation(
                gesture.startRotation + Math.toDegrees(angle - gesture.startAngleRad).toFloat(),
            )
            pageScale = (gesture.startScale * dist / gesture.startDist).coerceIn(MIN_PAGE_SCALE, MAX_PAGE_SCALE)
            if (pageRotation == 0f && abs(pageScale - 1f) < 0.06f) pageScale = 1f
            // Pan so the paper point that started under the fingers' midpoint stays under it.
            pagePanX = 0f
            pagePanY = 0f
            updatePageMatrix()
            mapBuf[0] = gesture.anchorX
            mapBuf[1] = gesture.anchorY
            pageMatrix.mapPoints(mapBuf)
            pagePanX = (x1 + x2) / 2f - mapBuf[0]
            pagePanY = (y1 + y2) / 2f - mapBuf[1]
            keepPageOnScreen()
            invalidate()
        }

        /** Shifts the pan so the sheet stays on screen; scroll and fling can't lose it off an edge. */
        private fun keepPageOnScreen() {
            if (!isPageTransformed()) return
            val (panX, panY) = LassoGeometry.keepPageOnScreenPan(
                viewW = width.toFloat(), viewH = height.toFloat(), sheetW = pageWidth(), sheetH = sheetHeight,
                scale = pageScale, rotationDeg = pageRotation, offset = offset,
                panX = pagePanX, panY = pagePanY, keep = 64f * density,
            )
            pagePanX = panX
            pagePanY = panY
        }

        private fun finishPageGesture() {
            pageGesture = null
            if (pageScale == 1f && pageRotation == 0f) {
                // Back at the normal view: drop sideways pan and fold vertical pan into the scroll offset.
                val panY = pagePanY
                pagePanX = 0f
                pagePanY = 0f
                offset = (offset - panY).coerceIn(0f, maxOffset())
            }
            invalidate()
        }

        override fun onInterceptTouchEvent(event: MotionEvent) = true

        override fun dispatchHoverEvent(event: MotionEvent): Boolean {
            palmGuard.track(event)
            if (mousePolygon != null && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
                mouseHover = toPaper(event.x, event.y)
                invalidate()
            }
            return super.dispatchHoverEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            // Right-click drops a mouse lasso in progress (and is not turned into Back).
            if (mousePolygon != null && event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
                event.actionButton == MotionEvent.BUTTON_SECONDARY
            ) {
                cancelMousePolygon()
                return true
            }
            return super.dispatchGenericMotionEvent(event)
        }

        @SuppressLint("ClickableViewAccessibility") // Ink uses pointer positions and has no click action.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!readable || isSwitchingDate) return false
            palmGuard.track(event)
            val index = event.actionIndex
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> palmPointers.clear()
                MotionEvent.ACTION_POINTER_UP -> if (palmPointers.remove(event.getPointerId(index))) return true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasPalm = palmPointers.remove(event.getPointerId(index))
                    palmPointers.clear()
                    if (wasPalm && event.actionMasked == MotionEvent.ACTION_UP) return true
                }
            }
            val action = SamsungPen.action(event)
            when (action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    // A resting palm must neither scroll, zoom, nor cancel the pen's stroke.
                    if (palmGuard.isPalm(event, index)) {
                        palmPointers.add(event.getPointerId(index))
                        return true
                    }
                    val pointer = event.getPointerId(index)
                    val tool = event.getToolType(index)
                    val stylus = tool == MotionEvent.TOOL_TYPE_STYLUS
                    val stylusEraser = event.actionMasked == SamsungPen.ACTION_PEN_DOWN || isStylusEraserButton(event, tool)
                    // A finger beside a resting palm acts as the first touch, so it can still scroll or write.
                    val first = action == MotionEvent.ACTION_DOWN || event.pointerCount - 1 == palmPointers.size
                    downViewX = event.getX(index)
                    downViewY = event.getY(index)
                    val (paperX, paperY) = toPaper(downViewX, downViewY)
                    val wasFlinging = first && tool == MotionEvent.TOOL_TYPE_FINGER && isFlinging()
                    if (first) cancelGesture()

                    // Two-finger rotate & scale on any active selection (single sticker/item or lasso area).
                    if (!first && event.pointerCount == 2 && palmPointers.isEmpty()) {
                        fun isNonFingerPointer(pointerId: Int): Boolean {
                            val idx = event.findPointerIndex(pointerId)
                            return idx == -1 || event.getToolType(idx) != MotionEvent.TOOL_TYPE_FINGER
                        }
                        val penGestureActive = drawing != null || erasing != null || washiPulling != null || contourOrbit != null ||
                            (itemDrag?.let { isNonFingerPointer(it.pointerId) } == true) ||
                            (areaDrag?.let { isNonFingerPointer(it.pointerId) } == true) ||
                            (lassoing?.let { it.points.size > 1 || isNonFingerPointer(it.pointerId) } == true)
                        val toolTypes = intArrayOf(event.getToolType(0), event.getToolType(1))
                        if (LassoGeometry.canStartTwoFingerTransform(toolTypes, hasSelection, stylusEraser, penGestureActive)) {
                            startTwoFingerTransform(event)
                            return true
                        }
                        // No selection: two fingers zoom, rotate and pan the page. A finger stroke or lasso is dropped.
                        val bothFingers = toolTypes.all { it == MotionEvent.TOOL_TYPE_FINGER }
                        val pagePenBusy = erasing != null || washiPulling != null || contourOrbit != null ||
                            itemDrag != null || areaDrag != null || twoFinger != null ||
                            (drawing?.let { isNonFingerPointer(it.pointerId) } == true) ||
                            (lassoing?.let { isNonFingerPointer(it.pointerId) } == true)
                        if (!hasSelection && bothFingers && !stylusEraser && !pagePenBusy) {
                            startPageGesture(event)
                            return true
                        }
                    }

                    if (activeTool == DiaryTool.SELECT && first && !stylusEraser && tool == MotionEvent.TOOL_TYPE_MOUSE) {
                        val buttons = event.buttonState
                        val otherButton = buttons and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY) != 0
                        // A right or middle click adds no corner. Taking its down keeps a lasso in progress, so
                        // the ACTION_BUTTON_PRESS that follows reaches dispatchGenericMotionEvent and drops it.
                        if (otherButton && buttons and MotionEvent.BUTTON_PRIMARY == 0) return mousePolygon != null
                        return handleMouseSelectDown(pointer, paperX, paperY, wasFlinging)
                    }
                    if (activeTool == DiaryTool.SELECT && first && !stylusEraser) {
                        if (!wasFlinging && handleSelectDown(pointer, paperX, paperY)) return true
                        if (stylus || fingerInk) {
                            // Defer clearing selection until the lasso actually drags,
                            // so a 2-finger rotate starting outside a small sticker still works.
                            lassoing = Lassoing(pointer, mutableListOf(paperX to paperY))
                            invalidate()
                        } else if (tool == MotionEvent.TOOL_TYPE_FINGER) {
                            if (!wasFlinging && hasSelection) pendingDeselectPointerId = pointer
                            startScrolling(pointer, event.getX(index), event.getY(index), event)
                        }
                        return true
                    }

                    val fingerAllowed = first && fingerInk && tool == MotionEvent.TOOL_TYPE_FINGER
                    val shouldErase = stylusEraser || (activeTool == DiaryTool.ERASER && (stylus || fingerAllowed))
                    // Zoomed out, the pen can land on the desk around the sheet: ink and tape there would be lost.
                    val onSheet = paperX in 0f..pageWidth() && paperY in 0f..sheetHeight
                    val shouldWashi = onSheet && !shouldErase && activeTool == DiaryTool.WASHI_TAPE && (stylus || fingerAllowed)
                    val shouldDraw = onSheet && !shouldErase && !shouldWashi && activeTool != DiaryTool.SELECT && (stylus || fingerAllowed)

                    if (drawing == null && erasing == null && washiPulling == null && shouldErase) {
                        pendingHistoryAction = null
                        cancelGesture()
                        clearSelection()
                        erasing = Erasing(pointer, paperX, paperY, strokes)
                        eraseSegment(paperX, paperY, paperX, paperY)
                        invalidate()
                    } else if (drawing == null && erasing == null && washiPulling == null && shouldWashi) {
                        val spec = itemsStore.washiCatalog.find(washiPrefs.selectedTapeId)
                            ?: itemsStore.washiCatalog.defaultSpec()
                        if (spec != null) {
                            pendingHistoryAction = null
                            cancelGesture()
                            clearSelection()
                            if (washiPopover.visibility == VISIBLE) hidePopovers()
                            val itemId = UUID.randomUUID().toString()
                            washiPulling = WashiPulling(
                                pointerId = pointer,
                                itemId = itemId,
                                spec = spec,
                                edgeStyle = washiPrefs.edgeStyle,
                                thicknessPx = washiPrefs.widthDp * density,
                                seed = WashiTapeGeometry.edgeSeed(itemId),
                                startX = paperX,
                                startY = paperY,
                                endX = paperX,
                                endY = paperY,
                            )
                            invalidate()
                        }
                    } else if (drawing == null && erasing == null && washiPulling == null && shouldDraw) {
                        pendingHistoryAction = null
                        cancelGesture()
                        requestUnbufferedDispatch(event)
                        updatePageMatrix()
                        viewToPaper.set(pageInverse)
                        val brush = brushes.brushFor(activeTool)
                        drawing = Drawing(pointer, ink.startStroke(event, pointer, brush, viewToPaper))
                    } else if (first && tool == MotionEvent.TOOL_TYPE_FINGER) {
                        if (!wasFlinging) {
                            val playable = findPlayableHit(paperX, paperY)
                            if (playable != null) {
                                mediaTap = MediaTap(pointer, playable, event.getX(index), event.getY(index))
                            }
                        }
                        startScrolling(pointer, event.getX(index), event.getY(index), event)
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    pageGesture?.let { gesture ->
                        updatePageGesture(gesture, event)
                        return true
                    }
                    twoFinger?.let { tf ->
                        val i1 = event.findPointerIndex(tf.pointer1Id)
                        val i2 = event.findPointerIndex(tf.pointer2Id)
                        if (i1 != -1 && i2 != -1) {
                            val (x1, y1) = toPaper(event.getX(i1), event.getY(i1))
                            val (x2, y2) = toPaper(event.getX(i2), event.getY(i2))
                            val midX = (x1 + x2) / 2f
                            val midY = (y1 + y2) / 2f
                            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                            val dist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
                            val deltaDeg = if (tf.allowRotate) {
                                Math.toDegrees(angle - tf.startAngleRad).toFloat()
                            } else {
                                0f
                            }
                            val scale = if (tf.allowScale && tf.startDist * pageScale > 20f * density) {
                                (dist / tf.startDist).coerceIn(0.25f, 4f)
                            } else {
                                1f
                            }
                            val tx = midX - tf.startMidX
                            val ty = midY - tf.startMidY
                            liveTransform = SelectionTransform(
                                pivotX = tf.pivotX,
                                pivotY = tf.pivotY,
                                translateX = tx,
                                translateY = ty,
                                scale = scale,
                                rotationDeg = deltaDeg,
                            )
                            if (!tf.moved) {
                                val translatePx = hypot(tx.toDouble(), ty.toDouble()).toFloat()
                                tf.moved = LassoGeometry.isTransformMeaningful(translatePx, scale, deltaDeg, thresholdPx = 4f * density / pageScale)
                            }
                            invalidate()
                        }
                        return true
                    }
                    contourOrbit?.let { orbit ->
                        val pointerIndex = event.findPointerIndex(orbit.pointerId)
                        if (pointerIndex != -1) {
                            val rawX = event.getX(pointerIndex)
                            val rawY = event.getY(pointerIndex)
                            val dx = rawX - orbit.downRawX
                            val dy = rawY - orbit.downRawY
                            orbit.currentYaw = ContourDocument.normalizeYaw(
                                orbit.startYaw + dx / (140f * density) * PI.toFloat(),
                            )
                            orbit.currentPitch = ContourDocument.clampPitch(
                                orbit.startPitch + dy / (180f * density) * (PI.toFloat() * 0.5f),
                            )
                            orbit.dirty = true
                            if (!orbit.framePending) {
                                orbit.framePending = true
                                postOnAnimation {
                                    orbit.framePending = false
                                    if (contourOrbit === orbit && orbit.dirty) {
                                        orbit.dirty = false
                                        renderOrbitPreview(orbit, gridStep = 2)
                                        invalidate()
                                    }
                                }
                            }
                        }
                        return true
                    }
                    lassoing?.let { active ->
                        val pointerIndex = event.findPointerIndex(active.pointerId)
                        if (pointerIndex != -1) {
                            val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                            val last = active.points.last()
                            if (hypot((cx - last.first).toDouble(), (cy - last.second).toDouble()) >= 4f * density / pageScale) {
                                if (hasSelection) clearSelection()
                                active.points.add(cx to cy)
                                invalidate()
                            }
                        }
                    }
                    areaDrag?.let { drag ->
                        val pointerIndex = event.findPointerIndex(drag.pointerId)
                        if (pointerIndex != -1) {
                            val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                            val dx = cx - drag.downX
                            val dy = cy - drag.downY
                            if (!drag.moved && hypot(dx.toDouble(), dy.toDouble()) > 4f * density / pageScale) {
                                drag.moved = true
                            }
                            if (drag.moved) {
                                liveTransform = when (drag.mode) {
                                    DragMode.MOVE -> SelectionTransform(
                                        pivotX = drag.startBounds.centerX(),
                                        pivotY = drag.startBounds.centerY(),
                                        translateX = dx,
                                        translateY = dy,
                                        scale = 1f,
                                        rotationDeg = 0f,
                                    )

                                    DragMode.RESIZE -> {
                                        val baseW = drag.startBounds.width().coerceAtLeast(24f * density)
                                        val baseH = drag.startBounds.height().coerceAtLeast(24f * density)
                                        val scale = LassoGeometry.areaDragScale(baseW, baseH, dx, dy)
                                        SelectionTransform(
                                            pivotX = drag.startBounds.left,
                                            pivotY = drag.startBounds.top,
                                            translateX = 0f,
                                            translateY = 0f,
                                            scale = scale,
                                            rotationDeg = 0f,
                                        )
                                    }
                                }
                                invalidate()
                            }
                        }
                    }
                    itemDrag?.let { drag ->
                        val pointerIndex = event.findPointerIndex(drag.pointerId)
                        if (pointerIndex != -1) {
                            val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                            val dx = cx - drag.downX
                            val dy = cy - drag.downY
                            if (!drag.moved && hypot(dx.toDouble(), dy.toDouble()) > 4f * density / pageScale) {
                                drag.moved = true
                                cancelPendingOrbit()
                            }
                            if (drag.moved) applyItemDrag(drag, dx, dy)
                        }
                    }
                    drawing?.let { stroke ->
                        val pointerIndex = event.findPointerIndex(stroke.pointerId)
                        if (pointerIndex != -1) {
                            if (isStylusEraserButton(event, event.getToolType(pointerIndex))) {
                                ink.cancelStroke(stroke.strokeId, event)
                                drawing = null
                                clearSelection()
                                val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                                erasing = Erasing(stroke.pointerId, cx, cy, strokes)
                                eraseSegment(cx, cy, cx, cy)
                                invalidate()
                            } else {
                                ink.addToStroke(event, stroke.pointerId, stroke.strokeId, null)
                            }
                        }
                    }
                    erasing?.let { active ->
                        val pointerIndex = event.findPointerIndex(active.pointerId)
                        if (pointerIndex != -1) {
                            for (h in 0 until event.historySize) {
                                val (hx, hy) = toPaper(event.getHistoricalX(pointerIndex, h), event.getHistoricalY(pointerIndex, h))
                                eraseSegment(active.lastX, active.lastY, hx, hy)
                                active.lastX = hx
                                active.lastY = hy
                            }
                            val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                            eraseSegment(active.lastX, active.lastY, cx, cy)
                            active.lastX = cx
                            active.lastY = cy
                            invalidate()
                        }
                    }
                    washiPulling?.let { pull ->
                        val pointerIndex = event.findPointerIndex(pull.pointerId)
                        if (pointerIndex != -1) {
                            val (cx, cy) = toPaper(event.getX(pointerIndex), event.getY(pointerIndex))
                            pull.endX = cx
                            pull.endY = cy
                            if (!pull.dragged && hypot((cx - pull.startX).toDouble(), (cy - pull.startY).toDouble()) >= 12f * density / pageScale) {
                                pull.dragged = true
                            }
                            invalidate()
                        }
                    }
                    scrolling?.let { scroll ->
                        velocityTracker?.addMovement(event)
                        lastScrollMoveEventTimeMs = event.eventTime
                        val pointerIndex = event.findPointerIndex(scroll.pointerId)
                        if (pointerIndex != -1) {
                            val moveY = event.getY(pointerIndex)
                            if (hypot(scroll.downX - event.getX(pointerIndex), scroll.downY - moveY) > 6f * density) {
                                mediaTap = null
                                if (pendingDeselectPointerId == scroll.pointerId) {
                                    pendingDeselectPointerId = null
                                }
                            }
                            // One finger scrolls along the page, whatever its zoom and rotation.
                            mapBuf[0] = scroll.downX - event.getX(pointerIndex)
                            mapBuf[1] = scroll.downY - moveY
                            updatePageMatrix()
                            pageInverse.mapVectors(mapBuf)
                            val song = scroll.songId?.let { id -> items.firstOrNull { it.id == id } }
                            if (song != null) {
                                // Along the card's own axis, so a rotated card scrolls with the finger.
                                val (_, cardDy) = LassoGeometry.rotatePoint(mapBuf[0], mapBuf[1], 0f, 0f, -song.rotation)
                                itemRenderer.songScroll[song.id] = (scroll.songStart + cardDy)
                                    .coerceIn(0f, itemRenderer.songMaxScroll(song, itemsStore))
                            } else {
                                // A two-finger pan can leave the offset outside the bounds; never jump back in one frame.
                                offset = (scroll.startOffset + mapBuf[1])
                                    .coerceIn(minOf(minOffset(), scroll.startOffset), maxOf(maxOffset(), scroll.startOffset))
                                keepPageOnScreen()
                            }
                            invalidate()
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val pointer = event.getPointerId(index)
                    val canceled = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0

                    pageGesture?.takeIf { pointer == it.pointer1Id || pointer == it.pointer2Id }?.let { gesture ->
                        finishPageGesture()
                        // The finger still down carries on as a one-finger scroll.
                        val other = if (pointer == gesture.pointer1Id) gesture.pointer2Id else gesture.pointer1Id
                        val otherIndex = event.findPointerIndex(other)
                        if (!canceled && otherIndex != -1) {
                            startScrolling(other, event.getX(otherIndex), event.getY(otherIndex), event)
                        }
                        return true
                    }

                    twoFinger?.takeIf { pointer == it.pointer1Id || pointer == it.pointer2Id }?.let { tf ->
                        twoFinger = null
                        val activeTransform = liveTransform
                        liveTransform = null
                        if (!canceled && tf.moved && activeTransform != null &&
                            !LassoGeometry.isIdentityTransform(activeTransform.translateX, activeTransform.translateY, activeTransform.scale, activeTransform.rotationDeg)
                        ) {
                            commitSelectionTransform(activeTransform, tf.preStrokes, tf.preItems)
                        }
                        invalidate()
                    }

                    lassoing?.takeIf { it.pointerId == pointer }?.let { active ->
                        lassoing = null
                        if (!canceled) {
                            finishLassoSelection(active.points)
                        }
                        invalidate()
                    }

                    areaDrag?.takeIf { it.pointerId == pointer }?.let { drag ->
                        areaDrag = null
                        val activeTransform = liveTransform
                        liveTransform = null
                        if (!canceled && drag.moved && activeTransform != null &&
                            !LassoGeometry.isIdentityTransform(
                                activeTransform.translateX,
                                activeTransform.translateY,
                                activeTransform.scale,
                                activeTransform.rotationDeg,
                            )
                        ) {
                            commitSelectionTransform(activeTransform, drag.preStrokes, drag.preItems)
                        }
                        invalidate()
                    }

                    contourOrbit?.takeIf { it.pointerId == pointer }?.let { orbit ->
                        contourOrbit = null
                        if (!canceled) {
                            val changed = abs(orbit.currentYaw - orbit.startYaw) > 0.002f ||
                                abs(orbit.currentPitch - orbit.startPitch) > 0.002f
                            if (changed) {
                                if (orbit.dirty) {
                                    orbit.dirty = false
                                    renderOrbitPreview(orbit, gridStep = 2)
                                }
                                val finalDoc = orbit.document.copy(
                                    yawRad = orbit.currentYaw,
                                    pitchRad = orbit.currentPitch,
                                )
                                finalizingContourPreviews[orbit.itemId] = orbit.previewBitmap
                                saveContourAsync(orbit.startItem, finalDoc, orbit.heightmap, orbit.voxels)
                            }
                        }
                        invalidate()
                    }

                    itemDrag?.takeIf { it.pointerId == pointer }?.let { drag ->
                        cancelPendingOrbit()
                        itemDrag = null
                        if (canceled) {
                            items = drag.preItems
                            recomputeSelectionBounds()
                        } else if (drag.moved) {
                            val previous = HistorySnapshot(strokes, drag.preItems)
                            if (!commitChange(previous, strokes, items)) {
                                items = drag.preItems
                            }
                            recomputeSelectionBounds()
                        } else if (drag.mode == DragMode.MOVE) {
                            when (drag.startItem.kind) {
                                PaperItemKind.VIDEO -> playVideo(drag.startItem)
                                PaperItemKind.AUDIO -> toggleAudio(drag.startItem)
                                PaperItemKind.HANZI -> openHanziPractice(drag.startItem)
                                PaperItemKind.SONG -> openSongPractice(drag.startItem)
                                else -> Unit
                            }
                        }
                        invalidate()
                    }

                    drawing?.takeIf { it.pointerId == pointer }?.let { stroke ->
                        drawing = null
                        if (canceled) {
                            ink.cancelStroke(stroke.strokeId, event)
                        } else {
                            finishing[stroke.strokeId] = FinishingStroke(entry, DayState.of(entry.date).clearGen.get())
                            ink.finishStroke(event, pointer, stroke.strokeId)
                        }
                    }
                    washiPulling?.takeIf { it.pointerId == pointer }?.let { pull ->
                        washiPulling = null
                        if (!canceled) {
                            commitWashiStrip(pull)
                        } else {
                            invalidate()
                        }
                    }
                    erasing?.takeIf { it.pointerId == pointer }?.let { active ->
                        erasing = null
                        if (canceled) {
                            strokes = active.preEraseStrokes
                        } else if (active.erasedAny) {
                            val previous = HistorySnapshot(active.preEraseStrokes, items)
                            if (!commitChange(previous, strokes, items)) {
                                strokes = active.preEraseStrokes
                            }
                        }
                        invalidate()
                    }
                    mediaTap?.takeIf { it.pointerId == pointer }?.let { tap ->
                        mediaTap = null
                        if (!canceled) {
                            val dx = event.getX(index) - tap.downX
                            val dy = event.getY(index) - tap.downY
                            if (hypot(dx.toDouble(), dy.toDouble()) <= 8f * density) {
                                when (tap.item.kind) {
                                    PaperItemKind.VIDEO -> playVideo(tap.item)
                                    PaperItemKind.AUDIO -> toggleAudio(tap.item)
                                    PaperItemKind.HANZI -> openHanziPractice(tap.item)
                                    PaperItemKind.SONG -> openSongPractice(tap.item)
                                    PaperItemKind.CONTOUR -> {
                                        selectedItemIds = setOf(tap.item.id)
                                        selectedStrokeIndices = emptySet()
                                        recomputeSelectionBounds()
                                        activeTool = DiaryTool.SELECT
                                        updateToolbar()
                                        preloadContourAsync(tap.item)
                                        invalidate()
                                    }
                                    else -> Unit
                                }
                            }
                        }
                    }
                    if (scrolling?.pointerId == pointer) {
                        if (canceled) cancelGesture() else finishScrollingWithFling(event, pointer)
                    }
                    if (pendingDeselectPointerId == pointer) {
                        pendingDeselectPointerId = null
                        if (!canceled) clearSelection()
                    }
                    drainPendingBackgroundCommits()
                }

                MotionEvent.ACTION_CANCEL -> cancelGesture()
            }
            return true
        }

        private fun isStylusEraserButton(event: MotionEvent, tool: Int): Boolean =
            tool == MotionEvent.TOOL_TYPE_ERASER ||
                (tool == MotionEvent.TOOL_TYPE_STYLUS &&
                    (event.buttonState and (
                        MotionEvent.BUTTON_STYLUS_PRIMARY or
                            MotionEvent.BUTTON_STYLUS_SECONDARY or
                            MotionEvent.BUTTON_SECONDARY
                        )) != 0)

        private fun startTwoFingerTransform(event: MotionEvent) {
            cancelPendingOrbit()
            contourOrbit = null
            itemDrag?.let {
                items = it.preItems
                recomputeSelectionBounds()
            }
            itemDrag = null
            areaDrag = null
            lassoing = null
            washiPulling = null
            scrolling = null
            recycleVelocityTracker()
            stopFling()
            mediaTap = null
            pendingDeselectPointerId = null
            confirmingDelete = false
            liveTransform = null

            val (x1, y1) = toPaper(event.getX(0), event.getY(0))
            val (x2, y2) = toPaper(event.getX(1), event.getY(1))
            val midX = (x1 + x2) / 2f
            val midY = (y1 + y2) / 2f
            val bounds = selectionBounds
            twoFinger = TwoFingerTransform(
                pointer1Id = event.getPointerId(0),
                pointer2Id = event.getPointerId(1),
                startMidX = midX,
                startMidY = midY,
                startAngleRad = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble()),
                startDist = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat(),
                pivotX = bounds?.centerX() ?: midX,
                pivotY = bounds?.centerY() ?: midY,
                allowScale = selectionAllowsResize(),
                allowRotate = selectionAllowsRotate(),
                preStrokes = strokes,
                preItems = items,
            )
        }

        private fun finishLassoSelection(points: List<Pair<Float, Float>>) {
            if (points.size < 3) {
                clearSelection()
                return
            }
            var minX = Float.POSITIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for ((px, py) in points) {
                if (px < minX) minX = px
                if (py < minY) minY = py
                if (px > maxX) maxX = px
                if (py > maxY) maxY = py
            }
            // Paper distances; 12dp on screen is 12dp / pageScale on the paper.
            val minBox = 12f * density / pageScale
            if (maxX - minX < minBox && maxY - minY < minBox) {
                clearSelection()
                return
            }

            val hitStrokes = mutableSetOf<Int>()
            val scratch = StrokeInput()
            for (i in strokes.indices) {
                val stroke = strokes[i]
                val box = stroke.shape.computeBoundingBox()
                if (box != null && (box.xMax < minX || box.xMin > maxX || box.yMax < minY || box.yMin > maxY)) {
                    continue
                }
                val inputs = stroke.inputs
                var matched = false
                for (p in 0 until inputs.size) {
                    inputs.populate(p, scratch)
                    if (LassoGeometry.pointInPolygon(scratch.x, scratch.y, points)) {
                        matched = true
                        break
                    }
                }
                if (!matched) {
                    // Fall back to segment-segment intersection for fast strokes
                    // whose samples straddle a narrow lasso without landing inside.
                    val samples = mutableListOf<Pair<Float, Float>>()
                    for (p in 0 until inputs.size) {
                        inputs.populate(p, scratch)
                        samples.add(scratch.x to scratch.y)
                    }
                    matched = LassoGeometry.polylineIntersectsPolygon(samples, points)
                }
                if (matched) hitStrokes.add(i)
            }

            val hitItems = mutableSetOf<String>()
            for (item in items) {
                if (LassoGeometry.itemIntersectsLasso(item.x, item.y, item.width, item.height, item.rotation, points)) {
                    hitItems.add(item.id)
                }
            }

            selectedStrokeIndices = hitStrokes
            selectedItemIds = hitItems
            confirmingDelete = false
            recomputeSelectionBounds()
        }

        private fun commitSelectionTransform(
            transform: SelectionTransform,
            preStrokes: List<Stroke>,
            preItems: List<PaperItem>,
        ) {
            val pt = FloatArray(2)
            val minW = 44f * density
            val maxItemW = maxItemWidth(minW)

            // Clamp transform.scale once for the whole selection before building the matrix,
            // so item centers, item sizes, stroke points, and stroke widths share one scale.
            val resizableWidths = preItems
                .filter { it.id in selectedItemIds && !it.kind.isFixedSize }
                .map { it.width }
            val clampedScale = LassoGeometry.clampGroupScale(transform.scale, resizableWidths, minW, maxItemW)

            val matrix = Matrix()
            transform.copy(scale = clampedScale).fillMatrix(matrix)

            // First transform selected items (capping width to sheet) and measure overall group bounds.
            var groupMinX = Float.POSITIVE_INFINITY
            var groupMinY = Float.POSITIVE_INFINITY
            var groupMaxX = Float.NEGATIVE_INFINITY
            var groupMaxY = Float.NEGATIVE_INFINITY

            val prelimItems = preItems.map { item ->
                if (item.id !in selectedItemIds) return@map item
                val cx = item.x + item.width / 2f
                val cy = item.y + item.height / 2f
                pt[0] = cx
                pt[1] = cy
                matrix.mapPoints(pt)
                val itemScale = if (item.kind.isFixedSize) 1f else clampedScale
                val newW = (item.width * itemScale).coerceIn(minW, maxItemW)
                val ratio = if (item.width > 0f) newW / item.width else 1f
                val newH = if (item.kind == PaperItemKind.WASHI_TAPE) {
                    item.height
                } else {
                    (item.height * ratio).coerceAtLeast(24f * density)
                }
                val newRot = if (item.kind == PaperItemKind.CONTOUR) {
                    item.rotation
                } else {
                    LassoGeometry.normalizeAngle(item.rotation + transform.rotationDeg)
                }
                val updated = item.copy(
                    x = pt[0] - newW / 2f,
                    y = pt[1] - newH / 2f,
                    width = newW,
                    height = newH,
                    rotation = newRot,
                )
                val b = LassoGeometry.rotatedRectBounds(updated.x, updated.y, updated.width, updated.height, updated.rotation)
                if (b[0] < groupMinX) groupMinX = b[0]
                if (b[1] < groupMinY) groupMinY = b[1]
                if (b[2] > groupMaxX) groupMaxX = b[2]
                if (b[3] > groupMaxY) groupMaxY = b[3]
                updated
            }

            // Include transformed selected stroke bounds in the group bounding box.
            val scratch = StrokeInput()
            for (idx in selectedStrokeIndices) {
                val stroke = preStrokes.getOrNull(idx) ?: continue
                val inputs = stroke.inputs
                for (p in 0 until inputs.size) {
                    inputs.populate(p, scratch)
                    pt[0] = scratch.x
                    pt[1] = scratch.y
                    matrix.mapPoints(pt)
                    if (pt[0] < groupMinX) groupMinX = pt[0]
                    if (pt[1] < groupMinY) groupMinY = pt[1]
                    if (pt[0] > groupMaxX) groupMaxX = pt[0]
                    if (pt[1] > groupMaxY) groupMaxY = pt[1]
                }
            }

            val (shiftX, shiftY) = if (groupMinX.isFinite() && groupMinY.isFinite() && groupMaxX.isFinite() && groupMaxY.isFinite()) {
                LassoGeometry.computeGroupClampShift(
                    minX = groupMinX,
                    minY = groupMinY,
                    maxX = groupMaxX,
                    maxY = groupMaxY,
                    sheetWidth = pageWidth(),
                    sheetHeight = sheetHeight,
                )
            } else {
                0f to 0f
            }

            if (shiftX != 0f || shiftY != 0f) {
                matrix.postTranslate(shiftX, shiftY)
            }

            val nextItems = if (shiftX != 0f || shiftY != 0f) {
                prelimItems.map { item ->
                    if (item.id !in selectedItemIds) item else item.copy(x = item.x + shiftX, y = item.y + shiftY)
                }
            } else {
                prelimItems
            }

            val nextStrokes = preStrokes.mapIndexed { idx, stroke ->
                if (idx !in selectedStrokeIndices) stroke else transformStroke(stroke, matrix, clampedScale, transform.rotationDeg)
            }

            val previous = HistorySnapshot(preStrokes, preItems)
            if (commitChange(previous, nextStrokes, nextItems)) {
                recomputeSelectionBounds()
            }
        }

        private fun transformStroke(
            stroke: Stroke,
            matrix: Matrix,
            scale: Float,
            rotationDeg: Float,
        ): Stroke {
            val inputs = stroke.inputs
            if (inputs.isEmpty()) return stroke
            val batch = MutableStrokeInputBatch()
            batch.setNoiseSeed(inputs.getNoiseSeed())
            val scratch = StrokeInput()
            val pt = FloatArray(2)
            val rotRad = Math.toRadians(rotationDeg.toDouble()).toFloat()
            var hasPrev = false
            var prevX = 0f
            var prevY = 0f
            var prevElapsed = 0L
            for (i in 0 until inputs.size) {
                inputs.populate(i, scratch)
                pt[0] = scratch.x
                pt[1] = scratch.y
                matrix.mapPoints(pt)
                if (!pt[0].isFinite() || !pt[1].isFinite()) continue
                if (hasPrev &&
                    LassoGeometry.isDuplicateStrokeSample(
                        prevX = prevX,
                        prevY = prevY,
                        prevElapsedMillis = prevElapsed,
                        x = pt[0],
                        y = pt[1],
                        elapsedMillis = scratch.elapsedTimeMillis,
                    )
                ) {
                    continue
                }
                val orientation = if (scratch.hasOrientation) {
                    LassoGeometry.wrapOrientation(scratch.orientationRadians + rotRad)
                } else {
                    StrokeInput.NO_ORIENTATION
                }
                val unitLen = if (inputs.hasStrokeUnitLength()) {
                    scratch.strokeUnitLengthCm * scale
                } else {
                    StrokeInput.NO_STROKE_UNIT_LENGTH
                }
                scratch.update(
                    pt[0],
                    pt[1],
                    scratch.elapsedTimeMillis,
                    scratch.toolType,
                    unitLen,
                    scratch.pressure,
                    scratch.tiltRadians,
                    orientation,
                )
                batch.add(scratch)
                hasPrev = true
                prevX = pt[0]
                prevY = pt[1]
                prevElapsed = scratch.elapsedTimeMillis
            }
            if (batch.isEmpty()) return stroke
            val oldBrush = stroke.brush
            val newSize = (oldBrush.size * scale).coerceIn(1f, 200f * density)
            val newBrush = Brush.createWithColorIntArgb(
                oldBrush.family,
                oldBrush.colorIntArgb,
                newSize,
                oldBrush.epsilon,
            )
            return Stroke(newBrush, batch.toImmutable())
        }

        /** Title, 4 lyric rows, every row: the card snaps to the ruled lines so each row sits on one. */
        private fun cycleSongSize(item: PaperItem) {
            val lines = itemRenderer.songLinesFor(item, itemsStore)
            if (lines.isEmpty()) return // its file has not arrived yet
            val rule = 32f * density
            val height = SongCardSize.nextHeight(item.height, lines.size, density)
            // Rows of a rotated card cannot sit on the rules, so it keeps its place.
            val y = if (item.rotation != 0f) item.y else (Math.round(item.y / rule) * rule).coerceAtLeast(0f)
            // A rotated card grows about its new centre: shift it back if a corner would leave the sheet's
            // sides or top (the sheet grows downward on its own).
            val b = LassoGeometry.rotatedRectBounds(item.x, y, item.width, height, item.rotation)
            val shiftX = LassoGeometry.computeGroupClampShift(b[0], b[1], b[2], b[3], pageWidth(), maxOf(sheetHeight, b[3])).first
            val resized = item.copy(x = item.x + shiftX, y = y + maxOf(0f, -b[1]), height = height)
            val previous = HistorySnapshot(strokes, items)
            if (commitChange(previous, strokes, items.map { if (it.id == item.id) resized else it })) {
                itemRenderer.songScroll.remove(item.id)
                recomputeSelectionBounds()
            }
            invalidate()
        }

        private fun deleteCurrentSelection() {
            if (!hasSelection) return
            confirmingDelete = false
            if (mediaPlayback.playingAudioId in selectedItemIds) stopAudio()
            val previous = HistorySnapshot(strokes, items)
            val remainingStrokes = strokes.filterIndexed { idx, _ -> idx !in selectedStrokeIndices }
            val remainingItems = items.filterNot { it.id in selectedItemIds }
            if (commitChange(previous, remainingStrokes, remainingItems)) {
                cancelContourSavesFor(previous.items, remainingItems)
                clearSelection()
            }
            invalidate()
        }

        private fun hitTestTopHandles(
            localX: Float,
            localY: Float,
            boxRight: Float,
            boxTop: Float,
            copyCx: Float,
            minPillLeft: Float,
            minInlineLeft: Float,
            minPillTop: Float,
            distOther: Float,
        ): TopHandleAction? {
            val handleHitR = 22f * density
            if (confirmingDelete) {
                val pill = LassoGeometry.deleteConfirmPillBounds(boxRight, boxTop, density, minPillLeft, minInlineLeft, minPillTop)
                when (LassoGeometry.hitTestDeleteConfirmPill(localX, localY, pill, slopPx = 4f * density)) {
                    LassoGeometry.DeleteConfirmHit.OK -> return TopHandleAction.CONFIRM_OK
                    LassoGeometry.DeleteConfirmHit.NOT_OK -> return TopHandleAction.CONFIRM_NOT_OK
                    null -> Unit
                }
            }
            val distClose = hypot((localX - boxRight).toDouble(), (localY - boxTop).toDouble()).toFloat()
            val distCopy = hypot((localX - copyCx).toDouble(), (localY - boxTop).toDouble()).toFloat()
            val deleteCx = LassoGeometry.deleteIconCenterX(boxRight, density)
            val distDelete = if (!confirmingDelete) {
                hypot((localX - deleteCx).toDouble(), (localY - boxTop).toDouble()).toFloat()
            } else {
                Float.POSITIVE_INFINITY
            }
            if (distClose <= handleHitR && distClose <= distDelete && distClose <= distCopy && distClose <= distOther) {
                return TopHandleAction.CLOSE
            }
            if (!confirmingDelete && distDelete <= handleHitR && distDelete < distClose && distDelete <= distCopy && distDelete <= distOther) {
                return TopHandleAction.DELETE
            }
            if (distCopy <= handleHitR && distCopy < distClose && distCopy < distDelete && distCopy < distOther) {
                return TopHandleAction.COPY
            }
            return null
        }

        private fun applyTopHandleAction(action: TopHandleAction): Boolean {
            when (action) {
                TopHandleAction.CLOSE -> clearSelection()
                TopHandleAction.DELETE -> {
                    confirmingDelete = true
                    invalidate()
                }
                TopHandleAction.COPY -> {
                    confirmingDelete = false
                    // Open after this touch finishes; the dialog cancels the in-flight gesture.
                    mainHandler.post { openExportSelectionDialog(copyMode = true) }
                }
                TopHandleAction.CONFIRM_OK -> deleteCurrentSelection()
                TopHandleAction.CONFIRM_NOT_OK -> {
                    confirmingDelete = false
                    invalidate()
                }
            }
            return true
        }

        private fun handleSelectDown(pointer: Int, paperX: Float, paperY: Float): Boolean {
            val handleHitR = 22f * density
            val single = singleSelectedItem()
            if (single != null) {
                val pad = 4f * density
                val cx = single.x + single.width / 2f
                val cy = single.y + single.height / 2f
                val (localX, localY) = LassoGeometry.rotatePoint(paperX, paperY, cx, cy, -single.rotation)
                val left = single.x - pad
                val right = single.x + single.width + pad
                val top = single.y - pad
                val bottom = single.y + single.height + pad

                val distResize = if (!single.kind.isFixedSize) {
                    hypot((localX - right).toDouble(), (localY - bottom).toDouble()).toFloat()
                } else {
                    Float.POSITIVE_INFINITY
                }
                val distEdit = if (single.kind == PaperItemKind.CONTOUR) {
                    hypot((localX - left).toDouble(), (localY - top).toDouble()).toFloat()
                } else if (single.kind == PaperItemKind.SONG) {
                    hypot((localX - left).toDouble(), (localY - LassoGeometry.songSizeIconCenterY(top, density)).toDouble()).toFloat()
                } else {
                    Float.POSITIVE_INFINITY
                }
                val minPillLeft = if (single.rotation != 0f) Float.NEGATIVE_INFINITY else handleViewportLeft() + 4f * density
                val copyCx = LassoGeometry.copyIconCenterX(left, right, single.kind == PaperItemKind.CONTOUR, density)
                val minInlineLeft = maxOf(copyCx, if (single.kind == PaperItemKind.CONTOUR) left else copyCx) + 20f * density
                val minPillTop = if (single.rotation != 0f) Float.NEGATIVE_INFINITY else handleViewportTop() + 4f * density
                hitTestTopHandles(localX, localY, right, top, copyCx, minPillLeft, minInlineLeft, minPillTop, minOf(distResize, distEdit))
                    ?.let { return applyTopHandleAction(it) }

                if (confirmingDelete) {
                    confirmingDelete = false
                    invalidate()
                }

                if (distEdit <= handleHitR && distEdit <= distResize) {
                    if (single.kind == PaperItemKind.SONG) cycleSongSize(single) else openContourEditor(single)
                    return true
                }

                if (distResize <= handleHitR) {
                    itemDrag = ItemDrag(pointer, single.id, DragMode.RESIZE, paperX, paperY, single, items, pageWidth())
                    return true
                }

                // Move inside selected item (or hold to orbit selected 3D contour)
                if (localX >= single.x && localX <= single.x + single.width &&
                    localY >= single.y && localY <= single.y + single.height
                ) {
                    itemDrag = ItemDrag(pointer, single.id, DragMode.MOVE, paperX, paperY, single, items, pageWidth())
                    if (single.kind == PaperItemKind.CONTOUR) {
                        scheduleContourOrbit(pointer, single, downViewX, downViewY)
                    }
                    return true
                }
            } else if (hasSelection) {
                val bounds = selectionBounds
                if (bounds != null) {
                    val pad = 6f * density
                    val left = bounds.left - pad
                    val right = bounds.right + pad
                    val top = bounds.top - pad
                    val bottom = bounds.bottom + pad
                    val copyCx = LassoGeometry.copyIconCenterX(left, right, false, density)

                    val distResize = if (selectionAllowsResize()) {
                        hypot((paperX - right).toDouble(), (paperY - bottom).toDouble()).toFloat()
                    } else {
                        Float.POSITIVE_INFINITY
                    }

                    hitTestTopHandles(paperX, paperY, right, top, copyCx, handleViewportLeft() + 4f * density, copyCx + 20f * density, handleViewportTop() + 4f * density, distResize)
                        ?.let { return applyTopHandleAction(it) }

                    if (confirmingDelete) {
                        confirmingDelete = false
                        invalidate()
                    }

                    if (distResize <= handleHitR) {
                        areaDrag = AreaDrag(pointer, DragMode.RESIZE, paperX, paperY, RectF(bounds), strokes, items)
                        return true
                    }

                    // Move entire selected area
                    if (paperX >= bounds.left - pad && paperX <= bounds.right + pad &&
                        paperY >= bounds.top - pad && paperY <= bounds.bottom + pad
                    ) {
                        areaDrag = AreaDrag(pointer, DragMode.MOVE, paperX, paperY, RectF(bounds), strokes, items)
                        return true
                    }
                }
            }

            // Hit-test items top-most first (accounting for rotation)
            val hit = topItemAt(paperX, paperY)
            if (hit != null) {
                selectedItemIds = setOf(hit.id)
                selectedStrokeIndices = emptySet()
                recomputeSelectionBounds()
                itemDrag = ItemDrag(pointer, hit.id, DragMode.MOVE, paperX, paperY, hit, items, pageWidth())
                if (hit.kind == PaperItemKind.CONTOUR) {
                    preloadContourAsync(hit)
                }
                invalidate()
                return true
            }

            return false
        }

        /** The top-most item under a paper point, rotation included. */
        private fun topItemAt(paperX: Float, paperY: Float): PaperItem? = items.lastOrNull { item ->
            val (lx, ly) = LassoGeometry.rotatePoint(paperX, paperY, item.x + item.width / 2f, item.y + item.height / 2f, -item.rotation)
            lx >= item.x && lx <= item.x + item.width && ly >= item.y && ly <= item.y + item.height
        }

        private fun findPlayableHit(paperX: Float, paperY: Float): PaperItem? =
            items.lastOrNull { item ->
                val cx = item.x + item.width / 2f
                val cy = item.y + item.height / 2f
                val (lx, ly) = LassoGeometry.rotatePoint(paperX, paperY, cx, cy, -item.rotation)
                when (item.kind) {
                    PaperItemKind.AUDIO -> {
                        val playCx = item.x + 26f * density
                        val playCy = item.y + item.height / 2f
                        hypot((lx - playCx).toDouble(), (ly - playCy).toDouble()) <= 24f * density
                    }

                    PaperItemKind.VIDEO -> {
                        hypot((lx - cx).toDouble(), (ly - cy).toDouble()) <= 28f * density
                    }

                    PaperItemKind.HANZI, PaperItemKind.CONTOUR, PaperItemKind.SONG -> {
                        lx >= item.x && lx <= item.x + item.width &&
                            ly >= item.y && ly <= item.y + item.height
                    }

                    else -> false
                }
            }

        private fun applyItemDrag(drag: ItemDrag, dx: Float, dy: Float) {
            val base = drag.startItem
            val onSheet = sheetClamp(drag.sheetW)
            val updated = when (drag.mode) {
                DragMode.MOVE -> onSheet(base.copy(x = base.x + dx, y = base.y + dy))

                DragMode.RESIZE -> {
                    val minW = 44f * density
                    val maxW = maxItemWidth(minW, drag.sheetW)
                    val resized = LassoGeometry.resizeRotatedRect(
                        x = base.x,
                        y = base.y,
                        width = base.width,
                        height = base.height,
                        rotationDeg = base.rotation,
                        dx = dx,
                        dy = dy,
                        minWidth = minW,
                        maxWidth = maxW,
                        lockAspect = base.kind != PaperItemKind.WASHI_TAPE,
                    )
                    onSheet(base.copy(x = resized[0], y = resized[1], width = resized[2], height = resized[3]))
                }
            }
            items = drag.preItems.map { if (it.id == drag.itemId) updated else it }
            invalidate()
        }

        private fun keepOnSheet(item: PaperItem): PaperItem = sheetClamp()(item)

        /** Snapshot of the sheet size taken here (main thread), for clamping items built on a worker. */
        fun sheetClamp(sheetW: Float = pageWidth()): (PaperItem) -> PaperItem {
            val sheetH = sheetHeight
            return { item ->
                val (x, y) = LassoGeometry.clampRotatedItemToSheet(
                    item.x, item.y, item.width, item.height, item.rotation, sheetW, sheetH,
                )
                item.copy(x = x, y = y)
            }
        }

        private fun maxItemWidth(minW: Float, sheetW: Float = pageWidth()): Float = (sheetW - 16f * density).coerceAtLeast(minW)

        fun cancelGesture() {
            pendingHistoryAction = null
            cancelPendingOrbit()
            if (contourOrbit != null) {
                contourOrbit = null
                invalidate()
            }
            drawing?.let { ink.cancelStroke(it.strokeId) }
            drawing = null
            if (washiPulling != null) {
                washiPulling = null
                invalidate()
            }
            erasing?.let {
                strokes = it.preEraseStrokes
                invalidate()
            }
            erasing = null
            itemDrag?.let {
                items = it.preItems
                recomputeSelectionBounds()
                invalidate()
            }
            itemDrag = null
            if (pageGesture != null) {
                finishPageGesture()
            }
            if (areaDrag != null || twoFinger != null || lassoing != null || liveTransform != null) {
                areaDrag = null
                twoFinger = null
                lassoing = null
                liveTransform = null
                invalidate()
            }
            mediaTap = null
            pendingDeselectPointerId = null
            stopFling()
            recycleVelocityTracker()
            scrolling?.let {
                offset = it.startOffset.coerceIn(minOf(minOffset(), it.startOffset), maxOf(maxOffset(), it.startOffset))
                invalidate()
            }
            scrolling = null
            drainPendingBackgroundCommits()
        }

        private fun isFlinging(): Boolean = activeFling != null

        private fun startScrolling(pointerId: Int, downX: Float, downY: Float, event: MotionEvent) {
            stopFling()
            val (paperX, paperY) = toPaper(downX, downY)
            val song = topItemAt(paperX, paperY)?.takeIf {
                it.kind == PaperItemKind.SONG && SongCardSize.mode(it.height, density) == SongCardSize.Mode.COMPACT &&
                    itemRenderer.songMaxScroll(it, itemsStore) > 0f
            }
            scrolling = Scrolling(pointerId, downX, downY, offset, song?.id, song?.let { itemRenderer.songScroll[it.id] } ?: 0f)
            lastScrollMoveEventTimeMs = event.eventTime
            recycleVelocityTracker()
            velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
        }

        private fun finishScrollingWithFling(event: MotionEvent, pointerId: Int) {
            val inSong = scrolling?.songId != null
            scrolling = null
            if (inSong) recycleVelocityTracker()
            val tracker = velocityTracker
            velocityTracker = null
            if (tracker == null) return
            try {
                // Do not feed ACTION_UP into VelocityTracker: release events often repeat the
                // final coordinate with a later timestamp and dilute the flick velocity.
                val releaseGapMs = event.eventTime - lastScrollMoveEventTimeMs
                if (releaseGapMs <= KineticScroller.RELEASE_STOPPED_GAP_MS) {
                    tracker.computeCurrentVelocity(1000, maxFlingVelocity)
                    mapBuf[0] = tracker.getXVelocity(pointerId)
                    mapBuf[1] = tracker.getYVelocity(pointerId)
                    updatePageMatrix()
                    pageInverse.mapVectors(mapBuf)
                    val velocityY = mapBuf[1]
                    if (abs(velocityY) * pageScale >= minFlingVelocity) {
                        startFling(-velocityY * pageScale)
                    }
                }
            } finally {
                tracker.recycle()
            }
        }

        /** [velocityY] is screen speed along the page; the glide covers the same screen distance at any zoom. */
        private fun startFling(velocityY: Float) {
            val spec = KineticScroller.createFling(
                startOffset = offset,
                velocityPxPerSec = velocityY,
                minOffset = minOf(minOffset(), offset),
                maxOffset = maxOf(maxOffset(), offset),
                pixelsPerInch = density * 160f,
                startTimeNanos = System.nanoTime(),
            ) ?: return
            stopFling()
            activeFling = spec.copy(totalDistance = spec.totalDistance / pageScale)
            Choreographer.getInstance().postFrameCallback(flingFrameCallback)
        }

        private fun stepFling(frameTimeNanos: Long) {
            val spec = activeFling ?: return
            val (nextOffset, finished) = spec.offsetAt(frameTimeNanos)
            offset = nextOffset
            keepPageOnScreen()
            invalidate()
            if (finished) {
                activeFling = null
            } else {
                Choreographer.getInstance().postFrameCallback(flingFrameCallback)
            }
        }

        private fun stopFling() {
            if (activeFling != null) {
                activeFling = null
                Choreographer.getInstance().removeFrameCallback(flingFrameCallback)
            }
        }

        private fun recycleVelocityTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        private fun cancelPendingOrbit() {
            pendingOrbitRunnable?.let { removeCallbacks(it) }
            pendingOrbitRunnable = null
        }

        /** The document of a save that has not landed yet, when its terrain is already built (orbit saves or preloaded). */
        private fun pendingPreloaded(item: PaperItem): PreloadedContour? {
            val pending = contourRegistry.pendingDoc(currentDate to item.id) as? PendingContour ?: return null
            return pending.heightmap?.let { PreloadedContour(pending.document, it, pending.voxels) }
                ?: pendingPreloadedContours[PreloadKey(item.id, pending.token)]
        }

        private fun cachedPreloaded(item: PaperItem): PreloadedContour? =
            if (contourRegistry.pendingDoc(currentDate to item.id) is PendingContour) pendingPreloaded(item) else preloadedContours[item.ref]

        private fun preloadContourAsync(item: PaperItem, onLoaded: ((PreloadedContour) -> Unit)? = null) {
            val store = itemsStore
            val capturedDate = currentDate
            val capturedSeq = loadSeq
            val pendingDoc = contourRegistry.pendingDoc(capturedDate to item.id) as? PendingContour
            if (pendingDoc != null) {
                // A newer, unsaved edit exists: start from it, never from the old file or cache.
                pendingPreloaded(item)?.let { onLoaded?.invoke(it); return }
                val key = PreloadKey(item.id, pendingDoc.token)
                val waiters = preloadWaiters[key]
                if (waiters != null) {
                    onLoaded?.let { waiters.add(it) }
                    return
                }
                preloadWaiters[key] = mutableListOf<(PreloadedContour) -> Unit>().also { list -> onLoaded?.let { list.add(it) } }
                ioExecutor.execute {
                    val hm = ContourTerrainEngine.buildHeightmap(pendingDoc.document.strokes)
                    val vox = if (pendingDoc.document.style == ContourRenderStyle.BLOCK) {
                        ContourTerrainEngine.quantizeForBlocks(hm)
                    } else {
                        null
                    }
                    val loaded = PreloadedContour(pendingDoc.document, hm, vox)
                    post {
                        if (loadSeq != capturedSeq || itemsStore !== store) return@post
                        val list = preloadWaiters.remove(key).orEmpty()
                        if (!contourRegistry.isActive(capturedDate to item.id, pendingDoc.token)) return@post
                        pendingPreloadedContours[key] = loaded
                        list.forEach { it(loaded) }
                    }
                }
                return
            }
            preloadedContours[item.ref]?.let { cached ->
                onLoaded?.invoke(cached)
                return
            }
            val key = PreloadKey(item.ref, 0L)
            val waiters = preloadWaiters[key]
            if (waiters != null) {
                onLoaded?.let { waiters.add(it) }
                return
            }
            preloadWaiters[key] = mutableListOf<(PreloadedContour) -> Unit>().also { list -> onLoaded?.let { list.add(it) } }
            ioExecutor.execute {
                val doc = store.readContour(item)
                val loaded = doc?.let {
                    val hm = ContourTerrainEngine.buildHeightmap(it.strokes)
                    val vox = if (it.style == ContourRenderStyle.BLOCK) ContourTerrainEngine.quantizeForBlocks(hm) else null
                    PreloadedContour(it, hm, vox)
                }
                post {
                    if (loadSeq != capturedSeq || itemsStore !== store) return@post
                    val list = preloadWaiters.remove(key).orEmpty()
                    if (loaded == null) return@post
                    preloadedContours[item.ref] = loaded
                    list.forEach { it(loaded) }
                }
            }
        }

        private fun scheduleContourOrbit(pointer: Int, item: PaperItem, rawX: Float, rawY: Float) {
            cancelPendingOrbit()
            preloadContourAsync(item)
            val itemId = item.id
            val runnable = Runnable {
                pendingOrbitRunnable = null
                val drag = itemDrag ?: return@Runnable
                if (!isAttachedToWindow || drag.pointerId != pointer || drag.itemId != itemId || drag.moved || twoFinger != null) {
                    return@Runnable
                }
                val currentItem = items.firstOrNull { it.id == itemId } ?: return@Runnable
                val cached = cachedPreloaded(currentItem)
                if (cached != null) {
                    startContourOrbit(pointer, currentItem, rawX, rawY, cached)
                } else {
                    preloadContourAsync(currentItem) { loaded ->
                        val activeDrag = itemDrag
                        val latestItem = items.firstOrNull { it.id == itemId }
                        if (isAttachedToWindow &&
                            latestItem != null &&
                            activeDrag != null &&
                            activeDrag.pointerId == pointer &&
                            activeDrag.itemId == itemId &&
                            !activeDrag.moved &&
                            twoFinger == null &&
                            contourOrbit == null
                        ) {
                            startContourOrbit(pointer, latestItem, rawX, rawY, loaded)
                        }
                    }
                }
            }
            pendingOrbitRunnable = runnable
            postDelayed(runnable, 220L)
        }

        private fun startContourOrbit(
            pointer: Int,
            item: PaperItem,
            rawX: Float,
            rawY: Float,
            loaded: PreloadedContour,
        ) {
            itemDrag = null
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val previewBmp = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
            val previewCanvas = Canvas(previewBmp)
            val orbit = ContourOrbit(
                pointerId = pointer,
                itemId = item.id,
                startItem = item,
                downRawX = rawX,
                downRawY = rawY,
                startYaw = loaded.document.yawRad,
                startPitch = loaded.document.pitchRad,
                currentYaw = loaded.document.yawRad,
                currentPitch = loaded.document.pitchRad,
                document = loaded.document,
                heightmap = loaded.heightmap,
                voxels = loaded.voxels,
                previewBitmap = previewBmp,
                previewCanvas = previewCanvas,
            )
            renderOrbitPreview(orbit, gridStep = 2)
            contourOrbit = orbit
            invalidate()
        }

        private fun renderOrbitPreview(orbit: ContourOrbit, gridStep: Int = 1) {
            orbit.previewBitmap.eraseColor(Color.TRANSPARENT)
            val previewDoc = orbit.document.copy(
                yawRad = orbit.currentYaw,
                pitchRad = orbit.currentPitch,
            )
            Contour3DRenderer.draw(
                canvas = orbit.previewCanvas,
                document = previewDoc,
                width = orbit.previewBitmap.width.toFloat(),
                height = orbit.previewBitmap.height.toFloat(),
                heightmap = orbit.heightmap,
                voxels = orbit.voxels,
                gridStep = gridStep,
            )
        }

        fun undo() {
            when (
                DayRouting.historyActionWhileFinishing(
                    isRedo = false,
                    hasFinishingOnCurrentDate = finishing.values.any { it.entry.date == entry.date },
                )
            ) {
                FinishingHistoryAction.EXECUTE_NOW -> Unit
                FinishingHistoryAction.QUEUE_FOR_FINISH -> {
                    pendingHistoryAction = HistoryAction.UNDO
                    return
                }
                FinishingHistoryAction.DROP -> return
            }
            val previous = undoStack.removeLastOrNull() ?: return
            val current = HistorySnapshot(strokes, items)
            if (save(previous.strokes, previous.items)) {
                cancelContourSavesFor(current.items, previous.items)
                pushHistory(redoStack, current)
                clearSelection()
                updateHistoryButtons()
            } else {
                undoStack.addLast(previous)
            }
        }

        fun redo() {
            when (
                DayRouting.historyActionWhileFinishing(
                    isRedo = true,
                    hasFinishingOnCurrentDate = finishing.values.any { it.entry.date == entry.date },
                )
            ) {
                FinishingHistoryAction.EXECUTE_NOW -> Unit
                FinishingHistoryAction.QUEUE_FOR_FINISH -> {
                    pendingHistoryAction = HistoryAction.REDO
                    return
                }
                FinishingHistoryAction.DROP -> {
                    // A finishing stroke clears redoStack when it lands, so queuing REDO is always a no-op; drop it.
                    return
                }
            }
            val next = redoStack.removeLastOrNull() ?: return
            val current = HistorySnapshot(strokes, items)
            if (save(next.strokes, next.items)) {
                cancelContourSavesFor(current.items, next.items)
                pushHistory(undoStack, current)
                clearSelection()
                updateHistoryButtons()
            } else {
                redoStack.addLast(next)
            }
        }

        fun hasItem(id: String): Boolean = items.any { it.id == id }

        fun clearDay() {
            pendingHistoryAction = null
            val state = DayState.of(currentDate)
            // Clear and bump generation + diskRev in ONE critical section so off-sheet writes are discarded
            // and other sheets showing this date reload.
            val cleared = state.lock.withLock {
                val ok = saveSync(emptyList(), emptyList(), allowUnreadable = true)
                if (DayRouting.shouldBumpClearGen(ok)) {
                    state.clearGen.incrementAndGet()
                    state.diskRev.incrementAndGet()
                    state.inkWriteFailed.set(false)
                    state.itemsWriteFailed.set(false)
                }
                ok
            }
            if (!cleared) return
            offset = 0f
            sheetHeight = height * 2f
            resetPageView()
            loadSeq++
            cancelPendingHanziPick()
            loading = false
            loadedDiskItemRevision = state.diskRev.get()
            readable = true
            stopAudio()
            val storeToClear = itemsStore
            storeToClear.clearCache()
            preloadWaiters.clear()
            pendingPreloadedContours.clear()
            preloadedContours.clear()
            finalizingContourPreviews.clear()
            contourRegistry.clearDate(currentDate)
            pendingBackgroundCommits.forEach { it.targetStore.clearPendingImport(it.item.ref) }
            pendingBackgroundCommits.clear()
            cancelGesture()
            finishing.entries.removeAll { it.value.entry.date == currentDate }
            clearSelection()
            undoStack.clear()
            redoStack.clear()
            updateHistoryButtons()
            notifyAttachedSheetsDiskChanged(currentDate)
            CloudflareSyncManager.markDayDirty(context, currentDate, deleted = true)
            DiaryActivity.notifyDayWritten()
            // Prune with an EMPTY retained set so in-flight jobs keep their protected files
            pruneUnusedMediaAsync(storeToClear, emptySet())
        }

        private fun eraseSegment(x0: Float, y0: Float, x1: Float, y1: Float) {
            val active = erasing ?: return
            if (strokes.isEmpty()) return
            val radius = brushes.eraserRadiusPx
            val eraserArea = if (x0 == x1 && y0 == y1) {
                ImmutableParallelogram.fromCenterAndDimensions(ImmutableVec(x0, y0), radius * 2f, radius * 2f)
            } else {
                val segment = ImmutableSegment(ImmutableVec(x0, y0), ImmutableVec(x1, y1))
                ImmutableParallelogram.fromSegmentAndPadding(segment, radius)
            }
            val remaining = strokes.filterNot { stroke ->
                eraserArea.intersects(stroke.shape, AffineTransform.IDENTITY)
            }
            if (remaining.size != strokes.size) {
                strokes = remaining
                active.erasedAny = true
            }
        }

        private fun commitChange(
            previous: HistorySnapshot,
            nextStrokes: List<Stroke>,
            nextItems: List<PaperItem>,
            showError: Boolean = true,
        ): Boolean {
            if (!save(nextStrokes, nextItems, showError = showError)) return false
            pushHistory(undoStack, previous)
            redoStack.clear()
            updateHistoryButtons()
            return true
        }

        private fun pushHistory(stack: ArrayDeque<HistorySnapshot>, snapshot: HistorySnapshot) {
            if (stack.size >= MAX_HISTORY) stack.removeFirst()
            stack.addLast(snapshot)
        }

        private fun save(
            nextStrokes: List<Stroke>,
            nextItems: List<PaperItem>,
            showError: Boolean = true,
        ): Boolean {
            if (!readable) return false
            val capturedEntry = entry
            val capturedStore = itemsStore
            touchedSinceLoad = true
            val state = DayState.of(capturedEntry.date)
            val startGen = state.clearGen.get()
            val prevStrokes = persistedStrokes
            val prevItems = persistedItems
            val writeStrokes = nextStrokes !== prevStrokes
            val writeItems = nextItems !== prevItems
            persistedStrokes = nextStrokes
            persistedItems = nextItems
            strokes = nextStrokes
            items = nextItems
            keepPageOnScreen()
            invalidate()

            if (writeStrokes || writeItems || state.inkWriteFailed.get() || state.itemsWriteFailed.get()) {
                entryWriteExecutor.execute {
                    try {
                        var wrote = false
                        state.lock.withLock {
                            if (state.clearGen.get() != startGen) return@execute
                            val doInk = writeStrokes || state.inkWriteFailed.getAndSet(false)
                            val doItems = writeItems || state.itemsWriteFailed.getAndSet(false)
                            if (doInk) {
                                capturedEntry.write(nextStrokes)
                            }
                            if (doItems) {
                                try {
                                    capturedStore.write(nextItems)
                                } catch (error: Exception) {
                                    if (doInk) {
                                        runCatching { capturedEntry.write(prevStrokes) }
                                        state.inkWriteFailed.set(true)
                                    }
                                    state.itemsWriteFailed.set(true)
                                    throw error
                                }
                            }
                            wrote = doInk || doItems
                        }
                        if (wrote) {
                            CloudflareSyncManager.markDayDirty(
                                context,
                                capturedEntry.date,
                                deleted = nextStrokes.isEmpty() && nextItems.isEmpty(),
                            )
                            mainHandler.post { DiaryActivity.notifyDayWritten() }
                        }
                    } catch (error: Exception) {
                        if (state.clearGen.get() == startGen) {
                            if (writeStrokes) state.inkWriteFailed.set(true)
                            if (writeItems) state.itemsWriteFailed.set(true)
                            mainHandler.post {
                                if (state.clearGen.get() == startGen) {
                                    showEntryError(R.string.ink_save_failed, error, showToast = showError)
                                }
                            }
                        }
                    }
                }
            }
            return true
        }

        private fun saveSync(
            nextStrokes: List<Stroke>,
            nextItems: List<PaperItem>,
            allowUnreadable: Boolean = false,
            showError: Boolean = true,
        ): Boolean {
            if (!readable && !allowUnreadable) return false
            val state = DayState.of(entry.date)
            val previousStrokes = persistedStrokes
            var inkWritten = false
            try {
                state.lock.withLock {
                    if (allowUnreadable || nextStrokes !== previousStrokes) {
                        entry.write(nextStrokes)
                        inkWritten = true
                    }
                    if (allowUnreadable || nextItems !== persistedItems) {
                        try {
                            itemsStore.write(nextItems)
                        } catch (error: Exception) {
                            if (inkWritten) {
                                val rolledBack = runCatching { entry.write(previousStrokes) }.isSuccess
                                if (rolledBack) inkWritten = false
                            }
                            throw error
                        }
                        persistedItems = nextItems
                    }
                    if (inkWritten) {
                        persistedStrokes = nextStrokes
                    }
                }
                strokes = nextStrokes
                items = nextItems
                invalidate()
                return true
            } catch (error: Exception) {
                if (inkWritten) persistedStrokes = nextStrokes
                strokes = persistedStrokes
                items = persistedItems
                invalidate()
                showEntryError(R.string.ink_save_failed, error, showToast = showError)
                return false
            }
        }

        private fun showEntryError(message: Int, error: Exception, showToast: Boolean = true) {
            Log.e("DiaryInk", context.getString(message), error)
            if (showToast) {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }

        // A pan along the page shifts which offsets show its ends, so the scroll bounds move with it.
        private fun maxOffset(): Float {
            contentExtent() // grows sheetHeight if the content changed since the last frame
            return (sheetHeight - height).coerceAtLeast(0f) + scrollSlack() + panAlongPage()
        }
        private fun minOffset() = -scrollSlack() + panAlongPage()

        private fun panAlongPage(): Float =
            if (isPageTransformed()) LassoGeometry.panAlongPage(pagePanX, pagePanY, pageScale, pageRotation) else 0f

        // Zoomed in or turned sideways, less paper fits on screen; let one finger scroll to the page's ends.
        private fun scrollSlack(): Float =
            if (isPageTransformed()) LassoGeometry.pageScrollSlack(width.toFloat(), height.toFloat(), pageScale, pageRotation) else 0f
    }

    private data class PreloadKey(val idOrRef: String, val token: Long)

    /** Entry point for code outside the sheet (sync) to make open sheets reload a day from disk. */
    internal object DiskEvents {
        fun dayChanged(date: LocalDate) = notifyAttachedSheetsDiskChanged(date)

        private fun showing(date: LocalDate) = attachedSheets.filter { it.isAttachedToWindow && it.currentDate == date }

        /** Main thread. Whether every sheet showing [date] holds nothing that is not on disk. */
        fun mayReplaceOpenDay(date: LocalDate): Boolean = showing(date).all { it.settledForSync() }

        /** Main thread. If still settled, freezes those sheets so no touch lands before [releaseOpenDay]. */
        fun claimOpenDay(date: LocalDate): Boolean {
            val sheets = showing(date)
            if (!sheets.all { it.settledForSync() }) return false
            sheets.forEach { it.syncFrozen = true }
            return true
        }

        /** Main thread. Unfreezes and reloads, whether or not the write happened. */
        fun releaseOpenDay(date: LocalDate) {
            for (sheet in attachedSheets.toList()) {
                if (!sheet.syncFrozen) continue
                sheet.syncFrozen = false
                if (sheet.currentDate != date || sheet.isSwitchingDate) continue
                sheet.mediaPlayback.release()
                // dayChanged has usually started the reload already; start one only if the write failed.
                if (!sheet.paper.loading) sheet.paper.startLoad()
            }
        }
    }

    private companion object {
        const val MAX_HISTORY = 50
        val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "DiaryMediaIO").apply { isDaemon = true }
        }
        val entryWriteExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "DiaryEntryIO").apply { isDaemon = true }
        }
        val contourRegistry = ContourSaveRegistry<PendingDoc>()


        val nextContourToken = AtomicLong(1L)

        fun finishContourToken(key: Pair<LocalDate, String>?, token: Long?): Boolean =
            contourRegistry.finish(key, token)

        fun cancelContourSave(date: LocalDate, itemId: String) = contourRegistry.cancel(date, itemId)

        val attachedSheets = mutableSetOf<InkSheet>()

        fun notifyAttachedSheetsDiskChanged(date: LocalDate) {
            for (sheet in attachedSheets.toList()) {
                if (sheet.isAttachedToWindow && sheet.currentDate == date) {
                    sheet.paper.syncDiskItemUpdatesIfNeeded()
                }
            }
        }

        fun deleteMediaFileIfBacked(store: PaperItemsStore, item: PaperItem) {
            if (item.kind.isMediaBacked) {
                runCatching { store.mediaFile(item).delete() }
            }
        }

        fun failureToastForCommit(existingItemId: String?, item: PaperItem): Int = when {
            item.kind == PaperItemKind.SONG -> R.string.song_save_failed
            existingItemId != null -> R.string.contour_save_failed
            item.kind == PaperItemKind.STICKER || item.kind == PaperItemKind.HANZI -> R.string.ink_save_failed
            else -> R.string.media_import_failed
        }

        const val MIN_PAGE_SCALE = 0.5f
        const val MAX_PAGE_SCALE = 4f

    }
}
