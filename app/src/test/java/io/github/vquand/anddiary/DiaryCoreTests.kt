package io.github.vquand.anddiary

import android.media.ExifInterface
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class DiaryCoreTests {
    @Test
    fun hanziStrokeMatcherAcceptsAccurateStrokeAndRejectsReversed() {
        val horizontal = listOf(18f to 38f, 50f to 37f, 82f to 36f)
        val userGood = listOf(20f to 40f, 52f to 39f, 80f to 37f)
        val userReversed = listOf(82f to 36f, 50f to 37f, 18f to 38f)
        val userFar = listOf(18f to 85f, 50f to 85f, 82f to 85f)

        val goodScore = HanziStrokeMatcher.matchScore(userGood, horizontal)
        assertNotNull(goodScore)
        assertTrue("Expected high score, got $goodScore", goodScore!! >= 85)
        assertNull(HanziStrokeMatcher.matchScore(userReversed, horizontal))
        assertNull(HanziStrokeMatcher.matchScore(userFar, horizontal))
    }

    @Test
    fun hanziStrokeMatcherAcceptsShortDotStroke() {
        val dot = listOf(46f to 12f, 51f to 17f, 55f to 22f)
        val userDot = listOf(48f to 14f, 53f to 20f)
        val tooLong = listOf(46f to 12f, 46f to 75f)

        assertNotNull(HanziStrokeMatcher.matchScore(userDot, dot))
        assertNull(HanziStrokeMatcher.matchScore(tooLong, dot))
        // The tap floor must keep a real 丶 and drop a still tap.
        assertTrue(HanziStrokeMatcher.polylineLength(userDot) >= HanziStrokeMatcher.MIN_STROKE_BOX)
        assertTrue(HanziStrokeMatcher.polylineLength(listOf(50f to 50f, 50f to 50f)) < HanziStrokeMatcher.MIN_STROKE_BOX)
    }

    @Test
    fun stickerCatalogFiltersAcrossPacksAndMetadataTokens() {
        val catalog = StickerCatalog(
            packs = listOf(
                StickerPack("capybara", "Capybara", "Chubby capybara"),
                StickerPack("rabbit", "Lop Rabbit", "Low-eared bunny"),
                StickerPack("dog", "Dogs", "Friendly dogs"),
            ),
            stickers = listOf(
                StickerSpec("capybara/happy", "capybara", "", "Capybara Happy", "Happy smiling capybara", listOf("happy", "chubby"), "sheets/capybara.webp", 4, 3, 0, 0),
                StickerSpec("rabbit/happy", "rabbit", "", "Rabbit Happy", "Happy lop-eared rabbit", listOf("happy", "lop"), "sheets/rabbit.webp", 4, 3, 0, 0),
                StickerSpec("dog/samoyed_sleepy", "dog", "", "Samoyed Sleepy", "Sleepy fluffy samoyed", listOf("sleepy", "samoyed"), "sheets/dog.webp", 4, 3, 1, 1),
            ),
        )

        val happy = catalog.filter("happy", null)
        assertEquals(listOf("capybara/happy", "rabbit/happy"), happy.map { it.id })

        val capyHappy = catalog.filter("  HAPPY   capybara ", null)
        assertEquals(listOf("capybara/happy"), capyHappy.map { it.id })

        val rabbitOnly = catalog.filter("happy", "rabbit")
        assertEquals(listOf("rabbit/happy"), rabbitOnly.map { it.id })

        val byBreed = catalog.filter("samoyed", null)
        assertEquals(listOf("dog/samoyed_sleepy"), byBreed.map { it.id })
    }

    @Test
    fun formatsMediaDurationsCleanly() {
        assertEquals("", PaperItemsStore.formatDuration(0L))
        assertEquals("0:14", PaperItemsStore.formatDuration(14_000L))
        assertEquals("1:05", PaperItemsStore.formatDuration(65_000L))
        assertEquals("1:01:02", PaperItemsStore.formatDuration(3_662_000L))
    }

    @Test
    fun derivesAndroidPaletteFromRustCoreColors() {
        val light = DiaryPalette.fromCoreColors(
            isDark = false,
            paper = 0xfff8f3e8.toInt(),
            wash = 0xffeee5d5.toInt(),
            rule = 0xffe0d7c6.toInt(),
            text = 0xff302e29.toInt(),
            muted = 0xff736c60.toInt(),
            accent = 0xff984631.toInt(),
            danger = 0xff9b3a32.toInt(),
        )
        assertEquals(0xfff8f3e8.toInt(), light.paper)
        assertEquals(0xff984631.toInt(), light.accent)
        assertEquals(0x26736c60, light.eraserFill)
    }

    @Test
    fun prunesUnusedMediaWhileKeepingActiveAndInFlightImports() {
        val dir = Files.createTempDirectory("diary-media-test").toFile()
        try {
            val keepActive = File(dir, "active.jpg").apply { writeText("photo") }
            val keepPending = File(dir, "inflight.mp4").apply { writeText("video") }
            val orphan = File(dir, "deleted.m4a").apply { writeText("audio") }

            val activeItems = listOf(
                PaperItem(
                    id = "1",
                    kind = PaperItemKind.PHOTO,
                    ref = "active.jpg",
                    label = "Photo",
                    durationMs = 0L,
                    x = 0f,
                    y = 0f,
                    width = 100f,
                    height = 100f,
                ),
            )

            val state = DayState.of(java.time.LocalDate.of(2026, 11, 28))
            MediaPrune.prune(state, dir, { activeItems }, retained = setOf("inflight.mp4"))
            assertTrue(keepActive.exists())
            assertTrue(keepPending.exists())
            assertFalse(orphan.exists())

            // Once no items or pending refs remain, the directory itself is removed.
            MediaPrune.prune(state, dir, { emptyList() })
            assertFalse(dir.exists())
        } finally {
            DayState.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun inkEntryFramingRoundTripsPayloadsLargerThan8KbAndRejectsCorruptData() {
        val largePayload = ByteArray(12_345) { (it * 31).toByte() }
        val records = listOf(
            InkEntry.RawStrokeRecord(InkEntry.PEN, 0xff302e29.toInt(), 4.5f, 0.1f, largePayload),
            InkEntry.RawStrokeRecord(InkEntry.SOFT_BRUSH, 0xff984631.toInt(), 12f, 0.15f, byteArrayOf(1, 2, 3, 4)),
        )
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { InkEntry.encodeRecords(it, records) }
        val encoded = out.toByteArray()
        assertTrue(encoded.size > 12_345)

        val decoded = InkEntry.decodeRecords(encoded)
        assertEquals(2, decoded.size)
        assertEquals(InkEntry.PEN, decoded[0].brushKind)
        assertArrayEquals(largePayload, decoded[0].payload)
        assertEquals(InkEntry.SOFT_BRUSH, decoded[1].brushKind)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), decoded[1].payload)

        // Truncated payload must throw IOException rather than silently returning partial data.
        var threw = false
        try {
            InkEntry.decodeRecords(encoded.copyOf(encoded.size - 10))
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun brushBankRegistryIsOrderedUniqueAndRoundTrips() {
        val expectedIds = listOf(
            "pencil",
            "chinese-ink-brush",
            "calligraphy-quill",
            "airbrush",
            "charcoal",
        )
        val expectedCodes = listOf(16, 17, 18, 19, 20)

        assertEquals(expectedIds, BrushBank.all.map { it.id })
        assertEquals(expectedCodes, BrushBank.all.map { it.storageCode })
        assertEquals(BrushBank.all.size, BrushBank.all.map { it.id }.toSet().size)
        assertEquals(BrushBank.all.size, BrushBank.all.map { it.storageCode }.toSet().size)

        for (spec in BrushBank.all) {
            assertEquals(spec, BrushBank.byId(spec.id))
            assertEquals(spec, BrushBank.byStorageCode(spec.storageCode))
            assertTrue("Storage code out of 16..255 for ${spec.id}", spec.storageCode in 16..255)
            assertTrue("minSizeDp/defaultSizeDp invalid for ${spec.id}", spec.minSizeDp > 0f && spec.defaultSizeDp in spec.minSizeDp..spec.maxSizeDp)
            assertTrue("presetsDp empty for ${spec.id}", spec.presetsDp.isNotEmpty())
            for (preset in spec.presetsDp) {
                assertTrue("Preset $preset out of range for ${spec.id}", preset in spec.minSizeDp..spec.maxSizeDp)
            }
            assertTrue(
                "defaultColor for ${spec.id} must be in INK_SWATCHES",
                spec.defaultColor in BrushBank.INK_SWATCHES,
            )
        }
        assertNull(BrushBank.byId("nonexistent-brush"))
        assertNull(BrushBank.byStorageCode(99))
        assertEquals("pencil", BrushBank.defaultSpec.id)
    }

    private class FakeKeyValueStore : KeyValueStore {
        val strings = mutableMapOf<String, String>()
        val floats = mutableMapOf<String, Float>()
        val ints = mutableMapOf<String, Int>()
        val writes = mutableListOf<String>()

        override fun getString(key: String): String? = strings[key]
        override fun putString(key: String, value: String) {
            writes.add(key)
            strings[key] = value
        }

        override fun getFloat(key: String): Float? = floats[key]
        override fun putFloat(key: String, value: Float) {
            writes.add(key)
            floats[key] = value
        }

        override fun getInt(key: String): Int? = ints[key]
        override fun putInt(key: String, value: Int) {
            writes.add(key)
            ints[key] = value
        }
    }

    @Test
    fun brushBankSelectionPersistsAndFallsBackToPencil() {
        val store = FakeKeyValueStore()

        val first = BrushBankSelection(store)
        assertEquals("pencil", first.selectedId)
        assertEquals("pencil", first.selectedSpec.id)
        assertEquals(2.5f, first.sizeFor(first.selectedSpec), 0.001f)

        val quill = first.select("calligraphy-quill")
        first.setSize(quill, 18f)
        val airbrush = BrushBank.byId("airbrush")!!
        first.setSize(airbrush, 36f)

        val reloaded = BrushBankSelection(store)
        assertEquals("calligraphy-quill", reloaded.selectedId)
        assertEquals(18, reloaded.selectedSpec.storageCode)
        assertEquals(18f, reloaded.sizeFor(quill), 0.001f)
        assertEquals(36f, reloaded.sizeFor(airbrush), 0.001f)
        assertEquals(2.5f, reloaded.sizeFor(BrushBank.defaultSpec), 0.001f)

        // Unknown / removed brush id falls back to default "pencil".
        store.putString(BrushBankSelection.KEY_BANK_BRUSH_ID, "removed-legacy-brush")
        assertEquals("pencil", reloaded.selectedId)
        assertEquals(16, reloaded.selectedSpec.storageCode)
    }

    @Test
    fun brushBankSelectionClampsSizeOnWriteAndRead() {
        val store = FakeKeyValueStore()
        val selection = BrushBankSelection(store)
        val pencil = BrushBank.byId("pencil")!!

        assertEquals(pencil.minSizeDp, selection.setSize(pencil, 0.1f), 0.001f)
        assertEquals(pencil.minSizeDp, selection.sizeFor(pencil), 0.001f)

        assertEquals(pencil.maxSizeDp, selection.setSize(pencil, 99f), 0.001f)
        assertEquals(pencil.maxSizeDp, selection.sizeFor(pencil), 0.001f)

        store.floats[BrushBankSelection.sizeKey(pencil.id)] = -5f
        assertEquals(pencil.minSizeDp, selection.sizeFor(pencil), 0.001f)

        store.floats[BrushBankSelection.sizeKey(pencil.id)] = 250f
        assertEquals(pencil.maxSizeDp, selection.sizeFor(pencil), 0.001f)
    }

    @Test
    fun brushBankSelectionPersistsPerBrushColorWithOpaqueAlphaAndSelectWritesOnlyId() {
        val store = FakeKeyValueStore()
        val selection = BrushBankSelection(store)
        val pencil = BrushBank.byId("pencil")!!
        val quill = BrushBank.byId("calligraphy-quill")!!

        // Starring only writes bank_brush_id (never size or color keys).
        store.writes.clear()
        selection.select(quill.id)
        selection.select("charcoal")
        selection.select(pencil.id)
        assertEquals(
            listOf(
                BrushBankSelection.KEY_BANK_BRUSH_ID,
                BrushBankSelection.KEY_BANK_BRUSH_ID,
                BrushBankSelection.KEY_BANK_BRUSH_ID,
            ),
            store.writes,
        )

        // Per-brush color persistence + forced opaque alpha.
        val writtenColor = selection.setColor(pencil, 0x35984631)
        assertEquals(0xff984631.toInt(), writtenColor)

        val selectedB = selection.select(quill.id)
        assertEquals(quill.defaultColor, selection.colorFor(selectedB))

        val selectedA = selection.select(pencil.id)
        assertEquals(0xff984631.toInt(), selection.colorFor(selectedA))

        val reloaded = BrushBankSelection(store)
        assertEquals(0xff984631.toInt(), reloaded.colorFor(pencil))
        assertEquals(quill.defaultColor, reloaded.colorFor(quill))
    }

    @Test
    fun inkEntrySupportsBankBrushCodesAndLegacyKindsAndRejectsUnknownCode() {
        val records = listOf(
            InkEntry.RawStrokeRecord(InkEntry.PEN, 0xff283948.toInt(), 3f, 0.2f, byteArrayOf(10, 20)),
            InkEntry.RawStrokeRecord(InkEntry.SOFT_BRUSH, 0xff272320.toInt(), 12f, 0.2f, byteArrayOf(30, 40)),
            InkEntry.RawStrokeRecord(17, 0xff272320.toInt(), 10f, 0.2f, byteArrayOf(50, 60, 70)),
            InkEntry.RawStrokeRecord(20, 0xff984631.toInt(), 14f, 0.2f, byteArrayOf(80, 90)),
        )
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { InkEntry.encodeRecords(it, records) }
        val decoded = InkEntry.decodeRecords(out.toByteArray())
        assertEquals(listOf(0, 1, 17, 20), decoded.map { it.brushKind })
        assertArrayEquals(byteArrayOf(50, 60, 70), decoded[2].payload)

        // Unknown brush code must be rejected with IOException.
        val badOut = ByteArrayOutputStream()
        DataOutputStream(badOut).use {
            InkEntry.encodeRecords(
                it,
                listOf(InkEntry.RawStrokeRecord(99, 0xff000000.toInt(), 5f, 0.2f, byteArrayOf(1, 2))),
            )
        }
        var threw = false
        try {
            InkEntry.decodeRecords(badOut.toByteArray())
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun proceduralStampsAreDeterministicAndWithinByteBounds() {
        for (kind in ProceduralStampKind.entries) {
            val a = BrushStampGenerator.generateAlphaMask(kind, size = 32, seed = 16L)
            val b = BrushStampGenerator.generateAlphaMask(kind, size = 32, seed = 16L)
            assertEquals(32 * 32, a.size)
            assertArrayEquals(a, b)
            for (alpha in a) {
                assertTrue("Alpha out of bounds: $alpha", alpha in 0..255)
            }
        }

        // Grayscale opaque pixels convert luminance -> alpha while transparent pixels preserve alpha.
        val opaqueGray = intArrayOf(0xff000000.toInt(), 0xffffffff.toInt(), 0xff808080.toInt())
        val convertedOpaque = BrushStampGenerator.grayscalePixelsToMaskArgb(opaqueGray)
        assertEquals(0x00ffffff, convertedOpaque[0])
        assertEquals(0xffffffff.toInt(), convertedOpaque[1])
        assertEquals(128, (convertedOpaque[2] ushr 24) and 0xff)

        val alphaMask = intArrayOf(0x40123456, 0x00000000)
        val preservedAlpha = BrushStampGenerator.grayscalePixelsToMaskArgb(alphaMask)
        assertEquals(0x40ffffff, preservedAlpha[0])
        assertEquals(0x00ffffff, preservedAlpha[1])
    }

    @Test
    fun lassoPointInPolygonAndItemIntersectionWorkAccurately() {
        val square = listOf(0f to 0f, 100f to 0f, 100f to 100f, 0f to 100f)
        assertTrue(LassoGeometry.pointInPolygon(50f, 50f, square))
        assertFalse(LassoGeometry.pointInPolygon(150f, 50f, square))
        assertFalse(LassoGeometry.pointInPolygon(-10f, 50f, square))

        // Item inside lasso
        assertTrue(LassoGeometry.itemIntersectsLasso(20f, 20f, 40f, 40f, 0f, square))
        // Item outside lasso
        assertFalse(LassoGeometry.itemIntersectsLasso(120f, 120f, 40f, 40f, 0f, square))
        // Rotated item overlapping lasso corner
        assertTrue(LassoGeometry.itemIntersectsLasso(80f, 80f, 50f, 50f, 45f, square))
    }

    @Test
    fun rotationMathAndExportFilenameSanitization() {
        val (rx, ry) = LassoGeometry.rotatePoint(10f, 0f, 0f, 0f, 90f)
        assertEquals(0f, rx, 0.01f)
        assertEquals(10f, ry, 0.01f)

        assertEquals(0f, LassoGeometry.normalizeAngle(360f), 0.01f)
        assertEquals(-90f, LassoGeometry.normalizeAngle(270f), 0.01f)
        assertEquals(180f, LassoGeometry.normalizeAngle(-180f), 0.01f)

        assertEquals(0f, LassoGeometry.snapPageRotation(4f), 0.01f)
        assertEquals(90f, LassoGeometry.snapPageRotation(85f), 0.01f)
        assertEquals(-45f, LassoGeometry.snapPageRotation(-49f), 0.01f)
        assertEquals(135f, LassoGeometry.snapPageRotation(-224f), 0.01f)
        assertEquals(180f, LassoGeometry.snapPageRotation(-178f), 0.01f)
        assertEquals(20f, LassoGeometry.snapPageRotation(20f), 0.01f)

        // Panning by (panX, panY) shows the same as scrolling the page to offset - panAlongPage.
        fun pageToScreen(px: Float, py: Float, offset: Float, panX: Float, panY: Float, scale: Float, deg: Float): Pair<Double, Double> {
            val r = Math.toRadians(deg.toDouble())
            val x = scale * px
            val y = scale * (py - offset)
            return (Math.cos(r) * x - Math.sin(r) * y + panX) to (Math.sin(r) * x + Math.cos(r) * y + panY)
        }
        assertEquals(50f, LassoGeometry.panAlongPage(0f, 100f, 2f, 0f), 0.01f)
        assertEquals(50f, LassoGeometry.panAlongPage(-100f, 0f, 2f, 90f), 0.01f)
        assertEquals(0f, LassoGeometry.panAlongPage(100f, 0f, 2f, 0f), 0.01f)
        for (deg in listOf(0f, 45f, 90f, -135f, 180f)) {
            for (scale in listOf(0.5f, 1f, 4f)) {
                val panX = 37f
                val panY = -210f
                val along = LassoGeometry.panAlongPage(panX, panY, scale, deg)
                val r = Math.toRadians(deg.toDouble())
                // The pan left over once the along-page part moves into the offset is perpendicular to the page axis.
                val restX = panX + scale * along * Math.sin(r)
                val restY = panY - scale * along * Math.cos(r)
                val before = pageToScreen(120f, 900f, 300f, panX, panY, scale, deg)
                val after = pageToScreen(120f, 900f, 300f - along, restX.toFloat(), restY.toFloat(), scale, deg)
                assertEquals(before.first, after.first, 0.05)
                assertEquals(before.second, after.second, 0.05)
                assertEquals(0f, LassoGeometry.panAlongPage(restX.toFloat(), restY.toFloat(), scale, deg), 0.01f)
            }
        }

        // Sheet 1000×3200 in a 1000×1600 view, keep 64.
        fun keep(scale: Float, deg: Float, offset: Float, panX: Float, panY: Float) =
            LassoGeometry.keepPageOnScreenPan(1000f, 1600f, 1000f, 3200f, scale, deg, offset, panX, panY, 64f)
        // Covering the screen center: pan unchanged.
        assertEquals(30f to -40f, keep(2f, 45f, 800f, 30f, -40f))
        // 0°, 2×, offset 0: the sheet top is at screen y -800 + panY; pushed to 1590 it comes back to 1600 - 64.
        assertEquals(2336f, keep(2f, 0f, 0f, 0f, 2390f).second, 0.01f)
        // Screen position of the sheet point nearest the screen center, under the page mapping in keepPageOnScreenPan.
        fun nearestOnScreen(
            viewW: Float, viewH: Float, sheetW: Float, sheetH: Float,
            scale: Float, deg: Float, offset: Float, panX: Float, panY: Float,
        ): Pair<Double, Double> {
            val r = Math.toRadians(deg.toDouble())
            val (c, sn) = Math.cos(r) to Math.sin(r)
            val cx = viewW / 2.0
            val cy = viewH / 2.0
            val dx = (cx + (-c * panX - sn * panY) / scale).coerceIn(0.0, sheetW.toDouble()) - cx
            val dy = (cy + offset + (sn * panX - c * panY) / scale).coerceIn(0.0, sheetH.toDouble()) - offset - cy
            return (cx + scale * (c * dx - sn * dy) + panX) to (cy + scale * (sn * dx + c * dy) + panY)
        }
        data class KeepCase(
            val viewW: Float, val viewH: Float, val sheetW: Float, val sheetH: Float,
            val scale: Float, val deg: Float, val offset: Float, val panX: Float, val panY: Float, val keep: Float,
        )
        val keepCases = mutableListOf(
            // Wide, short view that needed ~35 rounds.
            KeepCase(2400f, 400f, 2400f, 800f, 1f, 80f, 0f, 1500f, -2500f, 128f),
            // View under 2·keep on both axes: must not throw, and settles on the center.
            KeepCase(100f, 200f, 100f, 400f, 2f, 30f, 50f, 900f, -900f, 128f),
        )
        for ((scale, deg) in listOf(0.5f to 45f, 2f to 45f, 4f to -135f, 1.5f to 90f, 1f to 10f, 3f to 80f)) {
            for (offset in listOf(0f, 900f)) {
                for ((panX, panY) in listOf(-50_000f to -50_000f, 40_000f to 0f, 0f to 30_000f)) {
                    keepCases += KeepCase(1000f, 1600f, 1000f, 3200f, scale, deg, offset, panX, panY, 64f)
                }
            }
        }
        for (k in keepCases) {
            val (px, py) = LassoGeometry.keepPageOnScreenPan(
                k.viewW, k.viewH, k.sheetW, k.sheetH, k.scale, k.deg, k.offset, k.panX, k.panY, k.keep,
            )
            val (vx, vy) = nearestOnScreen(k.viewW, k.viewH, k.sheetW, k.sheetH, k.scale, k.deg, k.offset, px, py)
            val kx = minOf(k.keep, k.viewW / 2f)
            val ky = minOf(k.keep, k.viewH / 2f)
            assertTrue("$k -> $vx", vx >= kx - 0.5 && vx <= k.viewW - kx + 0.5)
            assertTrue("$k -> $vy", vy >= ky - 0.5 && vy <= k.viewH - ky + 0.5)
            // Settled: a second call (next frame) doesn't move the page.
            val (qx, qy) = LassoGeometry.keepPageOnScreenPan(
                k.viewW, k.viewH, k.sheetW, k.sheetH, k.scale, k.deg, k.offset, px, py, k.keep,
            )
            assertEquals(px, qx, 0.5f)
            assertEquals(py, qy, 0.5f)
        }

        // Scroll slack: the sheet end reaches the screen edge along the page axis.
        assertEquals(400f, LassoGeometry.pageScrollSlack(1000f, 1600f, 2f, 0f), 0.01f)
        assertEquals(550f, LassoGeometry.pageScrollSlack(1000f, 1600f, 2f, 90f), 0.01f)
        assertEquals(28.6f, LassoGeometry.pageScrollSlack(1600f, 1000f, 1.5f, 45f), 0.1f)
        assertEquals(0f, LassoGeometry.pageScrollSlack(1000f, 1600f, 0.5f, 0f), 0.01f)

        assertEquals(
            "diary_2026-11-26_abc123.png",
            LassoGeometry.sanitizeExportFileName("diary_2026-11-26_abc123.png", "fallback", "png"),
        )
        assertEquals(
            "my_note.webp",
            LassoGeometry.sanitizeExportFileName("  my/note.jpg  ", "fallback", "webp"),
        )
        assertEquals(
            "fallback.jpg",
            LassoGeometry.sanitizeExportFileName("   ", "fallback", "jpg"),
        )
    }

    @Test
    fun rotatedResizeGrowsOutwardAndAnchorsTopLeftAtAnyAngle() {
        // At 180 degrees, dragging bottom-right outward is negative screen dx.
        val beforeCorners = LassoGeometry.rotatedRectCorners(100f, 100f, 80f, 40f, 180f)
        val resized180 = LassoGeometry.resizeRotatedRect(
            x = 100f,
            y = 100f,
            width = 80f,
            height = 40f,
            rotationDeg = 180f,
            dx = -40f,
            dy = 0f,
            minWidth = 20f,
            maxWidth = 400f,
        )
        assertEquals(120f, resized180[2], 0.01f)
        assertEquals(60f, resized180[3], 0.01f)
        val afterCorners = LassoGeometry.rotatedRectCorners(resized180[0], resized180[1], resized180[2], resized180[3], 180f)
        // Rotated top-left corner (index 0) must remain anchored in paper space.
        assertEquals(beforeCorners[0].first, afterCorners[0].first, 0.05f)
        assertEquals(beforeCorners[0].second, afterCorners[0].second, 0.05f)

        // At 90 degrees clockwise, outward along local +X is screen +Y.
        val resized90 = LassoGeometry.resizeRotatedRect(
            x = 100f,
            y = 100f,
            width = 80f,
            height = 80f,
            rotationDeg = 90f,
            dx = 0f,
            dy = 30f,
            minWidth = 20f,
            maxWidth = 400f,
        )
        assertEquals(110f, resized90[2], 0.01f)
    }

    @Test
    fun exportDimensionsScaleLargeSelectionsWithoutClipping() {
        val normal = SelectionExporter.computeExportDimensions(400f, 300f, maxDim = 2048)
        assertEquals(2f, normal.renderScale, 0.001f)
        assertEquals(800, normal.width)
        assertEquals(600, normal.height)

        // Tall selection > 4096 paper px must scale below 0.5x so the entire height fits in 2048px.
        val tall = SelectionExporter.computeExportDimensions(1000f, 5000f, maxDim = 2048)
        assertEquals(2048f / 5000f, tall.renderScale, 0.001f)
        assertEquals(2048, tall.height)
        assertEquals(410, tall.width)
        assertTrue(tall.width <= 2048 && tall.height <= 2048)
    }

    @Test
    fun clampRotatedItemToSheetKeepsItemsReachable() {
        val (x1, y1) = LassoGeometry.clampRotatedItemToSheet(-50f, -20f, 80f, 80f, 0f, 600f, 1200f)
        assertEquals(0f, x1, 0.01f)
        assertEquals(0f, y1, 0.01f)

        val (x2, y2) = LassoGeometry.clampRotatedItemToSheet(700f, 1300f, 80f, 80f, 0f, 600f, 1200f)
        assertEquals(520f, x2, 0.01f)
        assertEquals(1120f, y2, 0.01f)
    }

    @Test
    fun clampRotatedItemToSheetUsesRotatedBounds() {
        // A 256x58 card rotated 90deg occupies 58 wide by 256 tall around its center.
        val (x, y) = LassoGeometry.clampRotatedItemToSheet(100f, 0f, 256f, 58f, 90f, 600f, 1200f)
        val b = LassoGeometry.rotatedRectBounds(x, y, 256f, 58f, 90f)
        assertEquals(0f, b[1], 0.01f)
        assertEquals(256f, b[3] - b[1], 0.01f)
        assertEquals(100f, x, 0.01f)
    }

    @Test
    fun paperItemDefaultsRotationToZeroAndComputesRotatedBounds() {
        val unrotated = PaperItem(
            id = "s1",
            kind = PaperItemKind.STICKER,
            ref = "star",
            label = "Star",
            durationMs = 0L,
            x = 10f,
            y = 20f,
            width = 100f,
            height = 40f,
        )
        assertEquals(0f, unrotated.rotation, 0.001f)

        val rotated = unrotated.copy(rotation = 90f)
        val bounds = LassoGeometry.rotatedRectBounds(
            rotated.x,
            rotated.y,
            rotated.width,
            rotated.height,
            rotated.rotation,
        )
        // Center is (60, 40); rotating 100x40 by 90 deg yields 40x100 centered at (60, 40).
        assertEquals(40f, bounds[0], 0.05f)
        assertEquals(-10f, bounds[1], 0.05f)
        assertEquals(80f, bounds[2], 0.05f)
        assertEquals(90f, bounds[3], 0.05f)
    }

    @Test
    fun groupClampShiftKeepsMixedSelectionInsideSheetWithoutSplitting() {
        val (sx1, sy1) = LassoGeometry.computeGroupClampShift(-30f, 50f, 170f, 250f, 600f, 1200f)
        assertEquals(30f, sx1, 0.01f)
        assertEquals(0f, sy1, 0.01f)

        val (sx2, sy2) = LassoGeometry.computeGroupClampShift(500f, 1100f, 650f, 1260f, 600f, 1200f)
        assertEquals(-50f, sx2, 0.01f)
        assertEquals(-60f, sy2, 0.01f)
    }

    @Test
    fun uniqueFileAvoidsOverwritingExistingExports() {
        val dir = Files.createTempDirectory("diary-export-test").toFile()
        try {
            val first = SelectionExporter.uniqueFile(dir, "diary_2026-11-27.png")
            assertEquals("diary_2026-11-27.png", first.name)
            first.writeText("1")

            val second = SelectionExporter.uniqueFile(dir, "diary_2026-11-27.png")
            assertEquals("diary_2026-11-27 (1).png", second.name)
            second.writeText("2")

            val third = SelectionExporter.uniqueFile(dir, "diary_2026-11-27.png")
            assertEquals("diary_2026-11-27 (2).png", third.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun writeUniqueFileKeepsSuccessfulWritesAndRemovesFailedOnes() {
        val dir = Files.createTempDirectory("diary-export-write-test").toFile()
        try {
            File(dir, "shot.png").writeText("old")
            val saved = SelectionExporter.writeUniqueFile(dir, "shot.png") { out ->
                out.write(1)
                true
            }
            assertEquals("shot (1).png", saved.name)
            assertEquals(1L, saved.length())

            val compressFailure = runCatching {
                SelectionExporter.writeUniqueFile(dir, "shot.png") { false }
            }
            assertTrue(compressFailure.exceptionOrNull() is IOException)

            val writeFailure = runCatching {
                SelectionExporter.writeUniqueFile(dir, "shot.png") { out ->
                    out.write(1)
                    throw IOException("disk full")
                }
            }
            assertTrue(writeFailure.exceptionOrNull() is IOException)
            assertEquals(setOf("shot.png", "shot (1).png"), dir.list()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun itemsJsonRoundTripsRotationAndAcceptsFilesWithoutIt() {
        val item = PaperItem(
            id = "a",
            kind = PaperItemKind.PHOTO,
            ref = "a.webp",
            label = "Trip",
            durationMs = 0L,
            x = 12f,
            y = 34.5f,
            width = 200f,
            height = 120f,
            score = 0,
            rotation = -37.5f,
        )
        val decoded = PaperItemsStore.decodeItemsJson(PaperItemsStore.encodeItemsJson(listOf(item)))
        assertEquals(listOf(item), decoded)

        val legacy = """[{"id":"b","kind":"sticker","ref":"star","label":"Star","x":1,"y":2,"width":3,"height":4}]"""
        val legacyItem = PaperItemsStore.decodeItemsJson(legacy).single()
        assertEquals(0f, legacyItem.rotation, 0.001f)
        assertEquals(0, legacyItem.score)
        assertEquals(0L, legacyItem.durationMs)
    }

    @Test
    fun itemsJsonRejectsUnknownKinds() {
        val json = """[{"id":"c","kind":"hologram","ref":"x","x":0,"y":0,"width":1,"height":1}]"""
        assertTrue(runCatching { PaperItemsStore.decodeItemsJson(json) }.exceptionOrNull() is IOException)
    }

    @Test
    fun exifOrientationMapsToRotationAndFlip() {
        assertNull(PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_NORMAL))
        assertNull(PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_UNDEFINED))
        assertEquals(90f to false, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(180f to false, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(270f to false, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(0f to true, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(180f to true, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_FLIP_VERTICAL))
        assertEquals(90f to true, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(-90f to true, PaperItemsStore.exifTransform(ExifInterface.ORIENTATION_TRANSVERSE))
    }

    private val finger = 1
    private val stylus = 2

    @Test
    fun twoFingerTransformRequiresTwoFingersAndNoPenGesture() {
        assertTrue(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger, finger), true, false, false))
        // Palm (finger) landing while the S Pen is down must not start the transform.
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(stylus, finger), true, false, false))
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger, stylus), true, false, false))
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger, finger), true, false, true))
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger, finger), true, true, false))
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger, finger), false, false, false))
        assertFalse(LassoGeometry.canStartTwoFingerTransform(intArrayOf(finger), true, false, false))
    }

    @Test
    fun restingFingersAreNotAMeaningfulTransform() {
        assertFalse(LassoGeometry.isTransformMeaningful(1f, 1.005f, 0.2f))
        assertTrue(LassoGeometry.isTransformMeaningful(12f, 1f, 0f))
        assertTrue(LassoGeometry.isTransformMeaningful(0f, 1.1f, 0f))
        assertTrue(LassoGeometry.isTransformMeaningful(0f, 1f, 5f))
        assertTrue(LassoGeometry.isIdentityTransform(0.1f, -0.1f, 1.001f, 0.1f))
        assertFalse(LassoGeometry.isIdentityTransform(3f, 0f, 1f, 0f))
        assertFalse(LassoGeometry.isIdentityTransform(0f, 0f, 1.05f, 0f))
        assertFalse(LassoGeometry.isIdentityTransform(0f, 0f, 1f, 2f))
    }

    @Test
    fun areaDragScaleUsesDominantAxis() {
        // Wide selection follows horizontal drag.
        assertEquals(1.5f, LassoGeometry.areaDragScale(200f, 100f, 100f, 0f), 0.001f)
        // Tall narrow selection follows vertical drag; horizontal does nothing.
        assertEquals(1.5f, LassoGeometry.areaDragScale(50f, 200f, 0f, 100f), 0.001f)
        assertEquals(1f, LassoGeometry.areaDragScale(50f, 200f, 100f, 0f), 0.001f)
        // Clamped.
        assertEquals(0.25f, LassoGeometry.areaDragScale(100f, 100f, -1000f, 0f), 0.001f)
        assertEquals(4f, LassoGeometry.areaDragScale(100f, 100f, 1000f, 0f), 0.001f)
    }

    @Test
    fun fastStrokeCrossingNarrowLassoIsDetectedBySegments() {
        val narrow = listOf(40f to 0f, 60f to 0f, 60f to 100f, 40f to 100f)
        // Samples sit on both sides of the lasso, none inside.
        val samples = listOf(10f to 50f, 90f to 50f)
        assertFalse(samples.any { LassoGeometry.pointInPolygon(it.first, it.second, narrow) })
        assertTrue(LassoGeometry.polylineIntersectsPolygon(samples, narrow))
        // A polyline entirely outside does not hit.
        assertFalse(LassoGeometry.polylineIntersectsPolygon(listOf(0f to 150f, 100f to 150f), narrow))
        assertFalse(LassoGeometry.polylineIntersectsPolygon(listOf(10f to 50f), narrow))
    }

    @Test
    fun orientationWrapStaysInHalfOpenRange() {
        val twoPi = (2.0 * Math.PI).toFloat()
        for (v in listOf(0f, -1e-9f, -1e-12f, -0.5f, 7.5f, twoPi, -twoPi, 3f * twoPi + 0.1f)) {
            val o = LassoGeometry.wrapOrientation(v)
            assertTrue("wrap($v)=$o", o >= 0f && o < twoPi)
        }
        assertEquals(0.5f, LassoGeometry.wrapOrientation(twoPi + 0.5f), 0.001f)
    }

    @Test
    fun groupScaleClampCapsMixedSelectionAndSkipsZeroWidths() {
        // 300px wide item cannot grow past 600px (2x); 100px item could grow 6x, so group caps at 2x.
        assertEquals(2f, LassoGeometry.clampGroupScale(4f, listOf(100f, 300f), minWidth = 44f, maxWidth = 600f), 0.001f)
        // 88px item cannot shrink below 44px (0.5x).
        assertEquals(0.5f, LassoGeometry.clampGroupScale(0.25f, listOf(88f, 300f), minWidth = 44f, maxWidth = 600f), 0.001f)
        // Zero/negative widths are skipped safely (no division by zero / Infinity).
        assertEquals(2f, LassoGeometry.clampGroupScale(3f, listOf(0f, -10f, 300f), minWidth = 44f, maxWidth = 600f), 0.001f)
        // Strokes-only selection (no resizable items) preserves the requested scale.
        assertEquals(3.5f, LassoGeometry.clampGroupScale(3.5f, emptyList(), minWidth = 44f, maxWidth = 600f), 0.001f)
    }

    @Test
    fun diaryPluginBitmaskMatchesRustFlags() {
        assertFalse(DiarySettings.isPluginEnabled(0, DiaryPlugin.HANZI))
        assertFalse(DiarySettings.isPluginEnabled(0, DiaryPlugin.CONTOUR_3D))
        assertFalse(DiarySettings.isPluginEnabled(0, DiaryPlugin.WASHI_TAPE))
        assertTrue(DiarySettings.isPluginEnabled(1, DiaryPlugin.HANZI))
        assertFalse(DiarySettings.isPluginEnabled(1, DiaryPlugin.CONTOUR_3D))
        assertFalse(DiarySettings.isPluginEnabled(1, DiaryPlugin.WASHI_TAPE))
        assertFalse(DiarySettings.isPluginEnabled(2, DiaryPlugin.HANZI))
        assertTrue(DiarySettings.isPluginEnabled(2, DiaryPlugin.CONTOUR_3D))
        assertTrue(DiarySettings.isPluginEnabled(3, DiaryPlugin.HANZI))
        assertTrue(DiarySettings.isPluginEnabled(3, DiaryPlugin.CONTOUR_3D))
        assertFalse(DiarySettings.isPluginEnabled(3, DiaryPlugin.WASHI_TAPE))
        assertTrue(DiarySettings.isPluginEnabled(4, DiaryPlugin.WASHI_TAPE))
        assertTrue(DiarySettings.isPluginEnabled(7, DiaryPlugin.HANZI))
        assertTrue(DiarySettings.isPluginEnabled(7, DiaryPlugin.CONTOUR_3D))
        assertTrue(DiarySettings.isPluginEnabled(7, DiaryPlugin.WASHI_TAPE))
        assertTrue(DiarySettings.isPluginEnabled(8, DiaryPlugin.SONG))
        assertFalse(DiarySettings.isPluginEnabled(8, DiaryPlugin.HANZI))
        assertFalse(DiarySettings.isPluginEnabled(7, DiaryPlugin.SONG))
    }

    @Test
    fun contourDocumentRoundTripsJsonAndStyle() {
        val doc = ContourDocument(
            style = ContourRenderStyle.BLOCK,
            strokes = listOf(
                ContourStroke(listOf(0.2f to 0.2f, 0.8f to 0.2f, 0.8f to 0.8f, 0.2f to 0.8f, 0.2f to 0.2f), null),
                ContourStroke(listOf(0.4f to 0.4f, 0.6f to 0.4f, 0.6f to 0.6f, 0.4f to 0.6f, 0.4f to 0.4f), 3),
            ),
            yawRad = -1.75f,
            pitchRad = 1.05f,
        )
        val decoded = ContourDocument.fromJson(doc.toJson())
        assertEquals(ContourRenderStyle.BLOCK, decoded.style)
        assertEquals(2, decoded.strokes.size)
        assertNull(decoded.strokes[0].explicitLevel)
        assertEquals(3, decoded.strokes[1].explicitLevel)
        assertEquals(5, decoded.strokes[0].points.size)
        assertEquals(-1.75f, decoded.yawRad, 0.001f)
        assertEquals(1.05f, decoded.pitchRad, 0.001f)

        // Legacy JSON without yaw/pitch falls back to defaults, and pitch never drops below surface.
        val legacy = ContourDocument.fromJson("""{"version":1,"style":"smooth","strokes":[],"pitch":-0.8}""")
        assertEquals(ContourDocument.DEFAULT_YAW_RAD, legacy.yawRad, 0.001f)
        assertEquals(ContourDocument.MIN_PITCH_RAD, legacy.pitchRad, 0.001f)
        assertEquals(ContourDocument.MIN_PITCH_RAD, ContourDocument.clampPitch(-1.5f), 0.001f)
        assertEquals(ContourDocument.MAX_PITCH_RAD, ContourDocument.clampPitch(3.0f), 0.001f)
    }

    @Test
    fun contourTerrainEngineInfersNestedLevelsAndBuildsRisingHeightmap() {
        val outerHill = ContourStroke(
            listOf(0.15f to 0.20f, 0.55f to 0.20f, 0.55f to 0.80f, 0.15f to 0.80f, 0.15f to 0.20f),
        )
        val innerPeak = ContourStroke(
            listOf(0.25f to 0.35f, 0.45f to 0.35f, 0.45f to 0.65f, 0.25f to 0.65f, 0.25f to 0.35f),
        )
        val sideHill = ContourStroke(
            listOf(0.68f to 0.30f, 0.88f to 0.30f, 0.88f to 0.70f, 0.68f to 0.70f, 0.68f to 0.30f),
        )

        val levels = ContourTerrainEngine.resolveLevels(listOf(outerHill, innerPeak, sideHill))
        assertEquals(listOf(1, 2, 1), levels)

        val hm = ContourTerrainEngine.buildHeightmap(listOf(outerHill, innerPeak, sideHill), cols = 40, rows = 30)
        assertEquals(2, hm.maxLevel)
        // Outer border is anchored to base plane 0.
        assertEquals(0f, hm.heightAt(0, 0), 0.001f)
        // Center of innerPeak (nx=0.35, ny=0.50 -> gx=14, gy=15) rises above level 2 due to summit dome.
        assertTrue("Expected summit > 2.0, got ${hm.heightAt(14, 15)}", hm.heightAt(14, 15) > 2.0f)
        // Center of sideHill (nx=0.78, ny=0.50 -> gx=31, gy=15) rises above level 1.
        assertTrue("Expected side hill > 1.0, got ${hm.heightAt(31, 15)}", hm.heightAt(31, 15) > 1.0f)

        val voxels = ContourTerrainEngine.quantizeForBlocks(hm, blockCols = 16, blockRows = 12)
        assertEquals(0, voxels.heightAt(0, 0))
        assertTrue("Expected positive voxel peak", voxels.maxBlocks >= 2)
    }

    @Test
    fun contourItemRoundTripsItemsJsonAndIsKeptByMediaPruning() {
        val dir = Files.createTempDirectory("diary-contour-prune").toFile()
        try {
            val activeFile = File(dir, "hill.contour.json").apply { writeText("""{"version":1,"style":"smooth","strokes":[]}""") }
            val oldRevision = File(dir, "old.contour.json").apply { writeText("""{"version":1,"style":"block","strokes":[]}""") }
            val item = PaperItem(
                id = "c1",
                kind = PaperItemKind.CONTOUR,
                ref = "hill.contour.json",
                label = "smooth",
                durationMs = 3L,
                x = 20f,
                y = 40f,
                width = 240f,
                height = 180f,
            )
            val decoded = PaperItemsStore.decodeItemsJson(PaperItemsStore.encodeItemsJson(listOf(item)))
            assertEquals(listOf(item), decoded)

            MediaPrune.prune(DayState.of(java.time.LocalDate.of(2026, 11, 28)), dir, { listOf(item) })
            assertTrue(activeFile.exists())
            assertFalse(oldRevision.exists())
        } finally {
            DayState.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun contourTerrainEngineHandlesDegenerateAndZeroLevelStrokesSafely() {
        val empty = ContourStroke(emptyList())
        val singlePoint = ContourStroke(listOf(0.5f to 0.5f))
        val zeroLoop = ContourStroke(
            listOf(0.2f to 0.2f, 0.8f to 0.2f, 0.8f to 0.8f, 0.2f to 0.8f, 0.2f to 0.2f),
            explicitLevel = 0,
        )

        val hm = ContourTerrainEngine.buildHeightmap(listOf(empty, singlePoint, zeroLoop), cols = 16, rows = 12)
        assertEquals(0f, hm.maxHeight, 0.001f)

        val voxels = ContourTerrainEngine.quantizeForBlocks(hm, blockCols = 8, blockRows = 6)
        assertEquals(0, voxels.maxBlocks)
    }

    @Test
    fun contour3DRendererPainterOrderSortsFarthestToClosestFromEye() {
        assertEquals(listOf(0, 1, 2, 3), Contour3DRenderer.painterOrder(4, 2.0f).toList())
        assertEquals(listOf(3, 2, 1, 0), Contour3DRenderer.painterOrder(4, -1.0f).toList())
        // Overhead near center: cells on both sides converge toward 0.5f.
        val overhead = Contour3DRenderer.painterOrder(4, 0.5f).toList()
        assertEquals(listOf(0, 1, 3, 2), overhead)
    }

    @Test
    fun contourTerrainEngineHandlesOpenShortArcsConcaveWrapsAndMixedLevels() {
        // Short straight open stroke with gap == perimeter (< 0.16) must stay open, not closed.
        val shortLine = ContourStroke(
            listOf(0.20f to 0.20f, 0.24f to 0.20f, 0.28f to 0.20f, 0.32f to 0.20f),
        )
        assertFalse(ContourTerrainEngine.isClosedLoop(shortLine.points))

        // Concave C-shaped open arc wrapping around an inner closed hill:
        // its midpoint is outside the hill, so the hill stays higher than the outer arc.
        val outerArc = ContourStroke(
            listOf(
                0.25f to 0.25f,
                0.75f to 0.25f,
                0.75f to 0.75f,
                0.25f to 0.75f,
            ),
        )
        assertFalse(ContourTerrainEngine.isClosedLoop(outerArc.points))
        val innerHill = ContourStroke(
            listOf(
                0.42f to 0.42f,
                0.58f to 0.42f,
                0.58f to 0.58f,
                0.42f to 0.58f,
                0.42f to 0.42f,
            ),
        )
        assertTrue(ContourTerrainEngine.isClosedLoop(innerHill.points))
        // Explicit level combined with auto strokes.
        val explicitRidge = ContourStroke(
            listOf(0.48f to 0.48f, 0.52f to 0.52f),
            explicitLevel = 4,
        )

        val levels = ContourTerrainEngine.resolveLevels(listOf(outerArc, innerHill, explicitRidge))
        assertEquals(listOf(1, 1, 4), levels)

        // An open stroke wholly enclosed inside a closed loop rises by nesting depth.
        val enclosedArc = ContourStroke(
            listOf(0.46f to 0.48f, 0.50f to 0.50f, 0.54f to 0.52f),
        )
        assertEquals(listOf(1, 2), ContourTerrainEngine.resolveLevels(listOf(innerHill, enclosedArc)))
    }

    @Test
    fun contour3DRendererSampleCoordsCoversEndpointsAndSteps() {
        assertArrayEquals(intArrayOf(0, 1), Contour3DRenderer.sampleCoords(size = 2, step = 1))
        assertArrayEquals(intArrayOf(0, 1), Contour3DRenderer.sampleCoords(size = 2, step = 2))
        assertArrayEquals(intArrayOf(0, 1, 2, 3), Contour3DRenderer.sampleCoords(size = 4, step = 1))
        assertArrayEquals(intArrayOf(0, 2, 3), Contour3DRenderer.sampleCoords(size = 4, step = 2))
        assertArrayEquals(intArrayOf(0, 2, 4), Contour3DRenderer.sampleCoords(size = 5, step = 2))
    }

    @Test
    fun backgroundItemSaveLogicChecksStalenessAndMergesItems() {
        assertTrue(BackgroundItemSaveLogic.isSaveStillValid(startClearGen = 2, currentClearGen = 2))
        assertFalse(BackgroundItemSaveLogic.isSaveStillValid(startClearGen = 2, currentClearGen = 3))
        assertTrue(BackgroundItemSaveLogic.isSaveStillValid(startClearGen = 1, currentClearGen = 1, expectedToken = 7L, activeToken = 7L))
        assertFalse(BackgroundItemSaveLogic.isSaveStillValid(startClearGen = 1, currentClearGen = 1, expectedToken = 7L, activeToken = 8L))
        assertFalse(BackgroundItemSaveLogic.isSaveStillValid(startClearGen = 1, currentClearGen = 1, expectedToken = 7L, activeToken = null))

        val original = PaperItem(
            id = "contour-1",
            kind = PaperItemKind.CONTOUR,
            ref = "old.contour.json",
            label = "smooth",
            durationMs = 2L,
            x = 24f,
            y = 48f,
            width = 200f,
            height = 150f,
            score = 0,
            rotation = 15f,
        )
        val edited = original.copy(
            ref = "new.contour.json",
            label = "block",
            durationMs = 5L,
            x = 999f,
            rotation = 0f,
        )
        val mergedUpdate = BackgroundItemSaveLogic.mergeItemIntoList(listOf(original), "contour-1", edited)
        assertNotNull(mergedUpdate)
        assertEquals(1, mergedUpdate!!.size)
        assertEquals("new.contour.json", mergedUpdate.single().ref)
        assertEquals("block", mergedUpdate.single().label)
        assertEquals(5L, mergedUpdate.single().durationMs)
        assertEquals(24f, mergedUpdate.single().x)
        assertEquals(15f, mergedUpdate.single().rotation)
        assertNull(BackgroundItemSaveLogic.mergeItemIntoList(listOf(original), "deleted-id", edited))

        val extra = original.copy(id = "photo-2", kind = PaperItemKind.PHOTO, ref = "p.webp")
        val mergedAdd = BackgroundItemSaveLogic.mergeItemIntoList(listOf(original), null, extra)
        assertEquals(listOf(original, extra), mergedAdd)
    }

    @Test
    fun sharedPendingImportsProtectInflightFilesAcrossStoreInstances() {
        val dir = Files.createTempDirectory("diary-shared-pending").toFile()
        val date = java.time.LocalDate.of(2026, 11, 28)
        DayState.resetForTests()
        try {
            val inflight = File(dir, "inflight.contour.json").apply { writeText("{}") }
            val inflightTmp = File(dir, "inflight.contour.json.new").apply { writeText("{}") }
            val obsolete = File(dir, "obsolete.webp").apply { writeText("old") }
            val state = DayState.of(date)

            state.protect(inflight.name)
            MediaPrune.prune(state, dir, { emptyList() }, emptySet())

            assertTrue(inflight.exists())
            assertTrue(inflightTmp.exists())
            assertFalse(obsolete.exists())
            assertTrue(dir.exists())

            // Empty directory must not be deleted while an import for that date is still protected.
            inflight.delete()
            inflightTmp.delete()
            MediaPrune.prune(state, dir, { emptyList() }, emptySet())
            assertTrue(dir.exists())

            state.release(inflight.name)
            assertTrue(state.protectedSnapshot().isEmpty())
            MediaPrune.prune(state, dir, { emptyList() }, emptySet())
            assertFalse(dir.exists())
        } finally {
            DayState.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun lassoGeometryDetectsDuplicateStrokeSamples() {
        assertTrue(LassoGeometry.isDuplicateStrokeSample(1451.99f, 921.366f, 44L, 1451.99f, 921.366f, 44L))
        assertFalse(LassoGeometry.isDuplicateStrokeSample(1451.99f, 921.366f, 44L, 1452.00f, 921.366f, 44L))
        assertFalse(LassoGeometry.isDuplicateStrokeSample(1451.99f, 921.366f, 44L, 1451.99f, 921.367f, 44L))
        assertFalse(LassoGeometry.isDuplicateStrokeSample(1451.99f, 921.366f, 44L, 1451.99f, 921.366f, 45L))
    }

    @Test
    fun lassoGeometryPlacesCopyIconOnTopLeftAwayFromDelete() {
        val density = 2f
        // Wide box: on the corner, or beside the contour gear.
        assertEquals(100f, LassoGeometry.copyIconCenterX(100f, 500f, besideEdit = false, density = density), 0.01f)
        assertEquals(160f, LassoGeometry.copyIconCenterX(100f, 500f, besideEdit = true, density = density), 0.01f)
        // Narrow box: pushed left so it keeps 30dp from the delete icon.
        val narrowRight = 140f
        val copyCx = LassoGeometry.copyIconCenterX(100f, narrowRight, besideEdit = false, density = density)
        assertEquals(LassoGeometry.deleteIconCenterX(narrowRight, density) - 30f * density, copyCx, 0.01f)
        // Narrow contour: no room between gear and delete, so copy goes left of the gear.
        assertEquals(100f - 30f * density, LassoGeometry.copyIconCenterX(100f, 204f, besideEdit = true, density = density), 0.01f)
    }

    @Test
    fun lassoGeometryLayoutsAndHitTestsDeleteConfirmPill() {
        val density = 2f
        val boxRight = 500f
        val boxTop = 200f
        val pill = LassoGeometry.deleteConfirmPillBounds(boxRight, boxTop, density, minLeft = 4f * density)

        assertEquals(boxRight - 18f * density, pill.right, 0.01f)
        assertTrue(pill.left > 0f)
        assertEquals(pill.splitX - pill.left, pill.right - pill.splitX, 0.01f)

        assertEquals(
            LassoGeometry.DeleteConfirmHit.OK,
            LassoGeometry.hitTestDeleteConfirmPill((pill.left + pill.splitX) / 2f, boxTop, pill, slopPx = 8f),
        )
        assertEquals(
            LassoGeometry.DeleteConfirmHit.NOT_OK,
            LassoGeometry.hitTestDeleteConfirmPill((pill.splitX + pill.right) / 2f, boxTop, pill, slopPx = 8f),
        )
        assertNull(
            LassoGeometry.hitTestDeleteConfirmPill(boxRight, boxTop, pill, slopPx = 8f),
        )

        // When close to left sheet edge, flip right of [x] rather than clipping off-screen.
        val flipped = LassoGeometry.deleteConfirmPillBounds(boxRight = 60f, boxTop = 200f, density = density, minLeft = 4f * density)
        assertEquals(60f + 18f * density, flipped.left, 0.01f)

        // When a contour with an edit gear on the left is shrunk narrow, lift the pill above corner handles.
        val boxLeft = 200f
        val lifted = LassoGeometry.deleteConfirmPillBounds(
            boxRight = 260f,
            boxTop = 200f,
            density = density,
            minLeft = 4f * density,
            minInlineLeft = boxLeft + 20f * density,
        )
        assertTrue(lifted.bottom < boxTop - 12f * density)
        assertEquals(
            LassoGeometry.DeleteConfirmHit.OK,
            LassoGeometry.hitTestDeleteConfirmPill((lifted.left + lifted.splitX) / 2f, (lifted.top + lifted.bottom) / 2f, lifted, slopPx = 8f),
        )

        // When a narrow contour is also near the top edge, drop the pill below the top handles instead.
        val dropped = LassoGeometry.deleteConfirmPillBounds(
            boxRight = 260f,
            boxTop = 10f,
            density = density,
            minLeft = 4f * density,
            minInlineLeft = boxLeft + 20f * density,
        )
        assertTrue(dropped.top > 10f + 12f * density)

        // When scrolled (offset > 0), minTop tracks the viewport top rather than page y = 0.
        val scrollOffset = 500f
        val boxTopScrolled = scrollOffset + 10f
        val droppedWhenScrolled = LassoGeometry.deleteConfirmPillBounds(
            boxRight = 260f,
            boxTop = boxTopScrolled,
            density = density,
            minLeft = 4f * density,
            minInlineLeft = boxLeft + 20f * density,
            minTop = scrollOffset + 4f * density,
        )
        assertTrue(droppedWhenScrolled.top > boxTopScrolled + 12f * density)

        // Rotated items pass minTop = -Infinity so lifting is not suppressed by scroll offset.
        val liftedRotated = LassoGeometry.deleteConfirmPillBounds(
            boxRight = 260f,
            boxTop = boxTopScrolled,
            density = density,
            minLeft = Float.NEGATIVE_INFINITY,
            minInlineLeft = boxLeft + 20f * density,
            minTop = Float.NEGATIVE_INFINITY,
        )
        assertTrue(liftedRotated.bottom < boxTopScrolled - 12f * density)
    }

    @Test
    fun scrubberScansOnlyCanonicalCommittedEntryNames() {
        val days = DayScrubberPill.scanSavedDayNames(
            arrayOf(
                "2024-02-29.ink",
                "2026-11-28.items",
                "2026-11-28.ink.new",
                "2026-11-28.items.bak",
                "2025-02-29.ink",
                "2024-2-9.ink",
                "notes.txt",
            ),
        )
        assertEquals(setOf("2024-02-29", "2026-11-28"), days)
    }

    @Test
    fun hanziWordSelectorAvoidsPracticedWordsAndPicksRandomly() {
        fun word(char: String) = HanziWord(
            char = char,
            pinyin = char,
            hanViet = char,
            meaning = char,
            strokes = listOf(listOf(10f to 10f, 90f to 90f)),
        )

        fun hanziItem(char: String, score: Int) = PaperItem(
            id = "id-$char-$score",
            kind = PaperItemKind.HANZI,
            ref = char,
            label = char,
            durationMs = 1L,
            x = 0f,
            y = 0f,
            width = 100f,
            height = 100f,
            score = score,
        )

        val catalog = listOf("永", "心", "安", "日", "月", "山", "水", "木").map(::word)

        // Random selection across fresh catalog should not always pick the first element.
        val firstPicks = (0 until 20).map { seed ->
            HanziWordSelector.pickNextWord(
                words = catalog,
                currentDayItems = emptyList(),
                otherDaysHistory = HanziHistory(),
                random = kotlin.random.Random(seed),
            )!!.char
        }.toSet()
        assertTrue("Expected random selection to vary across seeds, got $firstPicks", firstPicks.size > 1)

        // Words practiced on previous days are avoided even when current day is empty.
        val practicedHistory = HanziHistory(
            practicedCounts = mapOf("永" to 1, "心" to 2, "安" to 1, "日" to 1, "月" to 1, "山" to 1),
            seenChars = setOf("永", "心", "安", "日", "月", "山"),
        )
        val remainingPicks = (0 until 20).map { seed ->
            HanziWordSelector.pickNextWord(
                words = catalog,
                currentDayItems = emptyList(),
                otherDaysHistory = practicedHistory,
                random = kotlin.random.Random(seed),
            )!!.char
        }.toSet()
        assertEquals(setOf("水", "木"), remainingPicks)

        // If one of the remaining words is already on today's sheet (even unpracticed), pick the other.
        val onlyLeft = HanziWordSelector.pickNextWord(
            words = catalog,
            currentDayItems = listOf(hanziItem("水", score = 0)),
            otherDaysHistory = practicedHistory,
            random = kotlin.random.Random(42),
        )
        assertEquals("木", onlyLeft!!.char)

        // When all words have been seen, prefer unpracticed words (score == 0 elsewhere) over practiced ones.
        val seenWithUnpracticed = HanziHistory(
            practicedCounts = mapOf("永" to 1, "心" to 1, "安" to 1, "日" to 1, "月" to 1, "山" to 1, "水" to 1),
            seenChars = setOf("永", "心", "安", "日", "月", "山", "水", "木"),
        )
        assertEquals(
            "木",
            HanziWordSelector.pickNextWord(
                words = catalog,
                currentDayItems = emptyList(),
                otherDaysHistory = seenWithUnpracticed,
                random = kotlin.random.Random(7),
            )!!.char,
        )

        // Once all words have been practiced, prefer the least-practiced words not on today's sheet.
        val allPracticed = HanziHistory(
            practicedCounts = mapOf("永" to 2, "心" to 2, "安" to 2, "日" to 2, "月" to 2, "山" to 2, "水" to 1, "木" to 1),
            seenChars = setOf("永", "心", "安", "日", "月", "山", "水", "木"),
        )
        val leastPracticedPicks = (0 until 20).map { seed ->
            HanziWordSelector.pickNextWord(
                words = catalog,
                currentDayItems = emptyList(),
                otherDaysHistory = allPracticed,
                random = kotlin.random.Random(seed),
            )!!.char
        }.toSet()
        assertEquals(setOf("水", "木"), leastPracticedPicks)

        assertNull(HanziWordSelector.pickNextWord(emptyList(), emptyList(), HanziHistory()))
    }

    @Test
    fun hanziHistoryScanReadsOnlyCanonicalOtherDayItemsFiles() {
        val dir = Files.createTempDirectory("diary-hanzi-history-test").toFile()
        val today = java.time.LocalDate.of(2026, 11, 28)
        DayState.resetForTests()
        try {
            fun hanziJson(char: String, score: Int) = PaperItemsStore.encodeItemsJson(
                listOf(
                    PaperItem(
                        id = "h-$char",
                        kind = PaperItemKind.HANZI,
                        ref = char,
                        label = char,
                        durationMs = 1L,
                        x = 0f,
                        y = 0f,
                        width = 100f,
                        height = 100f,
                        score = score,
                    ),
                ),
            )
            // Practiced on prior day.
            File(dir, "2026-11-26.items").writeText(hanziJson("永", 92))
            // Added but unpracticed on prior day.
            File(dir, "2026-11-27.items").writeText(hanziJson("心", 0))
            // Current day should be excluded from other-days scan.
            File(dir, "2026-11-28.items").writeText(hanziJson("安", 85))
            // Non-canonical / backup / corrupt files must be ignored safely.
            File(dir, "2026-11-25.items.bak").writeText(hanziJson("日", 95))
            File(dir, "2025-02-29.items").writeText(hanziJson("月", 95))
            File(dir, "2026-11-24.items").writeText("not valid json")

            val history = HanziWordSelector.scanOtherDaysHistory(
                entriesDir = dir,
                excludeDate = today,
                readJson = { it.readText(Charsets.UTF_8) },
            )
            assertEquals(mapOf("永" to 1), history.practicedCounts)
            assertEquals(setOf("永", "心"), history.seenChars)
        } finally {
            DayState.resetForTests()
            dir.deleteRecursively()
        }
    }

    @Test
    fun kineticScrollerProducesSubPixelMonotonicDeceleratingCurveAndStopsAtBounds() {
        val spec = KineticScroller.createFling(
            startOffset = 100f,
            velocityPxPerSec = 2400f,
            minOffset = 0f,
            maxOffset = 2000f,
            pixelsPerInch = 320f,
            startTimeNanos = 1_000_000_000L,
        )!!
        assertTrue(spec.durationNanos > 200_000_000L)
        assertTrue(spec.totalDistance > 100f)

        var prev = spec.startOffset
        var hasSubPixelStep = false
        val steps = 20
        for (i in 1 until steps) {
            val t = spec.startTimeNanos + spec.durationNanos * i / steps
            val (off, done) = spec.offsetAt(t)
            assertFalse("Should not finish mid-curve at step $i", done)
            assertTrue("Offset must increase monotonically ($prev -> $off)", off > prev)
            if (off != off.toInt().toFloat()) {
                hasSubPixelStep = true
            }
            prev = off
        }
        assertTrue("Expected sub-pixel float offsets", hasSubPixelStep)

        val (endOff, endDone) = spec.offsetAt(spec.startTimeNanos + spec.durationNanos)
        assertTrue(endDone)
        assertEquals(spec.startOffset + spec.totalDistance, endOff, 0.01f)

        // Clamps cleanly and marks finished when hitting bottom boundary.
        val edgeSpec = KineticScroller.createFling(
            startOffset = 950f,
            velocityPxPerSec = 4000f,
            minOffset = 0f,
            maxOffset = 1000f,
            pixelsPerInch = 320f,
            startTimeNanos = 0L,
        )!!
        val (clamped, hitEdge) = edgeSpec.offsetAt(edgeSpec.durationNanos / 2L)
        assertEquals(1000f, clamped, 0.001f)
        assertTrue(hitEdge)

        // Cannot fling further past an already-reached boundary.
        assertNull(
            KineticScroller.createFling(
                startOffset = 0f,
                velocityPxPerSec = -1000f,
                minOffset = 0f,
                maxOffset = 1000f,
                pixelsPerInch = 320f,
                startTimeNanos = 0L,
            ),
        )

        // Upward fling decreases offset monotonically and clamps cleanly at minOffset.
        val upSpec = KineticScroller.createFling(
            startOffset = 500f,
            velocityPxPerSec = -2400f,
            minOffset = 0f,
            maxOffset = 1000f,
            pixelsPerInch = 320f,
            startTimeNanos = 0L,
        )!!
        val (midUp, midUpDone) = upSpec.offsetAt(upSpec.durationNanos / 20L)
        assertFalse(midUpDone)
        assertTrue("Expected upward offset < 500f, got $midUp", midUp < 500f && midUp > 0f)
        val (clampedUp, hitTop) = upSpec.offsetAt(upSpec.durationNanos)
        assertEquals(0f, clampedUp, 0.001f)
        assertTrue(hitTop)
    }

    @Test
    fun washiCatalogGeometryPrefsAndItemsJsonRoundTrip() {
        val jsonText = java.io.File("../assets/washi/catalog.json").let { file ->
            if (file.exists()) file.readText() else java.io.File("assets/washi/catalog.json").readText()
        }
        val catalog = WashiTapeCatalog.fromJson(jsonText)
        assertEquals(4, catalog.tapes.size)
        assertEquals(listOf("ocean_wave", "the_wind", "fall_leaves", "lazy_cats"), catalog.tapes.map { it.id })
        assertTrue(catalog.find("ocean_wave")!!.hasTransparency)
        assertTrue(catalog.find("the_wind")!!.hasTransparency)
        assertFalse(catalog.find("fall_leaves")!!.hasTransparency)
        assertTrue(catalog.find("lazy_cats")!!.hasTransparency)

        // Snap angle near horizontal/vertical while leaving diagonals free.
        assertEquals(0f, WashiTapeGeometry.snapAngleDegrees(2.5f), 0.001f)
        assertEquals(90f, WashiTapeGeometry.snapAngleDegrees(91.8f), 0.001f)
        assertEquals(180f, WashiTapeGeometry.snapAngleDegrees(-178.5f), 0.001f)
        assertEquals(33f, WashiTapeGeometry.snapAngleDegrees(33f), 0.001f)

        // Drag placement keeps left edge aligned near startX when snapped horizontal.
        val snapped = WashiTapeGeometry.placementFromDrag(
            startX = 100f,
            startY = 200f,
            endX = 300f,
            endY = 204f,
            thicknessPx = 40f,
            minLengthPx = 28f,
        )
        assertEquals(0f, snapped.rotationDeg, 0.001f)
        assertEquals(100f, snapped.x, 0.2f)
        assertEquals(180f, snapped.y, 0.2f)
        assertTrue(snapped.width >= 200f)
        assertEquals(40f, snapped.height, 0.001f)

        val longPull = WashiTapeGeometry.placementFromDrag(
            startX = 10f,
            startY = 10f,
            endX = 410f,
            endY = 10f,
            thicknessPx = 32f,
            minLengthPx = 0f,
        )
        val shortPull = WashiTapeGeometry.placementFromDrag(
            startX = 10f,
            startY = 10f,
            endX = 90f,
            endY = 10f,
            thicknessPx = 32f,
            minLengthPx = 0f,
        )
        assertEquals(400f, longPull.width, 0.2f)
        assertEquals(80f, shortPull.width, 0.2f)
        assertTrue(longPull.width > shortPull.width)

        // Right-to-left and up-left pulls stay upright instead of flipping 180 deg.
        val rtlPull = WashiTapeGeometry.placementFromDrag(
            startX = 300f,
            startY = 120f,
            endX = 100f,
            endY = 120f,
            thicknessPx = 32f,
            minLengthPx = 0f,
        )
        assertEquals(0f, rtlPull.rotationDeg, 0.001f)
        assertEquals(100f, rtlPull.x, 0.2f)
        assertEquals(200f, rtlPull.width, 0.2f)

        val diagRtlPull = WashiTapeGeometry.placementFromDrag(
            startX = 300f,
            startY = 200f,
            endX = 200f,
            endY = 100f,
            thicknessPx = 32f,
            minLengthPx = 0f,
        )
        assertEquals(45f, diagRtlPull.rotationDeg, 0.001f)

        val nearEdge = WashiTapeGeometry.placementFromDrag(
            startX = 380f,
            startY = 100f,
            endX = 480f,
            endY = 100f,
            thicknessPx = 32f,
            minLengthPx = 0f,
        )
        val clamped = WashiTapeGeometry.clampToSheet(nearEdge, sheetWidth = 420f, sheetHeight = 800f)
        assertTrue(clamped.x + clamped.width <= 420f + 0.01f)
        assertTrue(clamped.x >= 0f)

        // Deterministic torn deckle offsets stay within [0f, amp].
        val offA = WashiTapeGeometry.tornEdgeOffsets(seed = 42L, sampleCount = 10, amplitudePx = 8f)
        val offB = WashiTapeGeometry.tornEdgeOffsets(seed = 42L, sampleCount = 10, amplitudePx = 8f)
        assertArrayEquals(offA, offB, 0.0f)
        assertTrue(offA.all { it in 0f..8f })

        // WashiTapePrefs clamps width and round-trips edge/roll choice.
        val map = mutableMapOf<String, Any>()
        val store = object : KeyValueStore {
            override fun getString(key: String) = map[key] as? String
            override fun putString(key: String, value: String) { map[key] = value }
            override fun getFloat(key: String) = map[key] as? Float
            override fun putFloat(key: String, value: Float) { map[key] = value }
            override fun getInt(key: String) = map[key] as? Int
            override fun putInt(key: String, value: Int) { map[key] = value }
        }
        val prefs = WashiTapePrefs(store)
        prefs.selectedTapeId = "lazy_cats"
        prefs.widthDp = 120f
        prefs.edgeStyle = WashiEdgeStyle.CLEAN
        assertEquals("lazy_cats", prefs.selectedTapeId)
        assertEquals(WashiTapePrefs.MAX_WIDTH_DP, prefs.widthDp, 0.001f)
        assertEquals(WashiEdgeStyle.CLEAN, prefs.edgeStyle)

        // PaperItemsStore JSON round-trip preserves WASHI_TAPE and edge style in durationMs.
        val item = PaperItem(
            id = "washi-1",
            kind = PaperItemKind.WASHI_TAPE,
            ref = "fall_leaves",
            label = "Fall's Leaves",
            durationMs = WashiEdgeStyle.CLEAN.wireCode,
            x = 40f,
            y = 120f,
            width = 320f,
            height = 48f,
            rotation = -12.5f,
        )
        val decoded = PaperItemsStore.decodeItemsJson(PaperItemsStore.encodeItemsJson(listOf(item)))
        assertEquals(1, decoded.size)
        assertEquals(item, decoded.first())
        assertEquals(WashiEdgeStyle.CLEAN, decoded.first().washiEdgeStyle)

        assertEquals("washi-1".hashCode().toLong(), WashiTapeGeometry.edgeSeed("washi-1"))
        val previewSeed = WashiTapeGeometry.edgeSeed("washi-1")
        val committedSeed = WashiTapeGeometry.edgeSeed(item.id)
        assertEquals(previewSeed, committedSeed)
        assertEquals(PaperItemRenderer.WASHI_ALPHA, PaperItemRenderer.fillAlpha(false))
        assertEquals(255, PaperItemRenderer.fillAlpha(true))
    }

    @Test
    fun washiCornerResizeKeepsThickness() {
        val resized = LassoGeometry.resizeRotatedRect(
            x = 40f,
            y = 80f,
            width = 200f,
            height = 36f,
            rotationDeg = 0f,
            dx = 50f,
            dy = 20f,
            minWidth = 44f,
            maxWidth = 400f,
            lockAspect = false,
        )
        assertEquals(250f, resized[2], 0.01f)
        assertEquals(36f, resized[3], 0.01f)
        assertEquals(40f, resized[0], 0.01f)
        assertEquals(80f, resized[1], 0.01f)
    }

    @Test
    fun typedTextItemsFromTheWebRoundTrip() {
        // Shape written by sync-worker/web/app.js.
        val json = """[{"id":"t1","kind":"text","ref":"","label":"Hello\nworld","durationMs":0,"x":64,"y":70,"width":800,"height":128,"rotation":0,"score":0}]"""
        val item = PaperItemsStore.decodeItemsJson(json).single()
        assertEquals(PaperItemKind.TEXT, item.kind)
        assertEquals("Hello\nworld", item.label)
        assertTrue(item.kind.isFixedSize)
        assertEquals(item, PaperItemsStore.decodeItemsJson(PaperItemsStore.encodeItemsJson(listOf(item))).single())
    }

    @Test
    fun browserTextMergesIntoLocalEditsInsteadOfReplacingThem() {
        fun item(id: String, kind: PaperItemKind, label: String = "", x: Float = 0f, ref: String = "") =
            PaperItem(id = id, kind = kind, ref = ref, label = label, durationMs = 0, x = x, y = 0f, width = 100f, height = 32f)
        val local = listOf(
            item("photo", PaperItemKind.PHOTO, x = 50f),       // added here since the last push
            item("t-moved", PaperItemKind.TEXT, "old words", x = 300f),
            item("t-gone", PaperItemKind.TEXT, "deleted in the browser"),
        )
        val remote = listOf(
            item("t-moved", PaperItemKind.TEXT, "new words", x = 10f, ref = "lora|24|ff984631"),
            item("t-new", PaperItemKind.TEXT, "typed in the browser"),
        )
        val merged = WebTextMerge.merge(local, remote)
        assertEquals(listOf("photo", "t-moved", "t-new"), merged.map { it.id })
        val moved = merged[1]
        assertEquals("new words", moved.label)
        assertEquals("lora|24|ff984631", moved.ref)
        assertEquals(300f, moved.x, 0f)

        fun meta(base: Long?) = LocalDayMeta(updatedAt = 5, dirty = true, deleted = false, baseUpdatedAt = base, baseAppUpdatedAt = base)
        fun remoteDay(app: Long?, deleted: Boolean = false) =
            RemoteDay("2026-12-14", 20, 1, deleted, null, null, "[]", null, appUpdatedAt = app)
        assertTrue(WebTextMerge.applies(meta(10), remoteDay(10)))
        assertTrue(WebTextMerge.applies(meta(null), remoteDay(null))) // only a browser wrote the day
        assertFalse(WebTextMerge.applies(meta(10), remoteDay(12)))     // another device wrote it
        assertFalse(WebTextMerge.applies(meta(10), remoteDay(10, deleted = true)))
        // A Worker without the web companion sends no appUpdatedAt: every day reads as an app write.
        assertFalse(WebTextMerge.applies(meta(null), RemoteDay("2026-12-14", 20, 1, false, null, null, "[]", null)))
        // Based on an earlier browser write (version 15 over app write 10): a newer browser write still merges.
        assertTrue(WebTextMerge.applies(meta(15).copy(baseAppUpdatedAt = 10), remoteDay(10)))
    }

    @Test
    fun textStyleReadsTheWebFormatAndFallsBack() {
        assertEquals(TextStyle("lora", 32f, 0xff984631.toInt()), TextStyle.parse("lora|32|ff984631"))
        assertEquals(64f, TextStyle.parse("lora|32|ff984631").lineDp, 0f)
        assertEquals(32f, TextStyle.parse("mali|24|").lineDp, 0f)
        assertEquals(TextStyle(), TextStyle.parse(""))
        assertEquals(TextStyle(), TextStyle.parse("comic_sans|500|zz"))
    }

    @Test
    fun mouseLassoClosesOnFirstCornerOrDoubleClick() {
        val corners = listOf(0f to 0f, 100f to 0f, 100f to 100f)
        assertTrue(LassoGeometry.closesMousePolygon(corners, 4f, 3f, 10f, sinceLastClickMs = 5_000))
        assertTrue(LassoGeometry.closesMousePolygon(corners, 101f, 99f, 10f, sinceLastClickMs = 200))
        assertFalse(LassoGeometry.closesMousePolygon(corners, 101f, 99f, 10f, sinceLastClickMs = 900))
        assertFalse(LassoGeometry.closesMousePolygon(corners, 50f, 80f, 10f, sinceLastClickMs = 200))
        assertFalse(LassoGeometry.closesMousePolygon(corners.take(2), 1f, 1f, 10f, sinceLastClickMs = 200))
    }

    @Test
    fun webPairingReadsOnlyDiarySignInCodes() {
        val code = "0123456789abcdef0123456789abcdef"
        assertEquals(code, WebPairing.codeFrom(" diary-pair:$code\n"))
        assertEquals("012345", WebPairing.checkCode("0123456789abcdef0123456789abcdef").lowercase())
        assertEquals("ABCDEF", WebPairing.checkCode("abcdef0123456789abcdef0123456789"))
        assertNull(WebPairing.codeFrom(null))
        assertNull(WebPairing.codeFrom("https://example.com/"))
        assertNull(WebPairing.codeFrom("diary-pair:${code.uppercase()}"))
        assertNull(WebPairing.codeFrom("diary-pair:${code}0"))
    }

    @Test
    fun syncUrlAndFilenameValidationRejectsUnsafeInputs() {
        assertEquals(
            "https://and-diary-sync.example.workers.dev",
            SyncUrlValidator.normalizeAndValidate("  https://and-diary-sync.example.workers.dev/  "),
        )
        assertNull(SyncUrlValidator.normalizeAndValidate("http://localhost:8787/"))
        assertNull(SyncUrlValidator.normalizeAndValidate("http://example.com"))
        assertNull(SyncUrlValidator.normalizeAndValidate("not-a-url"))

        assertTrue(SyncUrlValidator.isSafeFilename("abc-123.webp"))
        assertFalse(SyncUrlValidator.isSafeFilename("../secret.txt"))
        assertFalse(SyncUrlValidator.isSafeFilename("sub/file.webp"))
        assertFalse(SyncUrlValidator.isSafeFilename("."))
    }

    @Test
    fun cloudflareSyncEnginePushesPullsDeletesAndDefersOpenDate() {
        val dirA = Files.createTempDirectory("diary-sync-a").toFile()
        val dirB = Files.createTempDirectory("diary-sync-b").toFile()
        try {
            var serverSeq = 100L
            val serverDays = LinkedHashMap<String, RemoteDay>()
            val serverInk = LinkedHashMap<String, ByteArray>()
            val serverPins = LinkedHashMap<String, RemotePin>()
            val serverMedia = LinkedHashMap<String, Pair<RemoteMedia, ByteArray>>()
            var serverSettings: RemoteSettings? = null
            var failMediaDownload = false

            val transport = object : SyncTransport {
                override fun health(credentials: SyncCredentials) = Unit

                override fun fetchChanges(credentials: SyncCredentials, sinceCursor: Long): RemoteChanges {
                    val days = serverDays.values.filter { it.syncedAt > sinceCursor }.sortedBy { it.syncedAt }
                    val pins = serverPins.values.filter { it.syncedAt > sinceCursor }.sortedBy { it.syncedAt }
                    val settings = serverSettings?.takeIf { it.syncedAt > sinceCursor }
                    return RemoteChanges(maxOf(sinceCursor, serverSeq), days, pins, settings)
                }

                override fun uploadDayInk(
                    credentials: SyncCredentials,
                    date: String,
                    sha256: String,
                    file: File,
                ): String {
                    val key = "ink/$date/$sha256.ink"
                    serverInk[key] = file.readBytes()
                    return key
                }

                override fun downloadDayInk(
                    credentials: SyncCredentials,
                    date: String,
                    destination: File,
                ): Boolean {
                    val day = serverDays[date] ?: return false
                    val key = day.inkR2Key ?: return false
                    val bytes = serverInk[key] ?: return false
                    SyncMetaStore.writeBytesAtomically(destination, bytes)
                    return true
                }

                override fun putDay(
                    credentials: SyncCredentials,
                    date: String,
                    updatedAt: Long,
                    deleted: Boolean,
                    inkR2Key: String?,
                    inkSha256: String?,
                    inkBytes: Long,
                    itemsJson: String?,
                    itemsSha256: String?,
                    baseUpdatedAt: Long?,
                ): PutResult<RemoteDay> {
                    val existing = serverDays[date]
                    if (existing != null && existing.updatedAt != baseUpdatedAt) {
                        return PutResult.Conflict(existing)
                    }
                    val row = RemoteDay(
                        date = date,
                        updatedAt = updatedAt,
                        syncedAt = ++serverSeq,
                        deleted = deleted,
                        inkR2Key = if (deleted) null else inkR2Key,
                        inkSha256 = if (deleted) null else inkSha256,
                        itemsJson = if (deleted) null else itemsJson,
                        itemsSha256 = if (deleted) null else itemsSha256,
                        appUpdatedAt = updatedAt, // as the Worker records an app's write
                    )
                    serverDays[date] = row
                    if (deleted) serverMedia.keys.removeAll { it.startsWith("media/$date/") }
                    return PutResult.Applied(row)
                }

                override fun uploadMedia(
                    credentials: SyncCredentials,
                    date: String,
                    filename: String,
                    updatedAt: Long,
                    sha256: String,
                    contentType: String,
                    file: File,
                ): PutResult<RemoteMedia> {
                    val key = "media/$date/$filename"
                    val bytes = file.readBytes()
                    val row = RemoteMedia(
                        date = date,
                        filename = filename,
                        sha256 = sha256,
                        updatedAt = updatedAt,
                        syncedAt = ++serverSeq,
                        deleted = false,
                    )
                    serverMedia[key] = row to bytes
                    return PutResult.Applied(row)
                }

                override fun deleteMedia(credentials: SyncCredentials, date: String, filename: String, updatedAt: Long) {
                    serverMedia.remove("media/$date/$filename")
                }

                override fun downloadMedia(
                    credentials: SyncCredentials,
                    date: String,
                    filename: String,
                    destination: File,
                ): Boolean {
                    if (failMediaDownload) throw java.io.IOException("offline")
                    val pair = serverMedia["media/$date/$filename"] ?: return false
                    SyncMetaStore.writeBytesAtomically(destination, pair.second)
                    return true
                }

                override fun putPin(
                    credentials: SyncCredentials,
                    date: String,
                    updatedAt: Long,
                    deleted: Boolean,
                    pinCode: Int?,
                ): PutResult<RemotePin> {
                    val existing = serverPins[date]
                    if (existing != null && existing.updatedAt > updatedAt) {
                        return PutResult.Conflict(existing)
                    }
                    val row = RemotePin(date, if (deleted) null else pinCode, updatedAt, ++serverSeq, deleted)
                    serverPins[date] = row
                    return PutResult.Applied(row)
                }

                override fun putSettings(
                    credentials: SyncCredentials,
                    updatedAt: Long,
                    payload: String,
                ): PutResult<RemoteSettings> {
                    val existing = serverSettings
                    if (existing != null && existing.updatedAt > updatedAt) {
                        return PutResult.Conflict(existing)
                    }
                    val row = RemoteSettings(payload, updatedAt, ++serverSeq)
                    serverSettings = row
                    return PutResult.Applied(row)
                }
            }

            val creds = SyncCredentials("https://sync.example.workers.dev", "secret")
            var clockA = 5_000L
            var clockB = 6_000L
            val engineA = CloudflareSyncEngine(dirA, transport) { ++clockA }
            val engineB = CloudflareSyncEngine(dirB, transport) { ++clockB }

            // Populate Device A before sync is enabled (testing initial file reconciliation).
            val date = java.time.LocalDate.of(2026, 11, 30)
            val inkPayload = byteArrayOf(0x41, 0x44, 0x49, 0x31, 0, 0, 0, 0)
            File(dirA, "entries").mkdirs()
            File(dirA, "entries/2026-11-30.ink").writeBytes(inkPayload)
            val photoBytes = byteArrayOf(9, 8, 7, 6)
            File(dirA, "media/2026-11-30").mkdirs()
            File(dirA, "media/2026-11-30/photo-1.webp").writeBytes(photoBytes)
            val itemJson = PaperItemsStore.encodeItemsJson(
                listOf(
                    PaperItem(
                        id = "p1",
                        kind = PaperItemKind.PHOTO,
                        ref = "photo-1.webp",
                        label = "Photo",
                        durationMs = 0L,
                        x = 10f,
                        y = 20f,
                        width = 120f,
                        height = 90f,
                    ),
                ),
            )
            File(dirA, "entries/2026-11-30.items").writeText(itemJson)
            File(dirA, "pins").mkdirs()
            File(dirA, "pins/2026-11-30.pin").writeBytes(byteArrayOf(6))
            File(dirA, "settings.txt").writeText("theme=dark\ntoolbar=icon_only\n")

            val pushOutcome = engineA.sync(creds)
            assertEquals(1, pushOutcome.pushedDays)
            assertEquals(1, pushOutcome.pushedPins)
            assertTrue(pushOutcome.pushedSettings)

            // Device B has 2026-11-30 open on screen: day update must be deferred, while pin & settings apply.
            val deferredPull = engineB.sync(creds, isActiveOpenDate = { it == date })
            assertEquals(0, deferredPull.pulledDays)
            assertEquals(1, deferredPull.pulledPins)
            assertTrue(deferredPull.pulledSettings)
            assertFalse(File(dirB, "entries/2026-11-30.ink").exists())
            assertArrayEquals(byteArrayOf(6), File(dirB, "pins/2026-11-30.pin").readBytes())
            assertEquals("theme=dark\ntoolbar=icon_only\n", File(dirB, "settings.txt").readText())

            // With a guard, a touched open page is not even downloaded for; a settled one is claimed,
            // written and released (the page reloads) while it stays open.
            val calls = mutableListOf<String>()
            val guard = object : OpenDayGuard {
                var mayPull = false
                var claim = false
                override fun mayPull(date: java.time.LocalDate) = mayPull.also { calls += "mayPull" }
                override fun claim(date: java.time.LocalDate) = claim.also { calls += "claim" }
                override fun release(date: java.time.LocalDate) { calls += "release" }
            }
            val guardedB = CloudflareSyncEngine(dirB, transport, openDay = guard)
            assertEquals(0, guardedB.sync(creds, isActiveOpenDate = { it == date }).pulledDays)
            assertEquals(listOf("mayPull"), calls)
            assertFalse(File(dirB, "entries/2026-11-30.ink").exists())
            // Touched during the download: the claim fails, nothing is written or released, and the
            // cursor holds, so the pull below still gets the day.
            guard.mayPull = true
            calls.clear()
            assertEquals(0, guardedB.sync(creds, isActiveOpenDate = { it == date }).pulledDays)
            assertEquals(listOf("mayPull", "claim"), calls)
            assertFalse(File(dirB, "entries/2026-11-30.ink").exists())
            assertFalse(File(dirB, "entries/2026-11-30.items").exists())
            guard.claim = true
            calls.clear()
            val fullPull = guardedB.sync(creds, isActiveOpenDate = { it == date })
            assertEquals(listOf("mayPull", "claim", "release"), calls)
            assertEquals(1, fullPull.pulledDays)
            assertArrayEquals(inkPayload, File(dirB, "entries/2026-11-30.ink").readBytes())
            assertArrayEquals(photoBytes, File(dirB, "media/2026-11-30/photo-1.webp").readBytes())
            assertEquals(itemJson, File(dirB, "entries/2026-11-30.items").readText())

            // Device A clears the day -> Device B receives the tombstone and deletes local files.
            File(dirA, "entries/2026-11-30.ink").delete()
            File(dirA, "entries/2026-11-30.items").delete()
            File(dirA, "media/2026-11-30").deleteRecursively()
            engineA.markDayDirty(date, deleted = true)
            engineA.sync(creds)

            assertTrue(serverMedia.isEmpty())

            // The tombstone through the guard, with a failure after the write: the claim is still released.
            calls.clear()
            val failingB = CloudflareSyncEngine(dirB, transport, openDay = guard, onDayApplied = { error("reload failed") })
            val deletePull = failingB.sync(creds, isActiveOpenDate = { it == date })
            assertNotNull(deletePull.firstError)
            assertEquals(listOf("mayPull", "claim", "release"), calls)
            assertFalse(File(dirB, "entries/2026-11-30.ink").exists())
            assertFalse(File(dirB, "entries/2026-11-30.items").exists())
            assertFalse(File(dirB, "media/2026-11-30/photo-1.webp").exists())

            // Device B edits offline while Device A writes a newer version: B's copy is kept aside, not lost.
            File(dirB, "entries/2026-11-30.items").apply {
                writeText("local-b")
                setLastModified(1_000L)
            }
            // Earlier timestamps came from real file mtimes, so jump past wall-clock time.
            clockA = System.currentTimeMillis() + 3_600_000L
            File(dirA, "entries/2026-11-30.items").apply {
                writeText("[]")
                setLastModified(1_000L)
            }
            engineA.sync(creds)
            // Opened while the pull downloads (closed at the start): held under the lock, never claimed.
            guard.mayPull = false
            guard.claim = false
            calls.clear()
            var checks = 0
            val openedMidway = guardedB.sync(creds, isActiveOpenDate = { it == date && checks++ > 0 })
            assertEquals(0, openedMidway.pulledDays)
            assertFalse("claim" in calls)
            assertEquals("local-b", File(dirB, "entries/2026-11-30.items").readText())
            val conflictPull = engineB.sync(creds)
            assertEquals(1, conflictPull.pulledDays)
            assertEquals("[]", File(dirB, "entries/2026-11-30.items").readText())
            val backups = File(dirB, "sync_conflicts/2026-11-30").walk()
                .filter { it.name == "2026-11-30.items" }
                .map { it.readText() }
                .toList()
            assertEquals(listOf("local-b"), backups)

            // Open, dirty day on B with an older edit than A's: neither pull nor push may touch B's files.
            val openDate = java.time.LocalDate.of(2026, 12, 1)
            File(dirB, "entries/2026-12-01.items").apply {
                writeText("open-b")
                setLastModified(1_000L)
            }
            File(dirA, "entries/2026-12-01.items").apply {
                writeText("[]")
                setLastModified(System.currentTimeMillis())
            }
            engineA.sync(creds)
            val openSync = engineB.sync(creds, isActiveOpenDate = { it == openDate })
            assertEquals(0, openSync.pushedDays)
            assertEquals("open-b", File(dirB, "entries/2026-12-01.items").readText())
            assertFalse(File(dirB, "sync_conflicts/2026-12-01").exists())
            engineB.sync(creds)
            assertEquals("[]", File(dirB, "entries/2026-12-01.items").readText())
            assertTrue(File(dirB, "sync_conflicts/2026-12-01").exists())

            // An open day with no newer server copy is still backed up (pushed), e.g. after pressing Home.
            val openNewer = java.time.LocalDate.of(2026, 12, 3)
            File(dirB, "entries/2026-12-03.items").writeText("[ ]")
            val openPush = engineB.sync(creds, isActiveOpenDate = { it == openNewer })
            assertEquals(1, openPush.pushedDays)
            assertEquals("[ ]", serverDays["2026-12-03"]?.itemsJson)

            // A media download failure aborts the pull, so the next sync retries instead of leaving a hole.
            val photoDate = "2026-12-02"
            File(dirA, "media/$photoDate").mkdirs()
            File(dirA, "media/$photoDate/photo-2.webp").writeBytes(photoBytes)
            File(dirA, "entries/$photoDate.items").writeText(
                PaperItemsStore.encodeItemsJson(
                    listOf(
                        PaperItem(
                            id = "p2",
                            kind = PaperItemKind.PHOTO,
                            ref = "photo-2.webp",
                            label = "Photo",
                            durationMs = 0L,
                            x = 0f,
                            y = 0f,
                            width = 10f,
                            height = 10f,
                        ),
                    ),
                ),
            )
            engineA.sync(creds)
            failMediaDownload = true
            assertNotNull(engineB.sync(creds).firstError)
            assertFalse(File(dirB, "entries/$photoDate.items").exists())
            failMediaDownload = false
            engineB.sync(creds)
            assertArrayEquals(photoBytes, File(dirB, "media/$photoDate/photo-2.webp").readBytes())

            // Removing the photo on A deletes it from the server as well.
            File(dirA, "entries/$photoDate.items").writeText("[]")
            engineA.sync(creds)
            assertFalse(serverMedia.containsKey("media/$photoDate/photo-2.webp"))

            // Review scenario: B edits OLD content offline with a later clock after A's newer edit.
            // A's edit must survive, and B's must be kept aside rather than lost.
            val shared = "2026-12-05"
            fun sticker(id: String) = PaperItemsStore.encodeItemsJson(
                listOf(PaperItem(id, PaperItemKind.STICKER, "rabbit/eating", "", 0L, 0f, 0f, 10f, 10f)),
            )
            val t0 = sticker("t0")
            val fromA = sticker("from-a")
            val fromB = sticker("from-b")
            File(dirA, "entries/$shared.items").writeText(t0)
            engineA.sync(creds)
            engineB.sync(creds)
            assertEquals(t0, File(dirB, "entries/$shared.items").readText())
            File(dirA, "entries/$shared.items").writeText(fromA)
            engineA.sync(creds)
            clockB = System.currentTimeMillis() + 7_200_000L
            File(dirB, "entries/$shared.items").apply {
                writeText(fromB)
                setLastModified(System.currentTimeMillis() + 7_200_000L)
            }
            engineB.sync(creds)
            assertEquals(fromA, serverDays[shared]?.itemsJson)
            assertEquals(fromA, File(dirB, "entries/$shared.items").readText())
            val keptAside = File(dirB, "sync_conflicts/$shared").walk()
                .filter { it.name == "$shared.items" }
                .map { it.readText() }
                .toList()
            assertEquals(listOf(fromB), keptAside)
            engineA.sync(creds)
            assertEquals(fromA, File(dirA, "entries/$shared.items").readText())

            // Items this build cannot read (a newer item kind) must not wipe the day's media.
            val future = "2026-12-06"
            File(dirA, "media/$future").mkdirs()
            File(dirA, "media/$future/photo-3.webp").writeBytes(photoBytes)
            File(dirA, "entries/$future.items").writeText(
                PaperItemsStore.encodeItemsJson(
                    listOf(
                        PaperItem(
                            id = "p3",
                            kind = PaperItemKind.PHOTO,
                            ref = "photo-3.webp",
                            label = "Photo",
                            durationMs = 0L,
                            x = 0f,
                            y = 0f,
                            width = 10f,
                            height = 10f,
                        ),
                    ),
                ),
            )
            engineA.sync(creds)
            engineB.sync(creds)
            File(dirA, "entries/$future.items").writeText(
                File(dirA, "entries/$future.items").readText().replace("\"photo\"", "\"hologram\""),
            )
            engineA.sync(creds)
            assertTrue(serverMedia.containsKey("media/$future/photo-3.webp"))
            assertNotNull(engineB.sync(creds).firstError)
            assertArrayEquals(photoBytes, File(dirB, "media/$future/photo-3.webp").readBytes())

            // Upgrade from a build without baseUpdatedAt: the cursor resets, each day learns its base,
            // and a day edited before the upgrade with a newer timestamp still wins.
            val dirC = Files.createTempDirectory("diary-sync-c").toFile()
            try {
                File(dirC, "entries").mkdirs()
                File(dirC, "entries/$shared.items").writeText(fromA)
                val synced = File(dirC, "entries/$shared.items")
                File(dirC, "entries/2026-12-07.items").writeText(sticker("legacy-edit"))
                File(dirC, "sync_meta.json").writeText(
                    org.json.JSONObject()
                        .put("cursor", Long.MAX_VALUE / 2)
                        .put(
                            "days",
                            org.json.JSONObject()
                                .put(
                                    shared,
                                    org.json.JSONObject().put("updatedAt", serverDays.getValue(shared).updatedAt)
                                        .put("dirty", false).put("deleted", false)
                                        .put("itemsSha256", CloudflareSyncEngine.sha256Hex(fromA.toByteArray()))
                                        .put("fingerprint", "0:0:${synced.length()}:${synced.lastModified()}"),
                                )
                                .put(
                                    "2026-12-07",
                                    org.json.JSONObject().put("updatedAt", Long.MAX_VALUE / 4)
                                        .put("dirty", true).put("deleted", false),
                                ),
                        )
                        .toString(),
                )
                serverDays["2026-12-07"] = RemoteDay("2026-12-07", 1L, ++serverSeq, false, null, null, sticker("old-server"), null)
                val engineC = CloudflareSyncEngine(dirC, transport) { System.currentTimeMillis() }
                val upgrade = engineC.sync(creds)
                // Only the day with an unknown item kind (from the case above) is held back.
                assertTrue(upgrade.firstError?.message.orEmpty().contains("Unknown paper item kind"))
                assertEquals(sticker("legacy-edit"), serverDays["2026-12-07"]?.itemsJson)
                assertFalse(File(dirC, "sync_conflicts").exists())
                val meta = SyncMetaStore.forDir(dirC).read()
                assertTrue(listOf(shared, "2026-12-07").all { meta.days[it]?.baseUpdatedAt != null })
                assertEquals(fromA, File(dirC, "entries/$shared.items").readText())
            } finally {
                dirC.deleteRecursively()
            }

            // Browser text: B cleanly pulls a browser write, adds a sticker, then the browser writes
            // again before B syncs. B keeps its sticker and gets the new text; nothing is set aside.
            val webDate = "2026-12-20"
            File(dirA, "entries/$webDate.items").apply {
                writeText(sticker("a-sticker"))
                setLastModified(System.currentTimeMillis())
            }
            engineA.sync(creds)
            fun browserWrites(words: String) {
                val row = serverDays.getValue(webDate)
                val text = PaperItem("typed", PaperItemKind.TEXT, "", words, 0L, 0f, 64f, 200f, 32f)
                val items = PaperItemsStore.decodeItemsJson(row.itemsJson ?: "[]").filter { it.kind != PaperItemKind.TEXT } + text
                serverDays[webDate] = row.copy(
                    updatedAt = row.updatedAt + 1_000L,
                    syncedAt = ++serverSeq,
                    itemsJson = PaperItemsStore.encodeItemsJson(items),
                )
            }
            browserWrites("first")
            engineB.sync(creds)
            val webFile = File(dirB, "entries/$webDate.items")
            assertTrue(webFile.readText().contains("first"))
            webFile.writeText(
                PaperItemsStore.encodeItemsJson(
                    PaperItemsStore.decodeItemsJson(webFile.readText()) + PaperItemsStore.decodeItemsJson(sticker("b-sticker")),
                ),
            )
            webFile.setLastModified(System.currentTimeMillis() + 60_000L)
            browserWrites("second")
            engineB.sync(creds)
            val merged = PaperItemsStore.decodeItemsJson(webFile.readText())
            assertEquals(listOf("a-sticker", "typed", "b-sticker"), merged.map { it.id })
            assertEquals("second", merged.single { it.kind == PaperItemKind.TEXT }.label)
            assertFalse(File(dirB, "sync_conflicts/$webDate").exists())
            assertEquals(webFile.readText(), serverDays[webDate]?.itemsJson) // pushed in the same sync

            // Sync state saved before the web companion reads its base as an app write.
            val legacyDir = Files.createTempDirectory("diary-sync-legacy").toFile()
            try {
                File(legacyDir, "sync_meta.json").writeText(
                    """{"version":2,"cursor":5,"days":{"2026-12-01":{"updatedAt":3,"dirty":true,"deleted":false,"base":10}}}""",
                )
                assertEquals(10L, SyncMetaStore.forDir(legacyDir).read().days["2026-12-01"]?.baseAppUpdatedAt)
            } finally {
                legacyDir.deleteRecursively()
            }
        } finally {
            DayState.resetForTests()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun httpTransportReadsConflictBodyInsteadOfThrowing() {
        // HttpURLConnection.getInputStream() throws for 409; the body must be read from errorStream.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/days/2026-11-30") { exchange ->
            val body = """{"conflict":true,"day":{"date":"2026-11-30","updatedAt":200,"syncedAt":7,""" +
                """"deleted":false,"inkR2Key":null,"inkSha256":null,"itemsJson":"[]","itemsSha256":null}}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(409, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val creds = SyncCredentials("http://127.0.0.1:${server.address.port}", "secret")
            val result = HttpSyncTransport.putDay(creds, "2026-11-30", 100, false, null, null, 0L, "[]", null, 50L)
            assertTrue(result is PutResult.Conflict)
            assertEquals(200L, (result as PutResult.Conflict).server.updatedAt)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun moonIdlesShortOfItsPathThenFinishesFromWhereItWas() {
        assertEquals(0f, MoonProgress.idle(0), 0f)
        assertTrue(MoonProgress.idle(3_000) < 0.6f)
        assertTrue(MoonProgress.idle(60_000) <= 0.6f)
        val from = MoonProgress.idle(500)
        assertEquals(from, MoonProgress.finishing(from, 0), 0f)
        assertTrue(MoonProgress.finishing(from, MoonProgress.FINISH_MS / 2) in from..1f)
        assertEquals(1f, MoonProgress.finishing(from, MoonProgress.FINISH_MS), 0f)
        assertEquals(1f, MoonProgress.finishing(from, MoonProgress.FINISH_MS * 3), 0f)
    }

    @Test
    fun inkDwellPoolsWhileHeldAndRingsTheEnd() {
        val dwell = InkDwell(radius = 2f)
        assertEquals(0.4f, dwell.pressure(0f, 0f, 0, 0.4f), 0f)
        assertEquals(0.4f, dwell.pressure(1f, 0f, InkDwell.START_MS, 0.4f), 0f)
        assertEquals(1f, dwell.pressure(1f, 1f, InkDwell.START_MS + InkDwell.FULL_MS, 0.4f), 1e-4f)
        // Moving past the radius re-anchors, so pressure falls back at once.
        assertEquals(0.4f, dwell.pressure(10f, 0f, 2000, 0.4f), 0f)
        val ring = mutableListOf<Long>()
        dwell.settle { _, _, t, _ -> ring.add(t) }
        assertTrue(ring.isEmpty())
        dwell.pressure(10f, 0f, 2000 + InkDwell.START_MS + InkDwell.FULL_MS, 0.4f)
        dwell.settle { _, _, t, p -> ring.add(t); assertEquals(1f, p, 1e-4f) }
        assertEquals(InkDwell.RING, ring.size)
        assertTrue(ring.last() - ring.first() >= 60)
        dwell.reset()
        ring.clear()
        dwell.settle { _, _, t, _ -> ring.add(t) }
        assertTrue(ring.isEmpty())
    }

    @Test
    fun songCardSizeCyclesTitleCompactComplete() {
        val d = 2f
        val title = SongCardSize.TITLE_DP * d
        val compact = SongCardSize.nextHeight(title, 10, d)
        assertEquals((64f + 4 * 32f) * d, compact, 0f)
        assertEquals(SongCardSize.Mode.COMPACT, SongCardSize.mode(compact, d))
        val complete = SongCardSize.nextHeight(compact, 10, d)
        assertEquals((64f + 10 * 32f) * d, complete, 0f)
        assertEquals(SongCardSize.Mode.COMPLETE, SongCardSize.mode(complete, d))
        assertEquals(title, SongCardSize.nextHeight(complete, 10, d), 0f)
        // Four rows or fewer: the 4-row step is the whole song, so it goes title, all rows, title.
        val short = SongCardSize.nextHeight(title, 3, d)
        assertEquals((64f + 3 * 32f) * d, short, 0f)
        assertEquals(title, SongCardSize.nextHeight(short, 3, d), 0f)
        // One row (96dp) must read as expanded, or the card sticks at 96dp.
        val one = SongCardSize.nextHeight(title, 1, d)
        assertEquals((64f + 32f) * d, one, 0f)
        assertEquals(SongCardSize.Mode.COMPACT, SongCardSize.mode(one, d))
        assertEquals(title, SongCardSize.nextHeight(one, 1, d), 0f)
        // Exactly four rows: title, all four, title.
        val four = SongCardSize.nextHeight(title, 4, d)
        assertEquals((64f + 4 * 32f) * d, four, 0f)
        assertEquals(title, SongCardSize.nextHeight(four, 4, d), 0f)
    }
}
