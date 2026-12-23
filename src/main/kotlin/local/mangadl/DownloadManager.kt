package local.mangadl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class IndexedChapter(
    val orderIndex: Int,
    val chapter: MangaChapter,
)

class DownloadJob(
    val id: String,
    val manga: Manga,
    val chapters: List<IndexedChapter>,
    val compression: CompressionPreset,
    val outputDir: File,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val totalChapters: Int get() = chapters.size
    @Volatile var completedChapters: Int = 0
    @Volatile var failedChaptersCount: Int = 0
    @Volatile var currentChapter: String = ""
    @Volatile var currentPage: Int = 0
    @Volatile var totalPages: Int = 0
    @Volatile var status: String = "queued" // queued, downloading, completed, partial, error
    @Volatile var message: String = "Na fila..."
    @Volatile var failedChapterIds: List<Long> = emptyList()
    val originalBytes = AtomicLong(0L)
    val finalBytes = AtomicLong(0L)

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", manga.title)
        .put("source", manga.source.name)
        .put("compression", compression.label)
        .put("compressionId", compression.id)
        .put("totalChapters", totalChapters)
        .put("completedChapters", completedChapters)
        .put("failedChaptersCount", failedChaptersCount)
        .put("currentChapter", currentChapter)
        .put("currentPage", currentPage)
        .put("totalPages", totalPages)
        .put("status", status)
        .put("message", message)
        .put("canRetry", status == "error" || status == "partial")
        .put("originalBytes", originalBytes.get())
        .put("finalBytes", finalBytes.get())
        .put("outputDir", outputDir.absolutePath)
        .put("createdAt", createdAt)
}

