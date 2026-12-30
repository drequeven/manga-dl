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
import org.json.JSONWriter
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.RATING_UNKNOWN
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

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
    @Volatile var status: String = "queued" // queued, downloading, completed, partial, error
    @Volatile var message: String = "Na fila..."
    @Volatile var failedChapterIds: List<Long> = emptyList()
    val originalBytes = AtomicLong(0L)
    val finalBytes = AtomicLong(0L)
    internal val activeChapters = ConcurrentHashMap<Int, ChapterProgress>()
    internal val delivered = ConcurrentHashMap.newKeySet<Int>()
    internal var target: DeliveryTarget? = null
    @Volatile internal var resumeDelivery = false

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", manga.title)
        .put("source", manga.source.name)
        .put("contentRating", manga.contentRating?.name.orEmpty())
        .put("tags", JSONArray(manga.tags.map { it.title }))
        .put("compression", compression.label)
        .put("compressionId", compression.id)
        .put("totalChapters", totalChapters)
        .put("completedChapters", completedChapters)
        .put("failedChaptersCount", failedChaptersCount)
        .put("currentChapter", activeChapters.toSortedMap().values.joinToString(" + ") { it.title })
        .put("currentPage", activeChapters.values.sumOf { it.done.get() })
        .put("totalPages", activeChapters.values.sumOf { it.total })
        .put("inFlight", activeChapters.size)
        .put("delivered", delivered.size)
        .put("status", status)
        .put("message", message)
        .put("canRetry", target == null && (status == "error" || status == "partial"))
        .put("originalBytes", originalBytes.get())
        .put("finalBytes", finalBytes.get())
        .put("outputDir", outputDir.absolutePath)
        .put("createdAt", createdAt)
}

