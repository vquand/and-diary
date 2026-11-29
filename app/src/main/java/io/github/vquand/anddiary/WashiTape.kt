package io.github.vquand.anddiary

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class WashiTapeSpec(
    val id: String,
    val file: String,
    val label: String,
    val description: String,
    val hasTransparency: Boolean,
)

internal data class WashiTapeCatalog(val tapes: List<WashiTapeSpec>) {
    fun find(id: String): WashiTapeSpec? = tapes.firstOrNull { it.id == id }

    fun defaultSpec(): WashiTapeSpec? = tapes.firstOrNull()

    companion object {
        fun fromJson(jsonText: String): WashiTapeCatalog {
            val root = JSONObject(jsonText)
            val arr = root.getJSONArray("tapes")
            val tapes = List(arr.length()) { index ->
                val obj = arr.getJSONObject(index)
                WashiTapeSpec(
                    id = obj.getString("id"),
                    file = obj.getString("file"),
                    label = obj.getString("label"),
                    description = obj.optString("description", ""),
                    hasTransparency = obj.optBoolean("hasTransparency", false),
                )
            }
            return WashiTapeCatalog(tapes)
        }
    }
}

internal enum class WashiEdgeStyle(val wireCode: Long, val labelRes: Int) {
    TORN(0L, R.string.washi_edge_torn),
    CLEAN(1L, R.string.washi_edge_clean),
    ;

    companion object {
        fun fromDurationMs(value: Long): WashiEdgeStyle =
            if (value == CLEAN.wireCode) CLEAN else TORN

        fun fromWireCode(code: Int): WashiEdgeStyle =
            if (code.toLong() == CLEAN.wireCode) CLEAN else TORN
    }
}

internal class WashiTapePrefs(private val store: KeyValueStore) {
    constructor(context: Context) : this(prefsStore(context))

    var selectedTapeId: String
        get() = store.getString(KEY_TAPE_ID) ?: DEFAULT_TAPE_ID
        set(value) {
            store.putString(KEY_TAPE_ID, value)
        }

    var widthDp: Float
        get() = (store.getFloat(KEY_WIDTH_DP) ?: DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP)
        set(value) {
            store.putFloat(KEY_WIDTH_DP, value.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
        }

    var edgeStyle: WashiEdgeStyle
        get() = WashiEdgeStyle.fromWireCode(store.getInt(KEY_EDGE_STYLE) ?: WashiEdgeStyle.TORN.wireCode.toInt())
        set(value) {
            store.putInt(KEY_EDGE_STYLE, value.wireCode.toInt())
        }

    companion object {
        private const val PREFS_NAME = "diary_toolbox"
        const val KEY_TAPE_ID = "washi_tape_id"
        const val KEY_WIDTH_DP = "washi_width_dp"
        const val KEY_EDGE_STYLE = "washi_edge_style"
        const val DEFAULT_TAPE_ID = "ocean_wave"
        const val DEFAULT_WIDTH_DP = 34f
        const val MIN_WIDTH_DP = 18f
        const val MAX_WIDTH_DP = 64f
        val WIDTH_PRESETS_DP = floatArrayOf(24f, 34f, 48f)

        private fun prefsStore(context: Context): KeyValueStore {
            val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return object : KeyValueStore {
                override fun getString(key: String): String? = prefs.getString(key, null)
                override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
                override fun getFloat(key: String): Float? = if (prefs.contains(key)) prefs.getFloat(key, 0f) else null
                override fun putFloat(key: String, value: Float) = prefs.edit().putFloat(key, value).apply()
                override fun getInt(key: String): Int? = if (prefs.contains(key)) prefs.getInt(key, 0) else null
                override fun putInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
            }
        }
    }
}

internal object WashiTapeGeometry {
    data class StripPlacement(
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val rotationDeg: Float,
    )

    private val SNAP_ANGLES_DEG = floatArrayOf(-180f, -90f, 0f, 90f, 180f)

    /**
     * Snaps angles within [thresholdDeg] of horizontal or vertical axes so straight strips
     * across notebook rules stay crisp while still supporting any free diagonal angle.
     */
    fun snapAngleDegrees(rawDeg: Float, thresholdDeg: Float = 4f): Float {
        val norm = LassoGeometry.normalizeAngle(rawDeg)
        for (target in SNAP_ANGLES_DEG) {
            if (abs(norm - target) <= thresholdDeg) {
                return LassoGeometry.normalizeAngle(target)
            }
        }
        return norm
    }

    /**
     * Computes strip geometry pulled from ([startX], [startY]) to ([endX], [endY]).
     * The start point stays anchored at one end while the direction follows the drag,
     * keeping the pattern upright when pulled right-to-left.
     */
    fun placementFromDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        thicknessPx: Float,
        minLengthPx: Float,
        snapThresholdDeg: Float = 4f,
    ): StripPlacement {
        val dx = endX - startX
        val dy = endY - startY
        val rawLength = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val length = maxOf(rawLength, minLengthPx)
        val rawDeg = if (rawLength > 0.5f) Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat() else 0f
        val snapDeg = snapAngleDegrees(rawDeg, snapThresholdDeg)
        val rad = snapDeg * (PI.toFloat() / 180f)
        val midX = startX + cos(rad) * (length / 2f)
        val midY = startY + sin(rad) * (length / 2f)
        val uprightDeg = if (abs(snapDeg) > 90f) LassoGeometry.normalizeAngle(snapDeg + 180f) else snapDeg
        return StripPlacement(
            x = midX - length / 2f,
            y = midY - thicknessPx / 2f,
            width = length,
            height = thicknessPx,
            rotationDeg = uprightDeg,
        )
    }

    /** Clamps a strip placement inside the sheet bounds so preview and committed item match. */
    fun clampToSheet(placement: StripPlacement, sheetWidth: Float, sheetHeight: Float): StripPlacement {
        val (clampedX, clampedY) = LassoGeometry.clampRotatedItemToSheet(
            placement.x,
            placement.y,
            placement.width,
            placement.height,
            placement.rotationDeg,
            sheetWidth,
            sheetHeight,
        )
        return placement.copy(x = clampedX, y = clampedY)
    }

    /**
     * Generates deterministic serrated-paper deckle offsets in [0f, amplitudePx] along a tape end.
     * Alternates small uneven teeth so each strip has an organic hand-torn masking-tape edge.
     */
    fun tornEdgeOffsets(seed: Long, sampleCount: Int, amplitudePx: Float): FloatArray {
        val count = sampleCount.coerceAtLeast(2)
        val amp = amplitudePx.coerceAtLeast(0f)
        val out = FloatArray(count)
        var state = seed xor 0x5deece66dL
        for (i in 0 until count) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val unit = (((state ushr 24) and 0xffffL).toFloat() / 65535f)
            // Mix deterministic zig-zag tooth with per-vertex variation for torn kozo fiber look.
            val tooth = if (i % 2 == 0) 0.2f else 0.75f
            out[i] = ((tooth * 0.55f + unit * 0.45f).coerceIn(0f, 1f)) * amp
        }
        return out
    }

    fun recommendedTornSamples(heightPx: Float): Int =
        (heightPx / 5f).roundToInt().coerceIn(6, 24)

    /** Stable torn-edge seed so live preview and the saved item share the same deckle. */
    fun edgeSeed(itemId: String): Long = itemId.hashCode().toLong()
}
