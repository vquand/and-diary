package io.github.vquand.anddiary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class SongPracticeTests {
    @Test
    fun cleanDropsTimestampsCreditsAndNonHanLines() {
        val text = """
            编曲 Music Arr：某人
            吉他 Guitar:方杨
            [00:12.34]一曲定重樓
            [01:02]一眼  半生籌

            Oh yeah
        """.trimIndent()
        assertEquals(listOf("一曲定重樓", "一眼 半生籌"), SongLyrics.clean(text))
    }

    @Test
    fun cleanKeepsDuetAndDialogueLines() {
        val text = listOf(
            "作词：某人", "编曲 Music Arr：某人", "Producer: 某人", "Composed by: 张三", "Mixed by：李四", "男：雪侵染万千", "女声：拂尘情",
            "我说：爱你", "心弦：为你而动", "回忆录：翻到最后一页", "曲终人散：只剩我", "Baby：我爱你",
            "12:30 我还在等你", "一　曲",
        ).joinToString("\n")
        assertEquals(
            listOf(
                "雪侵染万千", "拂尘情", "我说：爱你", "心弦：为你而动", "回忆录：翻到最后一页",
                "曲终人散：只剩我", "Baby：我爱你", "12:30 我还在等你", "一 曲",
            ),
            SongLyrics.clean(text),
        )
    }

    @Test
    fun parseSearchFallsBackToSyncedLyricsAndDropsDuplicates() {
        val body = """
            [
              {"id":1,"trackName":"壁上观","artistName":"A","plainLyrics":"雪侵染万千\n拂尘情","syncedLyrics":null},
              {"id":2,"trackName":"壁上观","artistName":"A","plainLyrics":"雪侵染万千\n拂尘情","syncedLyrics":null},
              {"id":3,"trackName":"难解","artistName":"B","plainLyrics":null,"syncedLyrics":"[00:01.00]难解\n[00:02.00]la la"},
              {"id":4,"trackName":"Instrumental","artistName":"C","plainLyrics":"","syncedLyrics":""}
            ]
        """.trimIndent()
        val hits = LrclibClient.parseSearch(body)
        assertEquals(listOf(1L, 3L), hits.map { it.id })
        assertEquals(listOf("难解"), hits[1].lines)
    }

    @Test
    fun neteaseParseSearchReadsSongsAndArtists() {
        val body = """
            {"result":{"songs":[
              {"id":3384325017,"name":"尘念（十年生死两茫茫）","artists":[{"id":1,"name":"大川"}],"album":{"name":"尘念"}},
              {"id":3402918239,"name":"尘念","artists":[{"name":"秋秋"},{"name":"陈予恩"}]},
              {"id":0,"name":"broken"},
              {"id":5,"name":"No artists"}
            ],"hasMore":true,"songCount":315},"code":200}
        """.trimIndent()
        val songs = NeteaseClient.parseSearch(body)
        assertEquals(listOf(3384325017L, 3402918239L, 5L), songs.map { it.id })
        assertEquals("大川", songs[0].artist)
        assertEquals("秋秋, 陈予恩", songs[1].artist)
        assertEquals("", songs[2].artist)
    }

    @Test
    fun neteaseParseSearchTreatsAbroadAndErrorsAsNoHits() {
        assertEquals(emptyList<NeteaseClient.Song>(), NeteaseClient.parseSearch("""{"result":"9f2a0c...","code":200,"abroad":true}"""))
        assertEquals(emptyList<NeteaseClient.Song>(), NeteaseClient.parseSearch("""{"code":-460,"message":"Cheating"}"""))
        assertEquals(emptyList<NeteaseClient.Song>(), NeteaseClient.parseSearch("<html>captive portal</html>"))
        assertEquals(emptyList<NeteaseClient.Song>(), NeteaseClient.parseSearch("""{"result":{"songCount":0},"code":200}"""))
    }

    @Test
    fun neteaseParseLyricCleansLrcAndDropsTibetanAndCredits() {
        val lyric = listOf(
            "[ti:尘念]",
            "[by:某人]",
            """{"t":0,"c":[{"tx":"作词: "},{"tx":"某人"}]}""",
            """{"t":1000,"c":[{"tx":"作曲: "},{"tx":"某人"}]}""",
            "[00:12.345]十年生死两茫茫",
            "[00:15.10][01:15.10]不思量 自难忘",
            "[01:30.00]ཁྱེད་རང་གི་སེམས་",
            "[02:32.70]བཀྲ་ཤིས་བདེ་ལེགས།",
            "[02:40.00]{尾声} 尘念",
            "[02:50.00]纯音乐的梦",
        ).joinToString("\n")
        val body = JSONObject().put("lrc", JSONObject().put("version", 4).put("lyric", lyric)).put("code", 200).toString()
        assertEquals(listOf("十年生死两茫茫", "不思量 自难忘", "{尾声} 尘念", "纯音乐的梦"), NeteaseClient.parseLyric(body))
    }

    @Test
    fun neteaseMergeFailsOnlyWhenBothSourcesFail() {
        val hit = LyricsHit(1, "尘念", "大川", listOf("十年生死两茫茫"), "netease:1")
        val down = Result.failure<List<LyricsHit>>(java.io.IOException("down"))
        val none = Result.success(emptyList<LyricsHit>())
        assertEquals(listOf(hit), NeteaseClient.merge(down, Result.success(listOf(hit))).getOrNull())
        assertEquals(listOf(hit), NeteaseClient.merge(none, Result.success(listOf(hit))).getOrNull())
        assertEquals(emptyList<LyricsHit>(), NeteaseClient.merge(none, down).getOrNull())
        assertEquals(emptyList<LyricsHit>(), NeteaseClient.merge(down, none).getOrNull())
        assertTrue(NeteaseClient.merge(down, down).isFailure)
    }

    @Test
    fun neteaseParseLyricIsEmptyWithoutLyrics() {
        assertEquals(emptyList<String>(), NeteaseClient.parseLyric("""{"lrc":{"version":1,"lyric":""},"code":200}"""))
        assertEquals(emptyList<String>(), NeteaseClient.parseLyric("""{"nolyric":true,"code":200}"""))
        assertEquals(emptyList<String>(), NeteaseClient.parseLyric("""{"lrc":{"lyric":"[00:01.00]纯音乐，请欣赏"},"code":200}"""))
    }

    @Test
    fun songDocumentRoundTripsThroughJson() {
        val doc = SongDocument(
            title = "壁上观",
            artist = "一棵小葱",
            source = "lrclib:23720579",
            lines = listOf("雪侵染万千", "拂尘情"),
            ink = mutableListOf(
                SongInk(0, 1, 0xff272320.toInt(), 88, byteArrayOf(1, 2, 3, -1)),
                SongInk(1, 0, 0xff984631.toInt(), 61, byteArrayOf(9)),
            ),
        )
        val back = SongDocument.fromJson(doc.toJson())
        assertEquals(doc.title, back.title)
        assertEquals(doc.artist, back.artist)
        assertEquals(doc.source, back.source)
        assertEquals(doc.lines, back.lines)
        assertEquals(listOf(0 to 1, 1 to 0), back.ink.map { it.line to it.col })
        assertEquals(listOf(0xff272320.toInt(), 0xff984631.toInt()), back.ink.map { it.color })
        assertEquals(listOf(88, 61), back.ink.map { it.score })
        assertTrue(back.ink[0].inputs.contentEquals(byteArrayOf(1, 2, 3, -1)))
        assertEquals(75, back.averageScore())
        assertEquals("壁上观 · 一棵小葱", back.label)
    }

    @Test
    fun songDocumentKeepsOriginalLyricsOnlyWhenConverted() {
        val plain = SongDocument("t", "a", "s", listOf("头发"))
        assertTrue("orig" !in plain.toJson())
        val converted = SongDocument("t", "a", "s", listOf("头发"), orig = listOf("頭髮"))
        assertEquals(listOf("頭髮"), SongDocument.fromJson(converted.toJson()).orig)
        assertEquals(listOf("头发"), SongDocument.fromJson(plain.toJson()).orig)
    }

    @Test
    fun convertUsesPhrasesAndDetectsScript() {
        val toTrad = HashMap<String, String>()
        val toSimp = HashMap<String, String>()
        val shared = HashSet<Char>()
        java.util.zip.GZIPInputStream(java.io.File("../assets/hanzi/convert.txt.gz").inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) HanziConvert.parse(line, null, toTrad, toSimp, shared)
        }
        val conv = HanziConvert(toTrad, toSimp, shared)
        assertEquals("頭髮", conv.convert("头发", HanScript.TRADITIONAL))
        assertEquals("出發", conv.convert("出发", HanScript.TRADITIONAL))
        assertEquals("我们后来", conv.convert("我們後來", HanScript.SIMPLIFIED))
        assertEquals(HanScript.TRADITIONAL, conv.script(listOf("我們後來說")))
        assertEquals(HanScript.SIMPLIFIED, conv.script(listOf("我们后来说")))
        // Already traditional: the original comes back unchanged instead of a round trip.
        assertEquals(listOf("頭髮"), conv.lines(listOf("頭髮"), HanScript.TRADITIONAL))
        // Stray simplified 来 is fixed; 里 (village) and 后 (queen) are valid traditional and stay.
        assertEquals(listOf("我們後來鄰里皇后"), conv.lines(listOf("我們後来鄰里皇后"), HanScript.TRADITIONAL))
    }

    @Test
    fun switchingScriptDropsInkOnlyOnChangedCharacters() {
        val doc = SongDocument(
            "t", "a", "s", listOf("头发好"),
            ink = mutableListOf(
                SongInk(0, 0, 0, 80, byteArrayOf(1)),
                SongInk(0, 0, 0, 80, byteArrayOf(2)),
                SongInk(0, 1, 0, 80, byteArrayOf(3)),
                SongInk(0, 2, 0, 80, byteArrayOf(4)),
            ),
            orig = listOf("頭髮好"),
        )
        val (next, lost) = doc.withLines(listOf("頭髮好"))
        assertEquals(2, lost)
        assertEquals(listOf(0 to 2), next.ink.map { it.line to it.col })
        assertEquals(listOf("頭髮好"), next.lines)
        assertEquals(listOf("頭髮好"), next.orig)
    }

    @Test
    fun annotatePrefersLongestWordAndSkipsUnknown() {
        val dict = mapOf(
            "银行" to listOf("yín", "háng"),
            "行" to listOf("xíng"),
            "银" to listOf("yín"),
        )
        assertEquals(listOf("yín", "háng", "xíng", null, null), HanziPinyin.annotate("银行行，a", dict))
    }

    @Test
    fun bundledPinyinReadsPolyphonesInContext() {
        val asset = File("../assets/hanzi/pinyin.txt.gz").takeIf { it.exists() } ?: File("assets/hanzi/pinyin.txt.gz")
        val dict = HashMap<String, List<String>>()
        GZIPInputStream(asset.inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) {
                val word = line.substringBefore('\t')
                if (word in setOf("银行", "行", "长", "长大")) dict[word] = line.substringAfter('\t').split(' ')
            }
        }
        assertEquals(listOf("yín", "háng"), dict["银行"])
        assertEquals(listOf("xíng"), dict["行"])
        assertEquals(listOf("cháng"), dict["长"])
        assertEquals(listOf("zhǎng", "dà"), dict["长大"])
    }

    @Test
    fun hanVietFollowsTheLyricReading() {
        val info = HanziInfo.parse("cháng=trường;zhǎng=trưởng", "long; leader")
        assertEquals("trường", info.hanViet("cháng"))
        assertEquals("trưởng", info.hanViet("zhǎng"))
        assertEquals("trường, trưởng", info.hanViet(null))
        assertEquals("thanh", HanziInfo.parse("*=thanh", "sound").hanViet("shēng"))
    }

    @Test
    fun bundledInfoHasCommonReadingsOfSimplifiedCharacters() {
        val asset = File("../assets/hanzi/info.txt.gz").takeIf { it.exists() } ?: File("assets/hanzi/info.txt.gz")
        val info = HashMap<String, HanziInfo>()
        GZIPInputStream(asset.inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) {
                val parts = line.split('\t')
                if (parts[0] in setOf("万", "听", "叶")) info[parts[0]] = HanziInfo.parse(parts[1], parts.getOrElse(2) { "" })
            }
        }
        assertEquals("vạn", info.getValue("万").hanViet("wàn"))
        assertEquals("thính", info.getValue("听").hanViet("tīng"))
        assertEquals("diệp", info.getValue("叶").hanViet("yè"))
    }

    @Test
    fun bundledPartsSplitCharactersIntoComponents() {
        val asset = File("../assets/hanzi/parts.txt.gz").takeIf { it.exists() } ?: File("assets/hanzi/parts.txt.gz")
        val found = HashMap<String, HanziParts>()
        GZIPInputStream(asset.inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) {
                val char = line.substringBefore('\t')
                if (char in setOf("海", "好", "由", "们", "白")) found[char] = HanziParts.parse(line)!!
            }
        }
        val sea = found.getValue("海")
        assertEquals("pictophonetic", sea.type)
        assertEquals(listOf("氵", "每"), sea.parts.map { it.char })
        assertEquals("thủy", sea.parts[0].hanViet)
        assertTrue(sea.parts[0].meaning, sea.parts[0].meaning.endsWith("bộ 85"))
        assertTrue(sea.origin, sea.origin.startsWith("Chữ hình thanh"))
        assertEquals(listOf(0, 1, 2), sea.parts[0].strokes)
        assertEquals("每", sea.phonetic)
        assertTrue(sea.parts[0].givesMeaning && !sea.parts[0].givesSound)
        assertTrue(sea.parts[1].givesSound && !sea.parts[1].givesMeaning)
        assertEquals(listOf("nữ", "tử"), found.getValue("好").parts.map { it.hanViet })
        // Wiktionary: a picture of shoots, not "road 丨 + field 田".
        assertTrue(found.getValue("由").parts.isEmpty())
        assertTrue(found.getValue("由").origin.startsWith("Chữ tượng hình"))
        // 门 is radical 169 (môn), which the wiki table files under 168.
        assertTrue(found.getValue("们").parts[1].meaning.endsWith("bộ 169"))
        // "Two theories:" keeps the listed theories that follow it.
        assertTrue(found.getValue("白").origin, found.getValue("白").origin.contains("(2) Đầu người"))
    }

    @Test
    fun outlineDecoderReadsDeltasAndEscapes() {
        // M (10,20) abs; L delta (+2,-3); L escape to (200,40); Z
        val bytes = byteArrayOf('M'.code.toByte(), 10, 20, 'L'.code.toByte(), 2, -3, 'L'.code.toByte(), -128, 0, 200.toByte(), 40, 'Z'.code.toByte())
        val seen = mutableListOf<Pair<Char, List<Float>>>()
        HanziOutlines.decode(bytes) { cmd, p -> seen.add(cmd to p.toList()) }
        val unit = 4f / 10.24f
        assertEquals(listOf('M', 'L', 'L', 'Z'), seen.map { it.first })
        assertEquals(listOf(10 * unit, 100f - 20 * unit), seen[0].second)
        assertEquals(listOf(12 * unit, 100f - 17 * unit), seen[1].second)
        assertEquals(listOf(200 * unit, 100f - 40 * unit), seen[2].second)
    }

    @Test
    fun bundledOutlinesPairWithMedians() {
        val dir = File("../assets/hanzi").takeIf { it.exists() } ?: File("assets/hanzi")
        val raw = java.io.DataInputStream(GZIPInputStream(File(dir, "outlines.bin.gz").inputStream()).buffered())
        val counts = HashMap<String, Int>()
        raw.use { input ->
            while (true) {
                val len = input.read()
                if (len < 0) break
                val char = ByteArray(len).also(input::readFully).toString(Charsets.UTF_8)
                val n = input.readUnsignedByte()
                repeat(n) {
                    val bytes = ByteArray(input.readUnsignedShort()).also(input::readFully)
                    HanziOutlines.decode(bytes) { _, p -> assertTrue(p.all { it in -1f..101f }) }
                }
                counts[char] = n
            }
        }
        assertEquals(9574, counts.size)
        assertEquals(12, counts["游"])
        // Every outline must pair stroke-for-stroke with its median, or silhouettes and matching drift apart.
        val medians = HashMap<String, Int>()
        GZIPInputStream(File(dir, "strokes.txt.gz").inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) medians[line.substringBefore('\t')] = line.substringAfter('\t').split('|').size
        }
        assertEquals(medians, counts)
    }

    @Test
    fun bundledStrokeBankCoversCommonCharactersInBox() {
        val asset = File("../assets/hanzi/strokes.txt.gz").takeIf { it.exists() } ?: File("assets/hanzi/strokes.txt.gz")
        val wanted = setOf("永", "樓", "观", "难")
        val found = HashMap<String, HanziStrokes>()
        GZIPInputStream(asset.inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) {
                val char = line.substringBefore('\t')
                if (char in wanted) found[char] = HanziStrokeBank.parseStrokes(line.substringAfter('\t'))
            }
        }
        assertEquals(wanted, found.keys)
        assertEquals(5, found.getValue("永").size)
        for (strokes in found.values) {
            for (stroke in strokes) {
                assertTrue(stroke.size >= 2)
                assertTrue(stroke.all { (x, y) -> x in -5f..105f && y in -5f..105f })
            }
        }
    }
}
