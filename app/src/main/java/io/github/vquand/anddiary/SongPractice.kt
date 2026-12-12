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
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.ink.brush.Brush
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.InputToolType
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

internal typealias HanziStrokes = List<List<Pair<Float, Float>>>

/**
 * Stroke medians for ~9.5k characters (Make Me a Hanzi). The repo keeps `assets/hanzi/strokes.txt.gz`;
 * the Android asset packager inflates it and drops the `.gz`, so the APK holds `hanzi/strokes.txt`.
 */
internal object HanziStrokeBank {
    fun load(context: Context, chars: Set<String>): Map<String, HanziStrokes> {
        if (chars.isEmpty()) return emptyMap()
        val out = HashMap<String, HanziStrokes>()
        context.assets.open("hanzi/strokes.txt").use { raw ->
            raw.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val char = line.substring(0, tab)
                    if (char in chars) out[char] = parseStrokes(line.substring(tab + 1))
                    if (out.size == chars.size) break
                }
            }
        }
        return out
    }

    fun parseStrokes(text: String): HanziStrokes =
        text.split('|').map { stroke ->
            stroke.split(' ').mapNotNull { pt ->
                val comma = pt.indexOf(',')
                if (comma <= 0) return@mapNotNull null
                pt.substring(0, comma).toFloat() to pt.substring(comma + 1).toFloat()
            }
        }.filter { it.size >= 2 }
}

/**
 * Word pinyin from CC-CEDICT plus lone-character readings (`assets/hanzi/pinyin.txt.gz`, built by
 * tools/import_pinyin.py; packaged inflated as `hanzi/pinyin.txt`). Longest word wins, so a
 * polyphone inside a known word (银行) reads in context; a lone character gets its common reading.
 */
internal object HanziPinyin {
    const val MAX_WORD = 4

    /** Loads only headwords made entirely of [chars], so a song pulls a few thousand of ~190k entries. */
    fun load(context: Context, chars: Set<Char>): Map<String, List<String>> {
        if (chars.isEmpty()) return emptyMap()
        val out = HashMap<String, List<String>>()
        context.assets.open("hanzi/pinyin.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                var known = true
                for (i in 0 until tab) if (line[i] !in chars) { known = false; break }
                if (!known) continue
                out[line.substring(0, tab)] = line.substring(tab + 1).split(' ')
            }
        }
        return out
    }

    /** One syllable per character of [line], null where no reading is known (punctuation, Latin). */
    fun annotate(line: String, dict: Map<String, List<String>>): List<String?> {
        val out = arrayOfNulls<String>(line.length)
        var i = 0
        while (i < line.length) {
            val n = (minOf(MAX_WORD, line.length - i) downTo 1).firstOrNull { n ->
                dict[line.substring(i, i + n)]?.size == n
            }
            if (n == null) {
                i++
                continue
            }
            dict.getValue(line.substring(i, i + n)).forEachIndexed { k, syl -> out[i + k] = syl }
            i += n
        }
        return out.toList()
    }
}

/** Hán-Việt by pinyin (`*` = any) and an English gloss, from `assets/hanzi/info.txt.gz` (tools/import_hanzi_info.py). */
internal class HanziInfo(val readings: Map<String, List<String>>, val meaning: String) {
    /** Hán-Việt for the reading used in the lyric, else every known one. */
    fun hanViet(pinyin: String?): String =
        (readings[pinyin] ?: readings["*"] ?: readings.values.flatten().distinct()).joinToString(", ")

    companion object {
        fun load(context: Context, chars: Set<String>): Map<String, HanziInfo> {
            if (chars.isEmpty()) return emptyMap()
            val out = HashMap<String, HanziInfo>()
            // Packaged inflated, like strokes.txt.
            context.assets.open("hanzi/info.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val parts = line.split('\t')
                    if (parts.size < 3 || parts[0] !in chars) continue
                    out[parts[0]] = parse(parts[1], parts[2])
                    if (out.size == chars.size) break
                }
            }
            return out
        }

        fun parse(packed: String, meaning: String): HanziInfo = HanziInfo(
            packed.split(';').filter { '=' in it }.associate { entry ->
                entry.substringBefore('=') to entry.substringAfter('=').split(',')
            },
            meaning,
        )
    }
}

internal data class LyricsHit(val id: Long, val title: String, val artist: String, val lines: List<String>, val source: String = "lrclib:$id")

/** Bounded GET shared by the lyrics clients. */
internal object LyricsHttp {
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    fun get(
        url: String,
        name: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 15_000,
    ): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", "and-diary/${BuildConfig.VERSION_NAME}")
            conn.setRequestProperty("Accept", "application/json")
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            if (conn.responseCode != 200) throw IOException("$name HTTP ${conn.responseCode}")
            val bytes = conn.inputStream.use { input ->
                // A captive portal or broken proxy must not make the app buffer an unbounded body.
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    if (buf.size() > MAX_BODY_BYTES) throw IOException("$name response too large")
                }
                buf.toByteArray()
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }
}

/** optString maps JSON null to the text "null". */
private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

/**
 * LRCLIB (https://lrclib.net) is a free, open lyrics API with no key. Only the typed query
 * leaves the device; nothing about the diary is sent.
 */
internal object LrclibClient {
    private const val ENDPOINT = "https://lrclib.net/api/search?q="

    fun search(query: String): List<LyricsHit> =
        parseSearch(LyricsHttp.get(ENDPOINT + URLEncoder.encode(query.trim(), "UTF-8"), "LRCLIB"))

    fun parseSearch(body: String): List<LyricsHit> {
        val arr = JSONArray(body)
        val hits = ArrayList<LyricsHit>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val text = obj.text("plainLyrics").takeIf { it.isNotBlank() }
                ?: obj.text("syncedLyrics").takeIf { it.isNotBlank() }
                ?: continue
            val lines = SongLyrics.clean(text)
            if (lines.isEmpty()) continue
            hits.add(LyricsHit(obj.optLong("id"), obj.text("trackName"), obj.text("artistName"), lines))
        }
        // The same song is often uploaded several times; keep one per title + artist + text.
        return hits.distinctBy { Triple(it.title, it.artist, it.lines) }
    }
}

/**
 * NetEase Cloud Music's keyless web endpoints, used only when LRCLIB has no usable hit or fails.
 * They are unofficial and may change or answer with an encrypted body outside China
 * (`abroad: true`); any answer that does not parse counts as no hits. Only the typed query
 * and the ids of its top hits are sent.
 */
internal object NeteaseClient {
    private const val BASE = "https://music.163.com/api"
    private val headers = mapOf("Referer" to "https://music.163.com/")

    /** Many uploads have no lyrics, so lyrics are fetched for this many top hits and the empty ones dropped. */
    private const val TOP_HITS = 6
    private const val CONNECT_MS = 6_000
    private const val READ_MS = 8_000
    /** No new lyric fetch starts after this, so a slow network cannot hold the search for minutes. */
    private const val BUDGET_MS = 15_000L

