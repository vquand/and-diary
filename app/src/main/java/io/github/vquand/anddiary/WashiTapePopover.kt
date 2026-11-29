package io.github.vquand.anddiary

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor") // Constructed programmatically by InkSheet.
internal class WashiTapePopover(
    context: Context,
    private val storeProvider: () -> PaperItemsStore,
    private val prefs: WashiTapePrefs,
    private val onSelectRoll: (WashiTapeSpec) -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private var palette = DiarySettings.palette(context)
    private val dividers = mutableListOf<View>()
    private val mutedLabels = mutableListOf<TextView>()
    private val rollRows = mutableListOf<RollRowViews>()
    private val widthRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val edgeRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val listContainer = LinearLayout(context).apply { orientation = VERTICAL }

    private val titleView = TextView(context).apply {
        setText(R.string.washi_title)
        setTextColor(palette.text)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        paint.isFakeBoldText = true
    }
    private val hintView = TextView(context).apply {
        setText(R.string.washi_pull_hint)
        setTextColor(palette.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        mutedLabels.add(this)
    }

    private data class RollRowViews(
        val spec: WashiTapeSpec,
        val container: LinearLayout,
        val containerBg: GradientDrawable,
        val title: TextView,
        val badge: TextView?,
        val badgeBg: GradientDrawable?,
        val preview: WashiStripPreviewView,
    )

    private data class ChipViews<T>(
        val value: T,
        val label: TextView,
        val bg: GradientDrawable,
    )

    private val popoverBg = GradientDrawable().apply {
        cornerRadius = 10f * density
    }
    private val widthChips = mutableListOf<ChipViews<Float>>()
    private val edgeChips = mutableListOf<ChipViews<WashiEdgeStyle>>()

    init {
        orientation = VERTICAL
        isClickable = true
        elevation = 8f * density
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = popoverBg

        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(2)
        })
        addView(hintView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val scroll = ScrollView(context).apply {
            addView(listContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        val maxScrollHeight = (resources.displayMetrics.heightPixels * 0.42f).roundToInt()
        val scrollHeight = minOf(dp(260), maxScrollHeight).coerceAtLeast(dp(140))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, scrollHeight))

        addView(divider(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // Tape width presets + edge style row
        addView(sectionLabel(R.string.washi_width), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        addView(widthRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        addView(sectionLabel(R.string.washi_edge), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        addView(edgeRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        buildControls()
        applyPaletteDrawables()
        refreshControls()
    }

    fun refresh() {
        if (rollRows.isEmpty()) rebuildRolls()
        refreshRowSelections()
        refreshControls()
    }

    fun applyPalette(next: DiaryPalette) {
        palette = next
        applyPaletteDrawables()
        titleView.setTextColor(palette.text)
        for (view in dividers) view.setBackgroundColor(palette.rule)
        for (label in mutedLabels) label.setTextColor(palette.muted)
        refreshRowSelections()
        refreshControls()
    }

    private fun applyPaletteDrawables() {
        popoverBg.setColor(palette.paper)
        popoverBg.setStroke(dp(1), palette.rule)
    }

    private fun rebuildRolls() {
        listContainer.removeAllViews()
        rollRows.clear()
        val store = storeProvider()
        for (spec in store.washiCatalog.tapes) {
            val row = buildRollRow(spec, store)
            rollRows.add(row)
            listContainer.addView(row.container, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
        refreshRowSelections()
    }

    private fun buildRollRow(spec: WashiTapeSpec, store: PaperItemsStore): RollRowViews {
        val title = TextView(context).apply {
            text = spec.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(palette.text)
        }
        var badgeBg: GradientDrawable? = null
        val badge = if (spec.hasTransparency) {
            badgeBg = GradientDrawable().apply { cornerRadius = 6f * density }
            TextView(context).apply {
                setText(R.string.washi_transparent_badge)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(palette.muted)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = badgeBg
            }
        } else {
            null
        }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (badge != null) addView(badge)
        }
        val preview = WashiStripPreviewView(context, spec.id, spec.hasTransparency, prefs.edgeStyle).apply {
            val cached = store.cachedWashiBitmap(spec.id)
            if (cached != null) {
                setTileBitmap(cached)
            } else {
                store.loadWashiBitmapAsync(spec.id) { bmp -> setTileBitmap(bmp) }
            }
        }
        val containerBg = GradientDrawable().apply { cornerRadius = 8f * density }
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            isClickable = true
            contentDescription = spec.description.ifBlank { spec.label }
            setPadding(dp(8), dp(6), dp(8), dp(8))
            background = containerBg
            addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            })
            addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, dp(42)))
            setOnClickListener {
                prefs.selectedTapeId = spec.id
                refreshRowSelections()
                onSelectRoll(spec)
            }
        }
        return RollRowViews(spec, container, containerBg, title, badge, badgeBg, preview)
    }

    private fun refreshRowSelections() {
        val selectedId = prefs.selectedTapeId
        val edgeStyle = prefs.edgeStyle
        for (row in rollRows) {
            val selected = row.spec.id == selectedId
            row.containerBg.setColor(if (selected) palette.wash else palette.paperSoft)
            row.containerBg.setStroke(dp(1), if (selected) palette.accent else palette.rule)
            row.title.setTextColor(if (selected) palette.accent else palette.text)
            row.title.paint.isFakeBoldText = selected
            row.badge?.setTextColor(palette.muted)
            row.badgeBg?.setStroke(dp(1), palette.rule)
            row.preview.edgeStyle = edgeStyle
        }
    }

    private fun buildControls() {
        WashiTapePrefs.WIDTH_PRESETS_DP.forEachIndexed { idx, preset ->
            val bg = GradientDrawable().apply { cornerRadius = 6f * density }
            val chip = TextView(context).apply {
                text = context.getString(R.string.washi_width_dp, preset.roundToInt())
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                isClickable = true
                background = bg
                setOnClickListener {
                    prefs.widthDp = preset
                    refreshControls()
                }
            }
            widthChips.add(ChipViews(preset, chip, bg))
            widthRow.addView(chip, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < WashiTapePrefs.WIDTH_PRESETS_DP.lastIndex) marginEnd = dp(6)
            })
        }

        WashiEdgeStyle.entries.forEachIndexed { idx, style ->
            val bg = GradientDrawable().apply { cornerRadius = 6f * density }
            val chip = TextView(context).apply {
                setText(style.labelRes)
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                isClickable = true
                background = bg
                setOnClickListener {
                    prefs.edgeStyle = style
                    refreshRowSelections()
                    refreshControls()
                }
            }
            edgeChips.add(ChipViews(style, chip, bg))
            edgeRow.addView(chip, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < WashiEdgeStyle.entries.lastIndex) marginEnd = dp(6)
            })
        }
    }

    private fun refreshControls() {
        val currentWidth = prefs.widthDp
        for (chip in widthChips) {
            styleChip(chip, active = abs(currentWidth - chip.value) < 1f)
        }
        val currentEdge = prefs.edgeStyle
        for (chip in edgeChips) {
            styleChip(chip, active = chip.value == currentEdge)
        }
    }

    private fun <T> styleChip(chip: ChipViews<T>, active: Boolean) {
        chip.label.setTextColor(if (active) palette.accent else palette.text)
        chip.label.paint.isFakeBoldText = active
        chip.bg.setColor(if (active) palette.wash else palette.paper)
        chip.bg.setStroke(dp(1), if (active) palette.accent else palette.rule)
    }

    private fun sectionLabel(resId: Int) = TextView(context).apply {
        setText(resId)
        setTextColor(palette.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        mutedLabels.add(this)
    }

    private fun divider() = View(context).apply {
        setBackgroundColor(palette.rule)
        dividers.add(this)
    }

    private fun dp(value: Int) = (value * density).roundToInt()
}

