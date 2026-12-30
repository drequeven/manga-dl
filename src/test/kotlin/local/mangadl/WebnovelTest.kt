package local.mangadl

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class WebnovelTest {
    @get:Rule val folder = TemporaryFolder()
    private val context = CliMangaLoaderContext()
    private val book = "12345678901234567"
    private val path = "/pt/book/obra_$book/um_98765432101234567"
    private val requests = mutableListOf<String>()

    private fun client(html: String, code: Int = 200): WebnovelClient {
        val http = context.httpClient.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            check(req.url.host == "www.webnovel.com")
            requests.add(req.url.toString())
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(code).message("test").body(html.toResponseBody()).build()
        }.build()
        return WebnovelClient(context, http)
    }

    @Test fun searchPreservesIdsTagsLanguageAndPagination() {
        val row = """<li><h3><a data-bookid="$book" href="/pt/book/obra_$book"><strong>Ação</strong> &amp; Luz</a></h3>
            <p class="g_tags"><a>Fantasia</a><a>Magia</a></p><p class="ells">Sinopse</p></li>"""
        val result = client("""<ul class="j_result_wrap">$row$row</ul><script>g_data.isLast="0"</script>""")
            .listNovels("Luz & Sol", 2, "pt")
        check(requests.single() == "https://www.webnovel.com/pt/search?keywords=Luz%20%26%20Sol&pageIndex=2")
        val items = result.getJSONArray("items")
        check(result.getBoolean("hasMore") && items.length() == 1)
        val n = items.getJSONObject(0)
        check(n.getString("id") == book && n.getString("source") == "WEBNOVEL" && n.getString("lang") == "pt")
        check(n.getString("title") == "Ação & Luz" && n.getJSONArray("tags").length() == 2)
        check(n.getString("description") == "Sinopse")
    }

    @Test fun directBookLinksAndHighlightsAreRestrictedToNovels() {
        val c = client("""<h1>Obra</h1><address><strong>Autor</strong><span>Ana</span></address>
            <a href="/book/$book"><img alt="Obra"></a><a href="/comic/other_77"><img alt="Outra"></a>""")
        check(c.listNovels().getJSONArray("items").length() == 1)
        val novel = c.listNovels("https://www.webnovel.com/pt/book/obra_$book?ref=share")
            .getJSONArray("items").getJSONObject(0)
        check(novel.getString("author") == "Ana" && requests.last().endsWith("/pt/book/$book/catalog"))
        assertThrows(IllegalArgumentException::class.java) { c.listNovels("https://example.org/book/$book") }
        assertThrows(IllegalArgumentException::class.java) { c.getChapters("../x", "", folder.root) }
        assertThrows(IllegalArgumentException::class.java) { c.fetchChapterMarkdown("7", path, "", folder.root) }
        check(requests.size == 2)
    }

    @Test fun catalogSkipsPaidDuplicatesAndOtherBooks() {
        val first = """<li data-cid="98765432101234567"><a href="$path" title="Introdução"></a></li>"""
        val c = client("""<ul>$first$first
            <li data-cid="2"><a href="/book/$book/2" title="Parte um"><i class="_num">1</i></a></li>
            <li data-cid="3"><a href="/book/$book/3"><svg><use xlink:href="#i-lock"></use></svg></a></li>
            <li data-cid="4"><a href="/book/42/4"></a></li></ul>""")
        val result = c.getChapters(book, "Obra", folder.root, "pt")
        val list = result.getJSONArray("chapters")
        check(result.getInt("lockedCount") == 1 && list.length() == 2)
        check(list.getJSONObject(0).getString("title") == "Introdução")
        check(list.getJSONObject(0).getInt("number") == 1 && list.getJSONObject(1).getInt("number") == 2)
        check(list.getJSONObject(0).getString("file") == path)
    }

    @Test fun readerRejectsPreviewsAndKeepsOnlyPublicParagraphs() {
        val html = """<div class="chapter_content" data-cid="98765432101234567" data-islock="0">
            <p>Menu</p><div class="cha-words"><div class="cha-paragraph">
            <p>Um &amp; dois</p><i>5</i><p><em>Três</em></p></div></div></div>"""
        val c = client(html)
        repeat(2) { check(c.fetchChapterMarkdown(book, path, "Obra", folder.root).second == "Um & dois\n\nTrês") }
        check(requests.size == 1)
        for (blocked in listOf(client(html.replace("islock=\"0\"", "islock=\"1\"")), client(""), client(html, 403))) {
            assertThrows(NovelAccessException::class.java) { blocked.fetchChapterMarkdown(book, path, "Obra", folder.root) }
        }
    }

    @Test fun restoredWebnovelJobUsesItsOwnCacheAndLanguage() {
        val root = folder.root
        val record = novelRecord(book, "Obra", "WEBNOVEL").put("lang", "pt")
        val cache = File(bookDirectory(root, record), ".novel_cache").apply { mkdirs() }
        File(cache, "98765432101234567.md").writeSafely("Texto salvo")
        check(bookDirectory(root, novelRecord(book, "Obra")) != cache.parentFile)
        val progress = JSONObject().put("status", "downloading").put("id", "web")
        val chapters = JSONArray().put(JSONObject().put("file", path).put("title", "Um"))
        val row = JSONObject().put("novel", record).put("chapters", chapters).put("progress", progress)
        File(root, "downloads-jobs.json").writeSafely(JSONArray().put(row).toString())
        val manager = DownloadManager(context, root)
        check(manager.retryNovel("web") != null)
        for (n in 1..100) {
            if (manager.listJobs().getJSONObject(0).optString("status") == "completed") break
            Thread.sleep(50)
        }
        check(manager.listJobs().getJSONObject(0).getString("status") == "completed")
        check(manager.listDownloadedLibrary().getJSONArray("items").getJSONObject(0).getString("source") == "WEBNOVEL")
        manager.removeJob("web")
        val offline = client("", 403).chaptersWithFallback(book, "Obra", root, "pt")
        check(offline.getBoolean("offline") && offline.getJSONArray("chapters").getJSONObject(0).getBoolean("downloaded"))
        ZipFile(cache.parentFile.listFiles()!!.single { it.extension == "epub" }).use { zip ->
            fun text(name: String) = zip.getInputStream(zip.getEntry("OEBPS/$name")).bufferedReader().use { it.readText() }
            check("Texto salvo" in text("ch0001.xhtml") && "<dc:language>pt</dc:language>" in text("content.opf"))
        }
    }
}
