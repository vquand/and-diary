package io.github.vquand.anddiary

import android.app.Activity
import android.app.Dialog
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView

/**
 * Debug builds only. Checks and previews the character popup without a diary:
 *   adb shell am start -n io.github.vquand.anddiary.debug/io.github.vquand.anddiary.HanziPreviewActivity -e check 白要由
 *     logs (tag DiaryHanziCheck) each character's data and any character no font can draw.
 *   ... -e show 白 [--ez bottom true]
 *     opens the popup for one character, scrolled to its end with bottom.
 */
class HanziPreviewActivity : Activity() {
    private var dialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent.getStringExtra("check")?.let { check(it); finish(); return }
        val char = intent.getStringExtra("show") ?: return finish()
        val chars = setOf(char)
        val info = HanziInfo.load(this, chars)[char]
        val strokes = HanziStrokeBank.load(this, chars)[char] ?: return finish()
        val word = HanziWord(
            char = char,
            pinyin = info?.readings?.keys?.firstOrNull { it != "*" } ?: "—",
            hanViet = info?.hanViet(null)?.ifEmpty { null } ?: "—",
            meaning = info?.meaning?.ifEmpty { null } ?: "—",
            strokes = strokes,
        )
        dialog = HanziPracticeDialog.show(
            this, word, onCompleted = {}, onDismiss = {}, practice = false,
            outlines = HanziOutlines.load(this, chars)[char],
            parts = HanziParts.load(this, chars)[char],
        )
        if (intent.getBooleanExtra("bottom", false)) {
            dialog?.window?.decorView?.post { findScroll(dialog?.window?.decorView)?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun findScroll(view: View?): ScrollView? = when (view) {
        is ScrollView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findScroll(view.getChildAt(it)) }
        else -> null
    }

    private fun check(text: String) {
        val chars = text.codePoints().toArray().map { String(Character.toChars(it)) }.toSet()
        val parts = HanziParts.load(this, chars)
        val info = HanziInfo.load(this, chars)
        val strokes = HanziStrokeBank.load(this, chars)
        val outlines = HanziOutlines.load(this, chars)
        val system = Paint()
        val rare = Paint().apply { typeface = Typeface.createFromAsset(assets, "hanzi/rare_han.ttf") }
        var problems = 0
        for (char in chars) {
            val p = parts[char]
            val shown = listOfNotNull(char, p?.origin, p?.hint) + p?.parts.orEmpty().flatMap { listOf(it.char, it.hanViet, it.meaning) }
            val missing = shown.joinToString("").codePoints().toArray().filter { cp ->
                val s = String(Character.toChars(cp))
                cp >= 0x2E80 && !system.hasGlyph(s) && !rare.hasGlyph(s)
            }.map { "U+%X".format(it) }
            val issues = buildList {
                if (strokes[char] == null) add("no strokes")
                if (outlines[char]?.size != strokes[char]?.size) add("outlines do not match strokes")
                if (info[char]?.hanViet(null).isNullOrEmpty()) add("no Hán-Việt")
                if (p == null || (p.origin.isEmpty() && p.hint.isEmpty())) add("no explanation")
                p?.parts?.filter { it.hanViet.isEmpty() || it.meaning.isEmpty() }?.forEach { add("part ${it.char} lacks reading or meaning") }
                if (missing.isNotEmpty()) add("no glyph for $missing")
            }
            problems += issues.size
            Log.i(TAG, "$char ${if (issues.isEmpty()) "OK" else issues.joinToString("; ")} | parts=${p?.parts?.joinToString(" ") { it.char }} | origin=${p?.origin?.take(60)}")
        }
        Log.i(TAG, "DONE ${chars.size} characters, $problems problems")
    }

    private companion object {
        const val TAG = "DiaryHanziCheck"
    }
}