class DownloadManager(
    private val context: CliMangaLoaderContext,
    val rootDownloadsDir: File = File("downloads"),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, DownloadJob>()
    private data class NovelTask(val novel: JSONObject, val chapters: List<JSONObject>, val progress: JSONObject) {
        fun snapshot() = synchronized(progress) { JSONObject(progress.toString()) }
    }
    internal val novelClients = buildList<NovelClient> {
        add(WntlClient(context))
        add(WebnovelClient(context))
        NovelSite.entries.forEach { add(CatalogNovelClient(context, it)) }
    }.associateBy { it.source }
    private val novelJobs = ConcurrentHashMap<String, NovelTask>()
    private val writers = ConcurrentHashMap<File, kotlinx.coroutines.sync.Mutex>()
    private val limits = context.downloadLimits
    private fun deliveryRoot(chat: Long, thread: Int) = File(rootDownloadsDir, ".telegram/$chat/$thread")
    private val stateLock = Any()
    private val jobsStateFile = File(rootDownloadsDir, "downloads-jobs.json")

    init {
        rootDownloadsDir.mkdirs()
        loadState()
    }

    fun findLocalCbz(dir: File, orderIndex: Int, chapterTitle: String?): File? {
        if (!dir.exists() || !dir.isDirectory) return null
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) && f.length() > 0L }
            ?: return null

        val prefix = String.format("%04d_", orderIndex + 1)
        if (chapterTitle.isNullOrBlank()) return files.singleOrNull { it.name.startsWith(prefix) }
        val safeCh = sanitizeFileName(chapterTitle)
        return files.find { it.nameWithoutExtension == prefix + safeCh }
            ?: files.singleOrNull { it.nameWithoutExtension.endsWith("_$safeCh") }
    }

    fun listLocalCbzChapters(dir: File): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("cbz", ignoreCase = true) && f.length() > 0L }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    fun listDownloadedLibrary(): JSONObject {
        val dirs = rootDownloadsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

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
                null
            }

            val title = meta?.optString("title", "")?.ifBlank { dir.name } ?: dir.name
            val firstCbz = cbzFiles.firstOrNull()
            val firstEntry = firstCbz?.let { firstImageEntryInCbz(it) }
            val localThumbUrl = if (firstEntry != null) {
                val encManga = URLEncoder.encode(dir.name, Charsets.UTF_8)
                val encFile = URLEncoder.encode(firstCbz.name, Charsets.UTF_8)
                val encEntry = URLEncoder.encode(firstEntry, Charsets.UTF_8)
                "/api/reader/cbz-image?manga=$encManga&file=$encFile&entry=$encEntry"
            } else {
                ""
            }

            val isNovel = cbzFiles.isEmpty() && epubFiles.isNotEmpty()
            val obj = JSONObject()
                .put("id", meta?.opt("id")?.toString() ?: "local_${dir.name}")
                .put("title", title).put("localDir", dir.name)
                .put("contentRating", meta?.optString("contentRating").orEmpty())
                .put("isAdult", meta?.optBoolean("isAdult") == true).put("tags", meta?.opt("tags")).put("genre", meta?.opt("genre"))
                .put("altTitle", meta?.optString("altTitle").orEmpty())
                .put("url", meta?.optString("url", "") ?: "")
                .put("publicUrl", meta?.optString("publicUrl", "") ?: "")
                .put("coverUrl", meta?.optString("coverUrl", "") ?: "")
                .put("localThumbUrl", localThumbUrl)
                .put("source", meta?.optString("source", "") ?: if (isNovel) "WNTL" else "LOCAL")
                .put("authors", meta?.optString("authors").orEmpty().ifBlank { meta?.optString("author").orEmpty() })
                .put("lang", meta?.optString("lang").orEmpty())
                .put("description", meta?.optString("description").orEmpty())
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
        novelJobs.values.forEach { combined.add(it.snapshot()) }
        combined.sortByDescending { it.optLong("createdAt", 0L) }
        val arr = JSONArray()
        combined.forEach { arr.put(it) }
        return arr
    }

    fun removeJob(jobId: String): Boolean {
        if (jobs[jobId]?.let { it.target != null && (it.status in listOf("queued", "downloading") || it.resumeDelivery) } == true) return false
        val removedManga = jobs.remove(jobId) != null
        val removedNovel = novelJobs.remove(jobId) != null
        if (removedManga || removedNovel) saveState()
        return removedManga || removedNovel
    }

    @Synchronized
    fun retryNovel(id: String): JSONObject? {
        val task = novelJobs[id] ?: return null
        val old = task.snapshot()
        if (!old.optBoolean("canRetry")) return old
        val client = novelClients[task.novel.optString("source", "WNTL")] ?: error("Fonte da novel indisponível")
        return enqueueNovelEpub(client, task.novel, task.chapters, id, old.optLong("createdAt", System.currentTimeMillis()))
    }

    fun enqueueNovelEpub(
        client: NovelClient,
        novelJson: JSONObject,
        chapters: List<JSONObject>,
        jobId: String = UUID.randomUUID().toString().take(8),
        createdAt: Long = System.currentTimeMillis(),
    ): JSONObject {
        val novelId = novelJson.optString("id", "")
        val title = novelJson.optString("title", "Novel")
        val author = novelJson.optString("author", "")
        val desc = novelJson.optString("description", "")
        val coverUrl = novelJson.optString("coverUrl", "")
        val safeTitle = sanitizeFileName(title).take(75)
        require(novelId.isNotBlank())
        require(chapters.isNotEmpty())
        // Chapters completed from another source keep their own client, book ID and cache folder.
        val origins = chapters.map { chapterOrigin(it, client, novelId, title, novelClients) }
        chapters.forEachIndexed { i, ch -> origins[i].client.cacheName(origins[i].id, ch.getString("file")) }
        novelJson.put("source", client.source)
        val outDir = bookDirectory(rootDownloadsDir, novelJson).apply { mkdirs() }
        val cacheDir = File(outDir, ".novel_cache").apply { mkdirs() }

        chapters.indices.groupBy { origins[it] }.forEach { (origin, rows) ->
            val dir = if (origin.client === client) cacheDir else origin.client.cacheDir(rootDownloadsDir, origin.id, origin.title)
            dir.mkdirs()
            origin.client.rememberSelection(dir, origin.id, rows.map { chapters[it] })
        }
        File(outDir, "metadata.json").writeSafely(novelJson.toString(2))
        val jobObj = JSONObject()
            .put("id", jobId)
            .put("title", title)
            .put("source", "${client.source} (Novel)")
            .put("compression", "EPUB")
            .put("contentRating", novelJson.optString("contentRating"))
            .put("isAdult", novelJson.optBoolean("isAdult")).put("tags", novelJson.opt("tags"))
            .put("genre", novelJson.opt("genre")).put("altTitle", novelJson.opt("altTitle"))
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

        fun updateProgress(key: String, value: Any) = synchronized(jobObj) { jobObj.put(key, value) }
        val task = NovelTask(novelJson, chapters, jobObj)
        novelJobs[jobId] = task
        saveState()

        scope.launch {
            limits.jobs.withPermit(client.source) {
                updateProgress("status", "downloading")
                updateProgress("message", "Baixando capítulos da novel...")
                val chSem = Semaphore(limits.config.chapters)
                val downloaded = mutableMapOf<Int, EpubChapter>()


                try {
                    coroutineScope {
                        chapters.mapIndexed { idx, chJson ->
                            async {
                                chSem.withPermit {
                                    val chTitle = chJson.optString("title", "Chapter ${idx + 1}")
                                    val file = chJson.optString("file", "")
                                    val origin = origins[idx]
                                    val from = origin.client
                                    var ok = false
                                    repeat(3) { attempt ->
                                        if (ok) return@repeat
                                        try {
                                            val (_, md) = waitingForSource({ seconds ->
                                                updateProgress("message", "${from.source} pediu uma pausa. Continuo em ${seconds}s (${downloaded.size}/${chapters.size})...")
                                            }, novelRetryPauses(from.source)) {
                                                from.fetchChapterMarkdown(origin.id, file, origin.title, rootDownloadsDir)
                                            }
                                            if (md.isNotBlank()) {
                                                val cachedFile = File(from.cacheDir(rootDownloadsDir, origin.id, origin.title), from.cacheName(origin.id, file))
                                                if (cachedFile.length() == 0L) cachedFile.writeSafely(md)
                                                synchronized(jobObj) {
                                                    downloaded[idx] = EpubChapter(chTitle, md)
                                                    updateProgress("completedChapters", downloaded.size)
                                                    updateProgress("currentChapter", chTitle)
                                                    updateProgress("message", "Baixando capítulos (${downloaded.size}/${chapters.size})...")
                                                }
                                                ok = true
                                            }
                                        } catch (e: NovelAccessException) {
                                            throw e
                                        } catch (e: Exception) {
                                            if (attempt == 2) {
                                                AppLogger.error("${from.source}_DL", "Falha ao baixar $chTitle ($file): ${e.message}", e)
                                            } else {
                                                delay(700L * (attempt + 1))
                                            }
                                        }
                                    }

                                }
                            }
                        }.awaitAll()
                    }

                    val ordered = (chapters.indices).mapNotNull { downloaded[it] }
                    if (ordered.size != chapters.size) {
                        updateProgress("status", "error")
                        updateProgress("failedChaptersCount", chapters.size - ordered.size)
                        updateProgress("message", "Faltam ${chapters.size - ordered.size} capítulos. Retome para gerar o EPUB completo.")
                        return@withPermit
                    }

                    updateProgress("message", "Gerando arquivo EPUB...")
                    val firstNum = chapters.firstOrNull()?.optInt("number", 1) ?: 1
                    val lastNum = chapters.lastOrNull()?.optInt("number", chapters.size) ?: chapters.size
                    val epubName = if (chapters.size == 1) {
                        "${safeTitle}_Cap_${firstNum}.epub"
                    } else {
                        "${safeTitle}_Caps_${firstNum}-${lastNum}.epub"
                    }
                    val epubFile = File(outDir, epubName)
                    val coverBytes = client.fetchCoverBytes(coverUrl)

                    EpubBuilder.build(
                        outputFile = epubFile,
                        bookTitle = title,
                        author = author,
                        description = desc,
                        chapters = ordered,
                        coverBytes = coverBytes,
                        language = novelJson.optString("lang", "en"),
                    )

                    updateProgress("finalBytes", epubFile.length())
                    updateProgress("failedChaptersCount", 0)
                    updateProgress("status", "completed")
                    val count = if (ordered.size == 1) "1 capítulo" else "${ordered.size} capítulos"
                    updateProgress("message", "EPUB pronto: $epubName ($count)")
                } catch (e: Exception) {
                    AppLogger.error("${client.source}_DL", "Erro ao gerar EPUB de $title: ${e.message}", e)
                    updateProgress("status", "error")
                    updateProgress("message", "Erro ao gerar EPUB: ${e.message}")
                } finally {
                    updateProgress("canRetry", jobObj.optString("status") != "completed")
                    saveState()
                }
            }
        }

        return task.snapshot()
    }

    fun enqueue(
        manga: Manga,
        chapters: List<IndexedChapter>,
        compression: CompressionPreset = CompressionPreset.BALANCED,
    ): DownloadJob {
        val outDir = bookDirectory(rootDownloadsDir, manga.record()).apply { mkdirs() }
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
            limits.jobs.withPermit(manga.source.name) {
                runJob(job, job.chapters)
            }
        }
        return job
    }

    fun enqueueFullMangaAsync(
        mangaJson: JSONObject,
        compression: CompressionPreset = CompressionPreset.BALANCED,
        mode: String = "filtered",
    ) {
        val baseManga = mangaFromJson(mangaJson)
        val outDir = bookDirectory(rootDownloadsDir, mangaJson).apply { mkdirs() }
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
            limits.jobs.withPermit(baseManga.source.name) {
                try {
                    val details = context.fetchDetailsWithFallback(baseManga)
                    check(mode == "all" || (!isAdult(details.record()) &&
                        (mode != "strict" || details.contentRating?.name == "SAFE"))) { "Obra oculta pelo filtro" }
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

    fun retryJob(jobId: String, mode: String = "filtered"): DownloadJob? {
        val job = jobs[jobId] ?: return null
        if (job.target != null || job.status == "downloading" || job.status == "queued") return job

        if (job.chapters.isEmpty()) {
            job.status = "queued"
            job.message = "Tentando carregar capítulos novamente..."
            saveState()
            scope.launch {
                limits.jobs.withPermit(job.manga.source.name) {
                    try {
                        val details = context.fetchDetailsWithFallback(job.manga)
                        check(mode == "all" || (!isAdult(details.record()) &&
                            (mode != "strict" || details.contentRating?.name == "SAFE"))) { "Obra oculta pelo filtro" }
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
            limits.jobs.withPermit(job.manga.source.name) {
                runJob(job, toRetry, isManualRetry = true)
            }
        }
        return job
    }

    internal fun newDelivery(manga: Manga, chapters: List<IndexedChapter>, preset: CompressionPreset,
                             target: DeliveryTarget): DownloadJob {
        require(target.chat != 0L && target.thread > 0 && chapters.isNotEmpty())
        val dir = bookDirectory(deliveryRoot(target.chat, target.thread), manga.record()).apply { mkdirs() }
        saveMangaMetadata(dir, manga)
        val job = DownloadJob(UUID.randomUUID().toString(), manga, chapters, preset, dir)
        job.target = target
        jobs[job.id] = job
        try {
            saveState(strict = true)
        } catch (e: Exception) {
            jobs.remove(job.id)
            throw e
        }
        return job
    }

    internal fun pendingDeliveries() = jobs.values.filter { it.target != null && it.resumeDelivery }
        .sortedBy { it.createdAt }

    internal suspend fun runDelivery(job: DownloadJob, deliver: suspend (IndexedChapter, File) -> Boolean) =
        runBatchedDelivery(job, 1) { ready ->
            if (deliver(ready.first().item, ready.first().file)) 1 else 0
        }

    internal suspend fun runBatchedDelivery(job: DownloadJob, width: Int, send: suspend (List<ReadyChapter>) -> Int) {
        val deliver = DeliveryBatch(width.coerceIn(1, limits.config.ahead), send)
        job.resumeDelivery = false
        job.status = "queued"
        limits.jobs.withPermit(job.manga.source.name) { runJob(job, job.chapters, deliver = deliver) }
    }

    internal fun transferStatus() = limits.status()

    private suspend fun runJob(
        job: DownloadJob,
        targetChapters: List<IndexedChapter>,
        isManualRetry: Boolean = false,
        deliver: DeliveryBatch? = null,
    ) {
        val lock = writers.computeIfAbsent(job.outputDir.absoluteFile) { kotlinx.coroutines.sync.Mutex() }
        lock.lock()
        try {
            runExclusive(job, targetChapters, isManualRetry, deliver)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            job.failedChapterIds = job.chapters.filterNot { it.orderIndex in job.delivered }.map { it.chapter.id }
            job.failedChaptersCount = job.failedChapterIds.size
            job.status = if (job.delivered.isEmpty()) "error" else "partial"
            job.message = e.message ?: "Falha na tarefa"
            saveState()
            AppLogger.warn("DOWNLOAD", "Tarefa ${job.id} interrompida: ${e.javaClass.simpleName}")
        } finally {
            lock.unlock()
        }
    }

    private suspend fun runExclusive(job: DownloadJob, targetChapters: List<IndexedChapter>, isManualRetry: Boolean, deliver: DeliveryBatch?) {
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
        val failed = mutableListOf<IndexedChapter>()
        val active = job.activeChapters
        val pending = ConcurrentHashMap<Int, Long>()
        val slots = Semaphore(limits.config.chapters)

        fun release(index: Int) {
            pending.remove(index)?.let {
                limits.readyBytes.addAndGet(-it)
                limits.readyCount.decrementAndGet()
            }
        }

        suspend fun prepare(item: IndexedChapter): File? {
            val chapter = item.chapter
            val label = chapter.title?.takeIf { it.isNotBlank() } ?: "Cap_${chapter.number}"
            val cbz = chapterCbzFile(job.outputDir, item)
            if (cbz.isFile && cbz.length() > 0) {
                if (deliver != null) {
                    check(limits.packing.withPermit { PageEngine.validArchive(cbz) }) {
                        "CBZ pendente inválido. Confira ${cbz.name} antes de retomar."
                    }
                }
                return cbz
            }
            val tmp = File(job.outputDir, "${cbz.name}.tmp")
            val dir = File(cacheRoot, if (chapter.id != 0L) chapter.id.toString() else "index-${item.orderIndex}")
            val progress = ChapterProgress(label)
            active[item.orderIndex] = progress
            try {
                // Only this writer owns this chapter's temporary files.
                if (tmp.isFile) tmp.delete()
                dir.listFiles()?.filter { it.isFile && (it.name.startsWith(".page-") || it.name.startsWith(".jpg-")) && it.name.endsWith(".tmp") }
                    ?.forEach { it.delete() }
                limits.requireSpace(job.outputDir)
                val pages = getPagesWithRetry(parser, chapter)
                check(pages.isNotEmpty()) { "Capítulo sem páginas" }
                dir.mkdirs()
                fun files() = dir.listFiles().orEmpty().filter { it.isFile && it.length() > 0 &&
                    it.extension.lowercase() in setOf("jpg", "jpeg", "webp", "png", "avif") }
                    .associateBy { it.nameWithoutExtension.toIntOrNull() }
                val existing = files()
                val missing = pages.indices.filter { it + 1 !in existing }
                progress.total = pages.size
                progress.done.set(pages.size - missing.size)
                job.message = "Baixando ${active.size} capítulo(s)"
                limitedEach(missing, limits.config.pageWorkers) { pageIdx ->
                    val page = downloadPageWithRetry(parser, pages[pageIdx], job.manga.publicUrl,
                        job.compression, dir, pageIdx + 1)
                    if (page != null) {
                        job.originalBytes.addAndGet(page.originalSize)
                        job.finalBytes.addAndGet(page.file.length())
                        progress.done.incrementAndGet()
                    }
                }
                val byNumber = files()
                val cached = pages.indices.map { byNumber[it + 1] ?: error("Página ${it + 1} pendente") }
                limits.packing.withPermit {
                    limits.requireSpace(job.outputDir, cached.sumOf { it.length() })
                    try {
                        if (tmp.exists()) check(tmp.delete())
                        PageEngine.pack(tmp, cached)
                        tmp.publishTo(cbz)
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
                dir.deleteRecursively()
                return cbz
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                job.message = "Falha em $label: ${e.message}"
                AppLogger.warn("DOWNLOAD", job.message)
                return null
            } finally {
                active.remove(item.orderIndex)
            }
        }

        try {
            val chapters = targetChapters.sortedBy { it.orderIndex }
                .distinctBy { it.orderIndex }.filterNot { it.orderIndex in job.delivered }
            val window = if (deliver == null) limits.config.chapters else limits.config.ahead
            val ready = ArrayList<ReadyChapter>()
            suspend fun flush(all: Boolean) {
                val batch = checkNotNull(deliver)
                while (ready.isNotEmpty() && (all || ready.size >= batch.width)) {
                    job.message = "Enviando ${ready.first().file.name}"
                    val count = batch.send(ready.toList())
                    check(count in 1..ready.size) { "Entrega pendente. CBZ preservado para conferência." }
                    val confirmed = ready.take(count)
                    job.delivered.addAll(confirmed.map { it.item.orderIndex })
                    job.completedChapters = job.delivered.size
                    saveState(strict = true)
                    for ((item, file) in confirmed) {
                        if (!file.delete()) AppLogger.warn("DOWNLOAD", "CBZ confirmado ainda no disco")
                        release(item.orderIndex)
                    }
                    ready.subList(0, count).clear()
                }
            }
            orderedWindow(chapters, window, { count ->
                val inCache = cacheRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                val packing = job.outputDir.listFiles().orEmpty()
                    .filter { it.name.endsWith(".cbz.tmp") }.sumOf { it.length() }
                limits.canPrefetch(job.outputDir.usableSpace, inCache + packing, count + ready.size)
            }, { item ->
                var file = slots.withPermit { prepare(item) }
                if (file == null && job.outputDir.usableSpace > limits.config.reserve) {
                    delay(3000)
                    file = slots.withPermit { prepare(item) }
                }
                if (file != null && deliver != null) {
                    pending[item.orderIndex] = file.length()
                    limits.readyBytes.addAndGet(file.length())
                    limits.readyCount.incrementAndGet()
                }
                file
            }, { item, file ->
                if (file == null) {
                    failed.add(item)
                    if (deliver != null) {
                        flush(true)
                        error("Capítulo ${item.orderIndex + 1} pendente. ${job.message}")
                    }
                } else if (deliver != null) {
                    ready.add(ReadyChapter(item, file))
                    // Flush the tail, oversized single files or a full prefetch buffer immediately.
                    flush(item === chapters.last() || file.length() >= 19 * MIB ||
                        !limits.canPrefetch(job.outputDir.usableSpace, 0, 0))
                }
                if (deliver == null) {
                    updateCompletedCount(job)
                    saveState()
                }
            })
        } finally {
            pending.keys.toList().forEach(::release)
        }
        val remainingFailures = failed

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

    fun cbzNameFor(item: IndexedChapter): String = chapterCbzFile(File("."), item).name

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
            if (item.orderIndex in job.delivered || (job.target == null && cbzFile.exists() && cbzFile.length() > 0L)) {
                done++
            }
        }
        job.completedChapters = done
    }

    private fun saveMangaMetadata(outDir: File, manga: Manga) {
        File(outDir, "metadata.json").writeSafely(manga.record().toString(2))
    }

    private fun saveState(strict: Boolean = false) {
        synchronized(stateLock) {
            try {
                jobsStateFile.writeUtf8Safely { writer ->
                    val queue = JSONWriter(writer).array()
                    for (job in jobs.values.sortedByDescending { it.createdAt }) {
                        queue.`object`()
                            .key("id").value(job.id)
                            .key("manga").value(mangaToJson(job.manga))
                            .key("chapters").array()
                        for (item in job.chapters) {
                            val ch = item.chapter
                            queue.`object`()
                                .key("orderIndex").value(item.orderIndex.toLong())
                                .key("id").value(ch.id.toString())
                                .key("title").value(ch.title.orEmpty())
                                .key("number").value(ch.number.toDouble())
                                .key("volume").value(ch.volume.toLong())
                                .key("url").value(ch.url)
                                .key("scanlator").value(ch.scanlator.orEmpty())
                                .key("uploadDate").value(ch.uploadDate)
                                .key("branch").value(ch.branch.orEmpty())
                                .endObject()
                        }
                        queue.endArray()
                            .key("telegramChat").value(job.target?.chat?.toString())
                            .key("telegramThread").value(job.target?.thread)
                            .key("telegramReplay").value(job.target?.replay == true)
                            .key("resumeDelivery").value(job.resumeDelivery)
                            .key("delivered").value(JSONArray(job.delivered.toList()))
                            .key("compressionId").value(job.compression.id)
                            .key("outputDir").value(job.outputDir.absolutePath)
                            .key("createdAt").value(job.createdAt)
                            .key("status").value(job.status)
                            .key("message").value(job.message)
                            .key("failedChapterIds").value(JSONArray(job.failedChapterIds.map { it.toString() }))
                            .key("originalBytes").value(job.originalBytes.get())
                            .key("finalBytes").value(job.finalBytes.get())
                            .endObject()
                    }
                    novelJobs.values.forEach { task ->
                        queue.`object`().key("novel").value(task.novel).key("chapters").array()
                        task.chapters.forEach { queue.value(it) }
                        queue.endArray().key("progress").value(task.snapshot()).endObject()
                    }
                    queue.endArray()
                }
            } catch (e: Exception) {
                AppLogger.error("QUEUE", "Falha ao salvar fila", e)
                if (strict) throw e
            }
        }
    }

    private fun loadState() {
        if (!jobsStateFile.exists()) return
        try {
            val arr = JSONArray(jobsStateFile.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val novel = obj.optJSONObject("novel")
                if (novel != null) {
                    val progress = obj.getJSONObject("progress")
                    val chapters = obj.getJSONArray("chapters")
                    if (progress.optString("status") != "completed") {
                        progress.put("canRetry", true).put("status", "error")
                            .put("message", "EPUB pendente. Retome para aproveitar os capítulos salvos.")
                    }
                    novelJobs[progress.getString("id")] = NovelTask(novel,
                        List(chapters.length()) { chapters.getJSONObject(it) }, progress)
                    continue
                }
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

                val chat = obj.optLong("telegramChat", 0)
                val thread = obj.optInt("telegramThread", 0)
                val root = if (chat != 0L && thread > 0) deliveryRoot(chat, thread) else rootDownloadsDir
                val outDir = bookDirectory(root, mangaJson)
                if (chat == 0L) outDir.mkdirs()
                val job = DownloadJob(
                    id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                    manga = manga,
                    chapters = chapters,
                    compression = CompressionPreset.fromId(obj.optString("compressionId", "balanced")),
                    outputDir = outDir,
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                )
                if (chat != 0L && thread > 0) {
                    job.target = DeliveryTarget(chat, thread, obj.optBoolean("telegramReplay"))
                    job.resumeDelivery = obj.optBoolean("resumeDelivery") || obj.optString("status") in listOf("downloading", "queued")
                    obj.optJSONArray("delivered")?.let { ids ->
                        for (k in 0 until ids.length()) job.delivered.add(ids.getInt(k))
                    }
                }
                job.originalBytes.set(obj.optLong("originalBytes", 0L))
                job.finalBytes.set(obj.optLong("finalBytes", 0L))
                updateCompletedCount(job)

                val savedStatus = obj.optString("status", "partial")
                if (job.resumeDelivery) {
                    job.status = "queued"
                    job.message = "Aguardando retomada do Telegram"
                } else if (savedStatus == "downloading" || savedStatus == "queued") {
                    val missingIds = chapters.filterNot { it.orderIndex in job.delivered }.filter { item ->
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
        } catch (e: Exception) {
            AppLogger.error("QUEUE", "Falha ao ler fila", e)
            throw IllegalStateException("Fila inválida. Arquivo original preservado.", e)
        }
    }

    private fun mangaToJson(m: Manga) = m.record()

    private suspend fun getPagesWithRetry(
        parser: org.koitharu.kotatsu.parsers.MangaParser,
        chapter: MangaChapter,
    ): List<org.koitharu.kotatsu.parsers.model.MangaPage> {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return limits.fetch(chapter.source.name) { parser.getPages(chapter) }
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
        preset: CompressionPreset,
        dir: File,
        number: Int,
    ): CachedPage? {
        repeat(3) { attempt ->
            try {
                val imageUrl = limits.fetch(page.source.name) { parser.getPageUrl(page) }
                val req = Request.Builder().url(imageUrl).get()
                    .header("Accept", "image/webp,image/png;q=0.9,image/jpeg,*/*;q=0.8")
                    .header("User-Agent", context.getDefaultUserAgent())
                    .tag(MangaSource::class.java, page.source)
                    .apply { if (referer.isNotBlank()) header("Referer", referer) }.build()
                val host = req.url.host
                val raw = File.createTempFile(".page-", ".tmp", dir)
                try {
                    val ext = limits.fetch(host, page.source.name) {
                        context.httpClient.newCall(req).execute().use { resp ->
                            check(resp.isSuccessful) { "HTTP ${resp.code} em $host" }
                            val length = resp.body.contentLength()
                            limits.requireSpace(dir, length)
                            val copied = raw.outputStream().use { output ->
                                val input = resp.body.byteStream()
                                val buffer = ByteArray(64 * 1024)
                                var size = 0L
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    if (size / MIB != (size + n) / MIB) limits.requireSpace(dir, n.toLong())
                                    output.write(buffer, 0, n)
                                    size += n
                                }
                                size
                            }
                            check(copied > 0 && (length < 0 || copied == length)) { "Página incompleta" }
                            val ct = resp.header("Content-Type").orEmpty().lowercase()
                            when {
                                "png" in ct -> "png"
                                "webp" in ct -> "webp"
                                "avif" in ct -> "avif"
                                else -> "jpg"
                            }
                        }
                    }
                    return limits.conversion.withPermit {
                        ImageCompressor.finishPage(raw, ext, preset, dir, number)
                    }
                } finally {
                    raw.delete()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (attempt == 2 || dir.usableSpace <= limits.config.reserve) {
                    AppLogger.warn("PAGE_DL", "Falha em ${page.source.name} (${e.javaClass.simpleName})")
                    return null
                }
            }
            delay(800L * (attempt + 1))
        }
        return null
    }

    fun mangaFromJson(json: JSONObject): Manga {
        val sourceName = json.optString("source", "")
        val source = context.parsers.findSource(sourceName)
            ?: error("Fonte '$sourceName' não encontrada ou removida.")
        val mangaId = json.opt("id")?.toString()?.toLongOrNull() ?: 0L
        return Manga(
            id = mangaId,
            title = json.optString("title", "Sem título"),
            altTitles = json.optJSONArray("altTitles")?.let { a -> List(a.length()) { a.optString(it) }.toSet() }
                ?: setOfNotNull(json.optString("altTitle").takeIf { it.isNotBlank() }),
            state = null,
            rating = RATING_UNKNOWN,
            contentRating = org.koitharu.kotatsu.parsers.model.ContentRating.entries.find { it.name == json.optString("contentRating") },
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