class DownloadManager(private val context: CliMangaLoaderContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, DownloadJob>()
    private val novelJobs = ConcurrentHashMap<String, JSONObject>()
    private val jobSemaphore = Semaphore(2)
    private val stateLock = Any()
    val rootDownloadsDir = File("downloads").apply { mkdirs() }
    private val jobsStateFile = File(rootDownloadsDir, "downloads-jobs.json")

    init {
        loadState()
    }

    fun findLocalCbz(mangaTitle: String, orderIndex: Int, chapterTitle: String?): File? {
        val dir = File(rootDownloadsDir, sanitizeFileName(mangaTitle))
        if (!dir.exists() || !dir.isDirectory) return null
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) && f.length() > 0L }
            ?: return null

        val prefix = String.format("%04d_", orderIndex + 1)
        files.find { it.name.startsWith(prefix) }?.let { return it }

        if (!chapterTitle.isNullOrBlank()) {
            val safeCh = sanitizeFileName(chapterTitle)
            files.find { it.nameWithoutExtension.endsWith("_$safeCh") }?.let { return it }
        }
        return null
    }

    fun listLocalCbzChapters(mangaTitle: String): List<File> {
        val dir = File(rootDownloadsDir, sanitizeFileName(mangaTitle))
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) && f.length() > 0L }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun listDownloadedLibrary(): JSONObject {
        val dirs = rootDownloadsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

        val backupItemsByTitle = mutableMapOf<String, JSONObject>()
        try {
            val backupItems = BackupImporter.loadCached().optJSONArray("items") ?: JSONArray()
            for (i in 0 until backupItems.length()) {
                val obj = backupItems.optJSONObject(i) ?: continue
                backupItemsByTitle[sanitizeFileName(obj.optString("title", "")).lowercase()] = obj
            }
        } catch (_: Exception) {
        }

        val itemsArr = JSONArray()
        var totalLibraryBytes = 0L

        for (dir in dirs) {
            val cbzFiles = dir.listFiles { f ->
                f.isFile && f.extension.equals("cbz", ignoreCase = true) && f.length() > 0L
            }?.sortedBy { it.name }.orEmpty()
            val epubFiles = dir.listFiles { f ->
                f.isFile && f.extension.equals("epub", ignoreCase = true) && f.length() > 0L
            }?.sortedBy { it.name }.orEmpty()

            if (cbzFiles.isEmpty() && epubFiles.isEmpty()) continue

            val allFiles = cbzFiles + epubFiles
            val dirBytes = allFiles.sumOf { it.length() }
            totalLibraryBytes += dirBytes
            val lastMod = allFiles.maxOfOrNull { it.lastModified() } ?: dir.lastModified()

            val metaFile = File(dir, "metadata.json")
            val meta = if (metaFile.exists()) {
                try {
                    JSONObject(metaFile.readText(Charsets.UTF_8))
                } catch (_: Exception) {
                    null
                }
            } else {
                backupItemsByTitle[dir.name.lowercase()]
            }

            val title = meta?.optString("title", "")?.ifBlank { dir.name } ?: dir.name
            val firstCbz = cbzFiles.firstOrNull()
            val firstEntry = firstCbz?.let { firstImageEntryInCbz(it) }
            val localThumbUrl = if (firstEntry != null) {
                val encManga = URLEncoder.encode(title, Charsets.UTF_8)
                val encFile = URLEncoder.encode(firstCbz.name, Charsets.UTF_8)
                val encEntry = URLEncoder.encode(firstEntry, Charsets.UTF_8)
                "/api/reader/cbz-image?manga=$encManga&file=$encFile&entry=$encEntry"
            } else {
                ""
            }

            val isNovel = cbzFiles.isEmpty() && epubFiles.isNotEmpty()
            val obj = JSONObject()
                .put("id", meta?.opt("id")?.toString() ?: "local_${dir.name}")
                .put("title", title)
                .put("url", meta?.optString("url", "") ?: "")
                .put("publicUrl", meta?.optString("publicUrl", "") ?: "")
                .put("coverUrl", meta?.optString("coverUrl", "") ?: "")
                .put("localThumbUrl", localThumbUrl)
                .put("source", meta?.optString("source", "") ?: if (isNovel) "WNTL" else "LOCAL")
                .put("authors", meta?.optString("authors", "") ?: meta?.optString("author", "") ?: "")
                .put("chaptersCount", if (isNovel) epubFiles.size else cbzFiles.size)
                .put("format", if (isNovel) "EPUB" else "CBZ")
                .put("sizeBytes", dirBytes)
                .put("outputDir", dir.absolutePath)
                .put("updatedAt", lastMod)

            itemsArr.put(obj)
        }

        return JSONObject()
            .put("downloadsDir", rootDownloadsDir.absolutePath)
            .put("totalBytes", totalLibraryBytes)
            .put("items", itemsArr)
    }

    private fun firstImageEntryInCbz(cbzFile: File): String? {
        val imageExts = setOf("jpg", "jpeg", "png", "webp", "avif", "gif")
        return try {
            ZipFile(cbzFile).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory }
                    .filter { it.name.substringAfterLast('.', "").lowercase() in imageExts }
                    .sortedWith(
                        compareBy(
                            { it.name.substringAfterLast('/').substringBeforeLast('.').toIntOrNull() ?: Int.MAX_VALUE },
                            { it.name },
                        ),
                    )
                    .firstOrNull()
                    ?.name
            }
        } catch (_: Exception) {
            null
        }
    }

    fun listJobs(): JSONArray {
        val combined = mutableListOf<JSONObject>()
        jobs.values.forEach { combined.add(it.toJson()) }
        novelJobs.values.forEach { combined.add(JSONObject(it.toString())) }
        combined.sortByDescending { it.optLong("createdAt", 0L) }
        val arr = JSONArray()
        combined.forEach { arr.put(it) }
        return arr
    }

    fun removeJob(jobId: String): Boolean {
        val removedManga = jobs.remove(jobId) != null
        val removedNovel = novelJobs.remove(jobId) != null
        if (removedManga) saveState()
        return removedManga || removedNovel
    }

    fun enqueueNovelEpub(
        wntl: WntlClient,
        novelJson: JSONObject,
        chapters: List<JSONObject>,
    ): JSONObject {
        val novelId = novelJson.optString("id", "")
        val title = novelJson.optString("title", "Novel")
        val author = novelJson.optString("author", "")
        val desc = novelJson.optString("description", "")
        val coverUrl = novelJson.optString("coverUrl", "")
        val safeTitle = sanitizeFileName(title)
        val outDir = File(rootDownloadsDir, safeTitle).apply { mkdirs() }
        val cacheDir = File(outDir, ".novel_cache").apply { mkdirs() }

        try {
            File(outDir, "metadata.json").writeText(novelJson.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {
        }

        val jobId = UUID.randomUUID().toString().take(8)
        val createdAt = System.currentTimeMillis()
        val jobObj = JSONObject()
            .put("id", jobId)
            .put("title", title)
            .put("source", "WNTL (Novel)")
            .put("compression", "EPUB")
            .put("totalChapters", chapters.size)
            .put("completedChapters", 0)
            .put("failedChaptersCount", 0)
            .put("currentChapter", "")
            .put("currentPage", 0)
            .put("totalPages", 0)
            .put("status", "queued")
            .put("message", "Na fila (EPUB)...")
            .put("canRetry", false)
            .put("originalBytes", 0L)
            .put("finalBytes", 0L)
            .put("outputDir", outDir.absolutePath)
            .put("createdAt", createdAt)

        novelJobs[jobId] = jobObj

        scope.launch {
            jobSemaphore.withPermit {
                jobObj.put("status", "downloading")
                jobObj.put("message", "Baixando capítulos da novel...")
                val chSem = Semaphore(4)
                val downloaded = mutableMapOf<Int, EpubChapter>()
                var failed = 0

                try {
                    coroutineScope {
                        chapters.mapIndexed { idx, chJson ->
                            async {
                                chSem.withPermit {
                                    val chTitle = chJson.optString("title", "Chapter ${idx + 1}")
                                    val file = chJson.optString("file", "")
                                    var ok = false
                                    repeat(3) { attempt ->
                                        if (ok) return@repeat
                                        try {
                                            val (_, md) = wntl.fetchChapterMarkdown(novelId, file, title, rootDownloadsDir)
                                            if (md.isNotBlank()) {
                                                val cachedFile = File(cacheDir, sanitizeFileName(file))
                                                if (!cachedFile.exists()) cachedFile.writeText(md, Charsets.UTF_8)
                                                synchronized(downloaded) {
                                                    downloaded[idx] = EpubChapter(chTitle, md)
                                                    jobObj.put("completedChapters", downloaded.size)
                                                    jobObj.put("currentChapter", chTitle)
                                                    jobObj.put("message", "Baixando capítulos (${downloaded.size}/${chapters.size})...")
                                                }
                                                ok = true
                                            }
                                        } catch (e: Exception) {
                                            if (attempt == 2) {
                                                AppLogger.error("WNTL_DL", "Falha ao baixar $chTitle ($file): ${e.message}", e)
                                            } else {
                                                delay(700L * (attempt + 1))
                                            }
                                        }
                                    }
                                    if (!ok) {
                                        synchronized(downloaded) { failed++ }
                                    }
                                }
                            }
                        }.awaitAll()
                    }

                    val ordered = (chapters.indices).mapNotNull { downloaded[it] }
                    if (ordered.isEmpty()) {
                        jobObj.put("status", "error")
                        jobObj.put("message", "Nenhum capítulo pôde ser baixado.")
                        return@withPermit
                    }

                    jobObj.put("message", "Gerando arquivo EPUB...")
                    val firstNum = chapters.firstOrNull()?.optInt("number", 1) ?: 1
                    val lastNum = chapters.lastOrNull()?.optInt("number", chapters.size) ?: chapters.size
                    val epubName = if (chapters.size == 1) {
                        "${safeTitle}_Cap_${firstNum}.epub"
                    } else {
                        "${safeTitle}_Caps_${firstNum}-${lastNum}.epub"
                    }
                    val epubFile = File(outDir, epubName)
                    val coverBytes = wntl.fetchCoverBytes(coverUrl)

                    EpubBuilder.build(
                        outputFile = epubFile,
                        bookTitle = title,
                        author = author,
                        description = desc,
                        chapters = ordered,
                        coverBytes = coverBytes,
                    )

                    jobObj.put("finalBytes", epubFile.length())
                    jobObj.put("failedChaptersCount", failed)
                    if (failed == 0) {
                        jobObj.put("status", "completed")
                        jobObj.put("message", "EPUB pronto: $epubName (${ordered.size} capítulos)")
                    } else {
                        jobObj.put("status", "partial")
                        jobObj.put("message", "EPUB gerado com ${ordered.size}/${chapters.size} caps ($failed falharam): $epubName")
                    }
                } catch (e: Exception) {
                    AppLogger.error("WNTL_DL", "Erro ao gerar EPUB de $title: ${e.message}", e)
                    jobObj.put("status", "error")
                    jobObj.put("message", "Erro ao gerar EPUB: ${e.message}")
                }
            }
        }

        return jobObj
    }

    fun enqueue(
        manga: Manga,
        chapters: List<IndexedChapter>,
        compression: CompressionPreset = CompressionPreset.BALANCED,
    ): DownloadJob {
        val safeTitle = sanitizeFileName(manga.title)
        val outDir = File(rootDownloadsDir, safeTitle).apply { mkdirs() }
        saveMangaMetadata(outDir, manga)

        val job = DownloadJob(
            id = UUID.randomUUID().toString().take(8),
            manga = manga,
            chapters = chapters,
            compression = compression,
            outputDir = outDir,
        )
        updateCompletedCount(job)
        jobs[job.id] = job
        saveState()

        scope.launch {
            jobSemaphore.withPermit {
                runJob(job, job.chapters)
            }
        }
        return job
    }

    fun enqueueFullMangaAsync(
        mangaJson: JSONObject,
        compression: CompressionPreset = CompressionPreset.BALANCED,
    ) {
        val baseManga = mangaFromJson(mangaJson)
        val safeTitle = sanitizeFileName(baseManga.title)
        val outDir = File(rootDownloadsDir, safeTitle).apply { mkdirs() }
        saveMangaMetadata(outDir, baseManga)

        val placeholderJob = DownloadJob(
            id = UUID.randomUUID().toString().take(8),
            manga = baseManga,
            chapters = emptyList(),
            compression = compression,
            outputDir = outDir,
        )
        placeholderJob.message = "Buscando lista de capítulos..."
        jobs[placeholderJob.id] = placeholderJob
        saveState()

        scope.launch {
            jobSemaphore.withPermit {
                try {
                    val details = context.fetchDetailsWithFallback(baseManga)
                    saveMangaMetadata(outDir, details)
                    val allChapters = details.chapters.orEmpty().mapIndexed { idx, ch -> IndexedChapter(idx, ch) }
                    if (allChapters.isEmpty()) {
                        placeholderJob.status = "error"
                        placeholderJob.message = "Nenhum capítulo encontrado nesta fonte."
                        saveState()
                        return@withPermit
                    }
                    val fullJob = DownloadJob(
                        id = placeholderJob.id,
                        manga = details,
                        chapters = allChapters,
                        compression = compression,
                        outputDir = outDir,
                        createdAt = placeholderJob.createdAt,
                    )
                    updateCompletedCount(fullJob)
                    jobs[fullJob.id] = fullJob
                    saveState()
                    runJob(fullJob, allChapters)
                } catch (e: Exception) {
                    placeholderJob.status = "error"
                    placeholderJob.message = "Erro ao carregar capítulos: ${e.message}"
                    AppLogger.error("DOWNLOAD", "Falha ao buscar capítulos de ${baseManga.title} [${baseManga.source.name}]: ${e.message}", e)
                    saveState()
                }
            }
        }
    }

    fun retryJob(jobId: String): DownloadJob? {
        val job = jobs[jobId] ?: return null
        if (job.status == "downloading" || job.status == "queued") return job

        if (job.chapters.isEmpty()) {
            job.status = "queued"
            job.message = "Tentando carregar capítulos novamente..."
            saveState()
            scope.launch {
                jobSemaphore.withPermit {
                    try {
                        val details = context.fetchDetailsWithFallback(job.manga)
                        saveMangaMetadata(job.outputDir, details)
                        val allChapters = details.chapters.orEmpty().mapIndexed { idx, ch -> IndexedChapter(idx, ch) }
                        if (allChapters.isEmpty()) {
                            job.status = "error"
                            job.message = "Nenhum capítulo encontrado nesta fonte."
                            saveState()
                            return@withPermit
                        }
                        val fullJob = DownloadJob(
                            id = job.id,
                            manga = details,
                            chapters = allChapters,
                            compression = job.compression,
                            outputDir = job.outputDir,
                            createdAt = job.createdAt,
                        )
                        updateCompletedCount(fullJob)
                        jobs[fullJob.id] = fullJob
                        saveState()
                        runJob(fullJob, allChapters)
                    } catch (e: Exception) {
                        job.status = "error"
                        job.message = "Erro ao carregar capítulos: ${e.message}"
                        AppLogger.error("DOWNLOAD", "Falha ao tentar novamente '${job.manga.title}' [${job.manga.source.name}]: ${e.message}", e)
                        saveState()
                    }
                }
            }
            return job
        }

        val missingChapters = job.chapters.filter { item ->
            val cbz = chapterCbzFile(job.outputDir, item)
            !cbz.exists() || cbz.length() == 0L
        }
        val toRetry = if (missingChapters.isNotEmpty()) missingChapters else job.chapters
        if (toRetry.isEmpty()) {
            job.status = "completed"
            job.message = "Todos os capítulos já estão baixados."
            saveState()
            return job
        }

        job.status = "queued"
        job.message = "Retomando ${toRetry.size} capítulo(s) faltante(s)..."
        saveState()
        scope.launch {
            jobSemaphore.withPermit {
                runJob(job, toRetry, isManualRetry = true)
            }
        }
        return job
    }

    private suspend fun runJob(
        job: DownloadJob,
        targetChapters: List<IndexedChapter>,
        isManualRetry: Boolean = false,
    ) {
        job.status = "downloading"
        job.message = if (isManualRetry) "Retomando apenas o que faltou..." else "Iniciando download..."
        saveState()

        val parser = try {
            context.parserFor(job.manga.source)
        } catch (e: Exception) {
            job.status = "error"
            job.message = "Erro ao carregar parser: ${e.message}"
            AppLogger.error("DOWNLOAD", "Erro ao carregar parser [${job.manga.source.name}] para ${job.manga.title}", e)
            saveState()
            return
        }

        val cacheRoot = File(job.outputDir, ".cache").apply { mkdirs() }
        val pageSemaphore = Semaphore(3)

        suspend fun processChapterList(list: List<IndexedChapter>, passLabel: String): List<IndexedChapter> {
            val failedList = mutableListOf<IndexedChapter>()
            for (item in list) {
                val chapter = item.chapter
                val chLabel = chapter.title?.takeIf { it.isNotBlank() } ?: "Cap_${chapter.number}"
                val cbzFile = chapterCbzFile(job.outputDir, item)
                val tmpFile = File(job.outputDir, "${cbzFile.name}.tmp")
                val chCacheDir = File(cacheRoot, chapter.id.toString())

                job.currentChapter = chLabel
                job.currentPage = 0
                job.totalPages = 0

                if (cbzFile.exists() && cbzFile.length() > 0L) {
                    updateCompletedCount(job)
                    job.message = "Já baixado (pulando): $chLabel"
                    continue
                }

                job.message = "${passLabel}Listando páginas de $chLabel..."
                val pages = try {
                    getPagesWithRetry(parser, chapter)
                } catch (e: Exception) {
                    failedList.add(item)
                    job.message = "Erro ao listar $chLabel: ${e.message}"
                    AppLogger.error("DOWNLOAD", "Erro em getPages de '${job.manga.title}' / $chLabel [${job.manga.source.name}]: ${e.message}", e)
                    continue
                }

                if (pages.isEmpty()) {
                    failedList.add(item)
                    continue
                }

                chCacheDir.mkdirs()
                job.totalPages = pages.size

                val existingByPageIndex = mutableMapOf<Int, File>()
                chCacheDir.listFiles()?.forEach { f ->
                    val num = f.nameWithoutExtension.toIntOrNull()
                    if (num != null && f.length() > 0L) {
                        existingByPageIndex[num - 1] = f
                    }
                }
                job.currentPage = existingByPageIndex.size

                val missingIndices = pages.indices.filter { it !in existingByPageIndex }
                if (missingIndices.isEmpty()) {
                    job.message = "Empacotando $chLabel (páginas já em cache)..."
                } else {
                    job.message = "${passLabel}Baixando $chLabel (${missingIndices.size} pág(s) faltantes de ${pages.size})..."
                }

                val downloadSuccess = try {
                    val results = coroutineScope {
                        missingIndices.map { pageIdx ->
                            async {
                                pageSemaphore.withPermit {
                                    val downloaded = downloadPageWithRetry(parser, pages[pageIdx], job.manga.publicUrl)
                                    if (downloaded.second != null) {
                                        val processed = ImageCompressor.process(
                                            rawBytes = downloaded.second!!,
                                            originalExt = downloaded.first,
                                            preset = job.compression,
                                        )
                                        job.originalBytes.addAndGet(processed.originalSize)
                                        job.finalBytes.addAndGet(processed.bytes.size.toLong())

                                        val cachedFile = File(chCacheDir, String.format("%03d.%s", pageIdx + 1, processed.ext))
                                        cachedFile.writeBytes(processed.bytes)
                                        synchronized(job) {
                                            job.currentPage++
                                        }
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                    results.all { it }
                } catch (e: Exception) {
                    job.message = "Falha em $chLabel: ${e.message}"
                    AppLogger.error("DOWNLOAD", "Falha ao baixar páginas de '${job.manga.title}' / $chLabel [${job.manga.source.name}]: ${e.message}", e)
                    false
                }

                if (!downloadSuccess) {
                    failedList.add(item)
                    saveState()
                    continue
                }

                val cachedFiles = chCacheDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0L }
                    ?.sortedBy { it.nameWithoutExtension.toIntOrNull() ?: Int.MAX_VALUE }
                    .orEmpty()

                if (cachedFiles.size < pages.size) {
                    failedList.add(item)
                    saveState()
                    continue
                }

                try {
                    if (tmpFile.exists()) tmpFile.delete()
                    ZipOutputStream(FileOutputStream(tmpFile)).use { zip ->
                        zip.setLevel(Deflater.BEST_COMPRESSION)
                        for (file in cachedFiles) {
                            zip.putNextEntry(ZipEntry(file.name))
                            file.inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                    if (cbzFile.exists()) cbzFile.delete()
                    tmpFile.renameTo(cbzFile)
                    chCacheDir.deleteRecursively()
                    updateCompletedCount(job)
                    saveState()
                } catch (e: Exception) {
                    if (tmpFile.exists()) tmpFile.delete()
                    failedList.add(item)
                    job.message = "Erro ao compactar $chLabel: ${e.message}"
                    saveState()
                }
            }
            return failedList
        }

        var remainingFailures = processChapterList(targetChapters, "")

        if (remainingFailures.isNotEmpty()) {
            job.message = "${remainingFailures.size} capítulo(s) falharam. Tentando retomar automaticamente em 3s..."
            delay(3000)
            remainingFailures = processChapterList(remainingFailures, "[Retentativa auto] ")
        }

        if (cacheRoot.listFiles().isNullOrEmpty()) {
            cacheRoot.delete()
        }

        updateCompletedCount(job)
        job.failedChaptersCount = remainingFailures.size
        job.failedChapterIds = remainingFailures.map { it.chapter.id }

        if (remainingFailures.isEmpty()) {
            job.status = "completed"
            job.message = "Concluído! ${job.completedChapters}/${job.totalChapters} capítulo(s) em CBZ."
        } else if (job.completedChapters > 0) {
            job.status = "partial"
            job.message = "Atenção: ${remainingFailures.size} capítulo(s) falharam (páginas parciais salvas). Clique em Retomar para baixar só o que faltou."
        } else {
            job.status = "error"
            job.message = "Falha ao baixar ${remainingFailures.size} capítulo(s). Clique em Retomar para tentar novamente."
        }
        saveState()
    }

    private fun chapterCbzFile(outputDir: File, item: IndexedChapter): File {
        val chLabel = item.chapter.title?.takeIf { it.isNotBlank() } ?: "Cap_${item.chapter.number}"
        val safeChName = sanitizeFileName(chLabel)
        val prefix = String.format("%04d", item.orderIndex + 1)
        return File(outputDir, "${prefix}_$safeChName.cbz")
    }

    private fun updateCompletedCount(job: DownloadJob) {
        var done = 0
        for (item in job.chapters) {
            val cbzFile = chapterCbzFile(job.outputDir, item)
            if (cbzFile.exists() && cbzFile.length() > 0L) {
                done++
            }
        }
        job.completedChapters = done
    }

    private fun saveMangaMetadata(outDir: File, manga: Manga) {
        try {
            val obj = mangaToJson(manga)
            File(outDir, "metadata.json").writeText(obj.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun saveState() {
        synchronized(stateLock) {
            try {
                val arr = JSONArray()
                for (job in jobs.values.sortedByDescending { it.createdAt }) {
                    val chaptersArr = JSONArray()
                    for (item in job.chapters) {
                        val ch = item.chapter
                        chaptersArr.put(
                            JSONObject()
                                .put("orderIndex", item.orderIndex)
                                .put("id", ch.id.toString())
                                .put("title", ch.title.orEmpty())
                                .put("number", ch.number.toDouble())
                                .put("volume", ch.volume)
                                .put("url", ch.url)
                                .put("scanlator", ch.scanlator.orEmpty())
                                .put("uploadDate", ch.uploadDate)
                                .put("branch", ch.branch.orEmpty()),
                        )
                    }
                    val failedArr = JSONArray()
                    job.failedChapterIds.forEach { failedArr.put(it.toString()) }

                    arr.put(
                        JSONObject()
                            .put("id", job.id)
                            .put("manga", mangaToJson(job.manga))
                            .put("chapters", chaptersArr)
                            .put("compressionId", job.compression.id)
                            .put("outputDir", job.outputDir.absolutePath)
                            .put("createdAt", job.createdAt)
                            .put("status", job.status)
                            .put("message", job.message)
                            .put("failedChapterIds", failedArr)
                            .put("originalBytes", job.originalBytes.get())
                            .put("finalBytes", job.finalBytes.get()),
                    )
                }
                val tmp = File(rootDownloadsDir, "downloads-jobs.json.tmp")
                tmp.writeText(arr.toString(2), Charsets.UTF_8)
                if (jobsStateFile.exists()) jobsStateFile.delete()
                tmp.renameTo(jobsStateFile)
            } catch (_: Exception) {
            }
        }
    }

    private fun loadState() {
        if (!jobsStateFile.exists()) return
        try {
            val arr = JSONArray(jobsStateFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val mangaJson = obj.optJSONObject("manga") ?: continue
                val manga = try {
                    mangaFromJson(mangaJson)
                } catch (_: Exception) {
                    continue
                }
                val chaptersArr = obj.optJSONArray("chapters") ?: JSONArray()
                val chapters = mutableListOf<IndexedChapter>()
                for (j in 0 until chaptersArr.length()) {
                    val c = chaptersArr.optJSONObject(j) ?: continue
                    val chId = c.opt("id")?.toString()?.toLongOrNull() ?: continue
                    val ch = MangaChapter(
                        id = chId,
                        title = c.optString("title", "").ifBlank { null },
                        number = c.optDouble("number", 0.0).toFloat(),
                        volume = c.optInt("volume", 0),
                        url = c.optString("url", ""),
                        scanlator = c.optString("scanlator", "").ifBlank { null },
                        uploadDate = c.optLong("uploadDate", 0L),
                        branch = c.optString("branch", "").ifBlank { null },
                        source = manga.source,
                    )
                    chapters.add(IndexedChapter(c.optInt("orderIndex", j), ch))
                }

                val sanitizedDir = File(rootDownloadsDir, sanitizeFileName(manga.title))
                val savedOutDirStr = obj.optString("outputDir", "")
                val outDir = if (savedOutDirStr.isNotBlank() && !savedOutDirStr.trimEnd().endsWith(".")) {
                    File(savedOutDirStr)
                } else {
                    sanitizedDir
                }
                outDir.mkdirs()
                val job = DownloadJob(
                    id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                    manga = manga,
                    chapters = chapters,
                    compression = CompressionPreset.fromId(obj.optString("compressionId", "balanced")),
                    outputDir = outDir,
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                )
                job.originalBytes.set(obj.optLong("originalBytes", 0L))
                job.finalBytes.set(obj.optLong("finalBytes", 0L))
                updateCompletedCount(job)

                val savedStatus = obj.optString("status", "partial")
                if (savedStatus == "downloading" || savedStatus == "queued") {
                    val missingIds = chapters.filter { item ->
                        val cbz = chapterCbzFile(outDir, item)
                        !cbz.exists() || cbz.length() == 0L
                    }.map { it.chapter.id }
                    job.failedChapterIds = missingIds
                    job.failedChaptersCount = missingIds.size
                    if (missingIds.isEmpty() && chapters.isNotEmpty()) {
                        job.status = "completed"
                        job.message = "Concluído! ${job.completedChapters}/${job.totalChapters} capítulo(s) em CBZ."
                    } else {
                        job.status = "partial"
                        job.message = "Pausado ao fechar o app (${missingIds.size} faltando). Clique em Retomar Falhas para continuar."
                    }
                } else {
                    job.status = savedStatus
                    job.message = obj.optString("message", "")
                    val failedArr = obj.optJSONArray("failedChapterIds") ?: JSONArray()
                    val failedIds = mutableListOf<Long>()
                    for (k in 0 until failedArr.length()) {
                        failedArr.opt(k)?.toString()?.toLongOrNull()?.let { failedIds.add(it) }
                    }
                    job.failedChapterIds = failedIds
                    job.failedChaptersCount = failedIds.size
                }
                jobs[job.id] = job
            }
        } catch (_: Exception) {
        }
    }

    private fun mangaToJson(m: Manga): JSONObject = JSONObject()
        .put("id", m.id.toString())
        .put("title", m.title)
        .put("altTitle", m.altTitles.joinToString(", "))
        .put("url", m.url)
        .put("publicUrl", m.publicUrl)
        .put("coverUrl", m.largeCoverUrl ?: m.coverUrl.orEmpty())
        .put("source", m.source.name)
        .put("authors", m.authors.joinToString(", "))
        .put("state", m.state?.name.orEmpty())

    private suspend fun getPagesWithRetry(
        parser: org.koitharu.kotatsu.parsers.MangaParser,
        chapter: MangaChapter,
    ): List<org.koitharu.kotatsu.parsers.model.MangaPage> {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return parser.getPages(chapter)
            } catch (e: Exception) {
                lastError = e
                if (attempt < 2) delay(1500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("Falha ao listar páginas")
    }

    private suspend fun downloadPageWithRetry(
        parser: org.koitharu.kotatsu.parsers.MangaParser,
        page: org.koitharu.kotatsu.parsers.model.MangaPage,
        referer: String,
    ): Pair<String, ByteArray?> {
        var lastErr: String? = null
        repeat(3) { attempt ->
            try {
                val imageUrl = parser.getPageUrl(page)
                val reqBuilder = Request.Builder()
                    .url(imageUrl)
                    .get()
                    .header("Accept", "image/webp,image/png;q=0.9,image/jpeg,*/*;q=0.8")
                    .header("User-Agent", context.getDefaultUserAgent())
                    .tag(MangaSource::class.java, page.source)
                if (referer.isNotBlank()) {
                    reqBuilder.header("Referer", referer)
                }
                context.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body.bytes()
                        if (bytes.isNotEmpty()) {
                            val ct = resp.header("Content-Type").orEmpty().lowercase()
                            val ext = when {
                                ct.contains("png") -> "png"
                                ct.contains("webp") -> "webp"
                                ct.contains("avif") -> "avif"
                                else -> "jpg"
                            }
                            return ext to bytes
                        }
                        lastErr = "Resposta vazia (0 bytes) em $imageUrl"
                    } else {
                        lastErr = "HTTP ${resp.code} (${resp.message}) em $imageUrl"
                    }
                }
            } catch (e: Exception) {
                lastErr = "${e.javaClass.simpleName}: ${e.message}"
                if (attempt == 2) {
                    AppLogger.error("PAGE_DL", "Falha após 3 tentativas [${page.source.name}] url=${page.url}: $lastErr", e)
                }
            }
            if (attempt < 2) delay(800L * (attempt + 1))
        }
        if (lastErr != null) {
            AppLogger.warn("PAGE_DL", "Página falhou após 3 tentativas [${page.source.name}]: $lastErr")
        }
        return "jpg" to null
    }

    fun mangaFromJson(json: JSONObject): Manga {
        val sourceName = json.optString("source", "")
        val source = context.parsers.findSource(sourceName)
            ?: error("Fonte '$sourceName' não encontrada ou removida.")
        val mangaId = json.opt("id")?.toString()?.toLongOrNull() ?: 0L
        return Manga(
            id = mangaId,
            title = json.optString("title", "Sem título"),
            altTitles = emptySet(),
            state = null,
            rating = RATING_UNKNOWN,
            contentRating = null,
            url = json.optString("url", ""),
            publicUrl = json.optString("publicUrl", ""),
            coverUrl = json.optString("coverUrl", ""),
            largeCoverUrl = null,
            authors = emptySet(),
            source = source,
            tags = emptySet(),
            chapters = null,
        )
    }
}

fun sanitizeFileName(name: String): String =
    name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .trim()
        .trimEnd('.', ' ')
        .ifEmpty { "manga" }
