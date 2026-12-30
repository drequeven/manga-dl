package local.mangadl

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChapterFillTest {
    @Test fun freeWebNovelSpacesRequestsEvenAfterFailure() = runBlocking {
        val limits = WorkLimits()
        val site = NovelSite.FREEWEBNOVEL
        assertEquals(5, novelRetryPauses(site.name).first())
        assertEquals(30, novelRetryPauses(NovelSite.HENNOVEL.name).first())
        var ended = 0L
        try {
            limits.fetch(site.host) {
                ended = System.nanoTime()
                throw NovelRateLimitException("429")
            }
        } catch (_: NovelRateLimitException) {}
        limits.fetch(site.host) { check(System.nanoTime() - ended >= 290_000_000L) }
    }

    @get:Rule val folder = TemporaryFolder()
    private val ctx = CliMangaLoaderContext()

    private fun words(n: Int) = (0 until 40).joinToString(" ") { i ->
        "palavra" + ('a' + n % 26) + ('a' + n / 26) + ('a' + i % 26) + ('a' + i / 26)
    }

    /** Two rows per page. The text of number n is story chapter n + shift(n). */
    private inner class Fake(
        name: String, val title: String, val numbers: List<Int>, val label: String = "Chapter",
        val shift: (Int) -> Int = { 0 },
    ) : NovelClient(ctx, name) {
        override fun listNovels(query: String, page: Int, lang: String) = JSONObject().put("items",
            JSONArray().put(novelRecord("wrong", "Another Barbarian Story", source)).put(novelRecord("book", title, source)))
        override fun getChapters(novelId: String, novelTitle: String, rootDownloadsDir: File, lang: String) =
            chapterPage(novelId, novelTitle, rootDownloadsDir, lang, 1)
        override fun chapterPage(id: String, title: String, root: File, lang: String, page: Int): JSONObject {
            check(id == "book")
            val pages = numbers.chunked(2)
            return JSONObject().put("pages", pages.size).put("chapters", JSONArray(pages[page - 1].map {
                JSONObject().put("file", "/$source/$it").put("title", "$label $it").put("id", "$it")
            }))
        }
        override fun fetchChapter(novelId: String, file: String) = file.substringAfterLast('/').toInt().let { words(it + shift(it)) }
    }

    private fun fill(main: Fake, vararg others: Fake) = ChapterFill(listOf(main, *others), folder.root)
        .complete(main, novelRecord("book", main.title, main.source), "en")
    private fun titles(result: JSONObject) = result.getJSONArray("chapters").objects().map { it.getString("title") }

    private val main get() = Fake("MAIN", "Surviving Game as a barbarian(SGB)", listOf(2, 3, 6, 7, 10), "Episode")

    @Test fun fillsGapsInOrderFromSeveralSources() {
        val b = Fake("B", "Surviving the Game as a Barbarian", listOf(1, 2, 3, 4, 6, 7))
        val c = Fake("C", "Surviving the Game as a Barbarian", (1..12).filter { it != 9 } + 500)
        val result = fill(main, b, c)
        assertEquals(listOf("Chapter 1", "Episode 2", "Episode 3", "Chapter 4", "Chapter 5", "Episode 6", "Episode 7",
            "Chapter 8", "Episode 10", "Chapter 11", "Chapter 12"), titles(result))
        assertEquals(listOf(9), result.getJSONArray("missing").map { it as Int })
        val rows = result.getJSONArray("chapters").objects()
        assertEquals("B", rows[3].getJSONObject("from").getString("source"))
        assertEquals("C", rows[4].getJSONObject("from").getString("source"))
        assertEquals((0..10).toList(), rows.map { it.getInt("index") })
        check(!rows[1].has("from"))
        assertEquals(listOf(11, 12), result.getJSONArray("extra").map { it as Int })
        check(result.getInt("gaps") == 5 && result.getInt("filled") == 4)
    }

    @Test fun continuesACompleteSourceButNotWithShiftedNumbers() {
        val complete = Fake("MAIN", "Surviving the Game as a Barbarian", (1..5).toList())
        val longer = Fake("B", complete.title, (1..10).toList())
        assertEquals((1..10).map { "Chapter $it" }, titles(fill(complete, longer)))
        val shifted = Fake("B", complete.title, (1..10).toList(), shift = { 1 })
        assertEquals((1..5).map { "Chapter $it" }, titles(fill(complete, shifted)))
    }

    @Test fun rejectsShiftedNumberingOnlyWhereItDiffers() {
        val shifted = Fake("B", "Surviving the Game as a Barbarian", (1..10).toList(), shift = { if (it >= 6) 1 else 0 })
        val result = fill(main, shifted)
        assertEquals(listOf("Chapter 1", "Episode 2", "Episode 3"), titles(result).take(3))
        check("Chapter 8" !in titles(result) && "Chapter 9" !in titles(result))
        check(result.getJSONArray("notes").length() == 1)
    }

    @Test fun readsNumbersButNeverGuessesFromPosition() {
        fun number(title: String, file: String = "/x/abc") =
            novelChapterNumber(JSONObject().put("title", title).put("file", file))?.toPlainString()
        assertEquals("301", number("Chapter 301: Evil Spirit (5)"))
        assertEquals("2", number("Prólogo", "/episodes/stgb-episode-2/"))
        assertEquals("51", number("Sol", "/novels/teste/capitulos/volume-1-capitulo-51"))
        assertEquals("10.5", number("Capítulo 10,5"))
        assertEquals("12", number("12 - Volta"))
        assertEquals(null, number("100 Days Later"))
    }

    @Test fun sequelsAreDifferentNovels() {
        fun same(a: String, b: String) = ChapterFill.sameNovel(novelRecord("1", a), novelRecord("2", b))
        check(same("Surviving Game as a barbarian(SGB)", "Surviving the Game as a Barbarian"))
        check(!same("Solo Leveling", "Solo Leveling 2"))
        check(!same("Solo Leveling", "Solo Leveling: Ragnarok"))
        check("Game as a barbarian" in ChapterFill.searches(novelRecord("1", "Surviving Game as a barbarian(SGB)")))
    }

    @Test fun rateLimitWaitsAndContinues() = runBlocking {
        var calls = 0
        val waits = mutableListOf<Int>()
        val text = waitingForSource({ waits += it }, listOf(0, 0)) { if (++calls < 3) throw NovelRateLimitException("429") else "ok" }
        check(text == "ok")
        assertEquals(listOf(0, 0), waits)
    }

    @Test fun mixedEpubUsesTheOriginOfEachChapter() {
        val manager = DownloadManager(ctx, folder.root)
        val a = manager.novelClients.getValue("HENNOVEL")
        val b = manager.novelClients.getValue("FREEWEBNOVEL")
        // Cached text avoids the network and proves that each source uses its own folder.
        fun cache(c: NovelClient, id: String, title: String, file: String, text: String) =
            c.cacheDir(folder.root, id, title).apply { mkdirs() }.resolve(c.cacheName(id, file)).writeText(text)
        cache(a, "sgb", "SGB", "/episodes/e-1/", "Texto um")
        cache(b, "full", "Full", "/novel/full/chapter-2", "Texto dois")
        val rows = listOf(
            JSONObject().put("title", "Episode 1").put("file", "/episodes/e-1/").put("number", 1),
            JSONObject().put("title", "Chapter 2").put("file", "/novel/full/chapter-2").put("number", 2)
                .put("from", JSONObject().put("source", "FREEWEBNOVEL").put("id", "full").put("title", "Full")),
        )
        val id = manager.enqueueNovelEpub(a, novelRecord("sgb", "SGB", "HENNOVEL"), rows).getString("id")
        fun job() = manager.listJobs().objects().first { it.getString("id") == id }
        val end = System.currentTimeMillis() + 20_000
        while (job().getString("status") !in setOf("completed", "error") && System.currentTimeMillis() < end) Thread.sleep(50)
        assertEquals(job().getString("message"), "completed", job().getString("status"))
        val epub = File(job().getString("outputDir")).listFiles()!!.single { it.extension == "epub" }
        val text = java.util.zip.ZipFile(epub).use { zip ->
            zip.entries().asSequence().filter { it.name.endsWith("html") }.joinToString { zip.getInputStream(it).reader().readText() }
        }
        check("Texto um" in text && "Texto dois" in text && text.indexOf("Texto um") < text.indexOf("Texto dois"))
    }
}
