package local.mangadl

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File

class WebnovelClient(
    context: CliMangaLoaderContext,
    private val http: OkHttpClient = context.httpClient,
) : NovelClient(context, "WEBNOVEL") {
    override val languages = setOf("en", "pt")
    private val base = "https://www.webnovel.com"
    private val bookId = Regex("[0-9]{1,22}")
    private val bookPath = Regex("""/(pt/)?book/(?:[^/]+_)?([0-9]{1,22})(?:/catalog)?/?""")
    private val chapterPath = Regex("""/(?:pt/)?book/(?:[^/?#\\]+_)?([0-9]{1,22})/(?:[^/?#\\]+_)?([0-9]{1,22})""")

    // Reading a chapter and then selecting it for EPUB should not require two requests.
    private val recent = object : LinkedHashMap<String, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 8
    }

    private fun load(path: String): Document = runBlocking {
        val request = Request.Builder().url(base + path).build()
        context.downloadLimits.fetch(request.url.host, source) {
            http.newCall(request).execute().use { response ->
                when (response.code) {
                    401, 403 -> throw NovelAccessException("A Webnovel pediu verificação. Abra a obra no site ou tente mais tarde.")
                    429 -> throw NovelRateLimitException("Limite de consultas da Webnovel atingido. Tente mais tarde.")
                }
                check(response.isSuccessful) { "Webnovel retornou HTTP ${response.code}" }
                Jsoup.parse(response.body.byteStream(), "UTF-8", response.request.url.toString())
            }
        }
    }

    private fun prefix(lang: String) = if (lang == "pt") "/pt" else ""

    private fun novel(id: String, title: String, lang: String) =
        novelRecord(id, title, source).put("lang", lang)
            .put("publicUrl", "$base${prefix(lang)}/book/$id")
            .put("coverUrl", "https://book-pic.webnovel.com/bookcover/$id?imageMogr2/thumbnail/600x")

    private fun catalog(id: String, lang: String): Document {
        require(bookId.matches(id)) { "ID da Webnovel inválido" }
        return load("${prefix(lang)}/book/$id/catalog")
    }

    override fun listNovels(query: String, page: Int, lang: String): JSONObject {
        val q = query.trim()
        val items = JSONArray()
        val result = JSONObject().put("items", items)
        val link = q.toHttpUrlOrNull()
        if (link != null || q.matches(Regex("[0-9]{15,22}"))) {
            val match = link?.takeIf { it.host in setOf("www.webnovel.com", "webnovel.com", "m.webnovel.com") }
                ?.let { bookPath.matchEntire(it.encodedPath) }
            require(link == null || match != null) { "Cole o link de uma novel da Webnovel." }
            val id = match?.groupValues?.get(2) ?: q
            val locale = if (match == null) lang else if (match.groupValues[1].isBlank()) "en" else "pt"
            val doc = catalog(id, locale)
            val title = doc.selectFirst("h1")?.text() ?: error("Obra não encontrada na Webnovel")
            items.put(novel(id, title, locale).put("author", author(doc))
                .put("chapterCount", doc.select("li[data-cid]").size))
            return result
        }

        val seen = mutableSetOf<String>()
        if (q.isEmpty()) {
            val doc = load("${prefix(lang)}/")
            for (a in doc.select("a[href*=/book/]:has(img[alt])")) {
                val path = a.absUrl("href").toHttpUrlOrNull()?.encodedPath ?: continue
                val id = bookPath.matchEntire(path)?.groupValues?.get(2) ?: continue
                val title = a.attr("title").ifBlank { a.select("img").attr("alt") }
                if (title.isNotBlank() && seen.add(id)) items.put(novel(id, title, lang))
            }
            check(items.length() > 0) { "A Webnovel não retornou destaques." }
            return result
        }

        val url = "$base${prefix(lang)}/search".toHttpUrl().newBuilder().addQueryParameter("keywords", q)
        if (page > 1) url.addQueryParameter("pageIndex", page.toString())
        val doc = load(url.build().toString().removePrefix(base))
        for (row in doc.select(".j_result_wrap li")) {
            val a = row.selectFirst("h3 a[data-bookid][href*=/book/]") ?: continue
            val id = a.attr("data-bookid")
            if (!bookId.matches(id) || !seen.add(id)) continue
            val tags = row.select(".g_tags a").eachText()
            items.put(novel(id, a.text(), lang).put("tags", JSONArray(tags))
                .put("genre", tags.firstOrNull().orEmpty())
                .put("description", row.select("p.ells").text()))
        }
        val hasMore = doc.select("script").any { it.data().contains("g_data.isLast=\"0\"") }
        return result.put("hasMore", seen.isNotEmpty() && hasMore)
    }

    private fun author(doc: Document) = doc.selectFirst("address strong + span, address strong + a")?.text().orEmpty()

    override fun getChapters(novelId: String, novelTitle: String, rootDownloadsDir: File, lang: String): JSONObject {
        val doc = catalog(novelId, lang)
        val dir = cacheDir(rootDownloadsDir, novelId, novelTitle)
        val chapters = JSONArray()
        val seen = mutableSetOf<String>()
        var locked = 0
        for (row in doc.select("li[data-cid]")) {
            val id = row.attr("data-cid")
            val a = row.selectFirst("a[href]") ?: continue
            val path = a.absUrl("href").toHttpUrlOrNull()?.encodedPath ?: continue
            val match = chapterPath.matchEntire(path) ?: continue
            if (match.groupValues[1] != novelId || match.groupValues[2] != id || !seen.add(id)) continue
            if (row.select("use").any { it.attr("xlink:href") == "#i-lock" || it.attr("href") == "#i-lock" }) {
                locked++
                continue
            }
            val cached = File(dir, cacheName(novelId, path))
            chapters.put(JSONObject().put("index", chapters.length()).put("id", id)
                // A prologue may precede chapter 1. File names must use distinct list positions.
                .put("number", chapters.length() + 1)
                .put("title", a.attr("title").ifBlank { a.select("strong").text() })
                .put("file", path).put("date", a.select("small").text())
                .put("downloaded", cached.isFile && cached.length() > 0))
        }
        check(seen.isNotEmpty()) { "Não foi possível identificar capítulos no índice da Webnovel." }
        return JSONObject().put("chapters", chapters).put("lockedCount", locked).put("author", author(doc))
    }

    // Only follow a chapter path for this book. Use its stable numeric ID for the cache.
    private fun chapterId(novelId: String, file: String): String {
        val match = chapterPath.matchEntire(file)
        require(match != null && match.groupValues[1] == novelId) { "Capítulo inválido para esta obra da Webnovel" }
        return match.groupValues[2]
    }

    override fun cacheName(novelId: String, file: String) = "${chapterId(novelId, file)}.md"

    override fun fetchChapter(novelId: String, file: String): String {
        val id = chapterId(novelId, file)
        val key = "$novelId:$id"
        synchronized(recent) { recent[key]?.let { return it } }
        val body = load(file).selectFirst(".chapter_content[data-cid=$id]")
            ?: throw NovelAccessException("Capítulo indisponível na Webnovel.")
        if (body.attr("data-islock") != "0") throw NovelAccessException("Capítulo bloqueado na Webnovel.")
        val text = body.select(".cha-words .cha-paragraph p").eachText().joinToString("\n\n")
        if (text.isBlank()) throw NovelAccessException("A Webnovel não retornou o texto do capítulo.")
        synchronized(recent) { recent[key] = text }
        return text
    }

    override fun fetchCoverBytes(coverUrl: String): ByteArray? {
        val url = coverUrl.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.host != "book-pic.webnovel.com" || !url.encodedPath.startsWith("/bookcover/")) return null
        return super.fetchCoverBytes(coverUrl)
    }
}
