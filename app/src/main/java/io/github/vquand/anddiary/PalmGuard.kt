package io.github.vquand.anddiary

import android.util.Log
import android.view.MotionEvent

/**
 * Treats a finger touch as a resting palm while the stylus is hovering, shortly after the
 * stylus was last seen, or when the contact patch is palm-sized. Feed it every touch and hover
 * event of the view, then ask [isPalm] for a finger pointer going down.
 */
internal class PalmGuard(private val density: Float) {
    private var hovering = false
    private var lastStylusAt = Long.MIN_VALUE / 2

    fun track(event: MotionEvent) {
        var stylus = false
        for (i in 0 until event.pointerCount) {
            val tool = event.getToolType(i)
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) stylus = true
        }
        if (!stylus) return
        lastStylusAt = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (BuildConfig.DEBUG && !hovering) Log.d(TAG, "pen hover start")
                hovering = true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                if (BuildConfig.DEBUG) Log.d(TAG, "pen hover end")
                hovering = false
            }
        }
    }

    fun isPalm(event: MotionEvent, index: Int): Boolean {
        if (event.getToolType(index) != MotionEvent.TOOL_TYPE_FINGER) return false
        val sinceStylus = event.eventTime - lastStylusAt
        val majorDp = event.getTouchMajor(index) / density
        // A hover exit can go missing (pen leaves while the view is detached); stale hover expires.
        val hoverLive = hovering && sinceStylus < HOVER_STALE_MS
        val palm = hoverLive || sinceStylus < STYLUS_GRACE_MS || majorDp > PALM_MAJOR_DP
        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "finger down major=${majorDp.toInt()}dp size=${"%.3f".format(event.getSize(index))} " +
                    "hover=$hovering sinceStylus=${sinceStylus.coerceAtMost(99_999)}ms palm=$palm",
            )
        }
        return palm
    }

    private companion object {
        const val TAG = "DiaryPalm"
        // Logged palms landed up to ~800ms after the pen; a finger scroll right after writing waits 1s.
        const val STYLUS_GRACE_MS = 1_000L
        const val HOVER_STALE_MS = 2_000L
        // A fingertip reports roughly 6-15dp; the side of a hand is far wider.
        const val PALM_MAJOR_DP = 40f
    }
}

/** Samsung One UI sends custom MotionEvent actions while the S Pen side button is held. */
internal object SamsungPen {
    const val ACTION_PEN_DOWN = 211
    const val ACTION_PEN_UP = 212
    const val ACTION_PEN_MOVE = 213
    const val ACTION_PEN_CANCEL = 214

    /** [MotionEvent.getActionMasked] with the side-button actions mapped to the standard ones. */
    fun action(event: MotionEvent): Int = when (event.actionMasked) {
        ACTION_PEN_DOWN -> MotionEvent.ACTION_DOWN
        ACTION_PEN_MOVE -> MotionEvent.ACTION_MOVE
        ACTION_PEN_UP -> MotionEvent.ACTION_UP
        ACTION_PEN_CANCEL -> MotionEvent.ACTION_CANCEL
        else -> event.actionMasked
    }
}
