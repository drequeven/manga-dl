package local.mangadl

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun shortId(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).take(10).joinToString("") { "%02x".format(it) }

/** Read-only Telegram access. Never poll or send messages from the remote receiver. */
internal class TelegramFiles(token: String, client: OkHttpClient, private val rate: TelegramRate) {
    private val api = "https://api.telegram.org/bot$token"
    private val base = "https://api.telegram.org/file/bot$token/"
    private val http = client.newBuilder().followRedirects(false).build()

    internal fun fetch(id: String, output: OutputStream, left: Long): Long {
        val body = JSONObject().put("file_id", id).toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("$api/getFile").post(body).build()
        val result = rate.execute(null) {
            http.newCall(request).execute().use { it.telegramResult() }
        }
        val file = result.optJSONObject("result")
        val path = file?.optString("file_path").orEmpty()
        if (!result.optBoolean("ok") || path.isBlank()) {
            if (result.optString("description").contains("too big", true))
                throw ComboProblem("Uma parte antiga excede 20 MB. Baixe essa parte no Telegram Desktop.")
            throw ComboProblem("O Telegram não liberou um arquivo. Confira a mensagem original e o bot.")
        }
        require(path.matches(Regex("""[a-zA-Z0-9_./-]+""")) && ".." !in path && !path.startsWith('/'))
        val limit = minOf(left, 20 * MIB)
        val expected = file?.optLong("file_size", -1) ?: -1L
        if (expected > limit) throw ComboProblem("Tamanho da parte diferente do registro ou acima de 20 MB.")
        // A 429 can also occur on the file endpoint. Retry only before streaming any data.
        val download = Request.Builder().url(base + path).build()
        val transfer = rate.execute(null) {
            http.newCall(download).execute().use { response ->
                if (response.code == 429) return@use response.telegramResult()
                if (!response.isSuccessful) throw IOException()
                val input = response.body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var bytes = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    bytes += n
                    if (bytes > limit) throw ComboProblem("Parte maior que o esperado.")
                    output.write(buffer, 0, n)
                }
                if (bytes == 0L || (expected > 0 && bytes != expected)) throw IOException()
                JSONObject().put("bytes", bytes)
            }
        }
        if (!transfer.has("bytes")) throw ComboProblem("Telegram em pausa. Repita o pedido mais tarde.")
        return transfer.getLong("bytes")
    }

    fun download(chapter: JSONObject, destination: File) {
        val ids = chapter.getJSONArray("files")
        val expected = chapter.getLong("bytes")
        var size = 0L
        destination.outputStream().buffered().use { out ->
            for (i in 0 until ids.length()) size += fetch(ids.getString(i), out, expected - size)
        }
        if (size != expected) throw ComboProblem("O capítulo ${chapter.getString("label")} veio incompleto.")
    }
}

private val imageExt = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "bmp", "jxl")
private val digits = Regex("""\d+""")
private val storageId = Regex("""[0-9a-f]{20}""")
private val safeNumber = Regex("""\d{1,12}(?:\.\d{1,10})?""")

internal fun comicPages(zip: ZipFile, bytes: Long, slot: Int = 0): List<ZipEntry> {
    val entries = zip.entries().asSequence().filter {
        (slot == 0 || it.name.startsWith(bundlePrefix(slot))) &&
            !it.isDirectory && !it.name.startsWith("__MACOSX/") && it.name.substringAfterLast('.').lowercase() in imageExt
    }.toList()
    if (entries.isEmpty() || entries.any { it.size !in 1..(256 * MIB) || it.crc < 0 } ||
        entries.sumOf { it.size } > maxOf(16 * MIB, bytes * 20)) {
        throw ComboProblem("CBZ sem páginas válidas. Confira o arquivo no tópico.")
    }
    return entries.sortedBy { entry -> digits.replace(entry.name.lowercase()) { it.value.padStart(12, '0') } }
}

