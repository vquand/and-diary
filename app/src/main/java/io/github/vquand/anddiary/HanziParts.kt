package io.github.vquand.anddiary

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan

/**
 * One component of a character: its Hán-Việt, a short gloss, which of the character's strokes draw it (may be
 * empty), and whether it gives the meaning ([meaning]), the sound ([sound]), both, or neither as far as the sources say.
 */
internal data class HanziPart(
    val char: String,
    val hanViet: String,
    val meaning: String,
    val strokes: List<Int>,
    val givesMeaning: Boolean = false,
    val givesSound: Boolean = false,
)

/**
 * How a character is built, from `assets/hanzi/parts.txt.gz` (tools/import_hanzi_parts.py): components from
 * Make Me a Hanzi, [origin] from Wiktionary, [hint] from Make Me a Hanzi when Wiktionary has nothing.
 * [type] is pictophonetic, ideographic, pictographic or empty. Stroke indices follow strokes.txt / outlines.bin.
 */
internal data class HanziParts(
    val type: String,
    val semantic: String,
    val phonetic: String,
    val hint: String,
    val origin: String,
    val parts: List<HanziPart>,
) {
    companion object {
        fun load(context: Context, chars: Set<String>): Map<String, HanziParts> {
            if (chars.isEmpty()) return emptyMap()
            val out = HashMap<String, HanziParts>()
            // Packaged inflated, like strokes.txt.
            context.assets.open("hanzi/parts.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val char = line.substringBefore('\t')
                    if (char !in chars) continue
                    parse(line)?.let { out[char] = it }
                    if (out.size == chars.size) break
                }
            }
            return out
        }

        fun parse(line: String): HanziParts? {
            val fields = line.split('\t')
            if (fields.size < 6) return null
            val parts = fields.drop(6).mapNotNull { packed ->
                val p = packed.split('|')
                if (p.size < 4) return@mapNotNull null
                val role = p.getOrElse(4) { "" }
                HanziPart(p[0], p[1], p[2], p[3].split(',').mapNotNull(String::toIntOrNull), 'm' in role, 's' in role)
            }
            return HanziParts(fields[1], fields[2], fields[3], fields[4], fields[5], parts)
        }
    }
}

/**
 * Draws the characters the system font lacks (old forms Wiktionary quotes, such as 𡢗) with
 * `assets/hanzi/rare_han.ttf`, a Jigmo subset cut by tools/subset_hanzi_font.py.
 */
internal object RareHanFont {
    private var typeface: Typeface? = null
    private val probe = Paint()

    /** Main thread only: [probe] and the cached typeface are not shared across threads. */
    fun styled(context: Context, text: String): CharSequence {
        var out: SpannableString? = null
        var i = 0
        while (i < text.length) {
            val n = Character.charCount(text.codePointAt(i))
            if (text.codePointAt(i) >= 0x2E80 && !probe.hasGlyph(text.substring(i, i + n))) {
                val face = typeface ?: Typeface.createFromAsset(context.assets, "hanzi/rare_han.ttf").also { typeface = it }
                out = (out ?: SpannableString(text)).apply { setSpan(FaceSpan(face), i, i + n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            }
            i += n
        }
        return out ?: text
    }

    private class FaceSpan(private val face: Typeface) : MetricAffectingSpan() {
        override fun updateDrawState(paint: TextPaint) {
            paint.typeface = face
        }

        override fun updateMeasureState(paint: TextPaint) {
            paint.typeface = face
        }
    }
}
