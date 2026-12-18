package io.github.vquand.anddiary

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache

internal class PaperItemRenderer(
    private val density: Float,
    private val paperPalette: DiaryPalette,
) {
    private val tianzigeDash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.rule
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * density
        pathEffect = DashPathEffect(floatArrayOf(3f * density, 3f * density), 0f)
    }
    private val hanziSilhouettePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.muted
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 4.2f * density
    }
    private val hanziPinyinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.accent
        textSize = 14f * density
        isFakeBoldText = true
    }
    private val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.rule
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val selectStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.accent
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val lassoStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.accent
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val lassoFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = (0x1a shl 24) or (paperPalette.accent and 0x00ffffff)
        style = Paint.Style.FILL
    }
    private val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.paper
        textSize = 12f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.text
        textSize = 13f * density
        isFakeBoldText = true
    }
    private val subLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paperPalette.muted
        textSize = 11f * density
    }
    private val textLayouts = LruCache<String, Pair<StaticLayout, Float>>(64)
    private val rect = RectF()
    private val boxRect = RectF()
    private val pillRect = RectF()
    private val sealRect = RectF()
    private val clipPath = Path()
    private val trianglePath = Path()
    private val washiPath = Path()
    private val washiMatrix = Matrix()
    private val washiPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        style = Paint.Style.FILL
        alpha = WASHI_ALPHA
    }
    private val washiEdgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22302e29
        style = Paint.Style.STROKE
        strokeWidth = 0.7f * density
    }
    private val washiShaders = HashMap<String, Pair<Bitmap, BitmapShader>>()

    fun drawItem(
        canvas: Canvas,
        item: PaperItem,
        itemsStore: PaperItemsStore,
        playingAudioId: String?,
        overrideBitmap: Bitmap? = null,
        requestBitmap: (PaperItem, PaperItemsStore) -> Unit,
    ) {
        val rotated = item.rotation != 0f
        val saveCount = if (rotated) {
            canvas.save().also {
                canvas.rotate(item.rotation, item.x + item.width / 2f, item.y + item.height / 2f)
            }
        } else {
            -1
        }
        rect.set(item.x, item.y, item.x + item.width, item.y + item.height)
        val corner = 8f * density
        when (item.kind) {
            PaperItemKind.STICKER -> {
                val bmp = itemsStore.cachedBitmap(item)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, rect, null)
                } else if (!itemsStore.hasBitmapEntry(item)) {
                    requestBitmap(item, itemsStore)
                }
            }

            PaperItemKind.PHOTO -> {
                val bmp = itemsStore.cachedBitmap(item)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, rect, null)
                } else {
                    if (!itemsStore.hasBitmapEntry(item)) requestBitmap(item, itemsStore)
                    cardFill.color = paperPalette.wash
                    canvas.drawRoundRect(rect, corner, corner, cardFill)
                }
                canvas.drawRect(rect, cardStroke)
            }

            PaperItemKind.VIDEO -> {
                cardFill.color = 0xff22201d.toInt()
                canvas.drawRoundRect(rect, corner, corner, cardFill)
                val bmp = itemsStore.cachedBitmap(item)
                if (bmp != null) {
                    canvas.save()
                    clipPath.reset()
                    clipPath.addRoundRect(rect, corner, corner, Path.Direction.CW)
                    canvas.clipPath(clipPath)
                    canvas.drawBitmap(bmp, null, rect, null)
                    canvas.restore()
                } else if (!itemsStore.hasBitmapEntry(item)) {
                    requestBitmap(item, itemsStore)
                }
                canvas.drawRoundRect(rect, corner, corner, cardStroke)

                val cx = rect.centerX()
                val cy = rect.centerY()
                val playR = 20f * density
                badgeFill.color = 0xb8272320.toInt()
                canvas.drawCircle(cx, cy, playR, badgeFill)
                drawPlayTriangle(canvas, cx + 1.5f * density, cy, 8f * density, paperPalette.paper)

                val dur = PaperItemsStore.formatDuration(item.durationMs)
                if (dur.isNotEmpty()) {
                    val tw = badgeText.measureText(dur)
                    val padH = 6f * density
                    val pillH = 18f * density
                    pillRect.set(
                        rect.right - tw - padH * 2f - 6f * density,
                        rect.bottom - pillH - 6f * density,
                        rect.right - 6f * density,
                        rect.bottom - 6f * density,
                    )
                    badgeFill.color = 0xc8272320.toInt()
                    canvas.drawRoundRect(pillRect, 4f * density, 4f * density, badgeFill)
                    val baseline = pillRect.centerY() - (badgeText.descent() + badgeText.ascent()) / 2f
                    canvas.drawText(dur, pillRect.centerX(), baseline, badgeText)
                }
            }

            PaperItemKind.AUDIO -> {
                cardFill.color = paperPalette.wash
                canvas.drawRoundRect(rect, corner, corner, cardFill)
                canvas.drawRoundRect(rect, corner, corner, cardStroke)

                val playCx = rect.left + 26f * density
                val playCy = rect.centerY()
                val playR = 16f * density
                badgeFill.color = paperPalette.accent
                canvas.drawCircle(playCx, playCy, playR, badgeFill)
                if (playingAudioId == item.id) {
                    val barW = 3.2f * density
                    val barH = 11f * density
                    cardFill.color = paperPalette.paper
                    canvas.drawRect(playCx - 4.5f * density, playCy - barH / 2f, playCx - 4.5f * density + barW, playCy + barH / 2f, cardFill)
                    canvas.drawRect(playCx + 1.3f * density, playCy - barH / 2f, playCx + 1.3f * density + barW, playCy + barH / 2f, cardFill)
                } else {
                    drawPlayTriangle(canvas, playCx + 1.2f * density, playCy, 6.5f * density, paperPalette.paper)
                }

                val textX = rect.left + 50f * density
                val maxTextW = (rect.right - textX - 10f * density).coerceAtLeast(24f * density)
                val title = ellipsize(item.label.ifBlank { "Audio" }, labelPaint, maxTextW)
                canvas.drawText(title, textX, rect.top + 25f * density, labelPaint)
                val dur = PaperItemsStore.formatDuration(item.durationMs).ifEmpty { "Audio" }
                canvas.drawText(dur, textX, rect.top + 43f * density, subLabelPaint)
            }

            PaperItemKind.HANZI -> drawHanziCard(canvas, item, corner, itemsStore)

            PaperItemKind.SONG -> {
                val practiced = item.score > 0
                cardFill.color = if (practiced) paperPalette.paper else paperPalette.paperSoft
                canvas.drawRoundRect(rect, corner, corner, cardFill)
                val mode = SongCardSize.mode(item.height, density)
                // Rows first, so the card's border is drawn over their rules and stays whole.
                if (mode != SongCardSize.Mode.TITLE) drawSongRows(canvas, item, itemsStore)
                withCardStroke(if (practiced) paperPalette.accent else paperPalette.rule, cardStroke.strokeWidth) {
                    canvas.drawRoundRect(rect, corner, corner, cardStroke)
                }
                val headerCy = if (mode == SongCardSize.Mode.TITLE) rect.centerY() else rect.top + SongCardSize.HEADER_DP / 2f * density
                val noteCx = rect.left + 28f * density
                badgeFill.color = paperPalette.accent
                canvas.drawCircle(noteCx, headerCy, 16f * density, badgeFill)
                val noteBase = headerCy - (badgeText.descent() + badgeText.ascent()) / 2f
                canvas.drawText("♪", noteCx, noteBase, badgeText)
                val textX = rect.left + 54f * density
                val maxTextW = (rect.right - textX - 10f * density).coerceAtLeast(24f * density)
                canvas.drawText(ellipsize(item.label.ifBlank { "Song" }, labelPaint, maxTextW), textX, headerCy - 3f * density, labelPaint)
                val sub = if (practiced) "${item.durationMs} 字 · ${item.score}%" else "${item.durationMs} 字"
                canvas.drawText(sub, textX, headerCy + 15f * density, subLabelPaint)
            }

            PaperItemKind.CONTOUR -> {
                val bmp = overrideBitmap ?: itemsStore.cachedBitmap(item)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, rect, null)
                } else {
                    if (!itemsStore.hasBitmapEntry(item)) requestBitmap(item, itemsStore)
                    cardFill.color = paperPalette.wash
                    canvas.drawRoundRect(rect, corner, corner, cardFill)
                    canvas.drawRoundRect(rect, corner, corner, cardStroke)
                }
            }

            PaperItemKind.TEXT -> drawTextItem(canvas, item, itemsStore)

            PaperItemKind.WASHI_TAPE -> {
                val bmp = itemsStore.cachedBitmap(item)
                val edgeStyle = item.washiEdgeStyle
                val transparent = itemsStore.washiCatalog.find(item.ref)?.hasTransparency == true
                if (bmp != null) {
                    drawWashiStrip(
                        canvas = canvas,
                        bounds = rect,
                        bitmap = bmp,
                        edgeStyle = edgeStyle,
                        seed = WashiTapeGeometry.edgeSeed(item.id),
                        density = density,
                        outPath = washiPath,
                        shaderPaint = washiPaint,
                        edgePaint = washiEdgeStroke,
                        matrix = washiMatrix,
                        shader = shaderForBitmap(item.ref, bmp),
                        fillAlpha = fillAlpha(transparent),
                    )
                } else {
                    if (!itemsStore.hasBitmapEntry(item)) requestBitmap(item, itemsStore)
                    drawWashiPlaceholder(canvas, rect)
                }
            }
        }
        if (rotated) {
            canvas.restoreToCount(saveCount)
        }
    }

    /**
     * Same metrics as the web companion's editor (sync-worker/web/app.js): [TextStyle.sizeDp] type on
     * [TextStyle.lineDp] lines, each line centred in its band, so typed text sits on the page's rules.
     */
    private fun drawTextItem(canvas: Canvas, item: PaperItem, itemsStore: PaperItemsStore) {
        val width = item.width.toInt().coerceAtLeast(1)
        val key = "$width|${item.ref}|${item.label}"
        val entry = textLayouts.get(key) ?: run {
            val style = TextStyle.parse(item.ref)
            // Each layout keeps its own paint: StaticLayout reads it again on every draw.
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = style.color ?: paperPalette.text
                textSize = style.sizeDp * density
                typeface = TextFonts.typeface(itemsStore.assets, style.font)
            }
            val line = style.lineDp * density
            val natural = paint.fontMetrics.let { it.descent - it.ascent }
            val layout = StaticLayout.Builder.obtain(item.label, 0, item.label.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(line - natural, 1f)
                .build()
            (layout to (line - natural) / 2f).also { textLayouts.put(key, it) }
        }
        val restore = canvas.save()
        canvas.translate(item.x, item.y + entry.second)
        entry.first.draw(canvas)
        canvas.restoreToCount(restore)
    }

    fun drawWashiPreview(
        canvas: Canvas,
        bounds: RectF,
        tapeId: String,
        bitmap: Bitmap,
        edgeStyle: WashiEdgeStyle,
        seed: Long,
        fillAlpha: Int,
    ) {
        drawWashiStrip(
            canvas = canvas,
            bounds = bounds,
            bitmap = bitmap,
            edgeStyle = edgeStyle,
            seed = seed,
            density = density,
            outPath = washiPath,
            shaderPaint = washiPaint,
            edgePaint = washiEdgeStroke,
            matrix = washiMatrix,
            shader = shaderForBitmap(tapeId, bitmap),
            fillAlpha = fillAlpha,
        )
    }

    fun drawWashiPlaceholder(canvas: Canvas, bounds: RectF) {
        cardFill.color = (0x55 shl 24) or (paperPalette.wash and 0x00ffffff)
        canvas.drawRect(bounds, cardFill)
        canvas.drawRect(bounds, washiEdgeStroke)
    }

    private fun shaderForBitmap(tapeId: String, bitmap: Bitmap): BitmapShader {
        val existing = washiShaders[tapeId]
        if (existing != null && existing.first === bitmap) return existing.second
        val created = BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.CLAMP)
        washiShaders[tapeId] = bitmap to created
        return created
    }

    companion object {
        const val WASHI_ALPHA = 238

        fun fillAlpha(hasTransparency: Boolean): Int = if (hasTransparency) 255 else WASHI_ALPHA

        fun drawWashiStrip(
            canvas: Canvas,
            bounds: RectF,
            bitmap: Bitmap,
            edgeStyle: WashiEdgeStyle,
            seed: Long,
            density: Float,
            outPath: Path,
            shaderPaint: Paint,
            edgePaint: Paint,
            matrix: Matrix,
            shader: BitmapShader,
            fillAlpha: Int = WASHI_ALPHA,
        ) {
            val w = bounds.width()
            val h = bounds.height()
            if (w <= 0f || h <= 0f || bitmap.width <= 0 || bitmap.height <= 0) return

            val scale = (h / bitmap.height.toFloat()).coerceAtLeast(1e-4f)
            matrix.setScale(scale, scale)
            matrix.postTranslate(bounds.left, bounds.top)
            shader.setLocalMatrix(matrix)
            shaderPaint.shader = shader
            shaderPaint.alpha = fillAlpha

            outPath.reset()
            if (edgeStyle == WashiEdgeStyle.CLEAN || w < 10f * density) {
                outPath.addRect(bounds, Path.Direction.CW)
            } else {
                val deckleAmp = minOf(4.5f * density, h * 0.14f, w * 0.18f)
                val samples = WashiTapeGeometry.recommendedTornSamples(h)
                val leftOffsets = WashiTapeGeometry.tornEdgeOffsets(seed, samples, deckleAmp)
                val rightOffsets = WashiTapeGeometry.tornEdgeOffsets(seed xor -7046029254386353131L, samples, deckleAmp)

                outPath.moveTo(bounds.left + leftOffsets[0], bounds.top)
                outPath.lineTo(bounds.right - rightOffsets[0], bounds.top)
                for (i in 1 until samples) {
                    val y = bounds.top + h * (i.toFloat() / (samples - 1))
                    outPath.lineTo(bounds.right - rightOffsets[i], y)
                }
                for (i in samples - 1 downTo 0) {
                    val y = bounds.top + h * (i.toFloat() / (samples - 1))
                    outPath.lineTo(bounds.left + leftOffsets[i], y)
                }
                outPath.close()
            }

            canvas.drawPath(outPath, shaderPaint)
            canvas.drawPath(outPath, edgePaint)
        }
    }

    private fun drawHanziCard(canvas: Canvas, item: PaperItem, corner: Float, itemsStore: PaperItemsStore) {
        val completed = item.score > 0
        cardFill.color = if (completed) paperPalette.paper else paperPalette.paperSoft
        canvas.drawRoundRect(rect, corner, corner, cardFill)
        withCardStroke(if (completed) paperPalette.accent else paperPalette.rule, cardStroke.strokeWidth) {
            canvas.drawRoundRect(rect, corner, corner, cardStroke)
        }

        val pad = 10f * density
        val boxSize = (rect.height() - pad * 2f).coerceAtLeast(48f * density)
        val boxLeft = rect.left + pad
        val boxTop = rect.top + pad
        boxRect.set(boxLeft, boxTop, boxLeft + boxSize, boxTop + boxSize)

        cardFill.color = if (completed) paperPalette.paperSoft else paperPalette.paper
        canvas.drawRoundRect(boxRect, 6f * density, 6f * density, cardFill)
        tianzigeDash.color = paperPalette.rule
        canvas.drawLine(boxRect.centerX(), boxRect.top, boxRect.centerX(), boxRect.bottom, tianzigeDash)
        canvas.drawLine(boxRect.left, boxRect.centerY(), boxRect.right, boxRect.centerY(), tianzigeDash)
        canvas.drawRoundRect(boxRect, 6f * density, 6f * density, cardStroke)

        val word = itemsStore.hanziCatalog.find(item.ref)
        if (word != null) {
            hanziSilhouettePaint.color = if (completed) paperPalette.text else paperPalette.muted
            hanziSilhouettePaint.strokeWidth = (boxSize * if (completed) 0.068f else 0.052f)
                .coerceIn(2.5f * density, 6.8f * density)
            for (stroke in word.strokes) {
                if (stroke.size < 2) continue
                trianglePath.reset()
                trianglePath.moveTo(
                    boxLeft + stroke[0].first / 100f * boxSize,
                    boxTop + stroke[0].second / 100f * boxSize,
                )
                for (i in 1 until stroke.size) {
                    trianglePath.lineTo(
                        boxLeft + stroke[i].first / 100f * boxSize,
                        boxTop + stroke[i].second / 100f * boxSize,
                    )
                }
                canvas.drawPath(trianglePath, hanziSilhouettePaint)
            }
        }

        val playR = 9.5f * density
        val playCx = boxRect.right - playR - 3f * density
        val playCy = boxRect.bottom - playR - 3f * density
        badgeFill.color = paperPalette.accent
        canvas.drawCircle(playCx, playCy, playR, badgeFill)
        if (completed) {
            val baseline = playCy - (badgeText.descent() + badgeText.ascent()) / 2f
            canvas.drawText("✓", playCx, baseline, badgeText)
        } else {
            drawPlayTriangle(canvas, playCx + 0.8f * density, playCy, 4f * density, paperPalette.paper)
        }

        val sealReserve = if (completed) 32f * density else 0f
        if (completed) {
            val sealSize = 24f * density
            sealRect.set(
                rect.right - sealSize - 8f * density,
                rect.top + 8f * density,
                rect.right - 8f * density,
                rect.top + 8f * density + sealSize,
            )
            withCardStroke(paperPalette.accent, cardStroke.strokeWidth) {
                canvas.drawRoundRect(sealRect, 3.5f * density, 3.5f * density, cardStroke)
            }
            val prevColor = badgeText.color
            badgeText.color = paperPalette.accent
            val glyph = if (item.score >= 85) "優" else "好"
            val sealBase = sealRect.centerY() - (badgeText.descent() + badgeText.ascent()) / 2f
            canvas.drawText(glyph, sealRect.centerX(), sealBase, badgeText)
            badgeText.color = prevColor
        }

        val textX = boxRect.right + 10f * density
        val maxTextW = (rect.right - textX - 10f * density).coerceAtLeast(40f * density)
        hanziPinyinPaint.color = paperPalette.accent
        if (word != null) {
            canvas.drawText(
                ellipsize(word.pinyin, hanziPinyinPaint, (maxTextW - sealReserve).coerceAtLeast(32f * density)),
                textX,
                rect.top + 26f * density,
                hanziPinyinPaint,
            )
            canvas.drawText(ellipsize("Hán-Việt: ${word.hanViet}", labelPaint, maxTextW), textX, rect.top + 48f * density, labelPaint)
            canvas.drawText(ellipsize(word.meaning, subLabelPaint, maxTextW), textX, rect.top + 68f * density, subLabelPaint)
            if (completed) {
                val prevColor = subLabelPaint.color
                subLabelPaint.color = paperPalette.accent
                canvas.drawText(
                    ellipsize("✓ Practiced · ${item.score}%", subLabelPaint, maxTextW),
                    textX,
                    rect.bottom - 14f * density,
                    subLabelPaint,
                )
                subLabelPaint.color = prevColor
            } else {
                canvas.drawText(ellipsize("Tap to animate & write", subLabelPaint, maxTextW), textX, rect.bottom - 14f * density, subLabelPaint)
            }
        } else {
            canvas.drawText(item.ref, textX, rect.centerY(), labelPaint)
        }
    }

    private val songLines = LruCache<String, List<String>>(16)

    /** In-memory scroll of each 4-row song card, by item id; not saved. */
    val songScroll = HashMap<String, Float>()

    /** Lyric rows of a song card, cached by `ref` (each save writes a new file). Empty until its file exists. */
    fun songLinesFor(item: PaperItem, itemsStore: PaperItemsStore): List<String> {
        songLines.get(item.ref)?.let { return it }
        // shortcut: parses the whole .song.json on the UI thread once per save; move off-thread if big songs stutter.
        val lines = itemsStore.readSong(item)?.lines ?: return emptyList()
        songLines.put(item.ref, lines)
        return lines
    }

    fun songMaxScroll(item: PaperItem, itemsStore: PaperItemsStore): Float {
        val visible = item.height - SongCardSize.HEADER_DP * density
        return (songLinesFor(item, itemsStore).size * SongCardSize.ROW_DP * density - visible).coerceAtLeast(0f)
    }

    private val lyricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = paperPalette.text }

    /** One lyric line per 32dp ruled row, shrunk to fit the card's width. */
    private fun drawSongRows(canvas: Canvas, item: PaperItem, itemsStore: PaperItemsStore) {
        val lines = songLinesFor(item, itemsStore)
        val rowH = SongCardSize.ROW_DP * density
        val top = rect.top + SongCardSize.HEADER_DP * density
        val maxScroll = songMaxScroll(item, itemsStore)
        val scroll = (songScroll[item.id] ?: 0f).coerceIn(0f, maxScroll)
        val left = rect.left + 14f * density
        val avail = (rect.width() - 28f * density).coerceAtLeast(24f * density)
        val save = canvas.save()
        canvas.clipRect(rect.left, top, rect.right, rect.bottom)
        withCardStroke(paperPalette.rule, 1f * density) {
            canvas.drawLine(rect.left, top, rect.right, top, cardStroke)
        }
        val first = (scroll / rowH).toInt()
        val last = minOf(lines.size - 1, ((scroll + rect.bottom - top) / rowH).toInt())
        for (i in first..last) {
            val rowTop = top + i * rowH - scroll
            lyricPaint.textSize = 20f * density
            val w = lyricPaint.measureText(lines[i])
            if (w > avail) lyricPaint.textSize *= avail / w
            val baseline = rowTop + rowH / 2f - (lyricPaint.descent() + lyricPaint.ascent()) / 2f
            canvas.drawText(lines[i], left, baseline, lyricPaint)
            if (i < lines.size - 1) {
                withCardStroke(paperPalette.rule, 1f * density) {
                    canvas.drawLine(rect.left + 8f * density, rowTop + rowH, rect.right - 8f * density, rowTop + rowH, cardStroke)
                }
            }
        }
        if (maxScroll > 0f) {
            val trackH = rect.bottom - top - 8f * density
            val thumbH = (trackH * (rect.bottom - top) / (rect.bottom - top + maxScroll)).coerceAtLeast(16f * density)
            val thumbTop = top + 4f * density + (trackH - thumbH) * scroll / maxScroll
            withCardStroke(paperPalette.muted, 3f * density) {
                canvas.drawLine(rect.right - 5f * density, thumbTop, rect.right - 5f * density, thumbTop + thumbH, cardStroke)
            }
        }
        canvas.restoreToCount(save)
    }

    fun drawSelectionHandles(
        canvas: Canvas,
        item: PaperItem,
        showCornerHandles: Boolean = true,
        confirmingDelete: Boolean = false,
        viewportOffset: Float = 0f,
        viewportLeft: Float = 0f,
    ) {
        val rotated = item.rotation != 0f
        val saveCount = if (rotated) {
            canvas.save().also {
                canvas.rotate(item.rotation, item.x + item.width / 2f, item.y + item.height / 2f)
            }
        } else {
            -1
        }
        val pad = 4f * density
        rect.set(item.x - pad, item.y - pad, item.x + item.width + pad, item.y + item.height + pad)
        canvas.drawRoundRect(rect, 6f * density, 6f * density, selectStroke)
        if (showCornerHandles) {
            drawCornerHandles(
                canvas,
                rect,
                allowResize = !item.kind.isFixedSize,
                allowEdit = item.kind == PaperItemKind.CONTOUR,
                allowSongSize = item.kind == PaperItemKind.SONG,
                confirmingDelete = confirmingDelete,
                minPillLeft = if (rotated) Float.NEGATIVE_INFINITY else viewportLeft + 4f * density,
                minPillTop = if (rotated) Float.NEGATIVE_INFINITY else viewportOffset + 4f * density,
            )
        }
        if (rotated) {
            canvas.restoreToCount(saveCount)
        }
    }

    fun drawAreaSelectionHandles(
        canvas: Canvas,
        bounds: RectF,
        allowResize: Boolean,
        confirmingDelete: Boolean = false,
        viewportOffset: Float = 0f,
        viewportLeft: Float = 0f,
    ) {
        val pad = 6f * density
        rect.set(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad)
        canvas.drawRoundRect(rect, 8f * density, 8f * density, lassoFill)
        canvas.drawRoundRect(rect, 8f * density, 8f * density, lassoStroke)
        drawCornerHandles(
            canvas,
            rect,
            allowResize = allowResize,
            confirmingDelete = confirmingDelete,
            minPillLeft = viewportLeft + 4f * density,
            minPillTop = viewportOffset + 4f * density,
        )
    }

    private fun drawCornerHandles(
        canvas: Canvas,
        box: RectF,
        allowResize: Boolean,
        allowEdit: Boolean = false,
        allowSongSize: Boolean = false,
        confirmingDelete: Boolean = false,
        minPillLeft: Float = 4f * density,
        minPillTop: Float = 4f * density,
    ) {
        val handleR = 12f * density
        if (allowSongSize) {
            val cy = LassoGeometry.songSizeIconCenterY(box.top, density)
            badgeFill.color = paperPalette.accent
            canvas.drawCircle(box.left, cy, handleR, badgeFill)
            drawSongSizeIcon(canvas, box.left, cy)
        }
        if (allowEdit) {
            badgeFill.color = paperPalette.text
            canvas.drawCircle(box.left, box.top, handleR, badgeFill)
            drawGearIcon(canvas, box.left, box.top)
        }
        val copyCx = LassoGeometry.copyIconCenterX(box.left, box.right, allowEdit, density)
        badgeFill.color = paperPalette.accent
        canvas.drawCircle(copyCx, box.top, handleR, badgeFill)
        drawCopyIcon(canvas, copyCx, box.top)

        badgeFill.color = paperPalette.muted
        canvas.drawCircle(box.right, box.top, handleR, badgeFill)
        val baseline = box.top - (badgeText.descent() + badgeText.ascent()) / 2f
        canvas.drawText("×", box.right, baseline, badgeText)

        if (confirmingDelete) {
            val minInlineLeft = maxOf(copyCx, if (allowEdit) box.left else copyCx) + 20f * density
            val pill = LassoGeometry.deleteConfirmPillBounds(box.right, box.top, density, minPillLeft, minInlineLeft, minPillTop)
            val pillRadius = (pill.bottom - pill.top) / 2f
            val pillCenterY = (pill.top + pill.bottom) / 2f
            pillRect.set(pill.left, pill.top, pill.right, pill.bottom)
            clipPath.reset()
            clipPath.addRoundRect(pillRect, pillRadius, pillRadius, Path.Direction.CW)
            val clipSave = canvas.save()
            canvas.clipPath(clipPath)
            badgeFill.color = paperPalette.danger
            canvas.drawRect(pill.left, pill.top, pill.splitX, pill.bottom, badgeFill)
            badgeFill.color = paperPalette.paper
            canvas.drawRect(pill.splitX, pill.top, pill.right, pill.bottom, badgeFill)
            canvas.restoreToCount(clipSave)

            withCardStroke(paperPalette.rule, 1f * density) {
                canvas.drawLine(pill.splitX, pill.top + 4f * density, pill.splitX, pill.bottom - 4f * density, cardStroke)
            }
            withCardStroke(paperPalette.danger, 1.5f * density) {
                canvas.drawRoundRect(pillRect, pillRadius, pillRadius, cardStroke)
            }

            drawCheckIcon(canvas, (pill.left + pill.splitX) / 2f, pillCenterY, paperPalette.paper)
            drawCrossIcon(canvas, (pill.splitX + pill.right) / 2f, pillCenterY, paperPalette.text)
        } else {
            val deleteCx = LassoGeometry.deleteIconCenterX(box.right, density)
            badgeFill.color = paperPalette.danger
            canvas.drawCircle(deleteCx, box.top, handleR, badgeFill)
            drawTrashIcon(canvas, deleteCx, box.top)
        }

        if (allowResize) {
            badgeFill.color = paperPalette.accent
            canvas.drawCircle(box.right, box.bottom, handleR, badgeFill)
            withCardStroke(paperPalette.paper, cardStroke.strokeWidth) {
                canvas.drawCircle(box.right, box.bottom, handleR - 2.5f * density, cardStroke)
            }
        }
    }

    private inline fun withCardStroke(
        color: Int,
        widthPx: Float,
        join: Paint.Join = Paint.Join.ROUND,
        block: () -> Unit,
    ) {
        val prevColor = cardStroke.color
        val prevWidth = cardStroke.strokeWidth
        val prevCap = cardStroke.strokeCap
        val prevJoin = cardStroke.strokeJoin
        cardStroke.color = color
        cardStroke.strokeWidth = widthPx
        cardStroke.strokeCap = Paint.Cap.ROUND
        cardStroke.strokeJoin = join
        try {
            block()
        } finally {
            cardStroke.color = prevColor
            cardStroke.strokeWidth = prevWidth
            cardStroke.strokeCap = prevCap
            cardStroke.strokeJoin = prevJoin
        }
    }

    private fun drawCopyIcon(canvas: Canvas, cx: Float, cy: Float) {
        withCardStroke(paperPalette.paper, 1.4f * density) {
            val r = 1.2f * density
            // Back sheet (top-left) peeking out, front sheet (bottom-right) whole.
            trianglePath.reset()
            trianglePath.moveTo(cx - 1.6f * density, cy - 3.0f * density)
            trianglePath.lineTo(cx - 1.6f * density, cy - 4.6f * density)
            trianglePath.lineTo(cx + 4.6f * density, cy - 4.6f * density)
            trianglePath.lineTo(cx + 4.6f * density, cy + 1.6f * density)
            trianglePath.lineTo(cx + 3.0f * density, cy + 1.6f * density)
            canvas.drawPath(trianglePath, cardStroke)
            pillRect.set(cx - 4.6f * density, cy - 3.0f * density, cx + 3.0f * density, cy + 4.6f * density)
            canvas.drawRoundRect(pillRect, r, r, cardStroke)
        }
    }

    /** Up and down chevrons: the song card's size step. */
    private fun drawSongSizeIcon(canvas: Canvas, cx: Float, cy: Float) {
        withCardStroke(paperPalette.paper, 1.6f * density) {
            val w = 3.6f * density
            canvas.drawLine(cx - w, cy - 2.2f * density, cx, cy - 5.8f * density, cardStroke)
            canvas.drawLine(cx, cy - 5.8f * density, cx + w, cy - 2.2f * density, cardStroke)
            canvas.drawLine(cx - w, cy + 2.2f * density, cx, cy + 5.8f * density, cardStroke)
            canvas.drawLine(cx, cy + 5.8f * density, cx + w, cy + 2.2f * density, cardStroke)
        }
    }

    private fun drawTrashIcon(canvas: Canvas, cx: Float, cy: Float) {
        withCardStroke(paperPalette.paper, 1.5f * density) {
            // Lid handle and lid bar
            canvas.drawLine(cx - 1.6f * density, cy - 5.2f * density, cx + 1.6f * density, cy - 5.2f * density, cardStroke)
            canvas.drawLine(cx - 4.8f * density, cy - 3.3f * density, cx + 4.8f * density, cy - 3.3f * density, cardStroke)

            // Bin body
            trianglePath.reset()
            trianglePath.moveTo(cx - 3.6f * density, cy - 3.3f * density)
            trianglePath.lineTo(cx - 3.0f * density, cy + 5.0f * density)
            trianglePath.lineTo(cx + 3.0f * density, cy + 5.0f * density)
            trianglePath.lineTo(cx + 3.6f * density, cy - 3.3f * density)
            canvas.drawPath(trianglePath, cardStroke)

            cardStroke.strokeWidth = 1.2f * density
            canvas.drawLine(cx - 1.2f * density, cy - 1.2f * density, cx - 1.0f * density, cy + 3.0f * density, cardStroke)
            canvas.drawLine(cx + 1.2f * density, cy - 1.2f * density, cx + 1.0f * density, cy + 3.0f * density, cardStroke)
        }
    }

    private fun drawCheckIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        withCardStroke(color, 2.0f * density) {
            trianglePath.reset()
            trianglePath.moveTo(cx - 5.0f * density, cy + 0.3f * density)
            trianglePath.lineTo(cx - 1.3f * density, cy + 4.0f * density)
            trianglePath.lineTo(cx + 5.2f * density, cy - 3.6f * density)
            canvas.drawPath(trianglePath, cardStroke)
        }
    }

    private fun drawCrossIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        withCardStroke(color, 2.0f * density) {
            val r = 4.2f * density
            canvas.drawLine(cx - r, cy - r, cx + r, cy + r, cardStroke)
            canvas.drawLine(cx - r, cy + r, cx + r, cy - r, cardStroke)
        }
    }

    private fun drawGearIcon(canvas: Canvas, cx: Float, cy: Float) {
        withCardStroke(paperPalette.paper, 1.6f * density) {
            val ringR = 3.8f * density
            val toothInner = 4.2f * density
            val toothOuter = 6.3f * density
            canvas.drawCircle(cx, cy, ringR, cardStroke)

            cardStroke.strokeWidth = 1.8f * density
            for (i in 0 until 8) {
                val angle = i * (Math.PI / 4.0)
                val cosA = kotlin.math.cos(angle).toFloat()
                val sinA = kotlin.math.sin(angle).toFloat()
                canvas.drawLine(
                    cx + cosA * toothInner,
                    cy + sinA * toothInner,
                    cx + cosA * toothOuter,
                    cy + sinA * toothOuter,
                    cardStroke,
                )
            }
        }
    }

    fun drawLassoPath(canvas: Canvas, points: List<Pair<Float, Float>>) {
        if (points.size < 2) return
        clipPath.reset()
        clipPath.moveTo(points[0].first, points[0].second)
        for (i in 1 until points.size) {
            clipPath.lineTo(points[i].first, points[i].second)
        }
        if (points.size >= 3) {
            clipPath.close()
            canvas.drawPath(clipPath, lassoFill)
        }
        canvas.drawPath(clipPath, lassoStroke)
    }

    private fun drawPlayTriangle(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        trianglePath.reset()
        trianglePath.moveTo(cx - r * 0.65f, cy - r)
        trianglePath.lineTo(cx + r, cy)
        trianglePath.lineTo(cx - r * 0.65f, cy + r)
        trianglePath.close()
        cardFill.color = color
        canvas.drawPath(trianglePath, cardFill)
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, end) + "…"
    }
}

/** Bundled text fonts, loaded once per process. */
internal object TextFonts {
    private val loaded = java.util.concurrent.ConcurrentHashMap<String, Typeface>()

    fun typeface(assets: android.content.res.AssetManager, font: String): Typeface =
        if (font.isEmpty()) {
            Typeface.DEFAULT
        } else {
            loaded.getOrPut(font) {
                runCatching { Typeface.createFromAsset(assets, "fonts/$font.ttf") }.getOrDefault(Typeface.DEFAULT)
            }
        }
}
