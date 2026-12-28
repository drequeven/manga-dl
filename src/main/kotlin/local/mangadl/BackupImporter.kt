package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

object BackupImporter {
    private val cacheFile = File("futon-backup-cache.json")

    fun loadCached(): JSONObject {
        if (!cacheFile.exists()) {
            return emptyBackup()
        }
        return try {
            JSONObject(cacheFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            emptyBackup()
        }
    }

    fun importZip(zipBytes: ByteArray): JSONObject {
        var categoriesArr = JSONArray()
        var favouritesArr = JSONArray()
        var historyArr = JSONArray()
        var recognized = false

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val key = entry.name.substringAfterLast('/').removeSuffix(".json").lowercase()
                    if (key == "categories" || key == "favourites" || key == "history") {
                        val text = zis.readBytes().toString(Charsets.UTF_8).trim()
                        require(text.startsWith("[")) { "Seção do backup inválida." }
                        if (key == "favourites" || key == "history") recognized = true
                        when (key) {
                            "categories" -> categoriesArr = JSONArray(text)
                            "favourites" -> favouritesArr = JSONArray(text)
                            "history" -> historyArr = JSONArray(text)
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        require(recognized) { "O arquivo não contém histórico ou favoritos do Futon." }
        val categoryTitles = mutableMapOf<Long, String>()
        val categoriesOut = JSONArray()
        for (i in 0 until categoriesArr.length()) {
            val cat = categoriesArr.optJSONObject(i) ?: continue
            val id = cat.optLong("category_id", -1L)
            val title = cat.optString("title", "Categoria $id")
            if (id >= 0) {
                categoryTitles[id] = title
                categoriesOut.put(
                    JSONObject()
                        .put("id", id)
                        .put("title", title)
                        .put("sortKey", cat.optInt("sort_key", i)),
                )
            }
        }

        val itemsByKey = linkedMapOf<String, JSONObject>()

        fun upsertManga(mangaObj: JSONObject): JSONObject {
            val source = mangaObj.optString("source", "")
            val url = mangaObj.optString("url", "")
            val id = mangaObj.opt("id")?.toString() ?: "0"
            val mapKey = source + "::" + (id.takeUnless { it == "0" || it.isBlank() } ?: url)
            return itemsByKey.getOrPut(mapKey) {
                JSONObject()
                    .put("id", id)
                    .put("title", mangaObj.optString("title", "Sem título"))
                    .put("altTitle", mangaObj.optString("alt_title", ""))
                    .put("url", url)
                    .put("publicUrl", mangaObj.optString("public_url", ""))
                    .put("coverUrl", mangaObj.optString("large_cover_url", "").ifBlank { mangaObj.optString("cover_url", "") })
                    .put("source", source)
                    .put("authors", mangaObj.optString("author", ""))
                    .put("state", mangaObj.optString("state", ""))
                    .put("contentRating", mangaObj.optString("content_rating", mangaObj.optString("contentRating")))
                    .put("isNsfw", mangaObj.optBoolean("is_nsfw") || mangaObj.optBoolean("isNsfw"))
                    .put("tags", mangaObj.opt("tags"))
                    .put("categoryIds", JSONArray())
                    .put("categoryNames", JSONArray())
                    .put("inHistory", false)
                    .put("isFavourite", false)
                    .put("progressPercent", -1.0)
                    .put("updatedAt", 0L)
            }
        }

        for (i in 0 until favouritesArr.length()) {
            val fav = favouritesArr.optJSONObject(i) ?: continue
            val mangaObj = fav.optJSONObject("manga") ?: continue
            val item = upsertManga(mangaObj)
            item.put("isFavourite", true)
            val catId = fav.optLong("category_id", -1L)
            if (catId >= 0) {
                val catIds = item.getJSONArray("categoryIds")
                var exists = false
                for (j in 0 until catIds.length()) {
                    if (catIds.optLong(j) == catId) {
                        exists = true
                        break
                    }
                }
                if (!exists) {
                    catIds.put(catId)
                    item.getJSONArray("categoryNames").put(categoryTitles[catId] ?: "Cat #$catId")
                }
            }
            val createdAt = fav.optLong("created_at", 0L)
            if (createdAt > item.optLong("updatedAt", 0L)) {
                item.put("updatedAt", createdAt)
            }
        }

        for (i in 0 until historyArr.length()) {
            val hist = historyArr.optJSONObject(i) ?: continue
            val mangaObj = hist.optJSONObject("manga") ?: continue
            val item = upsertManga(mangaObj)
            item.put("inHistory", true)
            item.put("progressPercent", hist.optDouble("percent", -1.0))
            val updatedAt = hist.optLong("updated_at", 0L)
            if (updatedAt > item.optLong("updatedAt", 0L)) {
                item.put("updatedAt", updatedAt)
            }
        }

        val itemsArray = JSONArray()
        itemsByKey.values
            .sortedByDescending { it.optLong("updatedAt", 0L) }
            .forEach { itemsArray.put(it) }

        val result = JSONObject()
            .put("importedAt", System.currentTimeMillis())
            .put("categories", categoriesOut)
            .put("items", itemsArray)

        cacheFile.writeSafely(result.toString(2))
        return result
    }

    private fun emptyBackup(): JSONObject = JSONObject()
        .put("importedAt", 0L)
        .put("categories", JSONArray())
        .put("items", JSONArray())
}