    private fun get(url: String) = LyricsHttp.get(url, "NetEase", headers, CONNECT_MS, READ_MS)
    private val instrumental = Regex("""^纯音乐[，,]?\s*请欣赏""")

    internal data class Song(val id: Long, val title: String, val artist: String)

    fun search(query: String, cancelled: () -> Boolean = { false }): List<LyricsHit> {
        val deadline = System.nanoTime() + BUDGET_MS * 1_000_000
        val songs = parseSearch(get("$BASE/search/get?type=1&limit=$TOP_HITS&s=" + URLEncoder.encode(query.trim(), "UTF-8")))
        val hits = ArrayList<LyricsHit>()
        for (song in songs.take(TOP_HITS)) {
            if (cancelled() || System.nanoTime() > deadline) break
            // One song's failure must not lose the others.
            val lines = runCatching { parseLyric(get("$BASE/song/lyric?lv=1&id=${song.id}")) }.getOrNull()
            if (!lines.isNullOrEmpty()) hits.add(LyricsHit(song.id, song.title, song.artist, lines, "netease:${song.id}"))
        }
        return hits.distinctBy { Triple(it.title, it.artist, it.lines) }
    }

    /**
     * The search result after a fallback: NetEase's hits when it has any. Otherwise LRCLIB's own
     * failure stands, since abroad NetEase answers "no hits" and an LRCLIB outage must not look
     * like a missing song; else no hits.
     */
    fun merge(lrclib: Result<List<LyricsHit>>, netease: Result<List<LyricsHit>>): Result<List<LyricsHit>> = when {
        netease.getOrNull()?.isNotEmpty() == true -> netease
        lrclib.isFailure -> lrclib
        else -> Result.success(emptyList())
    }

    fun parseSearch(body: String): List<Song> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (root.optInt("code") != 200) return emptyList()
        // Abroad, `result` is an encrypted string instead of an object.
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>()
        for (i in 0 until songs.length()) {
            val obj = songs.optJSONObject(i) ?: continue
            val id = obj.optLong("id")
            if (id <= 0) continue
            val artists = obj.optJSONArray("artists")
            val names = (0 until (artists?.length() ?: 0)).mapNotNull { j ->
                artists?.optJSONObject(j)?.text("name")?.takeIf { it.isNotBlank() }
            }
            out.add(Song(id, obj.text("name"), names.joinToString(", ")))
        }
        return out
    }

    /** `lrc.lyric` cleaned to Han lines; empty when the upload has none. */
    fun parseLyric(body: String): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val lrc = root.optJSONObject("lrc")?.text("lyric").orEmpty()
        // An instrumental has the placeholder line 纯音乐，请欣赏 ("instrumental, enjoy") instead of lyrics.
        return SongLyrics.clean(lrc.lineSequence().joinToString("\n") { jsonLine(it) ?: it })
            .filterNot { instrumental.containsMatchIn(it) }
    }

    /** NetEase puts credits as JSON lines (`{"t":0,"c":[{"tx":"作词: "},{"tx":"某人"}]}`); returns their text. */
    private fun jsonLine(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val parts = obj.optJSONArray("c") ?: return ""
        return (0 until parts.length()).joinToString("") { parts.optJSONObject(it)?.text("tx").orEmpty() }
    }
}

internal object SongLyrics {
    private val timestamp = Regex("""\[\d{1,3}:\d{2}(?:[.:]\d{1,3})?]""")
    /** LRC ID tags (`[ti:尘念]`, `[by:某人]`) carry metadata, not lyrics. */
    private val idTag = Regex("""^\[(?:ti|ar|al|au|by|re|ve|tool|length|offset|kana|#)\s*:[^\]]*]$""", RegexOption.IGNORE_CASE)
    private val whitespace = Regex("""[\s\p{Zs}]+""")

    fun isHan(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    private val credit = Regex(
        """(作?词|作?曲|编曲|制作人?|监制|出品(人|方)?|发行|企划|策划|统筹|录音(师|棚)?|混音(师)?|母带|和声|吉他|贝斯|鼓|弦乐|键盘|乐队|演奏|原唱|演唱|翻唱|版权|OP|SP|Lyrics?|Lyricist|Compos(er|ed)|Arrange[dr]?|Produce[dr]?|Vocals?|Guitar|Bass|Drums?|Keyboards?|Strings|Mix(ing|ed)?|Master(ing|ed)?|Recording|Engineer)""",
        RegexOption.IGNORE_CASE,
    )
    private val speaker = Regex("""^(男|女|合|男女|女男|合唱|齐|男声|女声)$""")

    /**
     * Drops LRC timestamps and ID tags, credit lines (`作词：…`, `Guitar:…`), and lines without any Han character.
     * Duet speaker labels (`男：…`) are stripped; other lines with a colon (`我说：…`) are lyrics.
     */
    fun clean(text: String): List<String> =
        text.lineSequence()
            .map { if (idTag.matches(it.trim())) "" else timestamp.replace(it, "").replace(whitespace, " ").trim() }
            .mapNotNull { line ->
                val colon = line.indexOfFirst { it == ':' || it == '：' }
                if (colon < 0) return@mapNotNull line
                val head = line.substring(0, colon).trim()
                when {
                    // A credit label is the whole head, possibly with a translation (`编曲 Music Arr`).
                    head.split(' ', '/', '&', '、').any { it.isNotEmpty() && credit.matches(it) } -> null
                    speaker.matches(head) -> line.substring(colon + 1).trim()
                    else -> line
                }
            }
            .filter { line -> line.isNotEmpty() && line.any(::isHan) }
            .toList()
}

/** One accepted lane stroke, in the 0–100 box of the character at [line]/[col]. */
internal class SongInk(
    val line: Int,
    val col: Int,
    val color: Int,
    val score: Int,
    /** Encoded `StrokeInputBatch`; kept as bytes so the file format stays plain JVM code. */
    val inputs: ByteArray,
)

/** A song practice: stored as `files/media/<date>/<uuid>.song.json`, one new file per save (like contours). */
internal class SongDocument(
    val title: String,
    val artist: String,
    val source: String,
    val lines: List<String>,
    val ink: MutableList<SongInk> = mutableListOf(),
    /** Lyrics as LRCLIB returned them, before any script conversion; same length per line as [lines]. */
    val orig: List<String> = lines,
) {
    val label: String get() = if (artist.isBlank()) title else "$title · $artist"

    /** Independent copy for a background save while the practice view keeps adding ink. */
    fun copy(): SongDocument = SongDocument(title, artist, source, lines, ink.toMutableList(), orig)

    /**
     * This song with [newLines] (same script switch, one character for one), keeping ink only on
     * cells whose character stays the same. Also returns how many written characters lose their ink.
     */
    fun withLines(newLines: List<String>): Pair<SongDocument, Int> {
        val (kept, lost) = ink.partition { s -> lines.getOrNull(s.line)?.getOrNull(s.col) == newLines.getOrNull(s.line)?.getOrNull(s.col) }
        return SongDocument(title, artist, source, newLines, kept.toMutableList(), orig) to lost.distinctBy { it.line to it.col }.size
    }

    fun averageScore(): Int = if (ink.isEmpty()) 0 else ink.map { it.score }.average().roundToInt().coerceIn(1, 100)

    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put("title", title)
        put("artist", artist)
        put("source", source)
        put("lines", JSONArray(lines))
        if (orig != lines) put("orig", JSONArray(orig))
        put("ink", JSONArray().apply {
            for (s in ink) {
                put(JSONObject().apply {
                    put("l", s.line)
                    put("c", s.col)
                    put("k", s.color)
                    put("s", s.score)
                    put("b", Base64.getEncoder().encodeToString(s.inputs))
                })
            }
        })
    }.toString()

