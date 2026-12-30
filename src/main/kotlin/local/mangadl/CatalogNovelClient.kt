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
import org.jsoup.nodes.Element
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer

private val slugPattern = Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,299}")
private fun validSlug(value: String) = slugPattern.matches(value) && ".." !in value

internal enum class NovelSite(val label: String, val host: String, val body: String) {
    NOVERA("NoveraNovels", "noveranovels.com.br", ".chapter-formatting"),
    MATCHA("MatchaNovels", "matchanovels.com", ".mn-lector"),
    NOVELMANIA("Novel Mania", "novelmania.com.br", ".rich-text-content"),
    RANOBEKI("Ranobeki", "ranobeki.com", "article.prose-reading"),
    NOVELFULL("NovelFull", "novelfull.com", "#chapter-content"),
    FREEWEBNOVEL("FreeWebNovel", "freewebnovel.com", "#article"),
    HENNOVEL("Hennovel Translations", "hennoveltranslations.com", ".episode-content");

    val origin = "https://$host"

    // The language is part of the Ranobeki identity, including for offline books.
    fun bookPath(id: String): String {
        if (this == RANOBEKI) {
            val locale = id.substringBefore(':')
            val slug = id.substringAfter(':', "")
            require(locale in setOf("en", "pt") && validSlug(slug)) { "Obra da Ranobeki inválida" }
            return "/$locale/series/$slug"
        }
        require(validSlug(id)) { "Obra inválida para $label" }
        return when (this) {
            NOVERA -> "/story/$id/"
            MATCHA -> "/pt-br/novela/$id"
            NOVELMANIA -> "/novels/$id"
            NOVELFULL -> "/$id.html"
            FREEWEBNOVEL -> "/novel/$id"
            HENNOVEL -> if (id.startsWith("archives_")) "/archives/novels/${id.removePrefix("archives_")}/" else "/novels/$id/"
            RANOBEKI -> error("Idioma ausente")
        }
    }

    fun chapterPath(id: String, slug: String): String {
        val book = bookPath(id)
        require(validSlug(slug)) { "Capítulo inválido para $label" }
        return when (this) {
            NOVERA -> "/chapter/$slug/"
            MATCHA -> "$book/capitulo/$slug"
            NOVELMANIA -> "$book/capitulos/$slug"
            RANOBEKI -> "$book/chapter-$slug"
            NOVELFULL -> "/$id/$slug.html"
            FREEWEBNOVEL -> "$book/chapter-$slug"
            HENNOVEL -> "/episodes/$slug/"
        }
    }

    fun chapterSlug(id: String, path: String): String? {
        val part = path.trimEnd('/').substringAfterLast('/')
        val slug = when (this) {
            RANOBEKI, FREEWEBNOVEL -> part.removePrefix("chapter-")
            NOVELFULL -> part.removeSuffix(".html")
            HENNOVEL -> part.takeIf { path.startsWith("/episodes/") && path.endsWith('/') }.orEmpty()
            else -> part
        }
        return slug.takeIf { validSlug(it) && chapterPath(id, it) == path }
    }

    fun allowsCover(link: String): Boolean {
        val u = link.toHttpUrlOrNull() ?: return false
        if (!u.isHttps || u.port != 443 || u.username.isNotEmpty() || u.password.isNotEmpty()) return false
        if (this == NOVELMANIA) return u.host == "assets.novelmania.com.br" && u.encodedPath.startsWith("/uploads/novel/")
        if (u.host != host) return false
        return when (this) {
            NOVERA -> u.encodedPath.startsWith("/wp-content/uploads/")
            MATCHA -> u.encodedPath.startsWith("/static/imagenes-portadas/")
            RANOBEKI -> u.encodedPath.startsWith("/covers/")
            NOVELFULL -> u.encodedPath.startsWith("/uploads/")
            FREEWEBNOVEL -> u.encodedPath.startsWith("/files/article/image/")
            HENNOVEL -> u.encodedPath.startsWith("/wp-content/uploads/")
            NOVELMANIA -> false
        }
    }
}

