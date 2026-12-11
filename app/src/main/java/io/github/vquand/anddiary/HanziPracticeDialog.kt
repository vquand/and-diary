package io.github.vquand.anddiary

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.ink.brush.Brush
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.InputToolType
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import kotlin.math.min
import kotlin.math.roundToInt

internal object HanziPracticeDialog {
    fun show(
        context: Context,
        word: HanziWord,
        onCompleted: (Int) -> Unit,
        onDismiss: () -> Unit,
        // false: an info card (stroke order, readings, meaning) with no writing.
        practice: Boolean = true,
        // Filled Kai stroke shapes matching word.strokes one-to-one; null draws median lines.
        outlines: List<android.graphics.Path>? = null,
        // Components and etymology; its stroke indices follow [outlines].
        parts: HanziParts? = null,
        // Practice ink family and colour; sized to the grid when writing starts.
        brushFamily: BrushFamily? = null,
        brushColor: Int = 0xff272320.toInt(),
    ): Dialog {
        require(!practice || brushFamily != null) { "practice needs a brush" }
        val density = context.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).roundToInt() }

        var dialogRef: Dialog? = null
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(COLOR_PAPER)
                setStroke(dp(1), COLOR_RULE)
                cornerRadius = 12f * density
            }
        }

        val statusView = TextView(context).apply {
            setTextColor(COLOR_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            text = context.getString(
                if (practice) R.string.hanzi_initial_status else R.string.hanzi_info_status,
                word.strokes.size,
            )
        }

        val canvasView = HanziPracticeCanvas(
            context = context,
            word = word,
            onStatus = { message, accent ->
                statusView.text = message
                statusView.setTextColor(if (accent) COLOR_ACCENT else COLOR_MUTED)
            },
            onCompleted = onCompleted,
            practice = practice,
            outlines = outlines?.takeIf { it.size == word.strokes.size },
            strokeColors = parts?.let { roleColors(it, word.strokes.size) },
            brushFamily = brushFamily,
            brushColor = brushColor,
        )

        // Header: character + pinyin / Hán-Việt / meaning + close
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL

            addView(TextView(context).apply {
                text = word.char
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
                setPadding(0, 0, dp(12), 0)
            })

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = context.getString(R.string.hanzi_pinyin_hanviet, word.pinyin, word.hanViet)
                    setTextColor(COLOR_ACCENT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    paint.isFakeBoldText = true
                })
                addView(TextView(context).apply {
                    text = context.getString(R.string.hanzi_meaning_strokes, word.meaning, word.strokes.size)
                    setTextColor(COLOR_TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(TextView(context).apply {
                setText(R.string.close_symbol)
                setTextColor(COLOR_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dp(10), dp(4), dp(4), dp(4))
                setOnClickListener { dialogRef?.dismiss() }
            })
        }

        val guideChip = makeButton(context, R.string.hanzi_guide, density, active = true)
        val animateChip = makeButton(context, R.string.hanzi_animate, density, active = false)
        val hintChip = makeButton(context, R.string.hanzi_hint, density, active = false)
        val resetChip = makeButton(context, R.string.hanzi_reset, density, active = false)

        animateChip.setOnClickListener { canvasView.playAnimation() }
        hintChip.setOnClickListener { canvasView.playHint() }
        guideChip.setOnClickListener {
            val enabled = canvasView.toggleGuide()
            styleButton(guideChip, density, active = enabled)
        }
        resetChip.setOnClickListener { canvasView.resetPractice() }

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(animateChip, LinearLayout.LayoutParams(0, dp(38), 1.25f).apply { marginEnd = dp(6) })
            if (practice) addView(hintChip, LinearLayout.LayoutParams(0, dp(38), 0.9f).apply { marginEnd = dp(6) })
            addView(guideChip, LinearLayout.LayoutParams(0, dp(38), 0.95f).apply { if (practice) marginEnd = dp(6) })
            if (practice) addView(resetChip, LinearLayout.LayoutParams(0, dp(38), 0.9f))
        }

        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(statusView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })
        root.addView(
            canvasView,
            LinearLayout.LayoutParams(dp(276), dp(276)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            },
        )
        root.addView(controls, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        if (parts != null) addParts(context, root, word, parts, outlines?.takeIf { it.size == word.strokes.size }, dp)

        return Dialog(context).apply {
            dialogRef = this
            // Scrolls when the component list makes the card taller than the screen.
            val scroll = (if (practice) PalmScrollView(context, canvasView) else ScrollView(context)).apply {
                isVerticalScrollBarEnabled = false
                addView(root)
            }
            if (practice) {
                // Without splitting, a palm landing while the pen writes goes to the grid (which ignores it), not a button.
                scroll.isMotionEventSplittingEnabled = false
                root.isMotionEventSplittingEnabled = false
            }
            setContentView(scroll, ViewGroup.LayoutParams(dp(348), ViewGroup.LayoutParams.WRAP_CONTENT))
            window?.setBackgroundDrawableResource(android.R.color.transparent)
            // A palm resting outside the card while writing must not close it; the info card still closes on a tap.
            setCanceledOnTouchOutside(!practice)
            setOnDismissListener {
                canvasView.stopAnimations()
                onDismiss()
            }
            show()
        }
    }

    /** A row per component (its strokes in the character on the left, Hán-Việt and gloss on the right), then why. */
    private fun addParts(
        context: Context,
        root: LinearLayout,
        word: HanziWord,
        parts: HanziParts,
        outlines: List<Path>?,
        dp: (Int) -> Int,
    ) {
        fun label(sp: Float, color: Int) = TextView(context).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }
        if (parts.parts.isNotEmpty()) {
            root.addView(label(13f, COLOR_MUTED).apply { setText(R.string.hanzi_parts_title) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14); bottomMargin = dp(4) })
        }
        for (part in parts.parts) {
            val role = when {
                part.givesMeaning && part.givesSound -> context.getString(R.string.hanzi_part_both)
                part.givesMeaning -> context.getString(R.string.hanzi_part_meaning)
                part.givesSound -> context.getString(R.string.hanzi_part_sound)
                else -> null
            }
            // The strokes, not the text, carry the colour: meaning red, sound blue, both or neither ink.
            val roleColor = roleColor(part)
            val glyph: View = if (outlines != null && part.strokes.isNotEmpty()) {
                HanziPartGlyph(context, outlines, part.strokes.toSet(), roleColor)
            } else {
                label(30f, roleColor).apply { text = RareHanFont.styled(context, part.char); gravity = Gravity.CENTER }
            }
            root.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
                addView(glyph, LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) })
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(14f, COLOR_ACCENT).apply {
                        text = RareHanFont.styled(context, listOfNotNull(part.char, part.hanViet.ifEmpty { null }, role).joinToString("  ·  "))
                        paint.isFakeBoldText = true
                    })
                    if (part.meaning.isNotEmpty()) addView(label(13f, COLOR_TEXT).apply { text = RareHanFont.styled(context, part.meaning) })
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val why = explain(context, word, parts) ?: return
        root.addView(label(13f, COLOR_TEXT).apply {
            text = RareHanFont.styled(context, why)
            setLineSpacing(0f, 1.15f)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
    }

    /** Per stroke of the character: red for a meaning part, blue for a sound part, 0 (ink) for the rest. */
    private fun roleColors(parts: HanziParts, strokeCount: Int): IntArray {
        val colors = IntArray(strokeCount)
        for (part in parts.parts) {
            val color = roleColor(part)
            if (color == COLOR_TEXT) continue
            for (i in part.strokes) if (i in 0 until strokeCount) colors[i] = color
        }
        return colors
    }

    private fun roleColor(part: HanziPart) = when {
        part.givesMeaning && part.givesSound -> COLOR_TEXT
        part.givesMeaning -> COLOR_MEANING
        part.givesSound -> COLOR_SOUND
        else -> COLOR_TEXT
    }

    private fun explain(context: Context, word: HanziWord, parts: HanziParts): String? {
        if (parts.origin.isNotEmpty()) return context.getString(R.string.hanzi_why_origin, parts.origin)
        fun named(char: String): String {
            val hv = parts.parts.firstOrNull { it.char == char }?.hanViet.orEmpty()
            return if (hv.isEmpty()) char else "$char ($hv)"
        }
        val hint = parts.hint.trimEnd('.')
        return when {
            // Make Me a Hanzi's hint for a sound-meaning character is the gloss of its meaning part.
            parts.type == "pictophonetic" && parts.semantic.isNotEmpty() && parts.phonetic.isNotEmpty() ->
                context.getString(
                    R.string.hanzi_why_pictophonetic,
                    word.char, named(parts.semantic), hint.ifEmpty { "—" }, named(parts.phonetic),
                )
            hint.isEmpty() -> null
            parts.type == "pictographic" -> context.getString(R.string.hanzi_why_pictographic, word.char, hint)
            parts.type == "ideographic" -> context.getString(R.string.hanzi_why_ideographic, word.char, hint)
            else -> context.getString(R.string.hanzi_why_hint, word.char, hint)
        }
    }

    private fun makeButton(context: Context, labelRes: Int, density: Float, active: Boolean) =
        TextView(context).apply {
            setText(labelRes)
            gravity = Gravity.CENTER
            isClickable = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            styleButton(this, density, active)
        }

    private fun styleButton(button: TextView, density: Float, active: Boolean) {
        button.setTextColor(if (active) COLOR_ACCENT else COLOR_TEXT)
        button.paint.isFakeBoldText = active
        button.background = GradientDrawable().apply {
            setColor(if (active) COLOR_WASH else COLOR_PAPER_LIGHT)
            setStroke((1f * density).roundToInt(), if (active) COLOR_ACCENT else COLOR_RULE)
            cornerRadius = 8f * density
        }
    }

    private const val COLOR_PAPER = 0xfff8f3e8.toInt()
    private const val COLOR_PAPER_LIGHT = 0xfffffdf7.toInt()
    private const val COLOR_WASH = 0xffeee5d5.toInt()
    private const val COLOR_RULE = 0xffe0d7c6.toInt()
    private const val COLOR_TEXT = 0xff302e29.toInt()
    private const val COLOR_MUTED = 0xff736c60.toInt()
    private const val COLOR_ACCENT = 0xff984631.toInt()
    private const val COLOR_MEANING = 0xffc0392b.toInt()
    private const val COLOR_SOUND = 0xff1f5fbf.toInt()
}

