package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** One private pipe per JVM. Neither Telegram credentials nor remote URLs are needed. */
internal class GoPages(private val binary: File?) : Closeable {
    private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "pages-timeout").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var disabled = binary == null
    @Volatile private var child: Process? = null
    val active: Boolean get() = child?.isAlive == true

    private fun launch(): Process {
        val builder = ProcessBuilder(checkNotNull(binary).absolutePath)
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().keys.removeIf { key ->
            key.uppercase() !in setOf("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR", "LANG")
        }
        return builder.start().also { child = it }
    }

    @Synchronized
    fun request(payload: JSONObject, timeoutSeconds: Long = 5): JSONObject? {
        if (disabled) return null
        return try {
            val process = child ?: launch()
            val timer = watchdog.schedule({ process.destroyForcibly(); Unit }, timeoutSeconds, TimeUnit.SECONDS)
            try {
                val writer = process.outputWriter(Charsets.UTF_8)
                writer.write(payload.toString())
                writer.newLine()
                writer.flush()
                val line = process.inputReader(Charsets.UTF_8).readLine() ?: throw IOException("Go encerrado")
                JSONObject(line).takeIf { it.getBoolean("OK") }
            } finally {
                timer.cancel(false)
            }
        } catch (e: Exception) {
            close()
            AppLogger.warn("PAGES", "Go indisponível. Continuando em Kotlin (${e.javaClass.simpleName}).")
            null
        }
    }

    @Synchronized
    override fun close() {
        disabled = true
        child?.let { p ->
            if (p.isAlive) {
                p.destroyForcibly()
                runCatching { p.waitFor(2, TimeUnit.SECONDS) }
            }
        }
        child = null
        watchdog.shutdownNow()
    }
}

internal object PageEngine {
    private fun findBinary(): File? {
        if (System.getenv("MANGA_DL_GO") == "0") return null
        System.getProperty("mangadl.worker")?.let { return File(it).takeIf(File::isFile) }
        // Only use a sibling of the installed application JAR. Never search a download directory.
        val jar = File(PageEngine::class.java.protectionDomain.codeSource.location.toURI())
        if (!jar.isFile || jar.parentFile.name != "lib") return null
        val os = System.getProperty("os.name")
        val platform = when {
            os.startsWith("Windows") -> "windows"
            os.startsWith("Mac") -> "darwin"
            os.startsWith("Linux") -> "linux"
            else -> return null
        }
        val arch = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "arm64"
            "amd64", "x86_64" -> "amd64"
            else -> return null
        }
        val suffix = if (platform == "windows") ".exe" else ""
        return File(jar.parentFile.parentFile, "bin/manga-pages-$platform-$arch$suffix").takeIf(File::isFile)
    }

    private val worker: GoPages by lazy {
        val client = GoPages(runCatching { findBinary() }.getOrNull())
        if (client.request(JSONObject().put("Op", "hello")) == null) client.close()
        else Runtime.getRuntime().addShutdownHook(Thread { client.close() })
        client
    }

    private val goArchives = when (System.getenv("MANGA_DL_GO_CBZ")) {
        "1" -> true
        "0" -> false
        // With one CPU Go used less CPU time. With two or more, Kotlin finished sooner.
        else -> Runtime.getRuntime().availableProcessors() == 1
    }

    fun status() = when {
        !worker.active -> "Páginas e CBZ em Kotlin"
        goArchives -> "Híbrido · Go analisa páginas e monta CBZ"
        else -> "Híbrido · Go analisa páginas · Kotlin monta CBZ"
    }

    fun keepOriginal(raw: File, ext: String, preset: CompressionPreset): Boolean {
        if (ext != "jpg" && ext != "jpeg" && ext != "webp") return false
        if (!worker.active) return false
        return worker.request(JSONObject().put("Op", "inspect").put("File", raw.absolutePath)
            .put("Preset", preset.id))?.optBoolean("Keep") == true
    }

    // On recovery the original pages may already be gone. Check the archive itself.
    internal fun validArchive(file: File): Boolean = try {
        ZipFile(file).use { zip ->
            val buffer = ByteArray(64 * 1024)
            zip.size() > 0 && zip.entries().asSequence().all { entry ->
                if (entry.isDirectory || entry.size <= 0) return@all false
                val crc = CRC32()
                var size = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        crc.update(buffer, 0, n)
                        size += n
                    }
                }
                size == entry.size && crc.value == entry.crc
            }
        }
    } catch (_: IOException) {
        false
    }

    fun pack(tmp: File, pages: List<File>) {
        require(pages.isNotEmpty() && pages.all { it.isFile && it.length() > 0 })
        val dir = pages.first().parentFile
        if (goArchives && worker.active && pages.all { it.parentFile == dir }) {
            val result = worker.request(JSONObject().put("Op", "pack").put("File", tmp.absolutePath)
                .put("Dir", dir.absolutePath).put("Names", JSONArray(pages.map { it.name })), 120)
            if (result != null && result.optInt("Pages") == pages.size &&
                result.optLong("Bytes") == pages.sumOf { it.length() } && matches(tmp, pages)) return
            AppLogger.warn("PAGES", "CBZ do Go não confirmado. Recriando pelo Kotlin.")
            if (tmp.exists() && !tmp.delete()) throw IOException("Não foi possível substituir o CBZ temporário")
        }
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_COMPRESSION)
            for (page in pages) {
                zip.putNextEntry(ZipEntry(page.name))
                page.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        if (!matches(tmp, pages)) throw IOException("O CBZ não confere com o cache de páginas")
    }

    // Compare actual decompressed bytes before DownloadManager publishes the CBZ and removes the cache.
    internal fun matches(tmp: File, pages: List<File>): Boolean {
        try {
            ZipFile(tmp).use { zip ->
                if (zip.size() != pages.size) return false
                val entries = zip.entries()
                val original = ByteArray(64 * 1024)
                val archived = ByteArray(original.size)
                for (file in pages) {
                    val entry = entries.nextElement()
                    if (entry.name != file.name || entry.size != file.length()) return false
                    val crc = CRC32()
                    zip.getInputStream(entry).use { stream ->
                        file.inputStream().use { page ->
                            while (true) {
                                val n = page.read(original)
                                if (n < 0) break
                                crc.update(original, 0, n)
                                if (stream.readNBytes(archived, 0, n) != n ||
                                    !java.util.Arrays.equals(original, 0, n, archived, 0, n)) return false
                            }
                            if (stream.read() != -1 || crc.value != entry.crc) return false
                        }
                    }
                }
            }
            return true
        } catch (_: Exception) {
            return false
        }
    }
}
