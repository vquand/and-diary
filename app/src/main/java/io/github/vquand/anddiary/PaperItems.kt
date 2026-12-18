package io.github.vquand.anddiary

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.util.LruCache
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

internal enum class PaperItemKind(val wire: String) {
    STICKER("sticker"),
    PHOTO("photo"),
    VIDEO("video"),
    AUDIO("audio"),
    HANZI("hanzi"),
    CONTOUR("contour"),
    WASHI_TAPE("washi_tape"),
    SONG("song"),

    /** Typed text from the web companion: `label` holds the text, laid out at `width`. */
    TEXT("text"),
    ;

    /** Its `ref` names a file in `files/media/<date>/`: pruned, synced, and deleted with the item. */
    val isMediaBacked: Boolean get() = this == PHOTO || this == VIDEO || this == AUDIO || this == CONTOUR || this == SONG

    /** Draws fixed-size contents, so it is moved and rotated but never resized or pinch-scaled. */
    val isFixedSize: Boolean get() = this == AUDIO || this == SONG || this == TEXT

    /** Drawn from its fields alone, with no bitmap to load. */
    val hasNoBitmap: Boolean get() = this == AUDIO || this == HANZI || this == SONG || this == TEXT

    companion object {
        fun fromWire(value: String): PaperItemKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * A song card's size lives in its height alone (no new items key): 72dp shows the title, a 64dp
 * header plus one 32dp ruled line per lyric row shows lyrics, 4 rows (scrolled inside) or all.
 * sync-worker/web/editor.js mirrors these numbers.
 */
internal object SongCardSize {
    const val TITLE_DP = 72f

    /** Under this a card shows only its title: halfway between the title (72dp) and one lyric row (96dp). */
    const val TITLE_MAX_DP = 84f
    const val HEADER_DP = 64f
    const val ROW_DP = 32f
    const val COMPACT_ROWS = 4

    enum class Mode { TITLE, COMPACT, COMPLETE }

    fun mode(heightPx: Float, density: Float): Mode = when {
        heightPx < TITLE_MAX_DP * density -> Mode.TITLE
        heightPx <= (HEADER_DP + ROW_DP * COMPACT_ROWS + 1f) * density -> Mode.COMPACT
        else -> Mode.COMPLETE
    }

    /** Title, then 4 rows, then every row, then title again; a song of 4 rows or fewer skips the 4-row step. */
    fun nextHeight(heightPx: Float, lineCount: Int, density: Float): Float {
        val rows = lineCount.coerceAtLeast(1)
        val next = when (mode(heightPx, density)) {
            Mode.TITLE -> if (rows > COMPACT_ROWS) Mode.COMPACT else Mode.COMPLETE
            Mode.COMPACT -> if (rows > COMPACT_ROWS) Mode.COMPLETE else Mode.TITLE
            Mode.COMPLETE -> Mode.TITLE
        }
        return when (next) {
            Mode.TITLE -> TITLE_DP * density
            Mode.COMPACT -> (HEADER_DP + ROW_DP * COMPACT_ROWS) * density
            Mode.COMPLETE -> (HEADER_DP + ROW_DP * rows) * density
        }
    }
}

/**
 * A `text` item's style, kept in its otherwise unused `ref` as `font|sizeDp|AARRGGBB`
 * (sync-worker/web/app.js writes it). An empty or unknown part falls back to the default.
 */
internal data class TextStyle(val font: String = "", val sizeDp: Float = DEFAULT_SIZE_DP, val color: Int? = null) {
    /** Lines snap to the page's 32dp rules: one rule per line, two for large type. */
    val lineDp: Float get() = 32f * max(1f, ceil(sizeDp * 1.3f / 32f))

    companion object {
        const val DEFAULT_SIZE_DP = 20f

        /** Bundled in assets/fonts/<id>.ttf (SIL OFL); "" is the system font. */
        val FONTS = listOf("patrick_hand", "dancing_script", "lora", "mali")

        fun parse(ref: String): TextStyle {
            val parts = ref.split('|')
            return TextStyle(
                font = parts.getOrNull(0)?.takeIf { it in FONTS }.orEmpty(),
                sizeDp = parts.getOrNull(1)?.toFloatOrNull()?.takeIf { it in 8f..96f } ?: DEFAULT_SIZE_DP,
                color = parts.getOrNull(2)?.takeIf { it.length == 8 }?.toLongOrNull(16)?.toInt(),
            )
        }
    }
}

internal data class HanziWord(
    val char: String,
    val pinyin: String,
    val hanViet: String,
    val meaning: String,
    val strokes: List<List<Pair<Float, Float>>>,
)

internal data class HanziCatalog(val words: List<HanziWord>) {
    fun find(char: String): HanziWord? = words.firstOrNull { it.char == char }
}

internal data class HanziHistory(
    val practicedCounts: Map<String, Int> = emptyMap(),
    val seenChars: Set<String> = emptySet(),
)

internal object HanziWordSelector {
    fun parseCanonicalItemsDate(filename: String): LocalDate? {
        if (!filename.endsWith(".items")) return null
        val stem = filename.removeSuffix(".items")
        val parsed = runCatching { LocalDate.parse(stem) }.getOrNull() ?: return null
        return if (parsed.toString() == stem) parsed else null
    }

    fun scanOtherDaysHistory(
        entriesDir: File,
        excludeDate: LocalDate,
        readJson: (File) -> String = { file -> String(AtomicFile(file).readFully(), Charsets.UTF_8) },
    ): HanziHistory {
        val files = entriesDir.listFiles() ?: return HanziHistory()
        val practicedCounts = HashMap<String, Int>()
        val seenChars = HashSet<String>()
        for (file in files) {
            if (!file.isFile) continue
            val date = parseCanonicalItemsDate(file.name) ?: continue
            if (date == excludeDate) continue
            val items = DayState.of(date).lock.withLock {
                val json = runCatching { readJson(file) }.getOrNull() ?: return@withLock null
                runCatching { PaperItemsStore.decodeItemsJson(json) }.getOrNull()
            } ?: continue
            for (item in items) {
                if (item.kind != PaperItemKind.HANZI) continue
                seenChars.add(item.ref)
                if (item.score > 0) {
                    practicedCounts[item.ref] = (practicedCounts[item.ref] ?: 0) + 1
                }
            }
        }
        return HanziHistory(practicedCounts = practicedCounts, seenChars = seenChars)
    }

    fun pickNextWord(
        words: List<HanziWord>,
        currentDayItems: List<PaperItem>,
        otherDaysHistory: HanziHistory,
        random: Random = Random.Default,
    ): HanziWord? {
        if (words.isEmpty()) return null
        val currentDayChars = HashSet<String>()
        val totalPracticeCounts = HashMap(otherDaysHistory.practicedCounts)
        val allSeenChars = HashSet(otherDaysHistory.seenChars)
        for (item in currentDayItems) {
            if (item.kind != PaperItemKind.HANZI) continue
            currentDayChars.add(item.ref)
            allSeenChars.add(item.ref)
            if (item.score > 0) {
                totalPracticeCounts[item.ref] = (totalPracticeCounts[item.ref] ?: 0) + 1
            }
        }

        val fresh = words.filter { it.char !in allSeenChars }
        if (fresh.isNotEmpty()) return fresh[random.nextInt(fresh.size)]

        val unpracticedNotToday = words.filter {
            (totalPracticeCounts[it.char] ?: 0) == 0 && it.char !in currentDayChars
        }
        if (unpracticedNotToday.isNotEmpty()) {
            return unpracticedNotToday[random.nextInt(unpracticedNotToday.size)]
        }

        val pool = words.filter { it.char !in currentDayChars }.ifEmpty { words }
        val minCount = pool.minOf { totalPracticeCounts[it.char] ?: 0 }
        val leastPracticed = pool.filter { (totalPracticeCounts[it.char] ?: 0) == minCount }
        return leastPracticed[random.nextInt(leastPracticed.size)]
    }
}

internal data class PaperItem(
    val id: String,
    val kind: PaperItemKind,
    val ref: String,
    val label: String,
    /**
     * Media duration in ms for video/audio; overloaded as stroke count for hanzi/contour,
     * Han character count for song, and as [WashiEdgeStyle.wireCode] for [PaperItemKind.WASHI_TAPE].
     */
    val durationMs: Long,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val score: Int = 0,
    val rotation: Float = 0f,
)

internal val PaperItem.washiEdgeStyle: WashiEdgeStyle
    get() = WashiEdgeStyle.fromDurationMs(durationMs)

internal data class StickerPack(
    val id: String,
    val name: String,
    val description: String,
)

internal data class StickerSpec(
    val id: String,
    val packId: String,
    val file: String,
    val label: String,
    val description: String,
    val tags: List<String>,
    val sheet: String? = null,
    val cols: Int = 1,
    val rows: Int = 1,
    val col: Int = 0,
    val row: Int = 0,
) {
    private val searchBlob: String by lazy {
        buildString {
            append(label.lowercase(Locale.US))
            append(' ')
            append(id.lowercase(Locale.US))
            append(' ')
            append(packId.lowercase(Locale.US))
            append(' ')
            append(description.lowercase(Locale.US))
            for (tag in tags) {
                append(' ')
                append(tag.lowercase(Locale.US))
            }
        }
    }

    fun matches(queryTokens: List<String>): Boolean =
        queryTokens.all { token -> searchBlob.contains(token) }
}

internal data class StickerCatalog(
    val packs: List<StickerPack>,
    val stickers: List<StickerSpec>,
) {
    fun filter(query: String, packId: String?): List<StickerSpec> {
        val tokens = query.trim().lowercase(Locale.US)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        return stickers.filter { sticker ->
            (packId == null || sticker.packId == packId) &&
                (tokens.isEmpty() || sticker.matches(tokens))
        }
    }

    fun specFor(stickerId: String): StickerSpec? =
        stickers.firstOrNull { it.id == stickerId }

    fun fileFor(stickerId: String): String =
        specFor(stickerId)?.file ?: "$stickerId.webp"
}

internal class PaperItemsStore(private val context: Context, val date: LocalDate) {
    val assets: android.content.res.AssetManager get() = context.assets

    val state = DayState.of(date)
    private val itemsFile = AtomicFile(File(context.filesDir, "entries/$date.items"))
    private val mediaDir = File(context.filesDir, "media/$date")
    private val failedMedia = mutableSetOf<String>()
    val catalog: StickerCatalog by lazy { loadCatalog(context) }
    val hanziCatalog: HanziCatalog by lazy { loadHanziCatalog(context) }
    val washiCatalog: WashiTapeCatalog by lazy { loadWashiCatalog(context) }

    fun scanOtherDaysHanziHistory(): HanziHistory =
        HanziWordSelector.scanOtherDaysHistory(File(context.filesDir, "entries"), date)

    fun read(): List<PaperItem> = state.lock.withLock {
        val bytes = try {
            itemsFile.readFully()
        } catch (error: FileNotFoundException) {
            if (itemsFile.baseFile.exists()) throw error
            return@withLock emptyList()
        }
        decodeItemsJson(String(bytes, Charsets.UTF_8))
    }

    fun write(items: List<PaperItem>) {
        state.lock.withLock {
            if (items.isEmpty()) {
                itemsFile.delete()
                if (itemsFile.baseFile.exists()) throw IOException("Could not remove empty items file")
                return
            }
            itemsFile.baseFile.parentFile?.mkdirs()
            val payload = encodeItemsJson(items).toByteArray(Charsets.UTF_8)
            val stream = itemsFile.startWrite()
            try {
                stream.write(payload)
                stream.flush()
                itemsFile.finishWrite(stream)
            } catch (error: Exception) {
                itemsFile.failWrite(stream)
                throw error
            }
        }
    }

    fun clearCache() {
        val prefix = "$date/"
        for (key in mediaBitmaps.snapshot().keys) {
            if (key.startsWith(prefix)) {
                mediaBitmaps.remove(key)
            }
        }
        synchronized(failedMedia) { failedMedia.clear() }
    }

    fun clearPendingImport(filename: String) {
        state.release(filename)
    }

    fun pruneUnusedMediaFromDisk(retained: Set<String> = emptySet()) {
        MediaPrune.prune(state, mediaDir, { runCatching { read() }.getOrNull() }, retained)
    }

    fun mediaFile(item: PaperItem): File = File(mediaDir, item.ref)

    fun createSticker(spec: StickerSpec, centerX: Float, centerY: Float, density: Float): PaperItem {
        val size = 76f * density
        return PaperItem(
            id = UUID.randomUUID().toString(),
            kind = PaperItemKind.STICKER,
            ref = spec.id,
            label = spec.label,
            durationMs = 0L,
            x = (centerX - size / 2f).coerceAtLeast(8f * density),
            y = (centerY - size / 2f).coerceAtLeast(8f * density),
            width = size,
            height = size,
        )
    }

    fun createHanzi(word: HanziWord, centerX: Float, centerY: Float, maxWidth: Float, density: Float): PaperItem {
        val width = minOf(maxWidth, 256f * density).coerceAtLeast(210f * density)
        val height = 114f * density
        return PaperItem(
            id = UUID.randomUUID().toString(),
            kind = PaperItemKind.HANZI,
            ref = word.char,
            label = word.pinyin,
            durationMs = word.strokes.size.toLong(),
            x = (centerX - width / 2f).coerceAtLeast(8f * density),
            y = (centerY - height / 2f).coerceAtLeast(8f * density),
            width = width,
            height = height,
        )
    }

    fun createWashiTape(
        spec: WashiTapeSpec,
        placement: WashiTapeGeometry.StripPlacement,
        edgeStyle: WashiEdgeStyle,
        id: String = UUID.randomUUID().toString(),
    ): PaperItem = PaperItem(
        id = id,
        kind = PaperItemKind.WASHI_TAPE,
        ref = spec.id,
        label = spec.label,
        durationMs = edgeStyle.wireCode,
        x = placement.x,
        y = placement.y,
        width = placement.width,
        height = placement.height,
        rotation = placement.rotationDeg,
    )

    fun createContour(
        document: ContourDocument,
        centerX: Float,
        centerY: Float,
        maxWidth: Float,
        density: Float,
    ): PaperItem {
        val filename = writeContourFile(document)
        val width = minOf(maxWidth, 260f * density).coerceAtLeast(180f * density)
        val height = width * 0.75f
        return PaperItem(
            id = UUID.randomUUID().toString(),
            kind = PaperItemKind.CONTOUR,
            ref = filename,
            label = document.style.wire,
            durationMs = document.strokes.size.toLong(),
            x = (centerX - width / 2f).coerceAtLeast(8f * density),
            y = (centerY - height / 2f).coerceAtLeast(8f * density),
            width = width,
            height = height,
        )
    }

    fun updateContour(existing: PaperItem, document: ContourDocument): PaperItem {
        val filename = writeContourFile(document)
        return existing.copy(
            ref = filename,
            label = document.style.wire,
            durationMs = document.strokes.size.toLong(),
        )
    }

    fun createSong(document: SongDocument, id: String, centerX: Float, centerY: Float, maxWidth: Float, density: Float): PaperItem {
        val width = minOf(maxWidth, 280f * density).coerceAtLeast(210f * density)
        val height = 72f * density
        return PaperItem(
            id = id,
            kind = PaperItemKind.SONG,
            ref = writeMediaJson("song.json", document.toJson()),
            label = document.label,
            durationMs = document.lines.sumOf { line -> line.count(SongLyrics::isHan) }.toLong(),
            x = (centerX - width / 2f).coerceAtLeast(8f * density),
            y = (centerY - height / 2f).coerceAtLeast(8f * density),
            width = width,
            height = height,
            score = document.averageScore(),
        )
    }

    fun readSong(item: PaperItem): SongDocument? {
        val file = mediaFile(item)
        if (!file.exists()) return null
        return runCatching { SongDocument.fromJson(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun readContour(item: PaperItem): ContourDocument? {
        val file = mediaFile(item)
        if (!file.exists()) return null
        return runCatching {
            ContourDocument.fromJson(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun writeContourFile(document: ContourDocument): String = writeMediaJson("contour.json", document.toJson())

    /** Writes a new immutable `<uuid>.<suffix>` media file; an edit gets a new name so sync sees a new blob. */
    private fun writeMediaJson(suffix: String, json: String): String {
        val filename = "${UUID.randomUUID()}.$suffix"
        val destination = File(mediaDir, filename)
        state.lock.withLock {
            state.protect(filename)
            mediaDir.mkdirs()
        }
        val atomic = AtomicFile(destination)
        var stream: FileOutputStream? = null
        var succeeded = false
        try {
            val payload = json.toByteArray(Charsets.UTF_8)
            stream = atomic.startWrite()
            stream.write(payload)
            stream.flush()
            atomic.finishWrite(stream)
            stream = null
            succeeded = true
            return filename
        } finally {
            if (!succeeded) {
                if (stream != null) {
                    atomic.failWrite(stream)
                }
                destination.delete()
                state.release(filename)
            }
        }
    }

    fun importMedia(
        uri: Uri,
        kind: PaperItemKind,
        centerX: Float,
        centerY: Float,
        maxWidth: Float,
        density: Float,
    ): PaperItem {
        val displayName = queryDisplayName(uri)
        val mime = context.contentResolver.getType(uri)
        val extension = if (kind == PaperItemKind.PHOTO) "webp" else extensionFor(displayName, mime, kind)
        val id = UUID.randomUUID().toString()
        val filename = "$id.$extension"
        val destination = File(mediaDir, filename)
        state.lock.withLock {
            state.protect(filename)
            mediaDir.mkdirs()
        }
        var succeeded = false
        try {
            if (kind == PaperItemKind.PHOTO) {
                importPhotoAsWebp(uri, destination)
            } else {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IOException("Could not open selected media")
            }

            val label = displayName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: when (kind) {
                PaperItemKind.PHOTO -> "Photo"
                PaperItemKind.VIDEO -> "Video"
                PaperItemKind.AUDIO -> "Audio"
                PaperItemKind.STICKER -> "Sticker"
                PaperItemKind.HANZI -> "Hanzi"
                PaperItemKind.CONTOUR -> "Contour"
                PaperItemKind.WASHI_TAPE -> "Washi Tape"
                PaperItemKind.SONG -> "Song"
                PaperItemKind.TEXT -> "Text"
            }

            var durationMs = 0L
            val targetWidth: Float
            val targetHeight: Float

            when (kind) {
                PaperItemKind.PHOTO -> {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(destination.absolutePath, opts)
                    val aspect = if (opts.outWidth > 0 && opts.outHeight > 0) {
                        opts.outHeight.toFloat() / opts.outWidth.toFloat()
                    } else {
                        0.75f
                    }
                    targetWidth = minOf(maxWidth, 220f * density).coerceAtLeast(96f * density)
                    targetHeight = (targetWidth * aspect).coerceIn(64f * density, 340f * density)
                }

                PaperItemKind.VIDEO -> {
                    var aspect = 9f / 16f
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(destination.absolutePath)
                        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                        val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                            ?.toIntOrNull() ?: 0
                        val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                            ?.toIntOrNull() ?: 0
                        val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                            ?.toIntOrNull() ?: 0
                        val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
                        if (w > 0 && h > 0) aspect = h.toFloat() / w.toFloat()
                    } catch (_: Exception) {
                    } finally {
                        retriever.release()
                    }
                    targetWidth = minOf(maxWidth, 230f * density).coerceAtLeast(120f * density)
                    targetHeight = (targetWidth * aspect).coerceIn(96f * density, 320f * density)
                }

                PaperItemKind.AUDIO -> {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(destination.absolutePath)
                        durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull() ?: 0L
                    } catch (_: Exception) {
                    } finally {
                        retriever.release()
                    }
                    targetWidth = minOf(maxWidth, 236f * density).coerceAtLeast(160f * density)
                    targetHeight = 58f * density
                }

                PaperItemKind.STICKER, PaperItemKind.HANZI, PaperItemKind.CONTOUR, PaperItemKind.WASHI_TAPE, PaperItemKind.SONG, PaperItemKind.TEXT -> {
                    targetWidth = 76f * density
                    targetHeight = 76f * density
                }
            }

            succeeded = true
            return PaperItem(
                id = id,
                kind = kind,
                ref = filename,
                label = label,
                durationMs = durationMs,
                x = (centerX - targetWidth / 2f).coerceAtLeast(8f * density),
                y = (centerY - targetHeight / 2f).coerceAtLeast(8f * density),
                width = targetWidth,
                height = targetHeight,
            )
        } finally {
            if (!succeeded) {
                destination.delete()
                state.release(filename)
            }
        }
    }

    private fun mediaBitmapKey(item: PaperItem): String = "$date/${item.kind.wire}:${item.ref}"

    fun cacheBitmap(item: PaperItem, bitmap: Bitmap) {
        val key = mediaBitmapKey(item)
        mediaBitmaps.put(key, bitmap)
        synchronized(failedMedia) { failedMedia.remove(key) }
    }

    fun cachedBitmap(item: PaperItem): Bitmap? {
        if (item.kind.hasNoBitmap) return null
        if (item.kind == PaperItemKind.STICKER) return cachedStickerBitmap(item.ref)
        if (item.kind == PaperItemKind.WASHI_TAPE) return cachedWashiBitmap(item.ref)
        return mediaBitmaps.get(mediaBitmapKey(item))
    }

    fun hasBitmapEntry(item: PaperItem): Boolean {
        if (item.kind.hasNoBitmap) return true
        if (item.kind == PaperItemKind.STICKER) {
            return stickerBitmaps.get(item.ref) != null || synchronized(failedStickers) { item.ref in failedStickers }
        }
        if (item.kind == PaperItemKind.WASHI_TAPE) {
            return washiBitmaps.get(item.ref) != null || synchronized(failedWashi) { item.ref in failedWashi }
        }
        val key = mediaBitmapKey(item)
        return mediaBitmaps.get(key) != null || synchronized(failedMedia) { key in failedMedia }
    }

    fun loadBitmap(item: PaperItem): Bitmap? {
        if (item.kind.hasNoBitmap) return null
        if (item.kind == PaperItemKind.STICKER) return loadStickerBitmap(item.ref)
        if (item.kind == PaperItemKind.WASHI_TAPE) return loadWashiBitmap(item.ref)
        val key = mediaBitmapKey(item)
        mediaBitmaps.get(key)?.let { return it }
        if (synchronized(failedMedia) { key in failedMedia }) return null

        val decoded = when (item.kind) {
            PaperItemKind.PHOTO -> decodeSampledFile(mediaFile(item), 1024)
            PaperItemKind.VIDEO -> decodeVideoFrame(mediaFile(item), 640)
            PaperItemKind.CONTOUR -> readContour(item)?.let { Contour3DRenderer.render(it, 800, 600) }
            else -> null
        }
        if (decoded != null) {
            mediaBitmaps.put(key, decoded)
        } else {
            synchronized(failedMedia) { failedMedia.add(key) }
        }
        return decoded
    }

    fun cachedWashiBitmap(tapeId: String): Bitmap? =
        washiBitmaps.get(tapeId)

    fun loadWashiBitmapAsync(tapeId: String, onLoaded: (Bitmap?) -> Unit) {
        washiBitmaps.get(tapeId)?.let { cached ->
            onLoaded(cached)
            return
        }
        if (synchronized(failedWashi) { tapeId in failedWashi }) {
            onLoaded(null)
            return
        }
        var cachedImmediate: Bitmap? = null
        val shouldStart = synchronized(washiLoadLock) {
            val cached = washiBitmaps.get(tapeId)
            if (cached != null) {
                cachedImmediate = cached
                false
            } else {
                val list = washiWaiters[tapeId]
                if (list != null) {
                    list.add(onLoaded)
                    false
                } else {
                    washiWaiters[tapeId] = mutableListOf(onLoaded)
                    true
                }
            }
        }
        cachedImmediate?.let {
            onLoaded(it)
            return
        }
        if (!shouldStart) return
        stickerExecutor.execute {
            val bitmap = loadWashiBitmap(tapeId)
            mainHandler.post {
                val waiters = synchronized(washiLoadLock) { washiWaiters.remove(tapeId) }.orEmpty()
                for (cb in waiters) cb(bitmap)
            }
        }
    }

    fun loadWashiBitmap(tapeId: String): Bitmap? {
        washiBitmaps.get(tapeId)?.let { return it }
        synchronized(washiDecodeLock) {
            washiBitmaps.get(tapeId)?.let { return it }
            if (synchronized(failedWashi) { tapeId in failedWashi }) return null
            val file = washiCatalog.find(tapeId)?.file ?: "$tapeId.webp"
            val decoded = runCatching {
                context.assets.open("washi/$file").use(BitmapFactory::decodeStream)
            }.getOrNull()
            if (decoded != null) {
                washiBitmaps.put(tapeId, decoded)
            } else {
                synchronized(failedWashi) { failedWashi.add(tapeId) }
            }
            return decoded
        }
    }

    fun cachedStickerBitmap(stickerId: String): Bitmap? =
        stickerBitmaps.get(stickerId)

    fun loadStickerBitmapAsync(stickerId: String, onLoaded: (Bitmap?) -> Unit) {
        stickerExecutor.execute {
            val bitmap = loadStickerBitmap(stickerId)
            mainHandler.post { onLoaded(bitmap) }
        }
    }

    /** Blocking; call off the UI thread. A sheet is decoded once, sliced into every cell, then released. */
    fun loadStickerBitmap(stickerId: String): Bitmap? {
        stickerBitmaps.get(stickerId)?.let { return it }
        if (synchronized(failedStickers) { stickerId in failedStickers }) return null
        val sheet = catalog.specFor(stickerId)?.sheet
        if (sheet != null) {
            synchronized(sheetLock) {
                if (stickerBitmaps.get(stickerId) == null && synchronized(failedStickers) { stickerId !in failedStickers }) {
                    sliceStickerSheet(sheet)
                }
            }
            return cachedStickerBitmap(stickerId)
        }
        val decoded = runCatching {
            context.assets.open("stickers/${catalog.fileFor(stickerId)}").use(BitmapFactory::decodeStream)
        }.getOrNull()
        if (decoded != null) {
            stickerBitmaps.put(stickerId, decoded)
        } else {
            synchronized(failedStickers) { failedStickers.add(stickerId) }
        }
        return decoded
    }

    private fun sliceStickerSheet(sheet: String) {
        val sheetBmp = runCatching {
            context.assets.open("stickers/$sheet").use(BitmapFactory::decodeStream)
        }.getOrNull()
        val specs = catalog.stickers.filter { it.sheet == sheet }
        for (spec in specs) {
            val cell = sheetBmp?.let { cropStickerCell(it, spec) }
            if (cell != null) {
                stickerBitmaps.put(spec.id, cell)
            } else {
                synchronized(failedStickers) { failedStickers.add(spec.id) }
            }
        }
        if (sheetBmp != null && specs.none { stickerBitmaps.get(it.id) === sheetBmp }) sheetBmp.recycle()
    }

    private fun cropStickerCell(sheetBmp: Bitmap, spec: StickerSpec): Bitmap? {
        if (spec.cols <= 0 || spec.rows <= 0) return null
        val cellW = sheetBmp.width / spec.cols
        val cellH = sheetBmp.height / spec.rows
        val x = (spec.col * cellW).coerceIn(0, (sheetBmp.width - cellW).coerceAtLeast(0))
        val y = (spec.row * cellH).coerceIn(0, (sheetBmp.height - cellH).coerceAtLeast(0))
        return runCatching { Bitmap.createBitmap(sheetBmp, x, y, cellW, cellH) }.getOrNull()
    }

    private fun decodeSampledFile(file: File, maxDim: Int): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val largest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (largest / sample > maxDim) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }

    private fun decodeVideoFrame(file: File, maxDim: Int): Bitmap? {
        if (!file.exists()) return null
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxDim, maxDim)
            } else {
                val frame = retriever.getFrameAtTime(0L) ?: return null
                val largest = max(frame.width, frame.height)
                if (largest <= maxDim || largest <= 0) {
                    frame
                } else {
                    val scale = maxDim.toFloat() / largest.toFloat()
                    val targetW = (frame.width * scale).roundToInt().coerceAtLeast(1)
                    val targetH = (frame.height * scale).roundToInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(frame, targetW, targetH, true)
                    if (scaled !== frame) frame.recycle()
                    scaled
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    private fun queryDisplayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }

    private fun importPhotoAsWebp(uri: Uri, destination: File) {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        } ?: throw IOException("Could not open selected image")
        val largest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (largest / sample > 2048) sample *= 2
        val decoded = context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IOException("Could not decode selected image")
        val oriented = applyExifOrientation(decoded, orientation)
        try {
            val format = webpCompressFormat()
            destination.outputStream().use { output ->
                if (!oriented.compress(format, 88, output)) {
                    throw IOException("Could not encode image as WebP")
                }
            }
        } finally {
            if (oriented !== decoded) oriented.recycle()
            decoded.recycle()
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val (degrees, flip) = exifTransform(orientation) ?: return bitmap
        val matrix = Matrix()
        matrix.setRotate(degrees)
        if (flip) matrix.postScale(-1f, 1f)
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun extensionFor(displayName: String?, mime: String?, kind: PaperItemKind): String {
        val fromMime = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        if (!fromMime.isNullOrBlank()) return fromMime
        val fromName = displayName?.substringAfterLast('.', "")?.lowercase(Locale.US)
        if (!fromName.isNullOrBlank() && fromName.length <= 5) return fromName
        return if (kind == PaperItemKind.AUDIO) "m4a" else "mp4"
    }

    companion object {
        @Volatile
        private var cachedCatalog: StickerCatalog? = null

        @Volatile
        private var cachedHanzi: HanziCatalog? = null

        @Volatile
        private var cachedWashiCatalog: WashiTapeCatalog? = null
        private val catalogLock = Any()
        private val hanziCatalogLock = Any()
        private val washiCatalogLock = Any()
        private val mediaBitmaps = object : LruCache<String, Bitmap>(mediaCacheBytes()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
        private val stickerBitmaps = object : LruCache<String, Bitmap>(stickerCacheBytes()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
        private val washiBitmaps = object : LruCache<String, Bitmap>(washiCacheBytes()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
        // Tracks ids whose decode failed (null result). LruCache cannot store null values.
        private val failedStickers = mutableSetOf<String>()
        private val failedWashi = mutableSetOf<String>()
        private val washiLoadLock = Any()
        private val washiDecodeLock = Any()
        private val washiWaiters = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
        private val sheetLock = Any()
        private val stickerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "DiaryStickerIO").apply { isDaemon = true }
        }
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        private fun mediaCacheBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 8).coerceIn(16L shl 20, 128L shl 20).toInt()

        private fun stickerCacheBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 12).coerceIn(8L shl 20, 64L shl 20).toInt()

        private fun washiCacheBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 16).coerceIn(6L shl 20, 24L shl 20).toInt()

        /** Rotation in degrees (clockwise) applied first, then an optional horizontal flip; null when upright. */
        fun exifTransform(orientation: Int): Pair<Float, Boolean>? = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0f to true
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f to false
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f to true
            ExifInterface.ORIENTATION_TRANSPOSE -> 90f to true
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f to false
            ExifInterface.ORIENTATION_TRANSVERSE -> -90f to true
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f to false
            else -> null
        }

        fun webpCompressFormat(): Bitmap.CompressFormat =
            if (Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }

        fun encodeItemsJson(items: List<PaperItem>): String {
            val array = JSONArray()
            for (item in items) {
                array.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("kind", item.kind.wire)
                        .put("ref", item.ref)
                        .put("label", item.label)
                        .put("durationMs", item.durationMs)
                        .put("x", item.x.toDouble())
                        .put("y", item.y.toDouble())
                        .put("width", item.width.toDouble())
                        .put("height", item.height.toDouble())
                        .put("score", item.score)
                        .put("rotation", item.rotation.toDouble()),
                )
            }
            return array.toString()
        }

        fun decodeItemsJson(json: String): List<PaperItem> {
            val array = JSONArray(json)
            return List(array.length()) { index ->
                val obj = array.getJSONObject(index)
                val kind = PaperItemKind.fromWire(obj.getString("kind"))
                    ?: throw IOException("Unknown paper item kind")
                PaperItem(
                    id = obj.getString("id"),
                    kind = kind,
                    ref = obj.getString("ref"),
                    label = obj.optString("label", ""),
                    durationMs = obj.optLong("durationMs", 0L),
                    x = obj.getDouble("x").toFloat(),
                    y = obj.getDouble("y").toFloat(),
                    width = obj.getDouble("width").toFloat(),
                    height = obj.getDouble("height").toFloat(),
                    score = obj.optInt("score", 0),
                    rotation = obj.optDouble("rotation", 0.0).toFloat(),
                )
            }
        }

        fun loadHanziCatalog(context: Context): HanziCatalog {
            cachedHanzi?.let { return it }
            synchronized(hanziCatalogLock) {
                cachedHanzi?.let { return it }
                val parsed = runCatching {
                    val jsonText = context.assets.open("hanzi/words.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    val root = JSONObject(jsonText)
                    val wordsArr = root.getJSONArray("words")
                    val words = List(wordsArr.length()) { i ->
                        val obj = wordsArr.getJSONObject(i)
                        val strokesArr = obj.getJSONArray("strokes")
                        val strokes = List(strokesArr.length()) { s ->
                            val ptsArr = strokesArr.getJSONArray(s)
                            List(ptsArr.length()) { p ->
                                val pt = ptsArr.getJSONArray(p)
                                pt.getDouble(0).toFloat() to pt.getDouble(1).toFloat()
                            }
                        }
                        HanziWord(
                            char = obj.getString("char"),
                            pinyin = obj.getString("pinyin"),
                            hanViet = obj.getString("hanViet"),
                            meaning = obj.getString("meaning"),
                            strokes = strokes,
                        )
                    }
                    HanziCatalog(words)
                }.getOrNull() ?: return HanziCatalog(emptyList())
                cachedHanzi = parsed
                return parsed
            }
        }

        fun loadWashiCatalog(context: Context): WashiTapeCatalog {
            cachedWashiCatalog?.let { return it }
            synchronized(washiCatalogLock) {
                cachedWashiCatalog?.let { return it }
                val parsed = runCatching {
                    val jsonText = context.assets.open("washi/catalog.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    WashiTapeCatalog.fromJson(jsonText)
                }.getOrNull() ?: return WashiTapeCatalog(emptyList())
                cachedWashiCatalog = parsed
                return parsed
            }
        }

        fun loadCatalog(context: Context): StickerCatalog {
            cachedCatalog?.let { return it }
            synchronized(catalogLock) {
                cachedCatalog?.let { return it }
                val parsed = runCatching {
                    val jsonText = context.assets.open("stickers/catalog.json")
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                    val root = JSONObject(jsonText)
                    val packsArr = root.getJSONArray("packs")
                    val packs = List(packsArr.length()) { index ->
                        val obj = packsArr.getJSONObject(index)
                        StickerPack(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            description = obj.optString("description", ""),
                        )
                    }
                    val stickersArr = root.getJSONArray("stickers")
                    val stickers = List(stickersArr.length()) { index ->
                        val obj = stickersArr.getJSONObject(index)
                        val tagsArr = obj.optJSONArray("tags")
                        val tags = if (tagsArr != null) {
                            List(tagsArr.length()) { t -> tagsArr.getString(t) }
                        } else {
                            emptyList()
                        }
                        val sheet = obj.optString("sheet", "").takeIf { it.isNotEmpty() }
                        StickerSpec(
                            id = obj.getString("id"),
                            packId = obj.getString("pack"),
                            file = obj.optString("file", ""),
                            label = obj.getString("label"),
                            description = obj.optString("description", ""),
                            tags = tags,
                            sheet = sheet,
                            cols = obj.optInt("cols", 1),
                            rows = obj.optInt("rows", 1),
                            col = obj.optInt("col", 0),
                            row = obj.optInt("row", 0),
                        )
                    }
                    StickerCatalog(packs, stickers)
                }.getOrNull() ?: return StickerCatalog(emptyList(), emptyList())
                cachedCatalog = parsed
                return parsed
            }
        }

        fun formatDuration(ms: Long): String {
            if (ms <= 0L) return ""
            val totalSeconds = (ms / 1000.0).roundToInt()
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%d:%02d", minutes, seconds)
            }
        }
    }
}