    companion object {
        fun fromJson(json: String): SongDocument {
            val obj = JSONObject(json)
            if (obj.optInt("v") != 1) throw IOException("Unsupported song format")
            val linesArr = obj.getJSONArray("lines")
            val inkArr = obj.optJSONArray("ink") ?: JSONArray()
            val ink = MutableList(inkArr.length()) { i ->
                val s = inkArr.getJSONObject(i)
                SongInk(
                    line = s.getInt("l"),
                    col = s.getInt("c"),
                    color = s.getInt("k"),
                    score = s.getInt("s"),
                    inputs = Base64.getDecoder().decode(s.getString("b")),
                )
            }
            val lines = List(linesArr.length()) { linesArr.getString(it) }
            val origArr = obj.optJSONArray("orig")
            return SongDocument(
                title = obj.getString("title"),
                artist = obj.optString("artist"),
                source = obj.optString("source"),
                lines = lines,
                ink = ink,
                orig = origArr?.let { a -> List(a.length()) { a.getString(it) } }?.takeIf { it.size == lines.size } ?: lines,
            )
        }
    }
}

internal enum class HanScript { SIMPLIFIED, TRADITIONAL }

/**
 * Simplified <-> traditional conversion from `assets/hanzi/convert.txt.gz` (OpenCC, tools/import_opencc.py).
 * Every entry is one character for one character, so ink keeps its line and column.
 */
internal class HanziConvert(
    private val toTrad: Map<String, String>,
    private val toSimp: Map<String, String>,
    /** Characters valid in both scripts (后 is also "queen" in traditional): never evidence, kept in place. */
    private val shared: Set<Char> = emptySet(),
) {
    fun convert(line: String, to: HanScript): String {
        val map = if (to == HanScript.TRADITIONAL) toTrad else toSimp
        val out = StringBuilder(line.length)
        var i = 0
        while (i < line.length) {
            // Longest phrase first, so 头发 becomes 頭髮 rather than 頭發.
            val n = (minOf(MAX_PHRASE, line.length - i) downTo 1).firstOrNull { map.containsKey(line.substring(i, i + it)) }
            if (n == null) {
                out.append(line[i])
                i++
            } else {
                out.append(map.getValue(line.substring(i, i + n)))
                i += n
            }
        }
        return out.toString()
    }

    /** Traditional when more characters only exist in traditional form than only in simplified form. */
    fun script(lines: List<String>): HanScript {
        var trad = 0
        var simp = 0
        for (line in lines) for (c in line) {
            if (c in shared) continue
            val key = c.toString()
            if (toSimp.containsKey(key) && !toTrad.containsKey(key)) trad++
            if (toTrad.containsKey(key) && !toSimp.containsKey(key)) simp++
        }
        return if (trad > simp) HanScript.TRADITIONAL else HanScript.SIMPLIFIED
    }

    /**
     * [lines] in script [to]. Text already written that way is kept as fetched, except stray
     * characters that are never valid in [to] (来 in mostly traditional lyrics).
     */
    fun lines(orig: List<String>, to: HanScript): List<String> {
        if (script(orig) != to) return orig.map { convert(it, to) }
        val map = if (to == HanScript.TRADITIONAL) toTrad else toSimp
        return orig.map { line -> line.map { c -> if (c in shared) c else map[c.toString()]?.single() ?: c }.joinToString("") }
    }

    companion object {
        private const val MAX_PHRASE = 12

        /** Loads only entries made entirely of [chars], like [HanziPinyin.load]. */
        fun load(context: Context, chars: Set<Char>): HanziConvert {
            val toTrad = HashMap<String, String>()
            val toSimp = HashMap<String, String>()
            val shared = HashSet<Char>()
            context.assets.open("hanzi/convert.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) parse(line, chars, toTrad, toSimp, shared)
            }
            return HanziConvert(toTrad, toSimp, shared)
        }

        /** `s`/`t` convert toward traditional/simplified; upper case also marks the character [shared]. */
        fun parse(line: String, chars: Set<Char>?, toTrad: MutableMap<String, String>, toSimp: MutableMap<String, String>, shared: MutableSet<Char>) {
            val parts = line.split('\t')
            if (parts.size != 3 || parts[1].length != parts[2].length || parts[1].length > MAX_PHRASE) return
            if (chars != null && parts[1].any { it !in chars }) return
            when (parts[0]) {
                "s", "S" -> toTrad[parts[1]] = parts[2]
                "t", "T" -> toSimp[parts[1]] = parts[2]
                else -> return
            }
            if (parts[0] == "S" || parts[0] == "T") shared.add(parts[1][0])
        }
    }
}

