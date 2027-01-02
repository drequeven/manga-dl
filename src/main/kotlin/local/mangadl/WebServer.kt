package local.mangadl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.zip.ZipFile

class WebServer(
    private val context: CliMangaLoaderContext,
    downloadManager: DownloadManager? = null,
) {
    private val downloadManager by lazy { downloadManager ?: DownloadManager(context) }
    private val adultSources by lazy {
        context.parsers.sources.filter { it.contentType.name == "HENTAI" ||
            isAdult(JSONObject().put("name", it.name).put("title", it.title)) }.map { it.name }.toSet()
    }

    private fun HttpExchange.mode() = requestHeaders.getFirst("X-Content-Mode")
        ?: if (requestURI.path == "/api/telegram/image") parseQuery(requestURI.rawQuery)["mode"] ?: "filtered" else "filtered"
    private fun HttpExchange.hidden(item: JSONObject, filter: String = mode()) = filter != "all" && (
        item.optString("source") in adultSources || isAdult(item) ||
            (filter == "strict" && !item.optString("contentRating").equals("SAFE", true))
        )

    private fun localDirectory(item: JSONObject): File {
        val root = downloadManager.rootDownloadsDir.canonicalFile
        val name = item.optString("localDir")
        val dir = if (name.isBlank()) bookDirectory(root, item) else File(root, name)
        require(dir.canonicalFile.parentFile == root)
        return dir.canonicalFile
    }

    private lateinit var server: HttpServer
    var port: Int = 8080
        private set

    fun start(preferredPort: Int = 8080) {
        port = findAvailablePort(preferredPort)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        server.executor = Executors.newVirtualThreadPerTaskExecutor()

        server.createContext("/") { ex -> handleStatic(ex) }
        server.createContext("/api/sources") { ex -> handleSources(ex) }
        server.createContext("/api/search") { ex -> handleSearch(ex) }
        server.createContext("/api/backup") { ex -> handleGetBackup(ex) }
        server.createContext("/api/backup/import") { ex -> handleImportBackup(ex) }
        server.createContext("/api/manga/details") { ex -> handleMangaDetails(ex) }
        server.createContext("/api/download") { ex -> handleDownload(ex) }
        server.createContext("/api/download-batch") { ex -> handleDownloadBatch(ex) }
        server.createContext("/api/downloads") { ex -> handleListDownloads(ex) }
        server.createContext("/api/downloads/retry") { ex -> handleRetryDownload(ex) }
        server.createContext("/api/downloads/remove") { ex -> handleRemoveDownload(ex) }
        server.createContext("/api/library") { ex -> handleLibrary(ex) }
        server.createContext("/api/telegram/") { ex -> handleTelegram(ex) }
        System.getenv("MANGA_DL_DAV_PASSWORD")?.takeIf { it.isNotBlank() }?.let { password ->
            val dav = LibraryDav(password, { telegramLibrary }) { c ->
                c.source !in adultSources && !isAdult(c.metadata())
            }
            server.createContext("/dav", dav::handle)
        }
        server.createContext("/api/reader/pages") { ex -> handleReaderPages(ex) }
        server.createContext("/api/reader/cbz-image") { ex -> handleCbzImage(ex) }
        server.createContext("/api/proxy-image") { ex -> handleProxyImage(ex) }
        server.createContext("/api/open-folder") { ex -> handleOpenFolder(ex) }
        server.createContext("/api/logs") { ex -> handleGetLogs(ex) }
        server.createContext("/api/logs/clear") { ex -> handleClearLogs(ex) }
        server.createContext("/api/open-logs") { ex -> handleOpenLogs(ex) }
        for (client in downloadManager.novelClients.values) {
            val base = "/api/novels/${client.source.lowercase()}"
            server.createContext(base) { ex -> handleNovel(ex, client, ex.requestURI.path.removePrefix(base)) }
        }

        server.start()
        forumSync.watch { telegramLibrary.index.refresh() }
    }

    private val telegramLibrary by lazy {
        // The parser client has source-specific interceptors and a shared cookie jar.
        TelegramLibrary(File("telegram-data"), okhttp3.OkHttpClient(), runCatching { telegramToken() }.getOrDefault(""))
            .also { library -> Runtime.getRuntime().addShutdownHook(Thread { library.close() }) }
    }
    private val readerSlots = java.util.concurrent.Semaphore(2, true)
    private val forumSync = ForumSync().also { sync ->
        Runtime.getRuntime().addShutdownHook(Thread { sync.close() })
    }

    fun startMobile() {
        val mobile = MobileReader(mobilePassword(File("telegram-data"))) { ex -> handleTelegram(ex, true) }
        mobile.start(8787)
        forumSync.watch { telegramLibrary.index.refresh() }
    }

    private fun handleTelegram(ex: HttpExchange, mobile: Boolean = false) {
        if (!mobile && !ex.localLibraryRequest()) return sendError(ex, 403, "Acesso local apenas.")
        val params = parseQuery(ex.requestURI.rawQuery)
        val filter = if (mobile) "filtered" else ex.mode()
        try {
            val library = telegramLibrary
            if (!mobile && ex.requestURI.path == "/api/telegram/sync") {
                if (ex.requestMethod == "POST" && ex.requestHeaders.getFirst("X-Forum-Sync") == "1") {
                    if (!library.hasRanges) return sendError(ex, 400, "Configure o MTProto e o token do bot.")
                    forumSync.start(params["rebuild"] == "1")
                } else if (ex.requestMethod != "GET") return sendError(ex, 403, "Pedido inválido.")
                return sendJson(ex, 200, forumSync.status())
            }
            if (ex.requestMethod != "GET") return sendError(ex, 405, "Método inválido.")
            val revision = forumSync.revision()
            library.index.refresh()
            if (ex.requestURI.path == "/api/telegram/library") {
                val rows = JSONArray()
                for (c in library.index.list()) {
                    if (ex.hidden(c.metadata(), filter)) continue
                    rows.put(JSONObject().put("id", c.id).put("group", c.group).put("title", c.title)
                        .put("source", c.source).put("label", c.label)
                        .put("readable", library.canRead && (library.hasRanges ||
                            (c.chunk <= 20 * MIB && c.bytes <= c.files.size * 20 * MIB && c.files.all { it.isNotBlank() }))))
                }
                return sendJson(ex, 200, JSONObject().put("chapters", rows).put("configured", library.canRead)
                    .put("ranges", library.hasRanges).put("revision", revision))
            }
            val c = library.index.get(params["id"].orEmpty())?.takeUnless { ex.hidden(it.metadata(), filter) }
                ?: return sendError(ex, 404, "Capítulo indisponível.")
            if (!library.canRead) return sendError(ex, 503, "Defina TELEGRAM_BOT_TOKEN_FILE no PC.")
            readerSlots.acquire()
            try {
                if (ex.requestURI.path == "/api/telegram/pages" && library.hasRanges && params.containsKey("ahead")) {
                    val following = params.getValue("ahead").split(',', limit = 5).take(4)
                        .mapNotNull { library.index.get(it) }
                        .filter { it.group == c.group && it.chat == c.chat && !ex.hidden(it.metadata(), filter) }
                    library.prime(c, following)
                }
                val archive = library.archive(c)
                when (ex.requestURI.path) {
                    "/api/telegram/pages" -> {
                        val pages = JSONArray()
                        val mode = filter.takeIf { it == "all" || it == "strict" } ?: "filtered"
                        repeat(archive.count) { pages.put("/api/telegram/image?id=${c.id}&page=$it&mode=$mode") }
                        sendJson(ex, 200, JSONObject().put("pages", pages).put("sourceType", "telegram"))
                    }
                    "/api/telegram/image" -> {
                        val i = params["page"]?.toIntOrNull()?.takeIf { it in 0 until archive.count }
                            ?: return sendError(ex, 400, "Página inválida.")
                        val bytes = archive.page(i)
                        val ext = archive.extension(i).let { if (it == "jpg") "jpeg" else it }
                        ex.responseHeaders.set("Content-Type", "image/$ext")
                        ex.responseHeaders.set("Cache-Control", "private, no-store")
                        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }
                    else -> sendError(ex, 404, "Rota inválida.")
                }
            } finally { readerSlots.release() }
        } catch (_: Exception) {
            if (ex.responseCode == -1) sendError(ex, 502, "Falha ao ler a biblioteca. Confira o histórico, o acesso do bot e a configuração do MTProto.")
        } finally { ex.close() }
    }

    private fun findAvailablePort(startPort: Int): Int {
        for (p in startPort..(startPort + 20)) {
            try {
                ServerSocket(p).use { return p }
            } catch (_: Exception) {
                // try next
            }
        }
        return 0
    }

    private fun handleStatic(ex: HttpExchange) {
        if (ex.requestMethod != "GET") {
            sendText(ex, 405, "Method Not Allowed")
            return
        }
        val path = ex.requestURI.path
        if (path !in setOf("/", "/index.html", "/preload.js")) {
            sendText(ex, 404, "Not Found")
            return
        }
        val script = path == "/preload.js"
        val stream = javaClass.classLoader.getResourceAsStream(if (script) "web/preload.js" else "web/index.html")
        if (stream == null) {
            sendText(ex, 500, "web/index.html not found in resources")
            return
        }
        val bytes = stream.use { it.readBytes() }
        ex.responseHeaders.set("Content-Type", if (script) "text/javascript; charset=utf-8" else "text/html; charset=utf-8")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun handleSources(ex: HttpExchange) {
        try {
            val params = parseQuery(ex.requestURI.rawQuery)
            val lang = params["lang"].orEmpty().trim().lowercase()
            val q = params["q"].orEmpty().trim().lowercase()

            val arr = JSONArray()
            context.parsers.sources
                .asSequence()
                .filter { !it.isBroken }
                .filter { ex.mode() == "all" || it.name !in adultSources }
                .filter { lang.isEmpty() || it.locale.lowercase().startsWith(lang) }
                .filter {
                    q.isEmpty() ||
                        it.title.lowercase().contains(q) ||
                        it.name.lowercase().contains(q)
                }
                .sortedBy { it.title.lowercase() }
                .forEach { src ->
                    arr.put(
                        JSONObject()
                            .put("name", src.name)
                            .put("title", src.title)
                            .put("locale", src.locale)
                            .put("contentType", src.contentType.name),
                    )
                }

            sendJson(ex, 200, JSONObject().put("sources", arr))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao listar fontes")
        }
    }

    private fun handleSearch(ex: HttpExchange) {
        try {
            val params = parseQuery(ex.requestURI.rawQuery)
            val sourceName = params["source"].orEmpty().trim()
            val query = params["q"].orEmpty().trim()
            val offset = params["offset"]?.toIntOrNull() ?: 0
            val orderName = params["order"].orEmpty().trim().uppercase()

            val source = context.parsers.findSource(sourceName)
                ?: return sendError(ex, 400, "Fonte '$sourceName' não encontrada")

            if (ex.mode() != "all" && source.name in adultSources)
                return sendJson(ex, 200, JSONObject().put("items", JSONArray()).put("rawCount", 0))
            val parser = context.newParserInstance(source)
            val order = SortOrder.entries.find { it.name == orderName }
                ?: parser.availableSortOrders.firstOrNull()
                ?: SortOrder.POPULARITY

            val list = runBlocking {
                parser.getList(
                    offset = offset,
                    order = order,
                    filter = MangaListFilter(query = query.ifBlank { null }),
                )
            }

            val arr = JSONArray()
            list.forEach { arr.put(mangaToJson(it)) }
            sendJson(ex, 200, JSONObject().put("items", arr).put("rawCount", list.size))
        } catch (e: Exception) {
            AppLogger.error("SEARCH", "Erro ao buscar catálogo: ${e.message}", e)
            sendError(ex, 500, e.message ?: "Erro ao buscar catálogo")
        }
    }

    private fun handleGetBackup(ex: HttpExchange) {
        try {
            sendJson(ex, 200, BackupImporter.loadCached())
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao carregar backup")
        }
    }

    private fun handleImportBackup(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val bytes = ex.requestBody.use { it.readBytes() }
            if (bytes.isEmpty()) {
                sendError(ex, 400, "Arquivo vazio")
                return
            }
            val result = BackupImporter.importZip(bytes)
            sendJson(ex, 200, result)
        } catch (e: Exception) {
            sendError(ex, 500, "Erro ao ler backup do Futon: ${e.message}")
        }
    }

    private fun handleMangaDetails(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            if (ex.hidden(body)) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
            val directory = localDirectory(body)

            val details = try {
                if (body.optString("source") == "LOCAL") error("Biblioteca local")
                val baseManga = downloadManager.mangaFromJson(body)
                runBlocking { context.fetchDetailsWithFallback(baseManga) }
            } catch (onlineErr: Exception) {
                val localFiles = downloadManager.listLocalCbzChapters(directory)
                if (localFiles.isEmpty()) throw onlineErr

                val chaptersArr = JSONArray()
                localFiles.forEachIndexed { idx, file ->
                    val displayName = file.nameWithoutExtension.replace(Regex("^\\d{4}_"), "")
                    chaptersArr.put(
                        JSONObject()
                            .put("index", idx)
                            .put("id", "local_$idx")
                            .put("title", displayName)
                            .put("number", (idx + 1).toFloat())
                            .put("volume", 0)
                            .put("scanlator", "Local CBZ")
                            .put("branch", "")
                            .put("uploadDate", file.lastModified())
                            .put("downloaded", true)
                            .put("localFile", file.name),
                    )
                }
                val offlineResp = JSONObject(body.toString())
                    .put("description", "Modo offline (fonte indisponível: ${onlineErr.message}). Mostrando capítulos já baixados.")
                    .put("chapters", chaptersArr)
                sendJson(ex, 200, offlineResp)
                return
            }

            if (ex.hidden(details.record())) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
            val chapterDir = if (body.has("localDir")) directory else localDirectory(details.record())
            val chaptersArr = JSONArray()
            details.chapters.orEmpty().forEachIndexed { idx, ch ->
                val chTitle = ch.title?.takeIf { it.isNotBlank() } ?: "Capítulo ${ch.number}"
                val localCbz = downloadManager.findLocalCbz(chapterDir, idx, ch.title?.takeIf { it.isNotBlank() } ?: "Cap_${ch.number}")
                chaptersArr.put(
                    JSONObject()
                        .put("index", idx)
                        .put("id", ch.id.toString())
                        .put("title", chTitle)
                        .put("number", ch.number)
                        .put("volume", ch.volume)
                        .put("scanlator", ch.scanlator.orEmpty())
                        .put("branch", ch.branch.orEmpty())
                        .put("uploadDate", ch.uploadDate)
                        .put("downloaded", localCbz != null)
                        .put("localFile", localCbz?.name.orEmpty()),
                )
            }

            val resp = mangaToJson(details)
                .put("localDir", body.opt("localDir"))
                .put("description", details.description.orEmpty())
                .put("chapters", chaptersArr)

            sendJson(ex, 200, resp)
        } catch (e: Exception) {
            AppLogger.error("DETAILS", "Erro ao carregar detalhes: ${e.message}", e)
            sendError(ex, 500, e.message ?: "Erro ao carregar detalhes do mangá")
        }
    }

    private fun handleDownload(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            val mangaJson = body.getJSONObject("manga")
            val chapterIdsJson = body.optJSONArray("chapterIds") ?: JSONArray()
            val chapterIndicesJson = body.optJSONArray("chapterIndices") ?: JSONArray()
            val compression = CompressionPreset.fromId(body.optString("compression", "balanced"))
            val requestedIds = mutableSetOf<Long>()
            for (i in 0 until chapterIdsJson.length()) {
                chapterIdsJson.opt(i)?.toString()?.toLongOrNull()?.let { requestedIds.add(it) }
            }
            val requestedIndices = mutableSetOf<Int>()
            for (i in 0 until chapterIndicesJson.length()) {
                val idxVal = chapterIndicesJson.optInt(i, -1)
                if (idxVal >= 0) requestedIndices.add(idxVal)
            }

            val baseManga = downloadManager.mangaFromJson(mangaJson)
            val details = runBlocking { context.fetchDetailsWithFallback(baseManga) }
            if (ex.hidden(details.record())) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
            val selectedChapters = details.chapters.orEmpty()
                .mapIndexedNotNull { idx, ch ->
                    if (ch.id in requestedIds || idx in requestedIndices) IndexedChapter(idx, ch) else null
                }

            if (selectedChapters.isEmpty()) {
                sendError(ex, 400, "Nenhum capítulo válido selecionado")
                return
            }

            val job = downloadManager.enqueue(details, selectedChapters, compression)
            sendJson(ex, 200, JSONObject().put("job", job.toJson()))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao iniciar download")
        }
    }

    private fun handleDownloadBatch(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            val items = body.optJSONArray("items") ?: JSONArray()
            val compression = CompressionPreset.fromId(body.optString("compression", "balanced"))
            if (items.length() == 0) {
                sendError(ex, 400, "Nenhum mangá selecionado")
                return
            }
            var count = 0
            for (i in 0 until items.length()) {
                val mangaJson = items.optJSONObject(i) ?: continue
                if (ex.hidden(mangaJson)) continue
                downloadManager.enqueueFullMangaAsync(mangaJson, compression, ex.mode())
                count++
            }
            sendJson(ex, 200, JSONObject().put("queued", count))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao enfileirar downloads em lote")
        }
    }

    private fun handleReaderPages(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            val mangaJson = body.getJSONObject("manga")
            if (ex.hidden(mangaJson)) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
            val chapterIndex = body.optInt("chapterIndex", -1)
            val chapterId = body.opt("chapterId")?.toString()?.toLongOrNull()
            val chapterTitle = body.optString("chapterTitle", "")
            val explicitLocalFile = body.optString("localFile", "")

            // 1) Prioritize downloaded local CBZ if available
            val mangaDir = localDirectory(mangaJson)
            val localFile: File? = when {
                explicitLocalFile.isNotBlank() -> {
                    val f = File(mangaDir, explicitLocalFile).canonicalFile
                    if (f.parentFile == mangaDir && f.extension.equals("cbz", true) && f.length() > 0L) f else null
                }
                chapterIndex >= 0 -> downloadManager.findLocalCbz(mangaDir, chapterIndex, chapterTitle)
                else -> null
            }

            if (localFile != null) {
                val imageExts = setOf("jpg", "jpeg", "png", "webp", "avif", "gif")
                val entries = ZipFile(localFile).use { zip ->
                    zip.entries().asSequence()
                        .filter { !it.isDirectory }
                        .filter { it.name.substringAfterLast('.', "").lowercase() in imageExts }
                        .sortedWith(compareBy({ it.name.substringAfterLast('/').substringBeforeLast('.').toIntOrNull() ?: Int.MAX_VALUE }, { it.name }))
                        .map { it.name }
                        .toList()
                }
                if (entries.isNotEmpty()) {
                    val pagesArr = JSONArray()
                    val encManga = URLEncoder.encode(mangaDir.name, Charsets.UTF_8)
                    val encFile = URLEncoder.encode(localFile.name, Charsets.UTF_8)
                    for (entryName in entries) {
                        val encEntry = URLEncoder.encode(entryName, Charsets.UTF_8)
                        pagesArr.put("/api/reader/cbz-image?manga=$encManga&file=$encFile&entry=$encEntry")
                    }
                    sendJson(
                        ex,
                        200,
                        JSONObject()
                            .put("sourceType", "local")
                            .put("localFile", localFile.name)
                            .put("pages", pagesArr),
                    )
                    return
                }
            }

            // 2) Fallback to online source
            val baseManga = downloadManager.mangaFromJson(mangaJson)
            val parser = context.parserFor(baseManga.source)
            val details = runBlocking { context.fetchDetailsWithFallback(baseManga) }
            if (ex.hidden(details.record())) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
            val chapters = details.chapters.orEmpty()
            val targetChapter = chapters.find { chapterId != null && it.id == chapterId }
                ?: chapters.getOrNull(chapterIndex)
                ?: return sendError(ex, 404, "Capítulo não encontrado na fonte")

            val pages = runBlocking { parser.getPages(targetChapter) }
            val pagesArr = JSONArray()
            val encReferer = URLEncoder.encode(details.publicUrl, Charsets.UTF_8)
            val encSource = URLEncoder.encode(details.source.name, Charsets.UTF_8)
            for (page in pages) {
                val pageUrl = runBlocking { parser.getPageUrl(page) }
                val encUrl = URLEncoder.encode(pageUrl, Charsets.UTF_8)
                pagesArr.put("/api/proxy-image?url=$encUrl&referer=$encReferer&source=$encSource")
            }

            sendJson(
                ex,
                200,
                JSONObject()
                    .put("sourceType", "online")
                    .put("pages", pagesArr),
            )
        } catch (e: Exception) {
            AppLogger.error("READER", "Erro ao carregar páginas no leitor: ${e.message}", e)
            sendError(ex, 500, e.message ?: "Erro ao carregar páginas para leitura")
        }
    }

    private fun handleCbzImage(ex: HttpExchange) {
        try {
            val params = parseQuery(ex.requestURI.rawQuery)
            val mangaTitle = params["manga"].orEmpty()
            val fileName = params["file"].orEmpty()
            val entryName = params["entry"].orEmpty()

            if (mangaTitle.isBlank() || fileName.isBlank() || entryName.isBlank()) {
                sendText(ex, 400, "Missing parameters")
                return
            }

            val mangaDir = localDirectory(JSONObject().put("localDir", mangaTitle))
            val cbzFile = File(mangaDir, fileName).canonicalFile
            if (cbzFile.parentFile != mangaDir || !cbzFile.extension.equals("cbz", true) || !cbzFile.isFile) {
                sendText(ex, 404, "CBZ not found")
                return
            }

            ZipFile(cbzFile).use { zip ->
                val entry = zip.getEntry(entryName) ?: run {
                    sendText(ex, 404, "Entry not found")
                    return
                }
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val ext = entryName.substringAfterLast('.', "").lowercase()
                val ct = when (ext) {
                    "png" -> "image/png"
                    "webp" -> "image/webp"
                    "avif" -> "image/avif"
                    "gif" -> "image/gif"
                    else -> "image/jpeg"
                }
                ex.responseHeaders.set("Content-Type", ct)
                ex.responseHeaders.set("Cache-Control", "public, max-age=3600")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        } catch (_: Exception) {
            sendText(ex, 500, "Error reading CBZ image")
        }
    }

    private fun handleLibrary(ex: HttpExchange) {
        try {
            sendJson(ex, 200, downloadManager.listDownloadedLibrary())
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao listar biblioteca baixada")
        }
    }

    private fun handleRemoveDownload(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            val id = body.optString("id", "").trim()
            val removed = downloadManager.removeJob(id)
            sendJson(ex, 200, JSONObject().put("removed", removed))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao remover item")
        }
    }

    private fun handleRetryDownload(ex: HttpExchange) {
        if (ex.requestMethod != "POST") {
            sendError(ex, 405, "Method Not Allowed")
            return
        }
        try {
            val body = JSONObject(ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8))
            val id = body.optString("id", "").trim()
            val job = downloadManager.retryNovel(id) ?: downloadManager.retryJob(id, ex.mode())?.toJson()
                ?: return sendError(ex, 404, "Download '$id' não encontrado")
            sendJson(ex, 200, JSONObject().put("job", job))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao retomar download")
        }
    }

    private fun handleListDownloads(ex: HttpExchange) {
        sendJson(
            ex,
            200,
            JSONObject()
                .put("downloadsDir", downloadManager.rootDownloadsDir.absolutePath)
                .put("jobs", downloadManager.listJobs()),
        )
    }

    private fun handleProxyImage(ex: HttpExchange) {
        try {
            val params = parseQuery(ex.requestURI.rawQuery)
            val url = params["url"].orEmpty()
            val referer = params["referer"].orEmpty()
            val sourceName = params["source"].orEmpty()
            if (url.isBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                sendText(ex, 400, "Invalid url")
                return
            }
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "image/webp,image/png;q=0.9,image/jpeg,*/*;q=0.8")
                .header("User-Agent", context.getDefaultUserAgent())
            if (referer.isNotBlank()) {
                reqBuilder.header("Referer", referer)
            }
            if (sourceName.isNotBlank()) {
                context.parsers.findSource(sourceName)?.let { src ->
                    reqBuilder.tag(MangaSource::class.java, src)
                }
            }
            context.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    AppLogger.warn("PROXY_IMG", "Falha HTTP ${resp.code} ao carregar imagem ($sourceName): $url")
                    sendText(ex, resp.code, "Image fetch failed")
                    return
                }
                val bytes = resp.body.bytes()
                val ct = resp.header("Content-Type") ?: "image/jpeg"
                ex.responseHeaders.set("Content-Type", ct)
                ex.responseHeaders.set("Cache-Control", "public, max-age=3600")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        } catch (e: Exception) {
            AppLogger.error("PROXY_IMG", "Erro no proxy de imagem: ${e.message}", e)
            sendText(ex, 502, "Proxy error")
        }
    }

    private fun handleGetLogs(ex: HttpExchange) {
        val entries = AppLogger.getEntries()
        val arr = JSONArray()
        entries.forEach { arr.put(it) }
        sendJson(
            ex,
            200,
            JSONObject()
                .put("logFile", AppLogger.logFile.absolutePath)
                .put("lines", arr),
        )
    }

    private fun handleClearLogs(ex: HttpExchange) {
        AppLogger.clear()
        sendJson(ex, 200, JSONObject().put("ok", true))
    }

    private fun handleOpenLogs(ex: HttpExchange) {
        try {
            val logsDir = AppLogger.logFile.parentFile
            ProcessBuilder("explorer.exe", logsDir.absolutePath).start()
            sendJson(ex, 200, JSONObject().put("ok", true))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao abrir pasta de logs")
        }
    }

    private fun handleNovel(ex: HttpExchange, client: NovelClient, path: String) {
        val method = when (path) {
            "", "/chapters", "/fill" -> "GET"
            "/chapter", "/download" -> "POST"
            else -> return sendError(ex, 404, "Rota de novels inexistente")
        }
        if (ex.requestMethod != method) return sendError(ex, 405, "Method Not Allowed")
        try {
            val params = parseQuery(ex.requestURI.rawQuery)
            val lang = if (params["lang"] == "pt") "pt" else "en"
            val root = downloadManager.rootDownloadsDir
            val response = when (path) {
                "" -> client.listNovels(params["q"].orEmpty(), params["page"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1, lang)
                "/chapters" -> {
                    val id = params["id"].orEmpty().trim()
                    require(id.isNotBlank()) { "Parâmetro id obrigatório" }
                    client.chaptersWithFallback(id, params["title"].orEmpty(), root, lang, params["page"]?.toIntOrNull() ?: 1)
                }
                "/fill" -> {
                    val id = params["id"].orEmpty().trim()
                    require(id.isNotBlank()) { "Parâmetro id obrigatório" }
                    val book = novelRecord(id, params["title"].orEmpty(), client.source).put("altTitle", params["alt"].orEmpty())
                    ChapterFill(downloadManager.novelClients.values, root) { !ex.hidden(it) }.complete(client, book, lang)
                }
                "/chapter" -> {
                    val body = JSONObject(ex.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val (sourceType, content) = client.fetchChapterMarkdown(
                        body.getString("novelId"), body.getString("file"), body.optString("novelTitle"), root,
                    )
                    JSONObject().put("sourceType", sourceType).put("content", content)
                }
                else -> {
                    val body = JSONObject(ex.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val novel = body.getJSONObject("novel")
                    require(novel.optString("source", client.source) == client.source) { "Fonte da novel incorreta" }
                    if (ex.hidden(novel)) return sendError(ex, 403, "Obra oculta pelo filtro de conteúdo")
                    val rows = body.getJSONArray("chapters")
                    require(rows.length() > 0) { "Nenhum capítulo selecionado" }
                    val job = downloadManager.enqueueNovelEpub(client, novel, List(rows.length()) { rows.getJSONObject(it) })
                    JSONObject().put("job", job)
                }
            }
            sendJson(ex, 200, response)
        } catch (e: IllegalArgumentException) {
            sendError(ex, 400, e.message ?: "Parâmetros inválidos")
        } catch (e: org.json.JSONException) {
            sendError(ex, 400, "Dados da novel inválidos")
        } catch (e: NovelAccessException) {
            sendError(ex, 403, e.message ?: "Acesso indisponível")
        } catch (e: Exception) {
            AppLogger.error(client.source, "Erro em $path: ${e.message}", e)
            sendError(ex, 502, e.message ?: "Erro ao acessar ${client.source}")
        }
    }

    private fun handleOpenFolder(ex: HttpExchange) {
        try {
            val bodyText = ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8).trim()
            val requestedPath = if (bodyText.startsWith("{")) {
                JSONObject(bodyText).optString("path", "")
            } else {
                ""
            }
            val target = if (requestedPath.isNotBlank()) {
                val candidate = File(requestedPath).canonicalFile
                val root = downloadManager.rootDownloadsDir.canonicalFile
                if (candidate.path.startsWith(root.path) && candidate.exists()) candidate else root
            } else {
                downloadManager.rootDownloadsDir
            }
            ProcessBuilder("explorer.exe", target.absolutePath).start()
            sendJson(ex, 200, JSONObject().put("ok", true))
        } catch (e: Exception) {
            sendError(ex, 500, e.message ?: "Erro ao abrir pasta")
        }
    }

    private fun mangaToJson(m: Manga) = m.record()

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8)
                val v = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8)
                result[k] = v
            }
        }
        return result
    }

    private fun sendJson(ex: HttpExchange, status: Int, json: JSONObject) {
        if (ex.mode() != "all") {
            for (key in listOf("items", "jobs", "categories")) {
                val rows = json.optJSONArray(key) ?: continue
                val visible = JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    if (if (key == "categories") !isAdult(row) else !ex.hidden(row)) visible.put(row)
                }
                json.put(key, visible)
            }
        }
        ex.responseHeaders.set("Cache-Control", "no-store")
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun sendError(ex: HttpExchange, status: Int, message: String) {
        sendJson(ex, status, JSONObject().put("error", message))
    }

    private fun sendText(ex: HttpExchange, status: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}
