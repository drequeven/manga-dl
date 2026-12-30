package local.mangadl

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile
import javax.imageio.ImageIO

class CatalogNovelTest {
    @get:Rule val folder = TemporaryFolder()
    private val ctx = CliMangaLoaderContext()

    private fun client(site: NovelSite, status: Int = 200, body: (String) -> String): CatalogNovelClient {
        val http = ctx.httpClient.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            check(req.url.host == site.host)
            val path = req.url.toString().removePrefix(site.origin)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("Test")
                .body(body(path).toResponseBody()).build()
        }.build()
        return CatalogNovelClient(ctx, site, http)
    }

    @Test fun noveraUsesReaderIndexAndRejectsWrongBook() {
        val c = client(NovelSite.NOVERA) { path ->
            when (path) {
                "/explorar/?q=Luz%20%26%20Sol" -> """<article class="nh-explore-card">
                    <h2><a href="/story/luz/">Luz &amp; Sol</a></h2><span class="nh-card-chapters">1.200 caps.</span>
                    </article><a href="/explorar/?pg=2">2</a>"""
                "/story/luz/" -> """<a class="nv-story-btn" href="/chapter/prologo/">Ler</a>"""
                "/chapter/prologo/" -> """<a class="chapter-index__back-link" href="/story/luz/">Voltar</a>
                    <ul id="chapter-index-list"><li><a href="/chapter/prologo/">Prólogo</a></li>
                    <li><a href="/chapter/um/">Um</a><a href="/chapter/um/">Um</a></li>
                    <li><a href="https://example.org/chapter/dois/">Outro site</a></li></ul>
                    <div class="chapter-formatting"><p>Texto.</p></div>"""
                else -> error(path)
            }
        }
        val result = c.listNovels("Luz & Sol")
        check(result.getBoolean("hasMore"))
        val book = result.getJSONArray("items").getJSONObject(0)
        check(book.getInt("chapterCount") == 1200 && book.getString("lang") == "pt")
        val list = c.getChapters("luz", "Luz", folder.root).getJSONArray("chapters")
        check(list.length() == 2 && list.getJSONObject(1).getString("title") == "Um")
        check(c.fetchChapterMarkdown("luz", "/chapter/prologo/", "Luz", folder.root).second == "Texto.")
        assertThrows(IllegalStateException::class.java) {
            c.fetchChapterMarkdown("outra", "/chapter/prologo/", "Outra", folder.root)
        }
    }

    @Test fun matchaReadsFullPublicListAndOmitsVipAndUnknownRows() {
        val payload = """{"slug":"Book","capitulos":[["1","hoje",false,null,null],
            ["2","hoje",true,null,2],["3","hoje"],["100","ontem",false,null,null]]}"""
        val c = client(NovelSite.MATCHA) {
            """<script>self.__next_f.push([1,${JSONObject.quote(payload)}])</script>"""
        }
        val idx = c.getChapters("Book", "Book", folder.root)
        val rows = idx.getJSONArray("chapters")
        check(rows.length() == 2 && idx.getInt("lockedCount") == 2)
        check(rows.getJSONObject(1).getString("file") == "/pt-br/novela/Book/capitulo/100")
        val fallback = client(NovelSite.MATCHA) {
            """<a data-mn-fila="1" data-bloqueado="1" href="/pt-br/novela/Book/capitulo/2"><span>2</span></a>"""
        }.getChapters("Book", "Book", folder.root)
        check(fallback.getInt("lockedCount") == 1 && fallback.getJSONArray("chapters").length() == 0)
    }

    @Test fun novelManiaUsesPublicPageAndAbsolutePositions() {
        val c = client(NovelSite.NOVELMANIA) { path ->
            check(path == "/api/novels/teste/chapters?page=2&items=50&sort=asc")
            """{"success":true,"meta":{"page":2,"limit":50,"pages":7},"data":[
                {"title":" Sol ","slug":"volume-1-capitulo-51","publishedAt":"2026-12-10T12:00:00"}]}"""
        }
        val result = c.chaptersWithFallback("teste", "Teste", folder.root, "pt", 2)
        val ch = result.getJSONArray("chapters").getJSONObject(0)
        check(ch.getString("title") == "Sol" && ch.getString("date") == "2026-12-10")
        check(ch.getInt("index") == 50 && ch.getInt("number") == 51 && result.getInt("pages") == 7)
        check(ch.getString("file") == "/novels/teste/capitulos/volume-1-capitulo-51")
    }

    @Test fun ranobekiDoesNotMixLanguagesOrAcceptRussianFallback() {
        val c = client(NovelSite.RANOBEKI) { path ->
            val lang = path.split('/')[1]
            if (path.endsWith("/chapters")) {
                """<ol id="ch-list"><li data-title="глава 1"><a href="/$lang/series/luz/chapter-1">1</a></li></ol>"""
            } else """<a href="/$lang/series/luz" aria-label="Lúz"><h3>Lúz</h3></a>"""
        }
        val editions = listOf("pt", "en").map { lang ->
            val book = c.listNovels("luz", 1, lang).getJSONArray("items").getJSONObject(0)
            check(book.getString("id") == "$lang:luz")
            assertThrows(NovelAccessException::class.java) { c.getChapters("$lang:luz", "Lúz", folder.root, lang) }
            bookDirectory(folder.root, book)
        }
        check(editions.distinct().size == 2)
        assertThrows(IllegalArgumentException::class.java) { c.cacheName("pt:luz", "/en/series/luz/chapter-1") }
    }

    @Test fun novelFullSkipsLatestPanelAndUnrelatedChapters() {
        val c = client(NovelSite.NOVELFULL) {
            """<a href="/sky/chapter-20.html">Latest</a><ul class="list-chapter">
               <li><a href="/sky/chapter-1.html">First</a></li>
               <li><a href="/other/chapter-2.html">Unrelated</a></li></ul>
               <a href="/sky.html?page=3">3</a>"""
        }
        val index = c.getChapters("sky", "Sky", folder.root)
        check(index.getInt("pages") == 3 && index.getJSONArray("chapters").length() == 1)
        check(index.getJSONArray("chapters").getJSONObject(0).getString("title") == "First")
    }

    @Test fun freeWebNovelParsesPagedChapterFragmentsAndRemovesAds() {
        val c = client(NovelSite.FREEWEBNOVEL) { path ->
            when (path) {
                "/novel/sky?ajax=chapters&page=2&pageSize=100" -> JSONObject().put("code", 200).put("page", 2)
                    .put("pageSize", 100).put("totalPage", 4)
                    .put("html", """<li><a class="con" href="/novel/sky/chapter-101">Next</a></li>""").toString()
                "/novel/sky/chapter-101" -> """<p>Navigation</p><div id="article"><p>A &amp; B</p>
                    <div class="reader-ad-skip"><p>Ad</p></div><p>End</p></div>"""
                else -> error(path)
            }
        }
        val page = c.chaptersWithFallback("sky", "Sky", folder.root, "en", 2)
        val row = page.getJSONArray("chapters").getJSONObject(0)
        check(row.getInt("index") == 100 && page.getInt("pages") == 4)
        check(c.fetchChapterMarkdown("sky", row.getString("file"), "Sky", folder.root).second == "A & B\n\nEnd")
    }

    @Test fun catalogValidatesPathsAndCannotTreatAccessPagesAsChapters() {
        for (site in NovelSite.entries) {
            val id = if (site == NovelSite.RANOBEKI) "pt:book" else "book"
            val c = client(site) { "<p>Sign in to continue</p>" }
            for (bad in listOf("../other", "https://example.org/x", "/chapter/../", "/chapter/x/?p=1")) {
                assertThrows(IllegalArgumentException::class.java) { c.cacheName(id, bad) }
            }
            check(c.fetchCoverBytes("https://example.org/image.jpg") == null)
            val path = site.chapterPath(id, "1")
            assertThrows(NovelAccessException::class.java) {
                client(site, 403) { "" }.fetchChapterMarkdown(id, path, "Book", folder.root)
            }
            assertThrows(IllegalStateException::class.java) { c.fetchChapterMarkdown(id, path, "Book", folder.root) }
        }
    }

    @Test fun epubCoverIsReallyJpeg() {
        val png = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", png)
        val file = File(folder.root, "test.epub")
        EpubBuilder.build(file, "Book", "", "", listOf(EpubChapter("1", "Text")), png.toByteArray())
        ZipFile(file).use {
            val img = it.getInputStream(it.getEntry("OEBPS/cover.jpg")).readBytes()
            check(img[0].toInt() == -1 && img[1].toInt() == -40)
            check(ImageIO.read(img.inputStream()).width == 2)
        }
    }
}