/**
 * The practice card's scroller. A palm that lands beside the grid neither scrolls the card nor presses
 * its buttons: its whole touch stream goes to the grid, which ignores the palm and still takes a pen
 * that lands with it. Pen hover and touches anywhere on the card feed the grid's [PalmGuard].
 */
@SuppressLint("ViewConstructor")
private class PalmScrollView(context: Context, private val canvas: HanziPracticeCanvas) : ScrollView(context) {
    private var toCanvas = false
    private var downOverGrid = false
    private var dx = 0f
    private var dy = 0f
    private val here = IntArray(2)
    private val there = IntArray(2)

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        canvas.palmGuard.track(event)
        return super.dispatchHoverEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        canvas.palmGuard.track(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            // The card cannot scroll under a stream the grid holds, so the offset is taken once.
            gridOffset()
            val x = event.x + dx
            val y = event.y + dy
            downOverGrid = x >= 0f && y >= 0f && x < canvas.width && y < canvas.height
            toCanvas = !downOverGrid && canvas.palmGuard.isPalm(event, 0)
        } else if (action == MotionEvent.ACTION_POINTER_DOWN && !toCanvas && !downOverGrid &&
            event.getToolType(event.actionIndex) == MotionEvent.TOOL_TYPE_STYLUS
        ) {
            // A hand not yet taken for a palm holds a button or the padding; the pen landing now writes
            // on the grid instead of joining that stream, and the button or scroll is cancelled.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            gridOffset()
            toCanvas = true
        }
        if (!toCanvas) return super.dispatchTouchEvent(event)
        val local = MotionEvent.obtain(event)
        local.offsetLocation(dx, dy)
        canvas.dispatchTouchEvent(local)
        local.recycle()
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) toCanvas = false
        return true
    }

    private fun gridOffset() {
        getLocationOnScreen(here)
        canvas.getLocationOnScreen(there)
        dx = (here[0] - there[0]).toFloat()
        dy = (here[1] - there[1]).toFloat()
    }
}