internal object SongPracticeDialog {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "DiarySongIO").apply { isDaemon = true } }
    // Searches can stall for 25 s on a bad network; they must not hold up opening a saved song.
    private val net = Executors.newSingleThreadExecutor { r -> Thread(r, "DiarySongNet").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    /**
     * Opens the song search (when [initial] is null) or the practice sheet. [onSave] gets a fresh
     * snapshot after each finished lyric line, on picking a song, and on close when something changed.
     */
    fun show(
        context: Context,
        initial: SongDocument?,
        brushFamily: BrushFamily,
        brushColor: Int,
        onSave: (SongDocument) -> Unit,
        onDismiss: () -> Unit,
    ): Dialog {
        val density = context.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).roundToInt() }
        val palette = DiaryPalette.LIGHT
        // Not a fullscreen theme: the status bar stays, so the notification shade still opens.
        val dialog = Dialog(context, android.R.style.Theme_Material_Light_NoActionBar)
        var practice: SongPracticeView? = null
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        var infoDialog: Dialog? = null
        // Set once openSong exists; the script toggle in showPractice reloads through it.
        var reopen: (SongDocument) -> Unit = {}

        // Edge-to-edge (targetSdk 35+) lets the window run under the system bars; pad content clear of them.
        fun setContent(root: View) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                val bars = intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                if (Build.VERSION.SDK_INT >= 28) {
                    insets.displayCutout?.let { cut ->
                        bars[0] = maxOf(bars[0], cut.safeInsetLeft)
                        bars[1] = maxOf(bars[1], cut.safeInsetTop)
                        bars[2] = maxOf(bars[2], cut.safeInsetRight)
                        bars[3] = maxOf(bars[3], cut.safeInsetBottom)
                    }
                }
                v.setPadding(bars[0], bars[1], bars[2], bars[3])
                insets
            }
            dialog.setContentView(root)
            root.requestApplyInsets()
        }

        fun text(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            paint.isFakeBoldText = bold
        }

        fun button(labelRes: Int) = text(14f, palette.accent, bold = true).apply {
            setText(labelRes)
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(palette.paperSoft)
                setStroke(dp(1), palette.rule)
                cornerRadius = 8f * density
            }
        }

        fun header(title: String, sub: TextView?, extra: View?): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(12), dp(12))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(20f, palette.text, bold = true).apply {
                    this.text = title
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                sub?.let { addView(it) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            extra?.let { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }) }
            addView(text(24f, palette.muted).apply {
                setText(R.string.close_symbol)
                isClickable = true
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minHeight = dp(48)
                contentDescription = context.getString(R.string.song_close)
                setOnClickListener { dialog.dismiss() }
            })
        }

        fun showPractice(
            doc: SongDocument,
            strokes: Map<String, HanziStrokes>,
            pinyin: List<List<String?>>,
            info: Map<String, HanziInfo>,
            outlines: Map<String, List<android.graphics.Path>>,
            parts: Map<String, HanziParts>,
            decoded: List<StrokeInputBatch>,
            converter: HanziConvert?,
        ) {
            val status = text(13f, palette.muted)
            val showInfo = { char: String, reading: String?, charStrokes: HanziStrokes ->
                val entry = info[char]
                val word = HanziWord(
                    char = char,
                    pinyin = reading ?: entry?.readings?.keys?.firstOrNull { it != "*" } ?: "—",
                    hanViet = entry?.hanViet(reading)?.ifEmpty { null } ?: "—",
                    meaning = entry?.meaning?.ifEmpty { null } ?: "—",
                    strokes = charStrokes,
                )
                infoDialog?.dismiss()
                infoDialog = HanziPracticeDialog.show(
                    context,
                    word,
                    onCompleted = {},
                    onDismiss = {},
                    practice = false,
                    outlines = outlines[char],
                    parts = parts[char],
                )
            }
            val view = SongPracticeView(context, doc, decoded, strokes, pinyin, outlines, brushFamily, brushColor, palette, status::setText, showInfo) {
                onSave(it)
            }
            practice = view
            val scroll = ScrollView(context).apply {
                isFillViewport = true
                addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            view.scrollTo = { y -> scroll.smoothScrollTo(0, (y - scroll.height / 3).coerceAtLeast(0)) }
            val script = converter?.script(doc.lines) ?: HanScript.SIMPLIFIED
            val other = if (script == HanScript.SIMPLIFIED) HanScript.TRADITIONAL else HanScript.SIMPLIFIED
            val toggle = converter?.let { conv ->
                button(if (other == HanScript.TRADITIONAL) R.string.song_to_traditional else R.string.song_to_simplified).apply {
                    setOnClickListener {
                        val current = view.snapshot()
                        val (next, lostChars) = current.withLines(conv.lines(current.orig, other))
                        val switch = {
                            view.stopHint()
                            practice = null
                            // Saved before loading, so closing mid-load keeps the ink written so far.
                            onSave(next.copy())
                            reopen(next)
                        }
                        if (lostChars == 0) {
                            switch()
                        } else {
                            android.app.AlertDialog.Builder(context)
                                .setMessage(context.getString(R.string.song_switch_script_message, lostChars))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.song_switch_script) { _, _ -> switch() }
                                .show()
                        }
                    }
                }
            }
            setContent(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(palette.paper)
                addView(header(doc.label, status, toggle))
                // Outside the ScrollView, so it stays put while the lyrics scroll.
                addView(ScriptRibbon(context, script), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)))
                addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            })
            scroll.post { view.scrollToCurrent() }
        }

        fun openSong(picked: SongDocument, saveNow: Boolean, simplify: Boolean = false) {
            setContent(LinearLayout(context).apply {
                setBackgroundColor(palette.paper)
                gravity = Gravity.CENTER
                addView(text(15f, palette.muted).apply { setText(R.string.song_loading) })
            })
            io.execute {
                val converter = runCatching { HanziConvert.load(context, (picked.lines + picked.orig).flatMapTo(HashSet()) { it.asIterable() }) }
                    .onFailure { Log.e("DiarySong", "Could not read conversion table", it) }
                    .getOrNull()
                // New songs always start in simplified; the header button switches.
                val doc = if (simplify && converter != null) {
                    SongDocument(picked.title, picked.artist, picked.source, converter.lines(picked.orig, HanScript.SIMPLIFIED), picked.ink, picked.orig)
                } else {
                    picked
                }
                val chars = doc.lines.flatMap { line -> line.filter(SongLyrics::isHan).map(Char::toString) }.toSet()
                val strokes = runCatching { HanziStrokeBank.load(context, chars) }
                    .onFailure { Log.e("DiarySong", "Could not read stroke data", it) }
                    .getOrNull()
                val dict = runCatching { HanziPinyin.load(context, chars.mapTo(HashSet()) { it[0] }) }.getOrDefault(emptyMap())
                val pinyin = doc.lines.map { HanziPinyin.annotate(it, dict) }
                val info = runCatching { HanziInfo.load(context, chars) }.getOrDefault(emptyMap())
                val outlines = runCatching { HanziOutlines.load(context, chars) }.getOrDefault(emptyMap())
                val parts = runCatching { HanziParts.load(context, chars) }.getOrDefault(emptyMap())
                // Decoding thousands of saved strokes stays off the UI thread.
                val decoded = runCatching { doc.ink.map { StrokeInputBatch.decode(it.inputs) } }.getOrNull()
                main.post {
                    // dismiss() delivers its listener later; isShowing is already false.
                    if (closed.get() || !dialog.isShowing) return@post
                    if (decoded == null || strokes == null || (chars.isNotEmpty() && strokes.isEmpty())) {
                        // Never open over ink we cannot read (the next save would drop it), nor save a
                        // song whose characters have no stroke data to practise.
                        android.widget.Toast.makeText(context, R.string.ink_load_failed, android.widget.Toast.LENGTH_LONG).show()
                        dialog.dismiss()
                        return@post
                    }
                    if (saveNow) onSave(doc.copy())
                    showPractice(doc, strokes, pinyin, info, outlines, parts, decoded, converter)
                }
            }
        }

        fun showSearch() {
            val input = EditText(context).apply {
                setHint(R.string.song_search_hint)
                setSingleLine()
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                setTextColor(palette.text)
            }
            val status = text(13f, palette.muted).apply { setText(R.string.song_search_note) }
            val results = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val seq = java.util.concurrent.atomic.AtomicInteger(0)
            fun runSearch() {
                val query = input.text.toString().trim()
                if (query.isEmpty()) return
                val mine = seq.incrementAndGet()
                status.setText(R.string.song_searching)
                results.removeAllViews()
                net.execute {
                    val lrclib = runCatching { LrclibClient.search(query) }
                    var outcome = lrclib
                    // NetEase is asked only when LRCLIB had nothing usable or could not be reached.
                    // Without NetEase hits, an LRCLIB failure still reads as a failed search.
                    val fallback = lrclib.getOrNull()?.isEmpty() != false && !closed.get() && mine == seq.get()
                    if (fallback) {
                        main.post { if (!closed.get() && mine == seq.get()) status.setText(R.string.song_searching_netease) }
                        // Atomics: the search thread must see the dialog closing or a newer search.
                        val netease = runCatching { NeteaseClient.search(query) { closed.get() || mine != seq.get() } }
                        outcome = NeteaseClient.merge(lrclib, netease)
                    }
                    main.post {
                        if (closed.get() || !dialog.isShowing || mine != seq.get()) return@post
                        val hits = outcome.getOrNull()
                        when {
                            hits == null -> status.setText(R.string.song_search_failed)
                            hits.isEmpty() -> status.setText(R.string.song_no_results)
                            fallback -> status.text = context.getString(R.string.song_results_netease, hits.size)
                            else -> status.text = context.getString(R.string.song_results, hits.size)
                        }
                        for (hit in hits.orEmpty()) {
                            results.addView(LinearLayout(context).apply {
                                orientation = LinearLayout.VERTICAL
                                isClickable = true
                                setPadding(dp(16), dp(12), dp(16), dp(12))
                                background = GradientDrawable().apply {
                                    setColor(palette.paperSoft)
                                    setStroke(dp(1), palette.rule)
                                    cornerRadius = 8f * density
                                }
                                addView(text(17f, palette.text, bold = true).apply {
                                    text = SongDocument(hit.title, hit.artist, "", hit.lines).label
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                                addView(text(14f, palette.muted).apply {
                                    text = hit.lines.take(2).joinToString("  /  ")
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                })
                                setOnClickListener {
                                    openSong(SongDocument(hit.title, hit.artist, hit.source, hit.lines), saveNow = true, simplify = true)
                                }
                            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = dp(8)
                            })
                        }
                    }
                }
            }
            input.setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) { runSearch(); true } else false
            }
            val go = button(R.string.song_search).apply { setOnClickListener { runSearch() } }
            setContent(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(palette.paper)
                addView(header(context.getString(R.string.song_title), null, null))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), 0, dp(20), dp(8))
                    addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(go, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
                })
                addView(status.apply { setPadding(dp(20), 0, dp(20), dp(8)) })
                addView(ScrollView(context).apply {
                    addView(results.apply { setPadding(dp(20), 0, dp(20), dp(20)) })
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            })
        }

        reopen = { openSong(it, saveNow = false) }
        if (initial == null) showSearch() else openSong(initial, saveNow = false)
        dialog.setOnDismissListener {
            closed.set(true)
            infoDialog?.dismiss()
            practice?.let { view ->
                view.stopHint()
                if (view.dirty) onSave(view.snapshot())
            }
            onDismiss()
        }
        dialog.show()
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            @Suppress("DEPRECATION")
            statusBarColor = palette.paper
            // The sheet is always ivory: dark status and navigation icons.
            if (Build.VERSION.SDK_INT >= 30) {
                val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                insetsController?.setSystemBarsAppearance(light, light)
            } else {
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
        return dialog
    }
}

