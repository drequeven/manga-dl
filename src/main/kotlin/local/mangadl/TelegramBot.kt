package local.mangadl

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bot do Telegram embutido: recebe comandos por long polling, cria um tópico por obra num
 * supergrupo com tópicos, baixa pelo DownloadManager e envia os arquivos no tópico,
 * apagando o arquivo local depois do envio confirmado.
 */
class TelegramBot internal constructor(
    private val context: CliMangaLoaderContext,
    private val dm: DownloadManager,
    private val token: String,
    private val dataDir: File,
    private val client: OkHttpClient,
    private val rate: TelegramRate = TelegramRate(File(dataDir, "rate.json")),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    pcOutput: File? = dm.rootDownloadsDir,
    pcFolder: File? = null,
) {
    constructor(context: CliMangaLoaderContext, dm: DownloadManager, token: String) : this(
        context, dm, token, File("telegram-data").apply { mkdirs() },
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .readTimeout(90, TimeUnit.SECONDS)
            .build(),
        pcOutput = comboPath("MANGA_DL_PC_DIR") ?: dm.rootDownloadsDir.takeIf {
            System.getProperty("os.name").startsWith("Windows")
        },
        pcFolder = comboPath("MANGA_DL_PC_QUEUE")
    )
    private val base = "https://api.telegram.org/bot$token"
    private val stateFile = File(dataDir, "state.json")
    private val topicsLock = Mutex()
    private val state = JSONObject()
    private val chatLocks = ConcurrentHashMap<Long, Mutex>()
    private val adultSources by lazy {
        context.parsers.sources.filter { s ->
            s.contentType.name == "HENTAI" || isAdult(JSONObject().put("name", s.name).put("title", s.title))
        }.map { it.name }.toSet()
    }

    // ---------------------------------------------------------------- estado

    /** Obras importadas do backup do Futon (histórico + favoritos), em telegram-data/backup-futon.json. */
    private fun backupFile(): File = File(dataDir, "backup-futon.json")

    private fun backupItems(): List<JSONObject> {
        val f = backupFile()
        if (!f.isFile) return emptyList()
        val arr = runCatching { JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("items") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    internal fun loadState(configuredOwner: String? = null) {
        val loaded = if (stateFile.exists()) JSONObject(stateFile.readText(Charsets.UTF_8)) else JSONObject()
        val saved = loaded.optLong("uid")
        val id = if (configuredOwner == null) saved else configuredOwner.trim().toLongOrNull() ?: 0L
        check(id > 0L) { "Defina MANGA_DL_OWNER_ID com o ID numérico do dono antes de iniciar o bot." }
        check(saved == 0L || saved == id) { "ID do dono diverge do estado existente" }
        for (k in loaded.keys()) state.put(k, loaded.get(k))
        offset = state.optLong("offset", 0L)
        if (saved == 0L) {
            state.put("uid", id).put("owner", id)
            saveState()
        }
    }

    private fun saveState() {
        synchronized(state) {
            state.put("offset", offset)
            stateFile.writeUtf8Safely { state.write(it) }
            if (state.has("topics")) snapshotTelegramState(stateFile)
        }
    }

    private fun topics(): JSONObject = synchronized(state) {
        state.optJSONObject("topics") ?: JSONObject().also { state.put("topics", it) }
    }

    private fun snapshotTopics(prefix: String) = synchronized(state) {
        val map = topics()
        map.keys().asSequence().filter { it.startsWith(prefix) }.mapNotNull { map.optJSONObject(it) }.toList()
    }

    /** Registra uma mensagem enviada pelo bot para o usuário poder responder por número. */
    private fun registrar(chatId: Long, threadId: Int?, message: JSONObject, kind: String, payload: JSONObject) {
        val mid = message.optInt("message_id", 0)
        if (mid == 0) return
        synchronized(state) {
            val sent = state.optJSONObject("sentMsgs") ?: JSONObject().also { state.put("sentMsgs", it) }
            sent.put(mid.toString(), message.optString("text").take(1500))
            if (sent.length() > 150) {
                sent.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }.take(sent.length() - 120).forEach { sent.remove(it) }
            }
            val map = state.optJSONObject("msgs") ?: JSONObject().also { state.put("msgs", it) }
            map.put(mid.toString(), payload.put("kind", kind).put("chat", chatId).put("thread", threadId ?: 0))
            if (map.length() > 400) {
                val keys = map.keys().asSequence().toList().sortedBy { it.toIntOrNull() ?: 0 }
                keys.take(keys.size - 300).forEach {
                    map.remove(it)
                    state.remove("res:$it")
                }
            }
            saveState()
        }
    }

    // ---------------------------------------------------------------- API

    private val bundleSize = minOf(limit("TG_BUNDLE_CHAPTERS", 3, 12), context.downloadLimits.config.ahead)
    private val delivery = Delivery(state, ::saveState, rate, ::callUpload)
    private val combos = TopicCombos(state, scope,
        pcOutput?.let { ComboArchive(it, TelegramFiles(token, client, rate)) },
        pcFolder?.let { ComboQueue(it, token) }, ::saveState, ::call,
        { chat, thread, text -> send(chat, thread, text) }, ::edit)
    private val activeTopics = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()
    private val preparing = SourceJobs(context.downloadLimits.config)

    private fun executeRequest(req: Request): JSONObject {
        return try {
            client.newCall(req).execute().use { it.telegramResult() }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("description", "Erro de rede (${e.javaClass.simpleName})")
        }
    }

    private fun call(method: String, payload: JSONObject): JSONObject {
        val req = Request.Builder().url("$base/$method").post(payload.toString().toRequestBody(jsonMedia)).build()
        val chat = payload.optLong("chat_id").takeIf { it != 0L }
        return rate.execute(chat) { executeRequest(req) }
    }

    /** Baixa um arquivo do Telegram (ex.: backup enviado pelo dono) pra pasta local. */
    private fun baixarArquivoTelegram(fileId: String, destino: File): Boolean {
        val info = call("getFile", JSONObject().put("file_id", fileId))
        val fp = info.optJSONObject("result")?.optString("file_path").orEmpty()
        if (!info.optBoolean("ok") || fp.isBlank()) { AppLogger.warn("TG", "getFile falhou: ${info.optString("description")}"); return false }
        val req = Request.Builder().url("https://api.telegram.org/file/bot$token/$fp").get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) { AppLogger.warn("TG", "download do backup HTTP ${resp.code}"); return false }
                destino.parentFile?.mkdirs()
                resp.body?.byteStream()?.use { input -> destino.outputStream().use { input.copyTo(it) } }
                true
            }
        } catch (e: Exception) {
            AppLogger.warn("TG", "Falha ao baixar backup (${e.javaClass.simpleName})")
            false
        }
    }

    /** Trata um documento enviado pelo dono no Telegram: se for backup do Futon, importa e guarda. */
    private suspend fun handleDocument(chatId: Long, threadId: Int?, msg: JSONObject) {
        val doc = msg.optJSONObject("document") ?: return
        val nome = doc.optString("file_name", "backup").lowercase()
        if (!nome.endsWith(".zip") && !nome.endsWith(".bk")) return
        val tamanho = doc.optLong("file_size", 0L)
        val status = send(chatId, threadId, "📦 Recebi \"${doc.optString("file_name", "arquivo")}\" (${tamanho / 1024} KB). Lendo backup do Futon...")
        if (tamanho > 20L * MIB) { edit(chatId, status, "❌ Backup muito grande (${tamanho / 1024 / 1024} MB). O bot do Telegram só baixa arquivos de até 20 MB; mande um backup menor."); return }
        val tmp = File(dataDir, "backup-recebido-${System.nanoTime()}.zip")
        try {
            if (!baixarArquivoTelegram(doc.optString("file_id"), tmp)) { edit(chatId, status, "❌ Não consegui baixar o arquivo do Telegram."); return }
            val result = BackupImporter.importZip(tmp.readBytes()).also { backupFile().writeSafely(it.toString(2)) }
            val items = result.optJSONArray("items") ?: JSONArray()
            val favs = (0 until items.length()).count { items.optJSONObject(it)?.optBoolean("isFavourite") == true }
            val fontes = (0 until items.length()).mapNotNull { items.optJSONObject(it)?.optString("source")?.takeIf { s -> s.isNotBlank() } }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(5).joinToString(", ") { "${it.key} (${it.value})" }
            AppLogger.info("TG", "Backup Futon importado: ${items.length()} obras ($favs favoritas)")
            edit(chatId, status, "✅ Backup importado: ${items.length()} obra(s), $favs favorita(s).\nFontes no backup: $fontes.\nUse /backup 1 10 para baixar até 10 capítulos da primeira obra, ou /backup 1 todos.")
        } catch (e: Exception) {
            AppLogger.error("TG", "Erro ao importar backup: ${e.message}", e)
            edit(chatId, status, "❌ Não consegui ler o backup: ${e.message}. Mande o .zip/.bk exportado pelo Futon (Configurações → Backup e restauração → Criar backup).")
        } finally {
            tmp.delete()
        }
    }

    private fun callUpload(target: DeliveryTarget, part: Part): JSONObject {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("document", part.name, part.body())
            .addFormDataPart("chat_id", target.chat.toString())
            .addFormDataPart("message_thread_id", target.thread.toString())
            .addFormDataPart("caption", part.caption.take(1024)).build()
        return executeRequest(Request.Builder().url("$base/sendDocument").post(body).build())
    }

    private fun send(chatId: Long, threadId: Int?, text: String, payload: JSONObject? = null, kind: String = "msg"): Int {
        val body = JSONObject().put("chat_id", chatId).put("text", text.take(4000)).put("disable_web_page_preview", true)
        if (threadId != null && threadId > 0) body.put("message_thread_id", threadId)
        val res = call("sendMessage", body)
        AppLogger.info("TG", "Mensagem processada. Sucesso=${res.optBoolean("ok")} código=${res.optInt("error_code")}")
        val msg = res.optJSONObject("result")
        if (msg != null) registrar(chatId, threadId, msg, kind, payload ?: JSONObject())
        return msg?.optInt("message_id", 0) ?: 0
    }

    private fun edit(chatId: Long, messageId: Int, text: String) {
        if (messageId == 0) return
        runCatching { call("editMessageText", JSONObject().put("chat_id", chatId).put("message_id", messageId).put("text", text.take(4000)).put("disable_web_page_preview", true)) }
    }

    private fun deleteMessage(chatId: Long, messageId: Int) {
        if (messageId == 0) return
        runCatching { call("deleteMessage", JSONObject().put("chat_id", chatId).put("message_id", messageId)) }
    }

    // ---------------------------------------------------------------- ciclo de vida

    @Volatile private var offset = 0L
    val running = AtomicBoolean(false)

    fun stop() { running.set(false); AppLogger.info("TG", "Bot parado") }

    internal fun indexSaved(confirm: Boolean): Int {
        check(!running.get() && stateFile.isFile) { "É necessário o estado do bot parado." }
        loadState(System.getenv("MANGA_DL_OWNER_ID"))
        val owner = state.getLong("uid")
        val chat = state.getLong("chat")
        check(owner > 0 && chat < 0 && state.optLong("owner", owner) == owner)
        val visible = snapshotTopics("t:").filter {
            it.optLong("chat") == chat && !ehOculto(it.optJSONObject("manga") ?: it)
        }
        return combos.index(visible, confirm)
    }

    fun start() {
        if (running.get()) return
        loadState(System.getenv("MANGA_DL_OWNER_ID"))
        if (running.getAndSet(true)) return
        AppLogger.info("TG", "Bot iniciado")
        resumeDeliveries()
        for (top in snapshotTopics("t:")) {
            if (top.has("pcRequest") && !ehOculto(top.optJSONObject("manga") ?: top)) combos.resume(top)
        }
        scope.launch { pollLoop() }
    }

    private suspend fun pollLoop() {
        while (running.get() && scope.isActive) {
            try {
                val res = call("getUpdates", JSONObject().put("offset", offset).put("timeout", 25))
                if (!res.optBoolean("ok")) {
                    AppLogger.warn("TG", "Polling falhou: ${res.optString("description")}")
                    delay(4000)
                    continue
                }
                val updates = res.optJSONArray("result") ?: continue
                for (i in 0 until updates.length()) {
                    val upd = updates.optJSONObject(i) ?: continue
                    AppLogger.info("TG", "Update recebido: ${upd.keys().asSequence().joinToString(",")}")
                    upd.optLong("update_id", 0L).let { if (it >= offset) offset = it + 1 }
                    // Cada comando roda em paralelo: busca demorada não bloqueia /status nem o próximo comando.
                    scope.launch {
                        runCatching { handleUpdate(upd) }.onFailure { AppLogger.error("TG", "Erro ao tratar update: ${it.message}", it) }
                    }
                }
                if (updates.length() > 0) synchronized(state) { saveState() }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    AppLogger.warn("TG", "Falha no polling: ${e.message}")
                    delay(4000)
                }
            }
        }
    }

    private fun chatMutex(chatId: Long): Mutex = chatLocks.computeIfAbsent(chatId) { Mutex() }

    // ---------------------------------------------------------------- updates

    internal suspend fun handleUpdate(upd: JSONObject) {
        // Only a message from the configured owner may select a group or run a command.
        val owner = synchronized(state) { state.optLong("uid") }
        if (owner <= 0L) return
        val msg = upd.optJSONObject("message") ?: upd.optJSONObject("edited_message") ?: return
        val chat = msg.optJSONObject("chat") ?: return
        val chatId = chat.optLong("id")
        val type = chat.optString("type")
        val threadId = msg.opt("message_thread_id")?.toString()?.toIntOrNull()
        val fromId = msg.optJSONObject("from")?.optLong("id") ?: 0L
        if (fromId != owner || type !in setOf("private", "supergroup", "group")) return
        val text = msg.optString("text").trim()
        val replyTo = msg.optJSONObject("reply_to_message")

        val replyId = replyTo?.optInt("message_id") ?: 0
        val reply = synchronized(state) {
            state.optJSONObject("msgs")?.optJSONObject(replyId.toString())?.takeIf {
                replyId > 0 && it.optLong("chat") == chatId && it.optInt("thread") == (threadId ?: 0)
            }
        }
        val searchReply = replyId.takeIf { reply?.optString("kind") == "search" }
        if (type == "private") {
            if (msg.optJSONObject("document") != null) { handleDocument(chatId, threadId, msg); return }
            if (text.isBlank()) return
            chatMutex(chatId).withLock { handleText(chatId, threadId, text, chat, searchReply) }
            return
        }
        synchronized(state) {
            state.put("chat", chatId)
            state.put("chatTitle", chat.optString("title"))
            state.put("isForum", chat.optBoolean("is_forum"))
            saveState()
        }
        if (msg.optJSONObject("document") != null) { handleDocument(chatId, threadId, msg); return }
        if (text.isBlank()) return
        chatMutex(chatId).withLock {
            handleText(chatId, threadId, text, chat, searchReply, msg.optInt("message_id"))
        }
    }

    private val cmdSuffix = Regex("@\\w+$")

    private suspend fun handleText(chatId: Long, threadId: Int?, rawText: String, chat: JSONObject,
                                   searchReply: Int? = null, messageId: Int = 0) {
        val text = rawText.trim()
        val clean = text.trimStart('/', '!').trim()
        val cmd = clean.substringBefore(' ').replace(cmdSuffix, "").lowercase()
        val rest = clean.substringAfter(' ', "").trim()
        when (cmd) {
            "start", "ajuda", "help" -> send(chatId, threadId, HELP)
            "status" -> send(chatId, threadId, statusText())
            "obras", "lista", "list" -> send(chatId, threadId, obrasText())
            "capas" -> {
                val number = rest.trim().toIntOrNull()
                if (number == null && rest.trim() != "pendentes") {
                    send(chatId, threadId, "Use /capas N ou /capas pendentes para publicar as capas ausentes.")
                    return
                }
                val selected = allTopics(chatId).filter {
                    (number == null || it.optInt("num") == number) && !ehOculto(it.optJSONObject("manga") ?: it)
                }
                scope.launch {
                    val count = selected.count { publishCover(it) }
                    send(chatId, threadId, "Capas publicadas: $count. Tópicos consultados: ${selected.size}.")
                }
            }
            "buscar", "search", "b" -> searchFlow(chatId, threadId, rest)
            "baixar", "download", "d" -> {
                val n = rest.substringBefore(' ').toIntOrNull()
                val top = threadId?.takeIf { it > 0 }?.let { topicByThread(chatId, it) }
                if (searchReply != null && n != null) {
                    downloadFlow(chatId, threadId, n, rest.substringAfter(' ', "").trim(), searchReply)
                } else if (cmd == "baixar" && top != null && searchReply == null) {
                    if (top.optLong("chat") != chatId || ehOculto(top.optJSONObject("manga") ?: top))
                        send(chatId, threadId, "Obra indisponível pelo filtro atual.")
                    else combos.request(top, rest, messageId)
                } else if (n != null) downloadFlow(chatId, threadId, n, rest.substringAfter(' ', "").trim())
                else send(chatId, threadId, "Responda uma lista de /buscar com /baixar N [qtd], ou use /atualizar N pras obras de /obras.")
            }
            "atualizar", "novos" -> {
                val n = rest.trim().substringBefore(' ').toIntOrNull()
                if (n != null) obraFlow(chatId, threadId, n, rest.substringAfter(' ', "").trim(), force = false)
                else send(chatId, threadId, "Use /atualizar N [qtd|todos] — N é o número da obra em /obras.")
            }
            "enviar", "reenviar" -> resendFlow(chatId, threadId, rest)
            "apagar", "limpar" -> deleteFlow(chatId, threadId, rest)
            "backup" -> backupFlow(chatId, threadId, rest).takeIf { it.isNotBlank() }?.let { send(chatId, threadId, it) }
            "fontes" -> send(chatId, threadId, fontesComando(rest))
            "fonte" -> send(chatId, threadId, fontesText(rest))
            "lang", "idioma" -> send(chatId, threadId, idiomaText(rest))
            "modo", "filtro" -> send(chatId, threadId, modoText(rest))
            "id", "chatid" -> send(chatId, threadId, "chat=${chat.optLong("id")} thread=${threadId ?: "nenhum"} título=${chat.optString("title")} fórum=${chat.optBoolean("is_forum")}")
            "" -> send(chatId, threadId, HELP)
            else -> send(chatId, threadId, "Não conheço /$cmd. Manda /ajuda.")
        }
    }

    // ---------------------------------------------------------------- comandos simples

    private fun statusText(): String = buildString {
        appendLine("Bot ativo. Grupo: ${state.optString("chatTitle", "nenhum")} fórum=${state.optBoolean("isForum")}")
        appendLine("Modo de conteúdo: ${modoEfetivo()} · idioma de busca: ${idioma()}")
        val n = snapshotTopics("t:").size
        appendLine("Obras com tópico: $n")
        appendLine(PageEngine.status())
        appendLine(dm.transferStatus())
        appendLine("Envios ${delivery.active}/${delivery.parallel} · até $bundleSize cap./CBZ · tópicos ativos ${activeTopics.size}")
        val pending = synchronized(state) { snapshotTopics("t:").mapNotNull { it.optJSONObject("pcRequest") } }
        appendLine("Combos: ${pending.size} pendente(s), ${pending.count { it.optBoolean("waiting") }} aguardando o PC")
        appendLine(rate.status())
        val jobs = dm.listJobs()
        val active = (0 until jobs.length()).mapNotNull { jobs.optJSONObject(it) }.filter { it.optString("status") in listOf("downloading", "queued") }
        if (active.isNotEmpty()) {
            val (runningJobs, queuedJobs) = active.partition { it.optString("status") == "downloading" }
            appendLine("${runningJobs.size} em andamento · ${queuedJobs.size} na fila")
            (runningJobs + queuedJobs).take(8).forEach {
                val progress = if (it.optString("status") == "queued") "Na fila" else it.optString("message").take(110)
                appendLine("• [${it.optString("source")}] ${it.optString("title").take(72)} · $progress")
                if (it.optInt("inFlight") > 0) appendLine("${it.optString("currentChapter").take(72)} · ${it.optInt("currentPage")}/${it.optInt("totalPages")} páginas")
            }
        } else appendLine("Nada baixando agora.")
    }

    private fun obraRows() = snapshotTopics("t:").sortedBy { it.optInt("num", 0) }

    private fun obrasText(): String = buildString {
        val rows = obraRows()
        if (rows.isEmpty()) { append("Nenhuma obra ainda. Manda /buscar nome da obra."); return@buildString }
        appendLine("Obras:")
        rows.forEach { r ->
            val enviados = r.optJSONArray("sent")?.length() ?: 0
            appendLine("#${r.optInt("num")} ${r.optString("title")} [${r.optString("source")}] — tópico ${r.optInt("thread")}, $enviados enviados")
        }
    }

    private fun modoEfetivo(): String = state.optString("contentMode", "filtered")

    private fun idioma(): String = state.optString("lang", "pt")

    private fun ehOculto(item: JSONObject): Boolean {
        val mode = modoEfetivo()
        if (mode == "all") return false
        return item.optString("source") in adultSources || isAdult(item) ||
            (mode == "strict" && !item.optString("contentRating").equals("SAFE", true))
    }

    private fun modoText(rest: String): String {
        if (rest.isNotBlank()) {
            synchronized(state) {
                val v = rest.lowercase()
                when {
                    v.startsWith("all") || v.startsWith("tudo") -> state.put("contentMode", "all")
                    v.startsWith("str") || v.startsWith("livre") || v.startsWith("safe") -> state.put("contentMode", "strict")
                    else -> state.put("contentMode", "filtered")
                }
                saveState()
            }
        }
        return when (modoEfetivo()) {
            "all" -> "Mostrar tudo: +18 liberado. /modo bloquear volta ao padrão."
            "strict" -> "Só classificação livre (SAFE). /modo bloquear volta ao padrão, /modo tudo libera tudo."
            else -> "Bloquear +18 ativo (padrão). /modo tudo mostra tudo, /modo livre deixa só SAFE."
        }
    }

    private fun idiomaText(rest: String): String {
        if (rest.isNotBlank()) {
            synchronized(state) {
                state.put("lang", rest.trim().lowercase().take(5))
                saveState()
            }
        }
        return "Fontes preferidas na busca: ${idioma()}. Use /lang pt, /lang en, /lang es, /lang all."
    }

    private fun fontesText(rest: String): String {
        val srcs = context.parsers.sources.filter { !it.isBroken && it.contentType.name != "HENTAI" }
        val q = rest.trim().lowercase()
        if (q.isEmpty()) return "Fontes: ${srcs.size} no total, ${srcs.count { it.locale.lowercase().startsWith("pt") }} em português. Use /fonte pt, /fonte en ou /fonte nome."
        val list = srcs.filter { it.locale.lowercase().startsWith(q) || it.name.lowercase().contains(q) || it.title.lowercase().contains(q) }
        return if (list.isEmpty()) "Nenhuma fonte para '$rest'." else list.take(40).joinToString("\n") { "${it.name} — ${it.title} (${it.locale})" }
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /**
     * Fontes liberadas: lista escolhida pelo dono. Fica em telegram-data/fontes.txt (uma por linha,
     * nome ou título; # comenta) e pode ser trocada por /fontes set, /fontes add e /fontes del.
     * Liste vazia = busca pelo idioma padrão (comportamento antigo).
     */
    private fun fontesFile(): File = File(dataDir, "fontes.txt")

    private fun fontesLiberadas(): List<String> {
        val f = fontesFile()
        if (!f.isFile) return emptyList()
        val sources = context.parsers.sources
        return f.readLines(Charsets.UTF_8).map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
            .map { v -> sources.firstOrNull { it.name.equals(v, true) }?.name ?: sources.firstOrNull { it.title.equals(v, true) }?.name ?: v }
            .distinct()
    }

    private fun salvarFontes(lista: List<String>) {
        fontesFile().writeSafely(lista.joinToString("\n") + if (lista.isEmpty()) "" else "\n")
    }

    private fun fontesComando(rest: String): String {
        val parts = rest.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val atual = fontesLiberadas()
        if (parts.isEmpty() || parts[0].equals("list", true) || parts[0].equals("lista", true)) {
            if (atual.isEmpty()) return "Fontes liberadas: nenhuma (busca por idioma: ${idioma()}). Use /fontes add ASURASCANS ou edite telegram-data/fontes.txt."
            return "Fontes liberadas (${atual.size}): ${atual.joinToString(", ")}\nTroque com /fontes set NOME[,NOME] · /fontes add NOME · /fontes del NOME · /fontes clear."
        }
        val acao = parts[0].lowercase()
        val nomesRaw = parts.drop(1).joinToString(" ").split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val sources = context.parsers.sources.filter { !it.isBroken && it.contentType.name != "HENTAI" }
        val nomes = nomesRaw.map { v -> sources.firstOrNull { it.name.equals(v, true) }?.name ?: sources.firstOrNull { it.title.equals(v, true) }?.name }
        val invalidos = nomesRaw.filterIndexed { i, _ -> nomes.getOrNull(i) == null }
        if (acao in listOf("set", "add", "del", "remove", "clear", "limpar") && nomesRaw.isEmpty() && acao != "clear" && acao != "limpar") return "Diga o nome: /fontes $acao ASURASCANS. Use /fonte nome pra ver o nome exato."
        val nova = when (acao) {
            "set" -> nomes.filterNotNull().distinct()
            "add" -> (atual + nomes.filterNotNull()).distinct()
            "del", "remove" -> atual - nomes.filterNotNull().toSet()
            "clear", "limpar" -> emptyList()
            else -> return "Use /fontes list · /fontes set NOME,NOME · /fontes add NOME · /fontes del NOME · /fontes clear."
        }
        salvarFontes(nova)
        return buildString {
            if (nova.isEmpty()) appendLine("Fontes liberadas limpas. A busca volta a usar o idioma ${idioma()}.") else appendLine("Fontes liberadas (${nova.size}): ${nova.joinToString(", ")}")
            if (invalidos.isNotEmpty()) appendLine("Não encontrei: ${invalidos.joinToString(", ")}. Veja o nome exato com /fonte pt ou /fonte nome.")
        }
    }

    // ---------------------------------------------------------------- backup do Futon

    private fun backupResumo(): String {
        val items = backupItems()
        if (items.isEmpty()) return "Nenhum backup importado ainda. Envie o .zip/.bk do Futon no privado do bot."
        val favs = items.count { it.optBoolean("isFavourite") }
        val fontes = items.map { it.optString("source") }.filter { it.isNotBlank() }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(6).joinToString(", ") { "${it.key} (${it.value})" }
        return "Backup Futon: ${items.size} obra(s), $favs favorita(s).\nFontes: $fontes.\nUse /backup 1 10 (até 10 capítulos da primeira obra), /backup 1 3 10 (3 a 10) ou /backup 1 todos."
    }

    private fun backupFlow(chatId: Long, threadId: Int?, rest: String): String {
        val parts = rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return backupResumo()
        val acao = parts[0].lowercase()
        if (acao in listOf("limpar", "clear")) { backupFile().delete(); return "Backup importado removido. As obras já criadas nos tópicos continuam em /obras." }
        if (acao in listOf("favoritos", "favoritas", "favs", "fav")) {
            val all = backupItems().sortedByDescending { it.optLong("updatedAt", 0L) }
            val favs = all.withIndex().filter { it.value.optBoolean("isFavourite") }
            if (favs.isEmpty()) return "Nenhuma favorita no backup. Envie o backup do Futon primeiro."
            val txt = buildString {
                appendLine("⭐ Favoritas do backup (${favs.size}):")
                favs.forEach { (i, m) -> appendLine("${i + 1}. ${m.optString("title")} [${m.optString("source")}]") }
                append("Use o número ao lado com /backup N [qtd|todos], ex.: /backup 1 3.")
            }
            send(chatId, threadId, txt)
            return ""
        }
        // /backup N [qtd|todos] — N é o número da obra na lista de /backup; números seguintes = faixa inicial 1.
        val n = parts[0].toIntOrNull()
        if (n == null) return "Use /backup (resumo) · /backup N [qtd|todos] · /backup N A B (faixa) · /backup favoritos · /backup limpar."
        val all = backupItems().sortedByDescending { it.optLong("updatedAt", 0L) }
        if (n < 1 || n > all.size) return "Obra #$n não existe no backup (${all.size} obras). Use /backup pra ver."
        val item = all[n - 1]
        val restBaixar = parts.drop(1).joinToString(" ").ifBlank { "1" }
        scope.launch {
            runCatching { baixarObra(chatId, threadId, item, restBaixar, force = false) }
                .onFailure { AppLogger.error("TG", "Falha no backup: ${it.message}", it); send(chatId, threadId, "❌ Falha ao processar obra do backup: ${it.message}") }
        }
        return ""
    }

    private fun nomeFonte(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return ""
        val sources = context.parsers.sources.filter { !it.isBroken }
        return sources.find { it.name.equals(v, true) }?.name
            ?: sources.find { it.title.equals(v, true) }?.name
            ?: v
    }

    // ---------------------------------------------------------------- busca

    private suspend fun searchFlow(chatId: Long, threadId: Int?, query: String) {
        if (query.isBlank()) { send(chatId, threadId, "Digite: /buscar nome da obra. Pode filtrar fonte: /buscar nome [MANGAFIRE_PT] ou /buscar nome fonte=MANGAFIRE_PT"); return }
        var q = query
        var forcedSource: String? = null
        Regex("(?i)(?:^|\\s)(?:fonte|source)[:=](\\S+)").find(q)?.let { m ->
            forcedSource = nomeFonte(m.groupValues[1]); q = q.removeRange(m.range).trim()
        }
        Regex("\\[([A-Za-z0-9_\\-]+)]").find(q)?.let { m ->
            forcedSource = nomeFonte(m.groupValues[1]); q = q.removeRange(m.range).trim()
        }
        val sources = context.parsers.sources.filter { !it.isBroken }
        val forced = forcedSource
        if (forced != null && sources.none { it.name.equals(forced, true) }) {
            send(chatId, threadId, "Fonte '$forced' não encontrada. Veja /fonte pt."); return
        }
        val liberadasAgora = fontesLiberadas()
        val statusId = send(chatId, threadId, "🔎 Buscando \"$q\"${
            when {
                forced != null -> " em $forced"
                liberadasAgora.isNotEmpty() -> " nas fontes liberadas (${liberadasAgora.joinToString(", ")})"
                else -> " nas fontes de ${idioma()}"
            }
        }...")
        val mode = modoEfetivo()
        val liberadas = fontesLiberadas()
        val targets = if (forced != null) sources.filter { it.name.equals(forced, true) }
        else if (liberadas.isNotEmpty()) sources.filter { it.name in liberadas }
        else sources.filter { idioma() == "all" || it.locale.lowercase().startsWith(idioma()) }
            .filter { mode == "all" || it.name !in adultSources }
            .sortedBy { it.title.lowercase() }
        val all = mutableListOf<JSONObject>()
        val sem = Semaphore(System.getenv("MANGA_DL_SEARCH_PARALLEL")?.toIntOrNull()?.coerceIn(1, 20) ?: 10)
        coroutineScope {
            targets.map { src ->
                async {
                    sem.withPermit {
                        withTimeoutOrNull(15000) {
                            runCatching {
                                val parser = context.parserFor(src)
                                val order = parser.availableSortOrders.firstOrNull() ?: SortOrder.POPULARITY
                                val list = parser.getList(0, order, MangaListFilter(query = q))
                                val kept = list.mapNotNull { m ->
                                    val obj = m.record().put("sourceTitle", src.title).put("locale", src.locale)
                                    if (!ehOculto(obj)) obj else null
                                }
                                if (kept.isNotEmpty()) synchronized(all) { all.addAll(kept) }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        deleteMessage(chatId, statusId)
        val groups = groupByTitle(all)
        if (groups.isEmpty()) { send(chatId, threadId, "Nada encontrado para \"$q\". Tenta outra grafia ou /buscar nome [fonte]."); return }
        val top = groups.take(12)
        val out = StringBuilder("🔎 \"$q\" — ${groups.size} obra(s):\n")
        top.forEachIndexed { idx, g ->
            val main = g.first()
            val vers = g.joinToString(", ") { "${it.optString("sourceTitle").ifBlank { it.optString("source") }}(${it.optString("locale").substringBefore('-')})" }
            out.appendLine("${idx + 1}. ${main.optString("title")} — ${g.size} versão(ões): $vers")
        }
        out.appendLine("\nResponda esta mensagem com /baixar N [qtd] pra criar o tópico e baixar. Ex: /baixar 1 5 · /baixar 1 todos · /baixar 1 3 fonte=MANGAFIRE_PT")
        val mid = send(chatId, threadId, out.toString())
        if (mid != 0) {
            synchronized(state) {
                val res = JSONArray()
                top.forEach { g -> res.put(JSONArray(g)) }
                state.put("res:$mid", res)
                state.put("lastRes:$chatId", res)
                val msgs = state.optJSONObject("msgs") ?: JSONObject().also { state.put("msgs", it) }
                msgs.put(mid.toString(), JSONObject().put("kind", "search").put("chat", chatId).put("thread", threadId ?: 0))
                saveState()
            }
        }
    }

    private fun groupByTitle(items: List<JSONObject>): List<List<JSONObject>> {
        val groups = mutableListOf<MutableList<JSONObject>>()
        val entries = mutableListOf<TitleIndex.Entry>()
        val seen = mutableSetOf<String>()
        val prefer = context.parsers.sources.filter { it.locale.lowercase().startsWith(idioma()) }.map { it.name }.toSet()
        for (item in items) {
            val key = item.optString("source") + ":" + (item.optString("id").takeIf { it.isNotBlank() && it != "0" } ?: item.optString("url"))
            if (!seen.add(key)) continue
            val e = TitleIndex.entryOf(item)
            var gi = -1
            for (i in groups.indices) {
                val g = groups[i]
                if (g.any { it.optString("source") == item.optString("source") }) continue
                if (TitleIndex.sameWork(e, entries[i])) { gi = i; break }
            }
            if (gi >= 0) groups[gi].add(item)
            else { groups.add(mutableListOf(item)); entries.add(e) }
        }
        return groups.sortedWith(compareByDescending<MutableList<JSONObject>> { g -> g.maxOf { it.optString("source") in prefer } }.thenByDescending { it.size })
    }

    // ---------------------------------------------------------------- obras / tópicos


    private fun mangaKeyOf(item: JSONObject): String {
        val id = item.optString("id").takeIf { it.isNotBlank() && it != "0" } ?: item.optString("url").ifBlank { item.optString("publicUrl") }
        return item.optString("source") + ":" + id
    }

    private fun findTopic(chatId: Long, source: String, id: String, url: String): JSONObject? {
        val key = "$source:${id.takeUnless { it.isBlank() || it == "0" } ?: url}"
        return snapshotTopics("t:$chatId:").firstOrNull { it.optString("key") == key || it.optString("origin") == key }
    }

    private fun allTopics(chatId: Long) = snapshotTopics("t:$chatId:").sortedBy { it.optInt("num", 0) }

    private val coverQueue = Mutex()

    private suspend fun publishCover(top: JSONObject): Boolean = coverQueue.withLock {
        val chat = top.optLong("chat")
        val thread = top.optInt("thread")
        if (chat == 0L || thread <= 0 || top.optInt("coverMessageId") > 0) return@withLock false
        val manga = top.optJSONObject("manga") ?: return@withLock false
        val url = manga.optString("coverUrl").toHttpUrlOrNull() ?: return@withLock false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return@withLock false
        // Telegram fetches the public cover. Do not forward source cookies or bot credentials.
        val result = try {
            call("sendPhoto", JSONObject().put("chat_id", chat).put("message_thread_id", thread)
                .put("photo", url.toString()).put("disable_notification", true)
                .put("caption", "#MangaDLCapa\n" + top.optString("title").take(240)))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            AppLogger.warn("TG", "Falha ao enviar capa da obra #${top.optInt("num")}.")
            return@withLock false
        }
        val id = result.optJSONObject("result")?.optInt("message_id") ?: 0
        if (!result.optBoolean("ok") || id <= 0) {
            AppLogger.warn("TG", "Capa indisponível para a obra #${top.optInt("num")}.")
            return@withLock false
        }
        synchronized(state) {
            top.put("coverMessageId",id)
            saveState()
        }
        true
    }

    private fun nextNum(chatId: Long): Int = (allTopics(chatId).maxOfOrNull { it.optInt("num", 0) } ?: 0) + 1

    private fun criarTopico(chatId: Long, item: JSONObject): Pair<Int, String?> {
        val titulo = item.optString("title").ifBlank { "Obra" }.take(120)
        val res = call("createForumTopic", JSONObject().put("chat_id", chatId).put("name", titulo))
        if (!res.optBoolean("ok")) return 0 to res.optString("description", "erro desconhecido")
        val thread = res.optJSONObject("result")?.optInt("message_thread_id", 0) ?: 0
        if (thread == 0) return 0 to "resposta sem message_thread_id"
        val num = nextNum(chatId)
        val key = mangaKeyOf(item)
        val t = topics()
        val obj = JSONObject()
            .put("num", num)
            .put("key", key)
            .put("title", item.optString("title"))
            .put("source", item.optString("source"))
            .put("thread", thread)
            .put("chat", chatId).put("createdAt", System.currentTimeMillis())
            .put("sent", JSONArray())
            .put("manga", item.put("sourceTitle", item.optString("sourceTitle")))
        synchronized(state) {
            t.put("t:$chatId:${sourceKey(item)}:${idKey(item)}", obj)
            state.put("next:" + chatId, num + 1)
            saveState()
        }
        return thread to null
    }

    private fun sourceKey(item: JSONObject) = item.optString("source")
    private fun idKey(item: JSONObject) = item.optString("id").takeIf { it.isNotBlank() && it != "0" } ?: item.optString("url").ifBlank { item.optString("publicUrl") }

    private fun topicByThread(chatId: Long, threadId: Int?): JSONObject? =
        if (threadId == null) null else allTopics(chatId).firstOrNull { it.optInt("thread") == threadId }

    // ---------------------------------------------------------------- baixar / enviar

    private suspend fun downloadFlow(chatId: Long, threadId: Int?, n: Int, rest: String, replyId: Int? = null) {
        val groups = if (replyId != null) state.optJSONArray("res:$replyId") else state.optJSONArray("lastRes:$chatId")
        if (groups == null || n < 1 || n > groups.length()) {
            send(chatId, threadId, "Índice $n inválido. Faça /buscar e responda a lista com /baixar N, ou veja /obras para usar o número da obra.")
            return
        }
        val group = groups.optJSONArray(n - 1) ?: return
        if (group.length() == 0) return
        // Escolhe versão: rest pode conter fonte=XXX
        val fonte = Regex("(?i)(?:^|\\s)(?:fonte|source)[:=](\\S+)").find(rest)?.groupValues?.get(1)?.let { nomeFonte(it) }
        val chosen = fonte?.let { f -> (0 until group.length()).mapNotNull { group.optJSONObject(it) }.firstOrNull { it.optString("source").equals(f, true) } }
            ?: group.optJSONObject(0) ?: return
        val item = JSONObject(chosen.toString())
        if (fonte != null && grupoNaoTem(group, fonte)) {
            val vers = (0 until group.length()).mapNotNull { group.optJSONObject(it) }.joinToString(", ") { it.optString("source") }
            send(chatId, threadId, "Fonte '$fonte' não tem essa obra. Versões: $vers"); return
        }
        if (ehOculto(item) && modoEfetivo() != "all") { send(chatId, threadId, "Essa obra está oculta pelo filtro atual (/modo)."); return }
        baixarObra(chatId, threadId, item, rest, force = false)
    }

    private fun grupoNaoTem(group: JSONArray, fonte: String) =
        (0 until group.length()).none { group.optJSONObject(it)?.optString("source").equals(fonte, true) }

    private suspend fun baixarObra(chatId: Long, threadId: Int?, itemIn: JSONObject, rest: String, force: Boolean) {
        val item = JSONObject(itemIn.toString())
        // Versões alternativas da mesma obra (outras fontes) pra cair de uma pra outra se a primeira falhar.
        val alternativas = LinkedHashMap<String, JSONObject>()
        fun addAlt(o: JSONObject?) {
            if (o == null) return
            val k = o.optString("source") + ":" + (o.optString("id").takeIf { it.isNotBlank() && it != "0" } ?: o.optString("url").ifBlank { o.optString("publicUrl") })
            if (alternativas.isEmpty() || alternativas.keys.first() != k) alternativas.putIfAbsent(k, JSONObject(o.toString()))
        }
        addAlt(item)
        // Procura no último resultado de busca uma versão com o mesmo título normalizado.
        val want = foldTitle(item.optString("title"))
        val chaveAtual = mangaKeyOf(item)
        val lastRes = state.optJSONArray("lastRes:$chatId")
        if (lastRes != null) for (i in 0 until lastRes.length()) {
            val g = lastRes.optJSONArray(i) ?: continue
            val has = (0 until g.length()).any { g.optJSONObject(it)?.let { o -> mangaKeyOf(o) == chaveAtual } == true }
            if (!has) continue
            for (j in 0 until g.length()) {
                val o = g.optJSONObject(j) ?: continue
                if (foldTitle(o.optString("title")) == want && !ehOculto(o)) addAlt(o)
            }
        }
        if (alternativas.size > 1) {
            // Prioriza as fontes que já funcionaram antes nesta instalação.
            val ok = state.optJSONArray("fontesOk")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
            val ordered = alternativas.values.sortedByDescending { it.optString("source") in ok }
            alternativas.clear(); ordered.forEach { addAlt(it) }
        }
        val origemThread = threadId ?: findTopic(chatId, item.optString("source"), item.optString("id"), item.optString("url"))?.optInt("thread") ?: 0
        val statusId = send(chatId, origemThread, "⏳ Preparando \"${item.optString("title")}\" [${item.optString("source")}]...")
        scope.launch {
            var reservation: Pair<Long, Int>? = null
            try {
                // Limit source lookups independently of the actual transfer queue.
                var details: org.koitharu.kotatsu.parsers.model.Manga? = null
                var tried = 0
                val motivos = mutableListOf<String>()
                for (cand in alternativas.values.toList()) {
                    tried++
                    val baseManga = runCatching { dm.mangaFromJson(cand) }.getOrNull() ?: continue
                    val det = runCatching {
                        preparing.withPermit(baseManga.source.name) { context.fetchDetailsWithFallback(baseManga) }
                    }.getOrNull()
                    if (det != null && det.chapters.orEmpty().isNotEmpty()) { details = det; break }
                    motivos.add("${cand.optString("source")}: ${if (det == null) "fonte não respondeu" else "sem capítulos"}")
                    AppLogger.warn("TG", "Versão ${cand.optString("source")} falhou para ${cand.optString("title")}; tentando próxima.")
                }
                if (details == null) {
                    edit(chatId, statusId, "❌ Não consegui obter os capítulos de \"${item.optString("title")}\". Tentei $tried versão(ões): ${motivos.joinToString("; ").take(300)}. Tente /buscar e escolher fonte=OUTRA.")
                    return@launch
                }
                val itemFinal = if (mangaKeyOf(details.record()) == chaveAtual) item else alternativas.values.firstOrNull { mangaKeyOf(it) == mangaKeyOf(details.record()) } ?: item
                AppLogger.info("TG", "Detalhes ok: ${details.title} [${details.source.name}] capítulos=${details.chapters?.size}")
                // Registra fonte que funcionou.
                synchronized(state) {
                    val a = state.optJSONArray("fontesOk") ?: JSONArray().also { state.put("fontesOk", it) }
                    val set = (0 until a.length()).map { a.optString(it) }.toMutableList()
                    if (details.source.name !in set) { set.add(details.source.name); state.put("fontesOk", JSONArray(set.takeLast(20))) }
                }
                if (ehOculto(details.record()) && modoEfetivo() != "all") {
                    edit(chatId, statusId, "Obra oculta pelo filtro atual.")
                    return@launch
                }
                val top = topicsLock.withLock {
                    findTopic(chatId, details.source.name, details.id.toString(), details.url)
                        ?: findTopic(chatId, item.optString("source"), item.optString("id"), item.optString("url"))
                        ?: run {
                            val (id, reason) = criarTopico(chatId, itemFinal)
                            check(id != 0) { "Não consegui criar o tópico. $reason" }
                            checkNotNull(topicByThread(chatId, id))
                        }
                }
                val thread = top.getInt("thread")
                val key = chatId to thread
                if (!activeTopics.add(key)) {
                    edit(chatId, statusId, "Esta obra já está na fila. Consulte /status.")
                    return@launch
                }
                reservation = key
                val notify: (String) -> Unit = { txt -> send(chatId, thread, txt); Unit }
                // Atualiza a versão que ficou valendo (assim /enviar e /atualizar usam a que funciona).
                synchronized(state) {
                    if (!top.has("origin")) top.put("origin", mangaKeyOf(item))
                    val cover = details.largeCoverUrl.orEmpty().ifBlank { details.coverUrl.orEmpty() }
                    if (cover.isNotBlank()) itemFinal.put("coverUrl",cover)
                    top.put("manga", itemFinal).put("key", mangaKeyOf(itemFinal)).put("source", itemFinal.optString("source"))
                    saveState()
                }
                publishCover(top)
                val all = details.chapters.orEmpty()
                if (all.isEmpty()) { notify("Nenhum capítulo encontrado nessa fonte."); return@launch }
                val indexed = all.mapIndexed { idx, ch -> IndexedChapter(idx, ch) }
                val topNow = top
                val sent = topNow.optJSONArray("sent") ?: JSONArray()
                val rows = (0 until sent.length()).mapNotNull { sent.optJSONObject(it) }
                val sentKeys = rows.mapNotNull { it.optString("key").takeIf(String::isNotBlank) }.toSet()
                val legacy = rows.filterNot { it.has("key") }.map { it.optString("file") }.toSet()
                fun pending(ch: IndexedChapter) = force || (chapterKey(details.source.name, ch) !in sentKeys &&
                    dm.cbzNameFor(ch) !in legacy)
                val nums = Regex("""(?<!\S)(\d{1,4})(?!\S)""").findAll(rest).map { it.groupValues[1].toInt() }.toList()
                val quantity = nums.firstOrNull()
                val todos = rest.contains("todos", true) || rest.contains("all", true)
                val candidatos = indexed.filter(::pending).distinctBy { chapterKey(details.source.name, it) }
                // /backup N A B ou /backup N 3-10: baixa da obra A até a B (posição na lista de capítulos, 1 = primeiro).
                val faixa = if (nums.size >= 2) nums[0]..nums[1] else Regex("(?:^|\\s)(\\d{1,4})-(\\d{1,4})(?:$|\\s)").find(rest)?.let { it.groupValues[1].toInt()..it.groupValues[2].toInt() }
                if (candidatos.isEmpty()) {
                    notify("✅ Todos os ${indexed.size} capítulos de \"${details.title}\" já foram enviados pra este tópico. Use /enviar ${topNow.optInt("num")} 1 pra reenviar do começo.")
                    return@launch
                }
                // Faixa usa a lista completa de capítulos (A = primeiro capítulo da obra, não o próximo pendente).
                val faixaEscolhidos = faixa?.let { r ->
                    val max = indexed.size
                    (r.first.coerceAtLeast(1)..r.last.coerceAtMost(max)).mapNotNull { pos -> indexed.getOrNull(pos - 1) }
                        .filter(::pending).distinctBy { chapterKey(details.source.name, it) }
                }
                val escolhidos = when {
                    faixaEscolhidos != null -> faixaEscolhidos
                    todos -> candidatos
                    quantity != null -> candidatos.take(quantity.coerceAtLeast(1))
                    else -> candidatos.take(1)
                }
                val preset = CompressionPreset.fromId(state.optString("compression", "balanced"))
                if (escolhidos.isEmpty()) {
                    notify("Nenhum capítulo novo nessa faixa.")
                    return@launch
                }
                val job = dm.newDelivery(details, escolhidos, preset, DeliveryTarget(chatId, thread, force))
                synchronized(state) {
                    topNow.put("jobId", job.id).put("lastTitle", details.title)
                    saveState()
                }
                // Keep the initial status message and edit it only when the batch ends.
                enviarDoJob(topNow, job) { resumo ->
                    if (statusId != 0) edit(chatId, statusId, resumo) else notify(resumo)
                }
            } catch (e: Exception) {
                AppLogger.error("TG", "Falha no download de ${item.optString("title")}: ${e.message}", e)
                val tErr = findTopic(chatId, item.optString("source"), item.optString("id"), item.optString("url"))?.optInt("thread") ?: origemThread
                edit(chatId, statusId, "❌ Falhou: ${e.message}")
                if (tErr != 0) send(chatId, tErr, "❌ Falhou: ${e.message}")
            } finally {
                reservation?.let { activeTopics.remove(it) }
            }
        }
    }

    private suspend fun enviarDoJob(top: JSONObject, job: DownloadJob, notify: (String) -> Unit) {
        val target = checkNotNull(job.target)
        dm.runBatchedDelivery(job, bundleSize) { ready ->
            val first = ready.first().item
            val batch = ready.takeWhile { it.item.chapter.volume == first.chapter.volume }
                .filterIndexed { index, chapter -> chapter.item.orderIndex == first.orderIndex + index }
                .map { (item, file) ->
                    val title = item.chapter.title.orEmpty().ifBlank { "Cap. ${item.chapter.number}" }
                    OutgoingChapter(Shipment(job.id, chapterKey(job.manga.source.name, item), title,
                        item.chapter.number.toDouble(), target.replay), file)
                }
            delivery.sendBatch(top, batch, context.downloadLimits.config.reserve)
        }
        val resumo = buildString {
            appendLine("📦 ${job.manga.title} [${job.manga.source.name}]")
            appendLine("Entregues ${job.delivered.size}/${job.chapters.size}")
            if (job.status != "completed") appendLine("⚠️ ${job.message}")
        }
        notify(resumo)
        AppLogger.info("TG", "Fim do job ${job.id}: enviados=${job.delivered.size} falhas=${job.failedChaptersCount}")
    }

    private fun resumeDeliveries() {
        if (state.optLong("uid") == 0L) return
        for (job in dm.pendingDeliveries()) {
            val target = job.target ?: continue
            val top = topicByThread(target.chat, target.thread)
            if (top == null || top.optLong("chat") != target.chat ||
                top.optString("key") != mangaKeyOf(job.manga.record()) ||
                ehOculto(top.optJSONObject("manga") ?: job.manga.record())) {
                AppLogger.warn("TG", "Entrega pausada. Confira o tópico e o filtro.")
                continue
            }
            val key = target.chat to target.thread
            if (!activeTopics.add(key)) continue
            scope.launch {
                try {
                    enviarDoJob(top, job) { summary -> send(target.chat, target.thread, summary) }
                } catch (e: Exception) {
                    AppLogger.warn("TG", "Retomada pausada (${e.javaClass.simpleName})")
                } finally {
                    activeTopics.remove(key)
                }
            }
        }
    }

    private suspend fun resendFlow(chatId: Long, threadId: Int?, rest: String) {
        val parts = rest.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val num = parts.firstOrNull()?.toIntOrNull()
        if (num == null) { send(chatId, threadId, "Use /enviar N [qtd|todos] — baixa de novo e reenvia no tópico da obra."); return }
        obraFlow(chatId, threadId, num, parts.drop(1).joinToString(" "), force = true)
    }

    /** Baixa/envia uma obra já registrada pelo número em /obras. */
    private suspend fun obraFlow(chatId: Long, threadId: Int?, num: Int, rest: String, force: Boolean) {
        val top = allTopics(chatId).firstOrNull { it.optInt("num") == num }
        if (top == null) { send(chatId, threadId, "Obra #$num não encontrada. Veja /obras."); return }
        val manga = top.optJSONObject("manga") ?: run { send(chatId, threadId, "Obra #$num sem dados salvos. Use /buscar."); return }
        // Quando a fonte preferida falhar, o bot procura versões equivalentes no último resultado de busca.
        baixarObra(chatId, threadId, manga, rest, force = force)
    }

    private suspend fun deleteFlow(chatId: Long, threadId: Int?, rest: String) {
        val num = rest.trim().substringBefore(' ').toIntOrNull()
        if (num == null) { send(chatId, threadId, "Use /apagar N (apaga os arquivos enviados no tópico) ou /apagar N tudo (marca como não enviados)."); return }
        val top = allTopics(chatId).firstOrNull { it.optInt("num") == num } ?: run { send(chatId, threadId, "Obra #$num não encontrada."); return }
        if (synchronized(state) { top.has("pcRequest") }) {
            send(chatId, threadId, "Aguarde o combo do PC antes de apagar mensagens.")
            return
        }
        val key = chatId to top.getInt("thread")
        if (!activeTopics.add(key)) {
            send(chatId, threadId, "Aguarde o término da entrega antes de apagar mensagens.")
            return
        }
        try {
            val sent = top.optJSONArray("sent") ?: JSONArray()
            val remaining = JSONArray()
            val results = mutableMapOf<Int, Boolean>()
            var n = 0
            for (i in 0 until sent.length()) {
                val row = sent.getJSONObject(i)
                val ids = row.optJSONArray("messageIds") ?: JSONArray().put(row.optInt("messageId"))
                var deleted = ids.length() > 0
                for (j in 0 until ids.length()) {
                    val mid = ids.optInt(j)
                    if (mid <= 0) { deleted = false; continue }
                    val ok = results.getOrPut(mid) {
                        val res = call("deleteMessage", JSONObject().put("chat_id", chatId).put("message_id", mid))
                        (res.optBoolean("ok") || res.optString("description").contains("message to delete not found"))
                            .also { if (it) n++ }
                    }
                    if (ok) synchronized(state) { row.put("removed", true) } else deleted = false
                }
                if (!deleted) remaining.put(row)
            }
            synchronized(state) {
                if (rest.contains("tudo", true)) top.put("sent", remaining)
                saveState()
            }
            send(chatId, threadId, "Apaguei $n mensagem(ns) de arquivo da obra #$num. O tópico continua lá.")
        } finally {
            activeTopics.remove(key)
        }
    }

    // Mensagens de arquivo enviadas: guarda o messageId pra permitir /apagar.

    companion object {
        val HELP = """
🤖 Bot do catálogo de mangás

Comandos (no privado ou em qualquer tópico do grupo):
/buscar nome da obra — procura nas fontes do idioma escolhido (/lang)
Responda a lista com /baixar N [qtd] — cria um tópico com o nome da obra e baixa
  Ex: /baixar 1 5 (baixa os 5 primeiros capítulos) · /baixar 1 todos
No tópico da obra, sem responder à busca:
/baixar · todos os capítulos salvos em um CBZ no PC
/baixar 20 · próximos 20 ainda não confirmados no PC
/baixar 30-50 · faixa pelo número do capítulo
/baixar ultimos 10 · os 10 finais
/baixar cancelar · retira um pedido à espera do PC
Capítulos pequenos podem vir juntos. /baixar seleciona só o que você pediu.
Arquivos antigos sem índice passam pelo seu privado uma vez. Abra /start lá primeiro.
/obras — lista as obras com tópico e quantos capítulos já foram enviados
/capas N ou /capas pendentes — publica fotos das capas ausentes nos tópicos
/atualizar N [qtd|todos] — continua pelo número da obra em /obras
/enviar N [qtd|todos] — baixa de novo e reenvia no tópico
/apagar N [tudo] — apaga os arquivos enviados no tópico
/backup - resumo do backup do Futon importado (mande o .zip/.bk aqui no chat pra importar)
/backup N [qtd|todos] - cria o tópico e baixa a obra N do backup (ex.: /backup 1 10 · /backup 1 3 10 · /backup 1 todos)
/backup favoritos - lista só as favoritas do backup · /backup limpar remove o backup importado
/fontes - mostra as fontes liberadas pra busca
/fontes set ASURASCANS,COMICK_FUN — busca só nessas (também vale editar telegram-data/fontes.txt)
/fontes add NOME · /fontes del NOME · /fontes clear (volta a buscar por idioma)
/fonte pt — lista fontes disponíveis · [NOME_DA_FONTE] na busca força uma só
/modo — filtro +18 (padrão: bloquear) · /modo tudo · /modo livre
/lang — idioma das fontes quando não há lista liberada (padrão: pt) · /lang all
/status — o que está baixando agora
/ajuda — esta mensagem

Os arquivos são enviados no tópico da obra e apagados do PC depois do envio.
""".trim()
    }
}

/** Muda o hash do ZIP sem alterar o conteúdo: escreve um comentário aleatório no fim do arquivo. */
object ZipHash {
    fun scramble(file: File) {
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val len = raf.length()
            if (len < 22) return
            val tailLen = minOf(len, 65557L).toInt()
            val tail = ByteArray(tailLen)
            raf.seek(len - tailLen)
            raf.readFully(tail)
            var eocd = -1
            for (i in tailLen - 22 downTo 0) {
                if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() && tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()) { eocd = i; break }
            }
            if (eocd < 0) return
            val commentLen = (tail[eocd + 20].toInt() and 0xFF) or ((tail[eocd + 21].toInt() and 0xFF) shl 8)
            if (eocd + 22 + commentLen != tailLen) return
            if (commentLen > 65000) return
            val nonce = java.util.UUID.randomUUID().toString().replace("-", "").take(16).toByteArray()
            val add = (if (commentLen == 0) "" else " ").toByteArray() + nonce
            val newLen = commentLen + add.size
            if (newLen > 65535) return
            raf.seek(len - tailLen + eocd + 20)
            raf.write(byteArrayOf((newLen and 0xFF).toByte(), ((newLen shr 8) and 0xFF).toByte()))
            raf.seek(len)
            raf.write(add)
        }
    }
}