@SuppressLint("ViewConstructor")
private class HanziPracticeCanvas(
    context: Context,
    private val word: HanziWord,
    private val onStatus: (String, Boolean) -> Unit,
    private val onCompleted: (Int) -> Unit,
    private val practice: Boolean,
    private val outlines: List<Path>?,
    // Per stroke, a component's role colour (0 keeps the default); applies to the filled outlines.
    strokeColors: IntArray? = null,
    private val brushFamily: BrushFamily? = null,
    private val brushColor: Int = 0,
) : View(context) {
    private val guideFill = HanziGlyph.fillPaint(0xffe2d9c8.toInt())
    private val inkFill = HanziGlyph.fillPaint(0xff272320.toInt())
    private val roleInk = strokeColors?.map { if (it != 0) HanziGlyph.fillPaint(it) else null }
    // The guide shows the same colours, faded, so the parts read before any stroke is written.
    private val roleGuide = strokeColors?.map { if (it != 0) HanziGlyph.fillPaint((it and 0x00ffffff) or 0x48000000) else null }
    private val roleGrow = strokeColors?.map { if (it != 0) HanziGlyph.growPaint(it) else null }
    private fun ink(i: Int) = roleInk?.getOrNull(i) ?: inkFill
    private fun guide(i: Int) = roleGuide?.getOrNull(i) ?: guideFill
    private val accentFill = HanziGlyph.fillPaint(0xff984631.toInt())
    private val accentGrow = HanziGlyph.growPaint(0xff984631.toInt())

    /** Runs [block] with the canvas in the 0–100 box. */
    private inline fun inBox(canvas: Canvas, block: () -> Unit) {
        val save = canvas.save()
        canvas.scale(width / 100f, height / 100f)
        block()
        canvas.restoreToCount(save)
    }

    private val density = resources.displayMetrics.density
    private var showGuide = true

    private var animator: ValueAnimator? = null
    private var animProgress = -1f
    private var hintStrokeIndex = -1
    private var hintProgress = 0f

    private var matchedCount = 0
    private val strokeScores = mutableListOf<Int>()
    private val activePoints = mutableListOf<Pair<Float, Float>>()

    // The writer's own brush strokes in view pixels (drawn unscaled, so edges stay crisp): one per matched stroke, then the live one.
    // 9% of the grid, the Song lane's 9 units in its 0–100 cell box.
    private val brush: Brush? by lazy {
        brushFamily?.let { Brush.createWithColorIntArgb(it, brushColor, width * 0.09f, 0.25f) }
    }
    private val renderer = CanvasStrokeRenderer.create()
    private val identity = android.graphics.Matrix()
    private val inkStrokes = mutableListOf<Stroke>()
    private var live: MutableStrokeInputBatch? = null
    private var liveStroke: Stroke? = null
    private val scratch = StrokeInput()
    private var activeId = -1
    private var downTime = 0L
    private var lastElapsed = 0L
    val palmGuard = PalmGuard(density)
    private val dwell = InkDwell(radius = 2f * density)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xfffffdf7.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffd2c5b0.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffe5dac7.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 4f * density), 0f)
    }
    private val guideStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffe2d9c8.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 11f * density
    }
    private val inkStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff272320.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10f * density
    }
    private val accentStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff984631.toInt()
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10.5f * density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff984631.toInt()
        style = Paint.Style.FILL
    }
    private val sealBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff984631.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val sealTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff984631.toInt()
        textSize = 18f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val drawPath = Path()
    private val rect = RectF()

    fun toggleGuide(): Boolean {
        showGuide = !showGuide
        invalidate()
        return showGuide
    }

    fun resetPractice() {
        stopAnimations()
        matchedCount = 0
        strokeScores.clear()
        inkStrokes.clear()
        clearLive()
        onStatus("Write stroke 1 of ${word.strokes.size}", false)
        invalidate()
    }

    fun stopAnimations() {
        animator?.cancel()
        animator = null
        animProgress = -1f
        hintStrokeIndex = -1
        hintProgress = 0f
    }

    fun playAnimation() {
        stopAnimations()
        val total = word.strokes.size.coerceAtLeast(1)
        animator = ValueAnimator.ofFloat(0f, total.toFloat()).apply {
            duration = (total * 720L).coerceAtLeast(900L)
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                animProgress = va.animatedValue as Float
                val current = min(total, animProgress.toInt() + 1)
                onStatus("Animating stroke $current / $total", false)
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animator === animation) {
                        animProgress = -1f
                        animator = null
                        if (practice) updatePracticePrompt() else onStatus(context.getString(R.string.hanzi_info_status, word.strokes.size), false)
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    fun playHint() {
        if (matchedCount >= word.strokes.size) {
            playAnimation()
            return
        }
        stopAnimations()
        hintStrokeIndex = matchedCount
        onStatus("Hint: trace stroke ${matchedCount + 1} from the red dot", true)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 750L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                hintProgress = va.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animator === animation) {
                        animator = null
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(1f * density, 1f * density, w - 1f * density, h - 1f * density)
        canvas.drawRoundRect(rect, 8f * density, 8f * density, bgPaint)

        // 田字格 center crosshairs + subtle diagonals
        canvas.drawLine(w / 2f, 0f, w / 2f, h, gridPaint)
        canvas.drawLine(0f, h / 2f, w, h / 2f, gridPaint)
        canvas.drawLine(0f, 0f, w, h, gridPaint)
        canvas.drawLine(w, 0f, 0f, h, gridPaint)
        canvas.drawRoundRect(rect, 8f * density, 8f * density, borderPaint)

        // Silhouette guide
        if (showGuide) {
            if (outlines != null) {
                inBox(canvas) { outlines.forEachIndexed { i, o -> canvas.drawPath(o, guide(i)) } }
            } else {
                for (stroke in word.strokes) {
                    drawNormalizedStroke(canvas, stroke, 1f, guideStrokePaint, drawTip = false)
                }
            }
        }

        if (animProgress >= 0f) {
            // Full stroke-order animation
            val fullCount = animProgress.toInt().coerceAtMost(word.strokes.size)
            val frac = (animProgress - fullCount).coerceIn(0f, 1f)
            if (outlines != null) {
                inBox(canvas) {
                    for (i in 0 until fullCount) canvas.drawPath(outlines[i], ink(i))
                    if (fullCount < word.strokes.size) {
                        val grow = roleGrow?.getOrNull(fullCount) ?: accentGrow
                        HanziGlyph.drawGrowing(canvas, outlines[fullCount], word.strokes[fullCount], frac, grow)
                    }
                }
                return
            }
            for (i in 0 until fullCount) {
                drawNormalizedStroke(canvas, word.strokes[i], 1f, inkStrokePaint, drawTip = false)
            }
            if (fullCount < word.strokes.size) {
                drawNormalizedStroke(canvas, word.strokes[fullCount], frac, accentStrokePaint, drawTip = true)
            }
            return
        }

        // Practice mode: the writer's matched brush strokes
        for (s in inkStrokes) renderer.draw(canvas, s, identity)

        // Optional hint stroke
        if (hintStrokeIndex in word.strokes.indices) {
            val stroke = word.strokes[hintStrokeIndex]
            if (outlines != null) {
                val progress = hintProgress.coerceIn(0.05f, 1f)
                inBox(canvas) {
                    if (progress >= 1f) canvas.drawPath(outlines[hintStrokeIndex], accentFill)
                    else HanziGlyph.drawGrowing(canvas, outlines[hintStrokeIndex], stroke, progress, accentGrow)
                }
            } else {
                drawNormalizedStroke(canvas, stroke, hintProgress.coerceIn(0.05f, 1f), accentStrokePaint, drawTip = true)
            }
            val start = stroke.first()
            canvas.drawCircle(start.first / 100f * w, start.second / 100f * h, 6f * density, dotPaint)
        }

        // Live user stroke
        liveStroke?.let { renderer.draw(canvas, it, identity) }

        // Completion vermilion seal stamp
        if (matchedCount >= word.strokes.size && word.strokes.isNotEmpty()) {
            val sealSize = 34f * density
            val sx = w - sealSize - 10f * density
            val sy = h - sealSize - 10f * density
            rect.set(sx, sy, sx + sealSize, sy + sealSize)
            canvas.drawRoundRect(rect, 4f * density, 4f * density, sealBorderPaint)
            val avg = if (strokeScores.isNotEmpty()) strokeScores.average().roundToInt() else 100
            val glyph = if (avg >= 85) "優" else "好"
            val baseline = rect.centerY() - (sealTextPaint.descent() + sealTextPaint.ascent()) / 2f
            canvas.drawText(glyph, rect.centerX(), baseline, sealTextPaint)
        }
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        palmGuard.track(event)
        return super.dispatchHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!practice || brushFamily == null || width <= 0 || height <= 0) return false
        palmGuard.track(event)
        val index = event.actionIndex
        // Side-button strokes arrive as Samsung's 211-214 actions.
        val action = SamsungPen.action(event)
        // The card sits in a ScrollView; keep strokes, and a palm resting before the pen lands, from scrolling it.
        if (action == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tool = event.getToolType(index)
                val stylus = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_MOUSE
                // One writer at a time; a pen landing beside a resting finger takes over, a palm or the pen's eraser end never writes.
                if (tool != MotionEvent.TOOL_TYPE_ERASER && (stylus || activeId == -1 && !palmGuard.isPalm(event, index))) {
                    if (animProgress >= 0f) stopAnimations()
                    clearLive()
                    activeId = event.getPointerId(index)
                    downTime = event.eventTime
                    live = MutableStrokeInputBatch()
                    dwell.reset()
                    addSamples(event, index, if (stylus) InputToolType.STYLUS else InputToolType.TOUCH)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(activeId)
                if (i >= 0) addSamples(event, i, toolOf(event, i))
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(index) == activeId) {
                    // The system cancelled this pointer (a palm or accidental touch): drop it, never score it.
                    val canceled = android.os.Build.VERSION.SDK_INT >= 33 && (event.flags and MotionEvent.FLAG_CANCELED) != 0
                    if (!canceled) {
                        val tool = toolOf(event, index)
                        addSamples(event, index, tool)
                        live?.let { batch ->
                            dwell.settle { x, y, t, p ->
                                scratch.update(x, y, t, tool, StrokeInput.NO_STROKE_UNIT_LENGTH, p, StrokeInput.NO_TILT, StrokeInput.NO_ORIENTATION)
                                runCatching { batch.add(scratch) }
                            }
                            if (!batch.isEmpty()) liveStroke = Stroke(brush ?: return@let, batch.toImmutable())
                        }
                        val points = activePoints.toList()
                        val stroke = liveStroke
                        // A still tap is not a stroke: never score it or keep its dot (same floor as the Song lanes).
                        val drawn = HanziStrokeMatcher.polylineLength(points) >= HanziStrokeMatcher.MIN_STROKE_BOX
                        // A finished character starts over only for a real stroke, so a stray tap keeps it.
                        if (drawn && matchedCount >= word.strokes.size) resetPractice()
                        if (drawn && evaluateStroke(points) && stroke != null) inkStrokes.add(stroke)
                    }
                    clearLive()
                }
            }

            MotionEvent.ACTION_CANCEL -> clearLive()
        }
        invalidate()
        return true
    }

    private fun toolOf(event: MotionEvent, index: Int) = when (event.getToolType(index)) {
        MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_MOUSE -> InputToolType.STYLUS
        else -> InputToolType.TOUCH
    }

    private fun clearLive() {
        activeId = -1
        live = null
        liveStroke = null
        activePoints.clear()
    }

    /** Adds the pointer's samples (with pressure) to the live brush stroke (view pixels) and the matcher's 0–100 points. */
    private fun addSamples(event: MotionEvent, pointer: Int, tool: InputToolType) {
        val batch = live ?: return
        val brush = brush ?: return
        for (h in 0..event.historySize) {
            val past = h < event.historySize
            val x = if (past) event.getHistoricalX(pointer, h) else event.getX(pointer)
            val y = if (past) event.getHistoricalY(pointer, h) else event.getY(pointer)
            val t = (if (past) event.getHistoricalEventTime(h) else event.eventTime) - downTime
            // A finger reports no real pressure; give it a mid weight so a held finger can still pool ink.
            val raw = if (tool == InputToolType.TOUCH) 0.5f else if (past) event.getHistoricalPressure(pointer, h) else event.getPressure(pointer)
            val p = dwell.pressure(x, y, t, raw.coerceIn(0f, 1f))
            val nx = (x / width * 100f).coerceIn(0f, 100f)
            val ny = (y / height * 100f).coerceIn(0f, 100f)
            val last = activePoints.lastOrNull()
            if (last != null && LassoGeometry.isDuplicateStrokeSample(last.first, last.second, lastElapsed, nx, ny, t)) continue
            scratch.update(x, y, t, tool, StrokeInput.NO_STROKE_UNIT_LENGTH, p, StrokeInput.NO_TILT, StrokeInput.NO_ORIENTATION)
            runCatching { batch.add(scratch) }.onSuccess {
                activePoints.add(nx to ny)
                lastElapsed = t
            }
        }
        liveStroke = if (batch.isEmpty()) null else Stroke(brush, batch.toImmutable())
    }

    /** Scores [userRaw] against the next expected stroke; true when it matched. */
    private fun evaluateStroke(userRaw: List<Pair<Float, Float>>): Boolean {
        if (matchedCount >= word.strokes.size) return false
        val expected = word.strokes[matchedCount]
        val score = HanziStrokeMatcher.matchScore(userRaw, expected)
        if (score != null) {
            hintStrokeIndex = -1
            strokeScores.add(score)
            matchedCount++
            if (matchedCount >= word.strokes.size && word.strokes.isNotEmpty()) {
                val avg = strokeScores.average().roundToInt()
                onCompleted(avg)
            }
            updatePracticePrompt()
            return true
        }
        onStatus("Stroke ${matchedCount + 1} didn't match — follow the red hint", true)
        playHint()
        return false
    }

    private fun updatePracticePrompt() {
        val total = word.strokes.size
        if (matchedCount >= total) {
            val avg = if (strokeScores.isNotEmpty()) strokeScores.average().roundToInt() else 100
            onStatus("Matched ${word.char}! $avg% accuracy — write again to replay", true)
        } else {
            onStatus("Write stroke ${matchedCount + 1} of $total", false)
        }
    }

    private fun drawNormalizedStroke(
        canvas: Canvas,
        points: List<Pair<Float, Float>>,
        fraction: Float,
        paint: Paint,
        drawTip: Boolean,
    ) {
        if (points.size < 2 || fraction <= 0f) return
        val w = width.toFloat()
        val h = height.toFloat()
        val totalLen = HanziStrokeMatcher.polylineLength(points)
        if (totalLen <= 0.001f) return
        val targetLen = totalLen * fraction.coerceIn(0f, 1f)

        drawPath.reset()
        drawPath.moveTo(points[0].first / 100f * w, points[0].second / 100f * h)
        var acc = 0f
        var tipX = points[0].first / 100f * w
        var tipY = points[0].second / 100f * h

        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            val seg = HanziStrokeMatcher.dist(prev, curr)
            if (acc + seg >= targetLen) {
                val t = if (seg > 0.001f) (targetLen - acc) / seg else 1f
                val px = prev.first + (curr.first - prev.first) * t
                val py = prev.second + (curr.second - prev.second) * t
                tipX = px / 100f * w
                tipY = py / 100f * h
                drawPath.lineTo(tipX, tipY)
                break
            } else {
                tipX = curr.first / 100f * w
                tipY = curr.second / 100f * h
                drawPath.lineTo(tipX, tipY)
                acc += seg
            }
        }
        canvas.drawPath(drawPath, paint)
        if (drawTip) {
            canvas.drawCircle(tipX, tipY, 5.5f * density, dotPaint)
        }
    }
}

/** The whole character in faint ink with one component's strokes dark, so the part shows where it sits. */
@SuppressLint("ViewConstructor")
private class HanziPartGlyph(
    context: Context,
    private val outlines: List<Path>,
    private val strokes: Set<Int>,
    color: Int,
) : View(context) {
    private val faint = HanziGlyph.fillPaint(0xffe2d9c8.toInt())
    private val ink = HanziGlyph.fillPaint(color)

    override fun onDraw(canvas: Canvas) {
        val save = canvas.save()
        canvas.scale(width / 100f, height / 100f)
        outlines.forEachIndexed { i, path -> canvas.drawPath(path, if (i in strokes) ink else faint) }
        canvas.restoreToCount(save)
    }
}
