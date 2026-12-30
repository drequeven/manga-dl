package local.mangadl

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/** Read one public index page at a time. A long novel can have dozens of pages. */
internal class NovelIndex(
    private val site: NovelSite,
    private val id: String,
    private val page: Int,
    private val load: (String) -> String,
) {
    data class Entry(val slug: String, val path: String, val title: String, val date: String)
    private val book = site.bookPath(id)
    private val seen = mutableSetOf<String>()
    val entries = mutableListOf<Entry>()
    var offset = 0
        private set
    var pages = 1
        private set
    var locked = 0
        private set

    fun read(): NovelIndex {
        require(page in 1..10000) { "Página inválida" }
        when (site) {
            NovelSite.NOVERA -> novera()
            NovelSite.MATCHA -> matcha()
            NovelSite.NOVELMANIA -> novelMania()
            NovelSite.RANOBEKI -> ranobeki()
            NovelSite.NOVELFULL -> novelFull()
            NovelSite.FREEWEBNOVEL -> freeWebNovel()
            NovelSite.HENNOVEL -> henNovel()
        }
        return this
    }

    private fun document(path: String) = Jsoup.parse(load(path), site.origin + path)

    private fun add(path: String?, title: String, date: String = "", blocked: Boolean = false) {
        if (path == null) return
        val slug = site.chapterSlug(id, path) ?: return
        if (!seen.add(slug)) return
        if (blocked) locked++
        else entries.add(Entry(slug, path, title.trim().ifEmpty { slug }, date))
    }

    private fun novera() {
        require(page == 1)
        val first = document(book).selectFirst("a.nv-story-btn[href*=/chapter/]")?.localPath(site)
        check(first != null && site.chapterSlug(id, first) != null) { "A NoveraNovels não informou o primeiro capítulo." }
        // The story page only shows recent releases. The reader includes the full index.
        val reader = document(first)
        reader.checkStory(site, id)
        for (a in reader.select("#chapter-index-list a[href]")) {
            add(a.localPath(site), a.text(), blocked = a.closest(".locked, ._locked") != null)
        }
    }

    private fun matcha() {
        require(page == 1)
        val doc = document(book)
        // Only the initial 25 rows are rendered. Read the public chapter table as data, never execute scripts.
        val payload = buildString {
            for (script in doc.select("script:not([src])")) {
                val data = script.data().trim()
                if (!data.startsWith("self.__next_f.push([1,")) continue
                val part = runCatching { JSONArray(JSONTokener(data.substringAfter("push("))).optString(1) }.getOrNull()
                if (part != null) append(part)
            }
        }
        val marker = "\"slug\":\"$id\",\"capitulos\":"
        if (marker in payload) {
            val rows = JSONArray(JSONTokener(payload.substringAfter(marker)))
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val number = row.getString(0)
                add(site.chapterPath(id, number), "Capítulo $number", row.optString(1), row.optBoolean(2, true))
            }
        } else {
            for (a in doc.select("a[data-mn-fila][href]")) {
                add(a.localPath(site), a.selectFirst("span")?.text().orEmpty(), blocked = a.attr("data-bloqueado") != "0")
            }
        }
    }

    private fun novelMania() {
        val json = JSONObject(load("/api/novels/$id/chapters?page=$page&items=50&sort=asc"))
        val meta = json.getJSONObject("meta")
        check(json.getBoolean("success") && meta.getInt("page") == page) { "Página indisponível na Novel Mania." }
        offset = (page - 1) * meta.getInt("limit")
        pages = meta.getInt("pages")
        val list = json.getJSONArray("data")
        for (i in 0 until list.length()) {
            val row = list.getJSONObject(i)
            val title = row.optString("title").ifBlank { row.optString("longTitle") }
            add(site.chapterPath(id, row.getString("slug")), title, row.optString("publishedAt").substringBefore('T'),
                row.optBoolean("locked"))
        }
    }

    private fun paged(path: String, size: Int): Document {
        val doc = document(if (page == 1) path else "$path?page=$page")
        offset = (page - 1) * size
        pages = doc.select("a[href*=page=]").mapNotNull { a ->
            val url = a.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (url.host == site.host && url.encodedPath == path) url.queryParameter("page")?.toIntOrNull() else null
        }.maxOrNull()?.coerceIn(page, 10000) ?: page
        return doc
    }

    private fun ranobeki() {
        val doc = paged("$book/chapters", 100)
        doc.checkTranslation(id)
        for (a in doc.select("#ch-list li a[href]")) {
            val title = a.selectFirst("span.truncate")?.text() ?: a.parent()?.attr("data-title").orEmpty()
            add(a.localPath(site), title)
        }
    }

    private fun novelFull() {
        for (a in paged(book, 50).select("ul.list-chapter a[href]")) add(a.localPath(site), a.text())
    }

    private fun freeWebNovel() {
        val json = JSONObject(load("$book?ajax=chapters&page=$page&pageSize=100"))
        check(json.getInt("code") == 200 && json.getInt("page") == page) { "Página indisponível na FreeWebNovel." }
        offset = (page - 1) * json.getInt("pageSize")
        pages = json.getInt("totalPage")
        val doc = Jsoup.parseBodyFragment(json.getString("html"), site.origin + book)
        for (a in doc.select("li a.con[href]")) add(a.localPath(site), a.text())
    }

    private fun henNovel() {
        require(page == 1) { "Página indisponível na Hennovel Translations." }
        val doc = document(book)
        check(doc.selectFirst("link[rel=canonical]")?.attr("href")?.trimEnd('/') == site.origin + book.trimEnd('/')) {
            "A Hennovel Translations não confirmou esta obra."
        }
        for (a in doc.select(".episode-list2 a[href*=/episodes/]").asReversed()) {
            val date = a.parent()?.selectFirst(".episode-time-single")?.text().orEmpty()
            add(a.localPath(site), a.text(), date)
        }
    }
}