internal class CatalogNovelClient(
    context: CliMangaLoaderContext,
    private val site: NovelSite,
    private val http: OkHttpClient = context.httpClient,
) : NovelClient(context, site.name) {
    override val languages = when (site) {
        NovelSite.RANOBEKI -> setOf("en", "pt")
        NovelSite.NOVELFULL, NovelSite.FREEWEBNOVEL, NovelSite.HENNOVEL -> setOf("en")
        else -> setOf("pt")
    }

    private fun load(path: String): String = runBlocking {
        val request = Request.Builder().url(site.origin + path).build()
        context.downloadLimits.fetch(site.host, source) {
            http.newCall(request).execute().use { response ->
                when (response.code) {
                    401, 403 -> throw NovelAccessException("${site.label} pediu verificação ou login. Tente outra fonte.")
                    429 -> throw NovelRateLimitException("Limite de consultas de ${site.label} atingido. Tente mais tarde.")
                }
                check(response.isSuccessful) { "${site.label} retornou HTTP ${response.code}" }
                val html = response.body.string()
                if (response.request.url.host != site.host || html.contains("<title>Just a moment...", true)) {
                    throw NovelAccessException("Acesso indisponível em ${site.label}. Tente outra fonte.")
                }
                html
            }
        }
    }

    private fun document(path: String) = Jsoup.parse(load(path), site.origin + path)

    private fun searchPath(query: String, page: Int, lang: String): String {
        val path = when (site) {
            NovelSite.NOVERA -> "/explorar/"
            NovelSite.MATCHA -> "/pt-br/explorar"
            NovelSite.NOVELMANIA -> "/novels"
            NovelSite.RANOBEKI -> return "/$lang/"
            NovelSite.NOVELFULL -> if (query.isEmpty()) "/" else "/search"
            NovelSite.FREEWEBNOVEL -> if (query.isEmpty()) "/home" else "/search"
            NovelSite.HENNOVEL -> return "/"
        }
        val url = (site.origin + path).toHttpUrl().newBuilder()
        val key = if (path == "/search") "keyword" else "q"
        if (query.isNotEmpty()) url.addQueryParameter(key, query)
        if (page > 1) url.addQueryParameter(pageKey, page.toString())
        return url.build().toString().removePrefix(site.origin)
    }

    private val pageKey get() = if (site == NovelSite.NOVERA) "pg" else "page"

    override fun listNovels(query: String, page: Int, lang: String): JSONObject {
        require(lang == "en" || lang == "pt")
        val locale = when (site) {
            NovelSite.RANOBEKI -> lang
            NovelSite.NOVELFULL, NovelSite.FREEWEBNOVEL -> "en"
            NovelSite.HENNOVEL -> "en"
            else -> "pt"
        }
        val q = query.trim()
        val doc = document(searchPath(q, page, locale))
        if (site == NovelSite.HENNOVEL) {
            val items = JSONArray()
            val filter = normalize(q)
            for (card in doc.select(".hr-book")) {
                val link = card.selectFirst(".hr-book-top h3 a[href]") ?: continue
                val path = link.localPath(site) ?: continue
                val slug = path.trimEnd('/').substringAfterLast('/')
                val id = if (path.startsWith("/archives/novels/")) "archives_$slug" else slug
                if (!validSlug(slug) || path.trimEnd('/') != site.bookPath(id).trimEnd('/')) continue
                val title = link.text().trim()
                if (title.isBlank() || (filter.isNotEmpty() && !normalize(title).contains(filter))) continue
                val img = card.selectFirst(".hr-book-top img")
                val genres = card.select(".genre, a[href*=/genre/]").eachText()
                items.put(novelRecord(id, title, source).put("lang", "en")
                    .put("publicUrl", site.origin + site.bookPath(id))
                    .put("coverUrl", img?.absUrl("src")?.takeIf(site::allowsCover).orEmpty())
                    .put("chapterCount", 0).put("genre", genres.joinToString(", ")).put("tags", JSONArray(genres)))
            }
            return JSONObject().put("items", items).put("hasMore", false)
        }
        val selector = when (site) {
            NovelSite.NOVERA -> ".nh-explore-card h2 a[href]"
            NovelSite.MATCHA -> "article a[data-mn-tarjeta-portada][href]"
            NovelSite.NOVELMANIA -> "a[href^=/novels/]:has(img[alt])"
            NovelSite.RANOBEKI -> "a[href*=/$locale/series/][aria-label]:has(h3)"
            NovelSite.NOVELFULL -> if (q.isEmpty()) ".index-intro .item a[href]" else "h3.truyen-title a[href]"
            NovelSite.FREEWEBNOVEL -> if (q.isEmpty()) ".home-rec-item .tit a[href]" else ".con .tit a[href]"
            NovelSite.HENNOVEL -> error("handled above")
        }
        val items = JSONArray()
        val seen = mutableSetOf<String>()
        val filter = normalize(q)
        for (link in doc.select(selector)) {
            val path = link.localPath(site) ?: continue
            if (site == NovelSite.HENNOVEL && q.isNotEmpty() && !normalize("${link.text()} ${doc.title()}").contains(normalize(q))) continue
            val slug = path.trimEnd('/').substringAfterLast('/').let {
                if (site == NovelSite.NOVELFULL) it.removeSuffix(".html") else it
            }
            if (!validSlug(slug)) continue
            val id = if (site == NovelSite.RANOBEKI) "$locale:$slug" else slug
            if (path.trimEnd('/') != site.bookPath(id).trimEnd('/') || !seen.add(id)) continue
            val row = when (site) {
                NovelSite.MATCHA, NovelSite.NOVERA -> link.closest("article")
                NovelSite.NOVELFULL -> link.closest(".row, .item")
                NovelSite.FREEWEBNOVEL -> link.closest(".con, .home-rec-item")
                NovelSite.HENNOVEL -> link.closest(".single-novels")
                else -> link
            } ?: link
            val img = row.selectFirst("img")
            val title = when (site) {
                NovelSite.NOVELMANIA -> img?.attr("alt").orEmpty()
                NovelSite.HENNOVEL -> doc.selectFirst("h1")?.text().orEmpty()
                NovelSite.RANOBEKI, NovelSite.MATCHA -> link.attr("aria-label")
                else -> link.attr("title")
            }.ifBlank { link.text() }.trim()
            if (title.isEmpty()) continue
            if (site == NovelSite.RANOBEKI && !normalize("$title $slug").contains(filter)) continue
            val url = if (site == NovelSite.HENNOVEL) doc.selectFirst(".novel-content img")?.absUrl("src").orEmpty() else img?.absUrl("src").orEmpty()
            val cover = if (site == NovelSite.MATCHA) url.toHttpUrlOrNull()?.queryParameter("url") ?: url else url
            val genres = row.select(".nh-ranking-genres, a[href*=/genre/]").eachText()
            val author = if (site == NovelSite.NOVELMANIA) link.nextElementSibling()?.text() else row.selectFirst(".author")?.text()
            val count = row.selectFirst(".nh-card-chapters, [data-mn-tarjeta-caps]")?.text()
                ?.filter(Char::isDigit)?.toIntOrNull()
            items.put(novelRecord(id, title, source).put("lang", locale)
                .put("publicUrl", site.origin + site.bookPath(id))
                .put("coverUrl", cover.takeIf(site::allowsCover).orEmpty())
                .put("author", author.orEmpty()).put("genre", genres.joinToString(", "))
                .put("tags", JSONArray(genres)).put("chapterCount", count ?: 0)
                .put("isAdult", row.text().contains("18+")))
        }
        if (q.isEmpty() && items.length() == 0) error("Não foi possível ler o catálogo de ${site.label}.")
        val more = items.length() > 0 && doc.select("a[href*=$pageKey=]").any {
            it.absUrl("href").toHttpUrlOrNull()?.queryParameter(pageKey) == (page + 1).toString()
        }
        return JSONObject().put("items", items).put("hasMore", more)
    }

    override fun getChapters(novelId: String, novelTitle: String, rootDownloadsDir: File, lang: String) =
        chapterPage(novelId, novelTitle, rootDownloadsDir, lang, 1)

    override fun chapterPage(id: String, title: String, root: File, lang: String, page: Int): JSONObject {
        val index = NovelIndex(site, id, page, ::load).read()
        val dir = cacheDir(root, id, title)
        val chapters = JSONArray()
        index.entries.forEachIndexed { i, ch ->
            val position = index.offset + i
            val cached = File(dir, cacheName(id, ch.path))
            chapters.put(JSONObject().put("id", ch.slug).put("title", ch.title)
                .put("file", ch.path).put("date", ch.date)
                .put("index", position).put("number", position + 1)
                .put("downloaded", cached.isFile && cached.length() > 0))
        }
        check(chapters.length() > 0 || index.locked > 0) { "Nenhum capítulo identificado em ${site.label}." }
        return JSONObject().put("chapters", chapters).put("lockedCount", index.locked)
            .put("page", page).put("pages", index.pages)
    }

    override fun cacheName(novelId: String, file: String): String {
        require(site.chapterSlug(novelId, file) != null) { "Capítulo inválido para ${site.label}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.toByteArray())
        return java.util.HexFormat.of().formatHex(digest, 0, 12) + ".md"
    }

    override fun fetchChapter(novelId: String, file: String): String {
        val doc = document(file)
        if (site == NovelSite.NOVERA) doc.checkStory(site, novelId)
        if (site == NovelSite.RANOBEKI) doc.checkTranslation(novelId)
        val body = doc.selectFirst(site.body)
            ?: throw NovelAccessException("Capítulo indisponível para leitura pública em ${site.label}.")
        body.select("script, style, [hidden], .reader-ad-skip, .adsbygoogle, .chapter-tools").remove()
        val text = body.select("p").eachText().joinToString("\n\n")
        if (text.isBlank()) throw NovelAccessException("${site.label} não retornou texto para esse capítulo.")
        return text
    }

    override fun fetchCoverBytes(coverUrl: String): ByteArray? =
        if (site.allowsCover(coverUrl)) super.fetchCoverBytes(coverUrl) else null

    private fun normalize(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace('-', ' ')
}

internal fun Element.localPath(site: NovelSite): String? {
    val url = absUrl("href").toHttpUrlOrNull() ?: return null
    return url.encodedPath.takeIf { url.host == site.host && url.isHttps && url.port == 443 }
}

internal fun Document.checkStory(site: NovelSite, id: String) {
    check(selectFirst(".chapter-index__back-link")?.localPath(site) == site.bookPath(id)) {
        "A NoveraNovels não confirmou a obra deste capítulo."
    }
}

internal fun Document.checkTranslation(id: String) {
    val sample = selectFirst("#ch-list li[data-title]")?.attr("data-title")
        ?: select("h1, article.prose-reading p").text().take(700)
    val letters = sample.count(Char::isLetter)
    if (sample.count { it in '\u0400'..'\u04ff' } > letters / 2) {
        val lang = if (id.startsWith("pt:")) "português" else "inglês"
        throw NovelAccessException("A Ranobeki devolveu texto em russo para esta obra em $lang. Tente outra fonte.")
    }
}
