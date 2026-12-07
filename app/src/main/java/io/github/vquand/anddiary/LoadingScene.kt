package io.github.vquand.anddiary

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Covers the empty native surface between launch and GPUI's first frame. It lives in its own
 * dialog window because NativeActivity hands the activity window's surface to Rust, so views
 * added there never draw. Rust calls [DiaryActivity.onShellDrawn], which runs [finish].
 */
internal class LoadingOverlay(activity: Activity, onDismissed: () -> Unit) {
    private val scene = LoadingScene(activity, DiarySettings.palette(activity))
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen).apply {
        setCancelable(false)
        setContentView(scene)
        setOnDismissListener { onDismissed() }
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(0)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setDimAmount(0f)
            // The shell underneath keeps focus, so Back still reaches the activity. Touches stop here,
            // so a tap cannot open something on the calendar that is not visible yet.
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            if (Build.VERSION.SDK_INT >= 28) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
    }
    private var finishing = false

    fun show() {
        runCatching { dialog.show() }
    }

    /** Lets the moon finish crossing, fades out, then removes the window. Safe to call twice. */
    fun finish() {
        if (finishing) return
        finishing = true
        scene.finish {
            scene.animate().alpha(0f).setDuration(FADE_MS).withEndAction(::dismiss).start()
        }
    }

    fun dismiss() {
        finishing = true
        scene.cancelFinish()
        scene.animate().cancel()
        if (dialog.isShowing) runCatching { dialog.dismiss() }
    }

    private companion object {
        const val FADE_MS = 220L
    }
}

/**
 * A small ink-brush painting centered on plain paper: bamboo bending over a river while the moon
 * crosses the sky. The moon's crossing is the loading progress. The art is vector drawables from
 * tools/make_loading_art.py, tinted here so light theme gets black ink on sepia and dark theme
 * white ink on gray.
 */
internal class LoadingScene(context: android.content.Context, palette: DiaryPalette) : View(context) {
    private val background = context.getColor(if (palette.isDark) R.color.loading_gray else R.color.loading_sepia)
    private val ink = if (palette.isDark) 0xfff4f1ea.toInt() else 0xff1a1713.toInt()
    private val started = SystemClock.uptimeMillis()

    private var readyAt = -1L
    private var readyProgress = 0f
    private var onFinished: (() -> Unit)? = null
    private val animate = ValueAnimator.areAnimatorsEnabled()

    private fun art(id: Int) = context.getDrawable(id)!!.mutate().apply { setTint(ink) }
    private val river = art(R.drawable.loading_river)
    private val bambooBack = art(R.drawable.loading_bamboo_back)
    private val bambooFront = art(R.drawable.loading_bamboo_front)
    private val moonFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = withAlpha(ink, 0.1f) }
    private val moonRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = withAlpha(ink, 0.55f) }
    private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    /** The art square: a quarter of the width, never taller than half the height. */
    private var left = 0f
    private var top = 0f
    private var unit = 1f

    fun finish(done: () -> Unit) {
        if (!animate) return done()
        readyAt = SystemClock.uptimeMillis()
        readyProgress = idleProgress(readyAt - started)
        onFinished = done
        invalidate()
    }

    fun cancelFinish() {
        onFinished = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val side = min(w / 4f, h / 2f)
        unit = side / 100f
        left = (w - side) / 2f
        top = (h - side) / 2f
        val bounds = Rect(left.toInt(), top.toInt(), (left + side).toInt(), (top + side).toInt())
        for (d in listOf(river, bambooBack, bambooFront)) d.bounds = bounds
        moonRing.strokeWidth = 0.6f * unit
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val t = if (animate) (now - started) / 1000f else 0f
        val progress = progress(now)
        canvas.drawColor(background)
        river.draw(canvas)
        drawMoon(canvas, progress, t)
        // Each stalk bends from its foot, the back one a beat behind the front.
        drawSwaying(canvas, bambooBack, 45f, 91.5f, 0.05f * sin(t * 1.1f + 1.3f) + 0.015f * sin(t * 2.7f))
        drawSwaying(canvas, bambooFront, 33f, 92f, 0.045f * sin(t * 0.9f) + 0.015f * sin(t * 2.3f + 0.6f))

        val done = onFinished
        if (done != null && progress >= 1f) {
            onFinished = null
            done()
        }
        if (animate && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun drawSwaying(canvas: Canvas, art: android.graphics.drawable.Drawable, footX: Float, footY: Float, lean: Float) {
        val x = left + footX * unit
        val y = top + footY * unit
        canvas.save()
        canvas.translate(x, y)
        canvas.skew(lean, 0f)
        canvas.translate(-x, -y)
        art.draw(canvas)
        canvas.restore()
    }

    private fun drawMoon(canvas: Canvas, progress: Float, t: Float) {
        // Rises behind the bamboo on the left and sets on the right, in art units (0..100).
        val mx = 40f + 50f * progress
        val my = 46f - 28f * sin(PI.toFloat() * progress)
        val r = 6f
        val cx = left + mx * unit
        val cy = top + my * unit
        canvas.drawCircle(cx, cy, r * unit, moonFill)
        canvas.drawCircle(cx, cy, r * unit, moonRing)
        // Its broken reflection on the water.
        for (j in 0 until 4) {
            val y = top + (76.5f + j * 2.6f) * unit
            val half = r * unit * (0.9f - j * 0.17f) * (0.8f + 0.2f * sin(t * 2.4f + j * 1.4f))
            val shift = sin(t * 1.6f + j) * unit
            ripple.strokeWidth = (0.7f - j * 0.08f) * unit
            ripple.color = withAlpha(ink, 0.4f * (1f - j / 5f))
            canvas.drawLine(cx - half + shift, y, cx + half + shift, y, ripple)
        }
    }

    private fun idleProgress(elapsedMs: Long) = if (animate) MoonProgress.idle(elapsedMs) else 0.4f

    private fun progress(now: Long): Float =
        if (readyAt < 0) idleProgress(now - started) else MoonProgress.finishing(readyProgress, now - readyAt)

    private companion object {
        fun withAlpha(color: Int, alpha: Float) =
            ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24) or (color and 0x00ffffff)
    }
}

/** Where the moon is along its path, 0 (rising) to 1 (set). */
internal object MoonProgress {
    const val FINISH_MS = 650L

    /** Before the shell is ready the moon eases toward 60% of its path, never quite arriving. */
    fun idle(elapsedMs: Long): Float = 0.6f * (1f - exp(-elapsedMs / 1600f))

    /** Once ready, it eases from where it was to the end of its path over [FINISH_MS]. */
    fun finishing(from: Float, sinceReadyMs: Long): Float {
        val f = (sinceReadyMs / FINISH_MS.toFloat()).coerceIn(0f, 1f)
        return from + (1f - from) * f * f * (3f - 2f * f)
    }
}