/** Keep verified chapter files for retries and overlapping requests. Never extract entry paths. */
internal class ComboArchive(
    private val root: File, private val telegram: TelegramFiles,
    val parallel: Int = limit("PC_DOWNLOAD_PARALLEL", 4, 8),
) {
    private fun valid(file: File, bytes: Long): Boolean = file.isFile && file.length() == bytes &&
        runCatching { ZipFile(file).use { comicPages(it, bytes) }; PageEngine.validArchive(file) }.getOrDefault(false)

    private fun cached(dir: File, chapter: JSONObject): File {
        val bytes = chapter.getLong("bytes")
        val target = File(dir, chapter.getString("id") + ".cbz")
        if (valid(target, bytes)) return target
        val tmp = File.createTempFile("cap-", ".tmp", dir)
        try {
            telegram.download(chapter, tmp)
            if (!valid(tmp, bytes)) throw ComboProblem("CBZ inválido no capítulo ${chapter.getString("label")}. Confira o original.")
            tmp.publishTo(target)
            return target
        } finally {
            tmp.delete()
        }
    }

    fun build(request: JSONObject): String {
        val chapters = request.getJSONArray("chapters").objects()
        val topic = request.getString("topic")
        require(storageId.matches(topic) && chapters.isNotEmpty())
        require(chapters.all { storageId.matches(it.getString("id")) &&
            safeNumber.matches(it.getString("label")) && it.getLong("bytes") > 0L })
        val title = sanitizeFileName(request.getString("title").filter { it >= ' ' }).trimStart('.').take(55).ifBlank { "Manga" }
        val dir = File(root, "$title [Telegram-$topic]").apply { mkdirs() }
        val cache = File(root, ".combos/$topic").apply { mkdirs() }
        val label = chapters.first().getString("label") +
            if (chapters.size == 1) "" else "-" + chapters.last().getString("label")
        // Bundled chapters share one cached CBZ, but different slices must never share an output.
        val hash = shortId(chapters.joinToString("|") {
            val id = it.getString("id")
            if (it.has("slot")) "$id#${it.getInt("slot")}" else id
        })
        val target = File(dir, "$title - Cap. $label [$hash].cbz")
        if (target.isFile && PageEngine.validArchive(target)) return target.name
        val metadata = File(dir, "metadata.json")
        if (!metadata.exists()) metadata.writeSafely(JSONObject().put("title", "$title (Telegram)")
            .put("source", "LOCAL").put("id", "telegram_$topic")
            .put("isAdult", request.optBoolean("isAdult")).toString())
        val documents = chapters.distinctBy { it.getString("id") }
        val size = documents.sumOf { it.getLong("bytes") }
        val missing = documents.sumOf {
            val bytes = it.getLong("bytes")
            if (File(cache, it.getString("id") + ".cbz").length() == bytes) 0L else bytes
        }
        if (dir.usableSpace in 1 until (size + missing + 16 * MIB)) throw ComboProblem("Pouco espaço no PC para o combo e o cache.")
        // Bounded workers populate the cache. Only the ordered writer touches the output ZIP.
        runBlocking(Dispatchers.IO) {
            limitedEach(documents, parallel) { cached(cache, it) }
        }
        val temp = File.createTempFile(".combo-", ".tmp", dir)
        try {
            ZipOutputStream(temp.outputStream().buffered()).use { out ->
                chapters.forEachIndexed { index, chapter ->
                    val source = File(cache, chapter.getString("id") + ".cbz")
                    val slot = if (chapter.has("slot")) chapter.getInt("slot").also { require(it in 1..12) } else 0
                    ZipFile(source).use { zip ->
                        comicPages(zip, source.length(), slot).forEachIndexed { page, entry ->
                            val ext = entry.name.substringAfterLast('.').lowercase()
                            val name = "%06d_cap_%s_p%06d.%s".format(java.util.Locale.ROOT,
                                index + 1, chapter.getString("label"), page + 1, ext)
                            copyPage(zip, entry, out, name)
                        }
                    }
                }
            }
            if (!PageEngine.validArchive(temp)) throw ComboProblem("Falha na verificação do combo.")
            temp.publishTo(target)
            return target.name
        } finally {
            temp.delete()
        }
    }
}
