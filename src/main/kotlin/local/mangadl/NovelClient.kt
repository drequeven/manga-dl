package local.mangadl

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

open class NovelAccessException(message: String) : IllegalStateException(message)
/** Temporary: the same request may work after a pause. */
class NovelRateLimitException(message: String) : NovelAccessException(message)

abstract class NovelClient(protected val context: CliMangaLoaderContext, val source: String) {
    open val languages: Set<String> = setOf("en")
    abstract fun listNovels(query: String = "", page: Int = 1, lang: String = "en"): JSONObject
    abstract fun getChapters(novelId: String, novelTitle: String, rootDownloadsDir: File, lang: String = "en"): JSONObject
    protected abstract fun fetchChapter(novelId: String, file: String): String

    internal fun cacheDir(root: File, id: String, title: String) =
        File(bookDirectory(root, novelRecord(id, title, source)), ".novel_cache")

    open fun cacheName(novelId: String, file: String): String = sanitizeFileName(file)

    // Keep the selection across queue cleanup. Only chapters with text on disk can be read offline.
    @Synchronized
    internal fun rememberSelection(dir: File, id: String, chapters: List<JSONObject>) {
        val index = File(dir, ".chapters.json")
        val rows = if (index.isFile) JSONObject(index.readText()) else JSONObject()
        for (ch in chapters) rows.put(cacheName(id, ch.getString("file")), ch)
        index.writeSafely(rows.toString())
    }

    internal open fun chapterPage(id: String, title: String, root: File, lang: String, page: Int): JSONObject {
        require(page == 1) { "Página inválida" }
        return getChapters(id, title, root, lang)
    }

    fun chaptersWithFallback(id: String, title: String, root: File, lang: String, page: Int = 1): JSONObject {
        if (page != 1) return chapterPage(id, title, root, lang, page)
        try {
            return getChapters(id, title, root, lang)
        } catch (e: Exception) {
            if (e !is java.io.IOException && e !is IllegalStateException) throw e
            val dir = cacheDir(root, id, title)
            val index = File(dir, ".chapters.json")
            if (!index.isFile) throw e
            val rows = JSONObject(index.readText())
            val saved = rows.keySet().map { rows.getJSONObject(it) }.filter {
                val file = File(dir, cacheName(id, it.getString("file")))
                file.isFile && file.length() > 0
            }.sortedBy { it.optInt("index") }
            if (saved.isEmpty()) throw e
            val chapters = JSONArray()
            saved.forEach { chapters.put(it.put("downloaded", true)) }
            return JSONObject().put("chapters", chapters).put("offline", true)
        }
    }

    fun fetchChapterMarkdown(novelId: String, file: String, novelTitle: String, rootDownloadsDir: File): Pair<String, String> {
        val name = cacheName(novelId, file)
        val cached = File(cacheDir(rootDownloadsDir, novelId, novelTitle), name)
        if (cached.isFile && cached.length() > 0) return "local" to cached.readText(Charsets.UTF_8)
        return "online" to fetchChapter(novelId, file)
    }

    open fun fetchCoverBytes(coverUrl: String): ByteArray? {
        if (coverUrl.isBlank()) return null
        return try {
            val req = Request.Builder()
                .url(coverUrl)
                .header("User-Agent", context.getDefaultUserAgent())
                .build()
            runBlocking {
                context.downloadLimits.fetch(req.url.host, source) {
                    context.httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body.bytes() else null
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
