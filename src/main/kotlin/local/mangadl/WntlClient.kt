package local.mangadl

import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

class WntlClient(private val context: CliMangaLoaderContext) {
    private val baseUrl = "https://wntl.net"
    @Volatile private var cachedNovels: JSONArray? = null
    @Volatile private var cachedAt: Long = 0L

    fun listNovels(query: String = ""): JSONArray {
        val all = fetchNovelsCached()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return all

        val filtered = JSONArray()
        for (i in 0 until all.length()) {
            val n = all.optJSONObject(i) ?: continue
            val hay = "${n.optString("id")} ${n.optString("title")} ${n.optString("altTitle")} ${n.optString("author")} ${n.optString("genre")}".lowercase()
            if (hay.contains(q)) filtered.put(n)
        }
        return filtered
    }

    private fun fetchNovelsCached(): JSONArray {
        val now = System.currentTimeMillis()
        val existing = cachedNovels
        if (existing != null && now - cachedAt < 5 * 60_000L) {
            return existing
        }

        val req = Request.Builder()
            .url("$baseUrl/api/novels")
            .header("User-Agent", context.getDefaultUserAgent())
            .build()

        context.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("WNTL /api/novels retornou HTTP ${resp.code}")
            }
            val root = JSONObject(resp.body.string())
            val rawArr = root.optJSONArray("novels") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until rawArr.length()) {
                val n = rawArr.optJSONObject(i) ?: continue
                val coverPath = n.optString("cover", "")
                val fullCover = if (coverPath.startsWith("http")) coverPath else if (coverPath.isNotBlank()) "$baseUrl$coverPath" else ""
                out.put(
                    JSONObject()
                        .put("id", n.optString("id", ""))
                        .put("title", n.optString("title", "Sem título"))
                        .put("altTitle", n.optString("alternate-title", ""))
                        .put("author", n.optString("author", ""))
                        .put("coverUrl", fullCover)
                        .put("description", n.optString("description", ""))
                        .put("genre", n.optString("genre", ""))
                        .put("tags", n.opt("tags"))
                        .put("isAdult", n.optBoolean("adult") || n.optBoolean("isAdult") || n.optBoolean("nsfw"))
                        .put("contentRating", n.optString("contentRating", n.optString("content_rating")))
                        .put("status", n.optString("status", ""))
                        .put("chapterCount", n.optInt("chapterCount", 0))
                        .put("publicUrl", "$baseUrl/series/${n.optString("id", "")}")
                        .put("source", "WNTL"),
                )
            }
            cachedNovels = out
            cachedAt = now
            return out
        }
    }

    fun getChapters(novelId: String, novelTitle: String, rootDownloadsDir: File): JSONArray {
        val encId = URLEncoder.encode(novelId, Charsets.UTF_8)
        val req = Request.Builder()
            .url("$baseUrl/api/chapters/$encId")
            .header("User-Agent", context.getDefaultUserAgent())
            .build()

        val cacheDir = File(bookDirectory(rootDownloadsDir, novelRecord(novelId, novelTitle)), ".novel_cache")

        context.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("WNTL /api/chapters/$novelId retornou HTTP ${resp.code}")
            }
            val root = JSONObject(resp.body.string())
            val rawArr = root.optJSONArray("chapters") ?: JSONArray()
            val out = JSONArray()
            for (i in 0 until rawArr.length()) {
                val ch = rawArr.optJSONObject(i) ?: continue
                val file = ch.optString("file", "")
                val cached = file.isNotBlank() && File(cacheDir, sanitizeFileName(file)).let { it.exists() && it.length() > 0L }
                out.put(
                    JSONObject()
                        .put("index", i)
                        .put("id", ch.optString("id", "${i + 1}"))
                        .put("number", ch.optDouble("number", (i + 1).toDouble()))
                        .put("title", ch.optString("title", "Chapter ${i + 1}"))
                        .put("file", file)
                        .put("date", ch.optString("date", ""))
                        .put("status", ch.optString("status", "published"))
                        .put("downloaded", cached),
                )
            }
            return out
        }
    }

    fun fetchChapterMarkdown(novelId: String, file: String, novelTitle: String, rootDownloadsDir: File): Pair<String, String> {
        val cacheDir = File(bookDirectory(rootDownloadsDir, novelRecord(novelId, novelTitle)), ".novel_cache")
        val cachedFile = File(cacheDir, sanitizeFileName(file))
        if (cachedFile.exists() && cachedFile.length() > 0L) {
            return "local" to cachedFile.readText(Charsets.UTF_8)
        }

        val encId = URLEncoder.encode(novelId, Charsets.UTF_8)
        val encFile = URLEncoder.encode(file, Charsets.UTF_8)
        val req = Request.Builder()
            .url("$baseUrl/api/chapter-content/$encId/$encFile")
            .header("User-Agent", context.getDefaultUserAgent())
            .header("Referer", "$baseUrl/series/$encId")
            .build()

        context.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("WNTL /api/chapter-content/$novelId/$file retornou HTTP ${resp.code}")
            }
            val text = resp.body.string()
            return "online" to text
        }
    }

    fun fetchCoverBytes(coverUrl: String): ByteArray? {
        if (coverUrl.isBlank()) return null
        return try {
            val req = Request.Builder()
                .url(coverUrl)
                .header("User-Agent", context.getDefaultUserAgent())
                .build()
            context.httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body.bytes() else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
