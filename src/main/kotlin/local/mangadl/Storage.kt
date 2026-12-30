package local.mangadl

import org.json.JSONObject
import org.koitharu.kotatsu.parsers.model.Manga
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.security.MessageDigest

// Same filesystem. If atomic replacement isn't supported, leave the old file intact.
fun File.publishTo(target: File) {
    Files.move(toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

fun File.writeUtf8Safely(write: (Writer) -> Unit) {
    val tmp = File.createTempFile(".write-", ".tmp", absoluteFile.parentFile)
    try {
        tmp.bufferedWriter(Charsets.UTF_8).use(write)
        tmp.publishTo(this)
    } finally {
        tmp.delete()
    }
}

fun File.writeSafely(text: String) = writeUtf8Safely { it.write(text) }

private fun JSONObject.identity(): String {
    val id = optString("id").takeUnless { it.isBlank() || it == "0" }
    val key = id ?: optString("url").ifBlank { optString("publicUrl") }
    return optString("source") + ":" + key
}

fun Manga.record() = JSONObject()
    .put("id", id.toString()).put("source", source.name).put("title", title)
    .put("url", url).put("publicUrl", publicUrl)
    .put("coverUrl", largeCoverUrl ?: coverUrl.orEmpty())
    .put("authors", authors.joinToString(", ")).put("state", state?.name.orEmpty())
    .put("altTitles", org.json.JSONArray(altTitles)).put("altTitle", altTitles.joinToString(", "))
    .put("contentRating", contentRating?.name.orEmpty())
    .put("tags", org.json.JSONArray(tags.map { it.title }))

fun novelRecord(id: String, title: String, source: String = "WNTL") = JSONObject()
    .put("source", source).put("id", id).put("title", title)

fun bookDirectory(root: File, item: JSONObject): File {
    val title = sanitizeFileName(item.optString("title", "manga"))
    val identity = item.identity()
    val legacy = File(root, title)
    val meta = File(legacy, "metadata.json")
    if (meta.isFile && runCatching { JSONObject(meta.readText()).identity() }.getOrNull() == identity) {
        return legacy
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        .take(10).joinToString("") { "%02x".format(it) }
    val suffix = " [${sanitizeFileName(item.optString("source")).take(24)}-$digest]"
    val dir = File(root, title.trimStart('.').take(75).ifBlank { "manga" } + suffix)
    return if (dir.isDirectory) dir else root.listFiles()?.firstOrNull { it.isDirectory && it.name.endsWith(suffix) } ?: dir
}
