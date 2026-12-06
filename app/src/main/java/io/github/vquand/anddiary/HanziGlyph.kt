package io.github.vquand.anddiary

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import java.io.BufferedInputStream
import java.io.DataInputStream

/**
 * Filled calligraphic stroke outlines (Make Me a Hanzi, Arphic Kai) from `assets/hanzi/outlines.bin.gz`,
 * packaged inflated as `hanzi/outlines.bin`. Paths are in the same 0–100, y-down box as the
 * medians in strokes.txt, so the two line up. Format: tools/import_hanzi_outlines.py.
 */
internal object HanziOutlines {
    fun load(context: Context, chars: Set<String>): Map<String, List<Path>> {
        if (chars.isEmpty()) return emptyMap()
        val out = HashMap<String, List<Path>>()
        DataInputStream(BufferedInputStream(context.assets.open("hanzi/outlines.bin"), 1 shl 16)).use { input ->
            while (out.size < chars.size) {
                val length = input.read()
                if (length < 0) break
                val char = ByteArray(length).also(input::readFully).toString(Charsets.UTF_8)
                val strokes = input.readUnsignedByte()
                if (char !in chars) {
                    repeat(strokes) { input.skipBytes(input.readUnsignedShort()) }
                    continue
                }
                out[char] = List(strokes) {
                    val bytes = ByteArray(input.readUnsignedShort()).also(input::readFully)
                    Path().also { path -> decode(bytes) { cmd, p -> apply(path, cmd, p) } }
                }
            }
        }
        return out
    }

    private fun apply(path: Path, cmd: Char, p: FloatArray) {
        when (cmd) {
            'M' -> path.moveTo(p[0], p[1])
            'L' -> path.lineTo(p[0], p[1])
            'Q' -> path.quadTo(p[0], p[1], p[2], p[3])
            'C' -> path.cubicTo(p[0], p[1], p[2], p[3], p[4], p[5])
            'Z' -> path.close()
        }
    }

    /** Calls [sink] with each command and its points in box units. */
    fun decode(bytes: ByteArray, sink: (Char, FloatArray) -> Unit) {
        var i = 0
        var x = 0
        var y = 0
        var first = true
        fun u(at: Int) = bytes[at].toInt() and 0xff
        while (i < bytes.size) {
            val cmd = bytes[i++].toInt().toChar()
            val n = when (cmd) {
                'M', 'L' -> 1
                'Q' -> 2
                'C' -> 3
                else -> 0
            }
            val points = FloatArray(n * 2)
            for (k in 0 until n) {
                if (first) {
                    x = u(i)
                    y = u(i + 1)
                    i += 2
                    first = false
                } else if (bytes[i].toInt() == -128) {
                    x = u(i + 2)
                    y = u(i + 3)
                    i += 4
                } else {
                    x += bytes[i]
                    y += bytes[i + 1]
                    i += 2
                }
                // Quantized font box (1024/4, y up) to the 0–100, y-down box.
                points[k * 2] = x * UNIT
                points[k * 2 + 1] = 100f - y * UNIT
            }
            sink(cmd, points)
        }
    }

    private const val UNIT = 4f / 10.24f
}

internal object HanziGlyph {
    private val scratch = Path()
    private val doneFill = fillPaint(0)

    /**
     * Draws [outline] filled up to [fraction] of its [median], the way a brush lays it down.
     * Coordinates are box units; [paint] must be a round-capped stroke wide enough to cover the stroke.
     */
    fun drawGrowing(canvas: Canvas, outline: Path, median: List<Pair<Float, Float>>, fraction: Float, paint: Paint) {
        if (median.size < 2 || fraction <= 0f) return
        if (fraction >= 1f) {
            doneFill.color = paint.color
            canvas.drawPath(outline, doneFill)
            return
        }
        partialMedian(median, fraction, scratch)
        val save = canvas.save()
        canvas.clipPath(outline)
        canvas.drawPath(scratch, paint)
        canvas.restoreToCount(save)
    }

    private fun partialMedian(points: List<Pair<Float, Float>>, fraction: Float, out: Path) {
        out.reset()
        val target = HanziStrokeMatcher.polylineLength(points) * fraction.coerceIn(0f, 1f)
        out.moveTo(points[0].first, points[0].second)
        var acc = 0f
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val seg = HanziStrokeMatcher.dist(a, b)
            if (acc + seg >= target) {
                val t = if (seg > 0.001f) (target - acc) / seg else 1f
                out.lineTo(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t)
                return
            }
            out.lineTo(b.first, b.second)
            acc += seg
        }
    }

    /** Stroke paint for [drawGrowing]: 30 box units covers broad Kai hooks (以, 之); the outline clips it. */
    fun growPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 30f
    }

    fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }
}