@SuppressLint("ViewConstructor") // Constructed programmatically by WashiTapePopover.
internal class WashiStripPreviewView(
    context: Context,
    private val tapeId: String,
    private val hasTransparency: Boolean,
    edgeStyle: WashiEdgeStyle,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DiaryPalette.LIGHT.paper
        style = Paint.Style.FILL
    }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DiaryPalette.LIGHT.rule
        strokeWidth = 1f * density
    }
    private val stripRect = RectF()
    private val washiPath = Path()
    private val washiMatrix = Matrix()
    private val washiPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val washiEdgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22302e29
        style = Paint.Style.STROKE
        strokeWidth = 0.7f * density
    }
    private var tileBitmap: Bitmap? = null
    private var tileShader: BitmapShader? = null

    var edgeStyle: WashiEdgeStyle = edgeStyle
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    fun setTileBitmap(bitmap: Bitmap?) {
        if (tileBitmap !== bitmap) {
            tileBitmap = bitmap
            tileShader = bitmap?.let { BitmapShader(it, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP) }
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Paint light ivory paper with horizontal guide lines so transparent tape areas show clearly.
        canvas.drawRoundRect(0f, 0f, w, h, 6f * density, 6f * density, fillPaint)
        canvas.drawLine(0f, h * 0.35f, w, h * 0.35f, rulePaint)
        canvas.drawLine(0f, h * 0.70f, w, h * 0.70f, rulePaint)

        val bmp = tileBitmap ?: return
        val shader = tileShader ?: return
        val padX = 6f * density
        val padY = 4f * density
        stripRect.set(padX, padY, (w - padX).coerceAtLeast(padX + 12f * density), (h - padY).coerceAtLeast(padY + 12f * density))
        PaperItemRenderer.drawWashiStrip(
            canvas = canvas,
            bounds = stripRect,
            bitmap = bmp,
            edgeStyle = edgeStyle,
            seed = WashiTapeGeometry.edgeSeed(tapeId),
            density = density,
            outPath = washiPath,
            shaderPaint = washiPaint,
            edgePaint = washiEdgeStroke,
            matrix = washiMatrix,
            shader = shader,
            fillAlpha = PaperItemRenderer.fillAlpha(hasTransparency),
        )
    }
}