/** Decorative band above the lyrics: ink-wash lace for traditional, embossed gold for simplified. */
@SuppressLint("ViewConstructor")
internal class ScriptRibbon(context: Context, script: HanScript) : View(context) {
    private val art = runCatching {
        val name = if (script == HanScript.TRADITIONAL) "traditional" else "simplified"
        context.assets.open("ribbons/$name.webp").use(android.graphics.BitmapFactory::decodeStream)
    }.getOrNull()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val bitmap = art ?: return
        // Mirrored tiles hide the seam between repeats of a pattern that was not drawn to tile.
        paint.shader = android.graphics.BitmapShader(bitmap, android.graphics.Shader.TileMode.MIRROR, android.graphics.Shader.TileMode.CLAMP).apply {
            setLocalMatrix(android.graphics.Matrix().apply { val k = h.toFloat() / bitmap.height; setScale(k, k) })
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (art != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

/**
 * One row pair per wrapped lyric line: the target text, then a 64dp writing lane (2 diary rules)
 * where each Han character has a square cell with its silhouette. Strokes must match the next
 * expected stroke in order; a wrong stroke is dropped and the expected one flashes as a hint.
 */
@SuppressLint("ViewConstructor")
internal class SongPracticeView(
    context: Context,
    private val doc: SongDocument,
    decoded: List<StrokeInputBatch>,
    private val strokeData: Map<String, HanziStrokes>,
    private val pinyin: List<List<String?>>,
    private val outlineData: Map<String, List<Path>>,
    private val brushFamily: BrushFamily,
    private val brushColor: Int,
    private val palette: DiaryPalette,
    private val onStatus: (String) -> Unit,
    private val onInfo: (String, String?, HanziStrokes) -> Unit,
    private val onLineDone: (SongDocument) -> Unit,
) : View(context) {
    private class Cell(val line: Int, val col: Int, val char: String, val strokes: HanziStrokes?, val pinyin: String?, val x: Float, val row: Int) {
        /** Filled stroke shapes, when they pair one-to-one with [strokes]. */
        var outlines: List<Path>? = null
    }

    private val density = resources.displayMetrics.density
    private val pinyinH = 14f * density
    private val ruleH = 32f * density
    private val headH = pinyinH + ruleH
    private val laneH = 64f * density
    private val cellW = laneH
    // Leaves room above each row's pinyin for the selected character's button group.
    private val rowGap = 26f * density
    private val rowH = headH + laneH + rowGap
    private val padX = 24f * density
    private val padTop = 28f * density

    private var cells: List<Cell> = emptyList()
    private var rows = 0
    private val renderer = CanvasStrokeRenderer.create()
    private val identity = android.graphics.Matrix()
    private val finished = HashMap<Long, MutableList<Stroke>>()
    // Brush size and epsilon are in the cell's 0–100 box; 9 units ≈ 5.8dp on a 64dp cell.
    private val brush = Brush.createWithColorIntArgb(brushFamily, brushColor, 9f, 0.1f)

    var dirty = false
        private set
    var scrollTo: (Int) -> Unit = {}

    private var currentIndex = -1
    /** A finished character the user tapped to write again; it is current until rewritten. */
    private var redoKey: Long? = null
    private val palmGuard = PalmGuard(resources.displayMetrics.density)
    private val dwell = InkDwell(radius = 2f * resources.displayMetrics.density)
    private var penId = -1
    private var penDownX = 0f
    private var penDownY = 0f
    private var live: MutableStrokeInputBatch? = null
    private var liveStroke: Stroke? = null
    private val livePoints = ArrayList<Pair<Float, Float>>()
    private var liveCell: Cell? = null
    private var downTime = 0L
    private val scratch = StrokeInput()

    private var hintAnimator: ValueAnimator? = null
    private var hintProgress = -1f
    private var hintKey: Long? = null
    private var hintFrom = 0
    private var hintCount = 0
    /** Character tapped with the pen; null means the current character is selected. */
    private var selectedKey: Long? = null
    private var fingerButton: Int = NO_BUTTON
    private var fingerId = -1
    private var fingerDownX = 0f
    private var fingerDownY = 0f

    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.text
        textSize = 22f * density
        textAlign = Paint.Align.CENTER
    }
    private val doneTargetPaint = Paint(targetPaint).apply { color = palette.muted }
    private val pinyinPaint = Paint(targetPaint).apply {
        color = palette.accent
        textSize = 11f * density
    }
    private val rulePaint = Paint().apply { color = palette.rule; strokeWidth = 1f * density }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.rule
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.rule
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val currentCellPaint = Paint(cellPaint).apply { color = palette.accent; strokeWidth = 2f * density }
    private val silhouettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x59000000 or (palette.muted and 0x00ffffff)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 6f * density
    }
    private val hintPaint = Paint(silhouettePaint).apply { color = palette.accent; strokeWidth = 5f * density }
    // Box-unit paints, drawn inside the cell's 0–100 transform.
    private val silhouetteFill = HanziGlyph.fillPaint(0x40000000 or (palette.muted and 0x00ffffff))
    private val hintFill = HanziGlyph.fillPaint(palette.accent)
    private val hintGrow = HanziGlyph.growPaint(palette.accent)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accent }
    private val buttonFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accent }
    private val buttonIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.paper
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2f * density
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val buttonR = 11f * density
    private val rewriteIcon = ToolIconView(context, ToolIconKind.UNDO).apply {
        iconColor = palette.paper
        val size = (buttonR * 1.6f).roundToInt()
        measure(MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY))
        layout(0, 0, size, size)
    }
    private val path = Path()
    private val rect = RectF()

    init {
        doc.ink.forEachIndexed { i, s ->
            finished.getOrPut(key(s.line, s.col)) { mutableListOf() }.add(Stroke(brushFor(s.color), decoded[i]))
        }
    }

    private fun key(line: Int, col: Int): Long = (line.toLong() shl 20) or col.toLong()
    private fun brushFor(color: Int) = if (color == brushColor) brush else Brush.createWithColorIntArgb(brushFamily, color, 9f, 0.1f)
    private fun doneCount(cell: Cell): Int = finished[key(cell.line, cell.col)]?.size ?: 0
    private fun laneTop(cell: Cell): Float = padTop + cell.row * rowH + headH
    private fun isPracticable(cell: Cell) = cell.strokes != null && cell.strokes.isNotEmpty()

    fun snapshot(): SongDocument = doc.copy()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        // Status text changes re-measure the sheet; cells only move when the width does.
        if (width != laidOutWidth) {
            layoutCells(width)
            laidOutWidth = width
        }
        setMeasuredDimension(width, (padTop * 2 + rows * rowH).roundToInt())
    }

    private var laidOutWidth = -1

    private fun layoutCells(width: Int) {
        val perRow = floor((width - padX * 2) / cellW).toInt().coerceAtLeast(4)
        val out = ArrayList<Cell>()
        var row = 0
        doc.lines.forEachIndexed { li, line ->
            var x = padX
            var used = 0
            line.forEachIndexed { ci, c ->
                if (c.isWhitespace()) {
                    if (used > 0) x += cellW / 2f
                    return@forEachIndexed
                }
                if (used >= perRow || x + cellW > width - padX + 1f) {
                    row++
                    x = padX
                    used = 0
                }
                val ch = c.toString()
                val cell = Cell(li, ci, ch, if (SongLyrics.isHan(c)) strokeData[ch] else null, pinyin.getOrNull(li)?.getOrNull(ci), x, row)
                cell.outlines = outlineData[ch]?.takeIf { it.size == cell.strokes?.size }
                out.add(cell)
                x += cellW
                used++
            }
            row++
        }
        cells = out
        rows = row
        updateCurrent()
    }

    private fun updateCurrent() {
        val before = currentIndex
        redoKey?.let { k ->
            val redo = cells.firstOrNull { key(it.line, it.col) == k }
            if (redo == null || doneCount(redo) >= redo.strokes!!.size) redoKey = null
        }
        currentIndex = redoKey?.let { k -> cells.indexOfFirst { key(it.line, it.col) == k } }
            ?: cells.indexOfFirst { isPracticable(it) && doneCount(it) < it.strokes!!.size }
        val total = cells.count(::isPracticable)
        val done = cells.count { isPracticable(it) && doneCount(it) >= it.strokes!!.size }
        val cell = cells.getOrNull(currentIndex)
        onStatus(
            if (cell == null) {
                context.getString(R.string.song_status_done, total, doc.averageScore())
            } else {
                context.getString(R.string.song_status, done, total, doneCount(cell) + 1, cell.strokes!!.size)
            },
        )
        if (currentIndex != before) selectedKey = null
        if (before >= 0 && currentIndex != before) {
            val prev = cells[before]
            if (cell == null || cell.line != prev.line) {
                // dirty stays set: closing saves again, which retries a line save that failed.
                onLineDone(snapshot())
            }
            if (cell != null && cell.row != prev.row) scrollToCurrent()
        }
    }

    fun scrollToCurrent() {
        cells.getOrNull(currentIndex)?.let { scrollTo(laneTop(it).roundToInt()) }
    }

    fun stopHint() {
        hintAnimator?.cancel()
        hintAnimator = null
        hintProgress = -1f
        hintKey = null
    }

    /** Next stroke of the current character, or the whole stroke order of a finished one. */
    private fun playHint(cell: Cell? = selectedCell()) {
        cell ?: return
        val strokes = cell.strokes ?: return
        val done = doneCount(cell)
        stopHint()
        hintKey = key(cell.line, cell.col)
        val nextStroke = done < strokes.size && cell === cells.getOrNull(currentIndex)
        hintFrom = if (nextStroke) done else 0
        hintCount = if (nextStroke) 1 else strokes.size
        hintAnimator = ValueAnimator.ofFloat(0f, hintCount.toFloat()).apply {
            duration = 750L * hintCount
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { hintProgress = it.animatedValue as Float; invalidate() }
            // A full replay clears itself so the hint fill does not stay over the user's ink.
            if (!nextStroke) {
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (hintAnimator === animation) {
                            stopHint()
                            invalidate()
                        }
                    }
                })
            }
            start()
        }
    }

    private fun selectedCell(): Cell? =
        selectedKey?.let { k -> cells.firstOrNull { key(it.line, it.col) == k } } ?: cells.getOrNull(currentIndex)

    /** Buttons float in a row above the selected character's pinyin: hint | info | rewrite. */
    private fun buttonCenter(cell: Cell, button: Int): Pair<Float, Float> {
        val step = BUTTON_STEP_DP * density
        return cell.x + cellW / 2f + (button - INFO_BUTTON) * step to padTop + cell.row * rowH - buttonR - 2f * density
    }

    /** Re-practice shows on any selected character except a current one with no ink yet. */
    private fun showsRedo(cell: Cell) = cell !== cells.getOrNull(currentIndex) || doneCount(cell) > 0

    private fun buttonAt(x: Float, y: Float): Int {
        val cell = selectedCell() ?: return NO_BUTTON
        // Each button takes half the spacing on either side, so neighbours never overlap.
        val capped = BUTTON_STEP_DP * density / 2f
        for (button in HINT_BUTTON..REDO_BUTTON) {
            if (button == REDO_BUTTON && !showsRedo(cell)) continue
            val (bx, by) = buttonCenter(cell, button)
            if (hypot(x - bx, y - by) <= capped) return button
        }
        return NO_BUTTON
    }

    private fun pressButton(button: Int) {
        val cell = selectedCell() ?: return
        when (button) {
            HINT_BUTTON -> playHint(cell)
            INFO_BUTTON -> cell.strokes?.let { onInfo(cell.char, cell.pinyin, it) }
            REDO_BUTTON -> startRedo(cell)
        }
        invalidate()
    }

    private fun drawButtons(canvas: Canvas, cell: Cell) {
        for (button in HINT_BUTTON..REDO_BUTTON) {
            if (button == REDO_BUTTON && !showsRedo(cell)) continue
            val (bx, by) = buttonCenter(cell, button)
            canvas.drawCircle(bx, by, buttonR, buttonFill)
            if (button != REDO_BUTTON) {
                buttonIcon.style = Paint.Style.FILL
                val glyph = if (button == HINT_BUTTON) "?" else "i"
                canvas.drawText(glyph, bx, by - (buttonIcon.descent() + buttonIcon.ascent()) / 2f, buttonIcon)
                buttonIcon.style = Paint.Style.STROKE
                continue
            }
            // The toolbar's Undo arrow, so rewrite reads the same as Undo everywhere.
            val half = rewriteIcon.width / 2f
            val save = canvas.save()
            canvas.translate(bx - half, by - half)
            rewriteIcon.draw(canvas)
            canvas.restoreToCount(save)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(DiaryPalette.LIGHT.paper)
        for (r in 0 until rows) {
            val top = padTop + r * rowH
            canvas.drawLine(padX, top + headH, width - padX, top + headH, rulePaint)
            canvas.drawLine(padX, top + headH + laneH, width - padX, top + headH + laneH, rulePaint)
        }
        val selected = selectedCell()
        for (cell in cells) {
            val rowTop = padTop + cell.row * rowH
            val cx = cell.x + cellW / 2f
            val baseline = rowTop + pinyinH + ruleH / 2f - (targetPaint.descent() + targetPaint.ascent()) / 2f
            val done = isPracticable(cell) && doneCount(cell) >= cell.strokes!!.size
            // Furigana-style reading above each character.
            cell.pinyin?.let { canvas.drawText(it, cx, rowTop + pinyinH - 2f * density, pinyinPaint) }
            canvas.drawText(cell.char, cx, baseline, if (done) doneTargetPaint else targetPaint)
            val strokes = cell.strokes ?: continue
            if (strokes.isEmpty()) continue
            val top = laneTop(cell)
            rect.set(cell.x + 2f * density, top + 2f * density, cell.x + cellW - 2f * density, top + laneH - 2f * density)
            canvas.drawLine(rect.centerX(), rect.top, rect.centerX(), rect.bottom, gridPaint)
            canvas.drawLine(rect.left, rect.centerY(), rect.right, rect.centerY(), gridPaint)
            canvas.drawRect(rect, if (cell === selected) currentCellPaint else cellPaint)
            val count = doneCount(cell)
            val outlines = cell.outlines
            if (count < strokes.size && outlines == null) {
                for (s in strokes) drawNormalized(canvas, cell, s, 1f, silhouettePaint)
            }
            val inkKey = key(cell.line, cell.col)
            val ink = finished[inkKey]
            val hinting = hintKey == inkKey && hintProgress >= 0f
            val save = canvas.save()
            canvas.translate(cell.x, top)
            canvas.scale(cellW / 100f, laneH / 100f)
            if (count < strokes.size && outlines != null) {
                for (o in outlines) canvas.drawPath(o, silhouetteFill)
            }
            ink?.forEach { renderer.draw(canvas, it, identity) }
            if (liveCell === cell) liveStroke?.let { renderer.draw(canvas, it, identity) }
            // Hint draws over the ink so a finished character can replay its stroke order.
            if (hinting && outlines != null) {
                val shown = hintProgress.toInt().coerceAtMost(hintCount - 1)
                for (k in 0..shown) {
                    val i = hintFrom + k
                    val outline = outlines.getOrNull(i) ?: break
                    if (k < shown) canvas.drawPath(outline, hintFill)
                    else HanziGlyph.drawGrowing(canvas, outline, strokes[i], (hintProgress - shown).coerceIn(0.05f, 1f), hintGrow)
                }
            }
            canvas.restoreToCount(save)
            if (hinting) {
                val shown = hintProgress.toInt().coerceAtMost(hintCount - 1)
                for (k in 0..shown) {
                    val stroke = strokes.getOrNull(hintFrom + k) ?: break
                    if (outlines == null) {
                        drawNormalized(canvas, cell, stroke, if (k < shown) 1f else (hintProgress - shown).coerceIn(0.05f, 1f), hintPaint)
                    }
                    if (k == shown) {
                        val (sx, sy) = toView(cell, stroke.first())
                        canvas.drawCircle(sx, sy, 3f * density, dotPaint)
                    }
                }
            }
        }
        selected?.let { drawButtons(canvas, it) }
    }

    private fun toView(cell: Cell, p: Pair<Float, Float>): Pair<Float, Float> =
        cell.x + p.first / 100f * cellW to laneTop(cell) + p.second / 100f * laneH

    private fun drawNormalized(canvas: Canvas, cell: Cell, points: List<Pair<Float, Float>>, fraction: Float, paint: Paint) {
        val pts = if (fraction >= 1f) points else points.take((points.size * fraction).toInt().coerceAtLeast(2))
        path.reset()
        pts.forEachIndexed { i, p ->
            val (x, y) = toView(cell, p)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        palmGuard.track(event)
        return super.dispatchHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        palmGuard.track(event)
        val index = event.actionIndex
        // Holding the S Pen side button turns pen events into Samsung's 211-214 actions.
        val action = SamsungPen.action(event)
        // The system cancelled the lifting pointer (palm or accidental touch): drop it, never score it.
        val canceled = Build.VERSION.SDK_INT >= 33 && (event.flags and MotionEvent.FLAG_CANCELED) != 0
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tool = event.getToolType(index)
                if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_MOUSE) {
                    if (penId == -1) startPen(event, index)
                } else if (action == MotionEvent.ACTION_DOWN) {
                    // Fingers scroll the sheet; a resting palm is held here so the sheet stays still.
                    val palm = palmGuard.isPalm(event, index)
                    fingerButton = if (palm) NO_BUTTON else buttonAt(event.x, event.y)
                    if (!palm && fingerButton == NO_BUTTON) return false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    fingerId = event.getPointerId(index)
                    fingerDownX = event.x
                    fingerDownY = event.y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val pen = event.findPointerIndex(penId)
                if (pen >= 0) addSamples(event, pen)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointer = event.getPointerId(index)
                if (penId != -1 && pointer == penId) {
                    if (canceled) {
                        clearLive()
                    } else {
                        addSamples(event, index)
                        live?.let { batch ->
                            dwell.settle { x, y, t, p ->
                                val cell = liveCell ?: return@settle
                                scratch.update((x - cell.x) / cellW * 100f, (y - laneTop(cell)) / laneH * 100f, t, InputToolType.STYLUS, StrokeInput.NO_STROKE_UNIT_LENGTH, p, StrokeInput.NO_TILT, StrokeInput.NO_ORIENTATION)
                                runCatching { batch.add(scratch) }
                            }
                        }
                        finishStroke(event.getX(index), event.getY(index), event.eventTime)
                    }
                    penId = -1
                } else if (pointer == fingerId) {
                    val x = event.getX(index)
                    val y = event.getY(index)
                    if (!canceled && fingerButton != NO_BUTTON && hypot(x - fingerDownX, y - fingerDownY) < TAP_SLOP_DP * density) {
                        pressButton(fingerButton)
                    }
                    fingerButton = NO_BUTTON
                    fingerId = -1
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                clearLive()
                penId = -1
                fingerButton = NO_BUTTON
                fingerId = -1
            }
        }
        invalidate()
        return true
    }

    private fun startPen(event: MotionEvent, index: Int) {
        parent?.requestDisallowInterceptTouchEvent(true)
        stopHint()
        penId = event.getPointerId(index)
        penDownX = event.getX(index)
        penDownY = event.getY(index)
        downTime = event.eventTime
        livePoints.clear()
        val cell = cells.getOrNull(currentIndex) ?: return
        liveCell = cell
        live = MutableStrokeInputBatch()
        dwell.reset()
        addSamples(event, index)
    }

    private fun addSamples(event: MotionEvent, pointer: Int) {
        val cell = liveCell ?: return
        val batch = live ?: return
        for (h in 0..event.historySize) {
            val past = h < event.historySize
            val x = if (past) event.getHistoricalX(pointer, h) else event.getX(pointer)
            val y = if (past) event.getHistoricalY(pointer, h) else event.getY(pointer)
            val t = (if (past) event.getHistoricalEventTime(h) else event.eventTime) - downTime
            val p = dwell.pressure(x, y, t, (if (past) event.getHistoricalPressure(pointer, h) else event.getPressure(pointer)).coerceIn(0f, 1f))
            val nx = (x - cell.x) / cellW * 100f
            val ny = (y - laneTop(cell)) / laneH * 100f
            val last = livePoints.lastOrNull()
            if (last != null && LassoGeometry.isDuplicateStrokeSample(last.first, last.second, lastElapsed, nx, ny, t)) continue
            scratch.update(nx, ny, t, InputToolType.STYLUS, StrokeInput.NO_STROKE_UNIT_LENGTH, p, StrokeInput.NO_TILT, StrokeInput.NO_ORIENTATION)
            runCatching { batch.add(scratch) }.onSuccess {
                livePoints.add(nx to ny)
                lastElapsed = t
            }
        }
        liveStroke = if (batch.isEmpty()) null else Stroke(brush, batch.toImmutable())
    }

    private var lastElapsed = 0L

    /** A practicable character under ([x], [y]), on its lane cell or its model character above. */
    private fun cellAt(x: Float, y: Float): Cell? = cells.firstOrNull { cell ->
        isPracticable(cell) &&
            x >= cell.x && x <= cell.x + cellW &&
            y >= padTop + cell.row * rowH && y <= laneTop(cell) + laneH
    }

    private fun finishStroke(upX: Float, upY: Float, upTime: Long) {
        val cell = liveCell
        val batch = live
        val points = livePoints.toList()
        clearLive()
        // A pen tap presses a corner button, or selects another character to show its buttons.
        val tap = upTime - downTime < TAP_MS && hypot(upX - penDownX, upY - penDownY) < TAP_SLOP_DP * density
        if (tap) {
            val button = buttonAt(penDownX, penDownY)
            if (button != NO_BUTTON) {
                pressButton(button)
                return
            }
            cellAt(penDownX, penDownY)?.takeIf { it !== cell }?.let {
                stopHint()
                selectedKey = key(it.line, it.col)
                return
            }
        }
        // A quick dot is a real stroke; a tap that barely moved is not, and must not score as one.
        if (HanziStrokeMatcher.polylineLength(points) < HanziStrokeMatcher.MIN_STROKE_BOX) {
            if (tap) selectedKey = cellAt(penDownX, penDownY)?.let { key(it.line, it.col) }
            return
        }
        if (cell == null || batch == null || batch.isEmpty()) return
        val strokes = cell.strokes ?: return
        val index = doneCount(cell)
        if (index >= strokes.size) return
        val score = HanziStrokeMatcher.matchScore(points, strokes[index])
        // Writing in the current character takes the selection back to it.
        selectedKey = null
        if (score == null) {
            playHint(cell)
            return
        }
        val inputs = batch.toImmutable()
        doc.ink.add(SongInk(cell.line, cell.col, brushColor, score, inputs.encode()))
        finished.getOrPut(key(cell.line, cell.col)) { mutableListOf() }.add(Stroke(brush, inputs))
        dirty = true
        updateCurrent()
    }

    private fun startRedo(cell: Cell) {
        doc.ink.removeAll { it.line == cell.line && it.col == cell.col }
        finished.remove(key(cell.line, cell.col))
        redoKey = key(cell.line, cell.col)
        selectedKey = null
        stopHint()
        dirty = true
        updateCurrent()
    }

    private companion object {
        const val TAP_MS = 350L
        const val TAP_SLOP_DP = 10f
        const val NO_BUTTON = 0
        const val BUTTON_STEP_DP = 36f
        const val HINT_BUTTON = 1
        const val INFO_BUTTON = 2
        const val REDO_BUTTON = 3
    }

    private fun clearLive() {
        live = null
        liveStroke = null
        liveCell = null
        livePoints.clear()
        lastElapsed = 0L
    }
}
