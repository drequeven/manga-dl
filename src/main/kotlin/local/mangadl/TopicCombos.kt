package local.mangadl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal fun indexKey(top: JSONObject, row: JSONObject, mid: Int) =
    shortId("${top.getLong("chat")}:${top.getInt("thread")}:$mid:${row.getLong("bytes")}")

/** One pending selection per topic. A receipt, not a successful enqueue, advances progress. */
internal class TopicCombos(
    private val state: JSONObject,
    private val scope: CoroutineScope,
    private val archive: ComboArchive?,
    private val queue: ComboQueue?,
    private val checkpoint: () -> Unit,
    private val api: (String, JSONObject) -> JSONObject,
    private val send: (Long, Int, String) -> Int,
    private val edit: (Long, Int, String) -> Unit,
    private val pollMs: Long = 10000,
) {
    private val work = Semaphore(1)

    fun request(top: JSONObject, command: String, messageId: Int) {
        val chat = top.getLong("chat")
        val thread = top.getInt("thread")
        val pending = synchronized(state) { top.optJSONObject("pcRequest") }
        if (pending != null) {
            if (command.equals("cancelar", true) && pending.optBoolean("waiting")) {
                synchronized(state) {
                    if (top.optJSONObject("pcRequest") !== pending) return
                    top.remove("pcRequest")
                    checkpoint()
                }
                queue?.finish(pending.getString("id"))
                send(chat, thread, "Pedido retirado da fila. Um combo em montagem no PC ainda pode terminar.")
            } else {
                send(chat, thread, if (pending.optBoolean("waiting")) "Aguardando o receptor do PC. Use /baixar cancelar para retirar o pedido."
                    else "Já estou preparando o combo deste tópico.")
            }
            return
        }
        if (archive == null && queue == null) {
            send(chat, thread, "Configure MANGA_DL_PC_QUEUE na VM e abra o receptor no PC.")
            return
        }
        val selected = try {
            queue?.checkFolder()
            synchronized(state) {
                if (messageId > 0 && top.optInt("pcLastMessage") == messageId) return
                ComboSelection.select(top, command)
            }
        } catch (e: ComboProblem) {
            send(chat, thread, e.message.orEmpty())
            return
        }
        val job = JSONObject().put("id", UUID.randomUUID().toString())
            .put("messages", JSONArray(selected.map { it.firstId }))
            .put("slots", JSONArray(selected.map { it.row.optInt("slot") }))
            .put("keys", JSONArray(selected.map { it.key }))
            .put("labels", JSONArray(selected.map { it.label }))
            .put("remote", queue != null)
        synchronized(state) {
            top.put("pcRequest", job).put("pcLastMessage", messageId)
            checkpoint()
        }
        start(top, job)
    }

    fun resume(top: JSONObject) {
        val job = synchronized(state) { top.optJSONObject("pcRequest") } ?: return
        start(top, job)
    }

    private fun start(top: JSONObject, job: JSONObject) {
        scope.launch {
            val chat = top.getLong("chat")
            val thread = top.getInt("thread")
            val id = job.getString("id")
            val count = job.getJSONArray("keys").length()
            val remote = job.getBoolean("remote")
            var status = job.optInt("status")
            fun update(message: String) {
                if (status > 0) edit(chat, status, message)
                else {
                    status = send(chat, thread, message)
                    synchronized(state) { job.put("status", status); checkpoint() }
                }
            }
            val result = try {
                if (remote && queue == null || !remote && archive == null) {
                    update("Pedido pausado. Restaure a configuração do PC e reinicie o bot.")
                    return@launch
                }
                if (status == 0) update("Preparando $count capítulo(s) do tópico para o PC. Arquivos antigos podem passar pelo seu privado.")
                if (remote) {
                    val bridge = checkNotNull(queue)
                    if (!job.optBoolean("waiting")) {
                        work.withPermit { bridge.submit(id, prepare(top, job)) }
                        synchronized(state) { job.put("waiting", true); checkpoint() }
                        update("$count capítulo(s) na fila. Aguardando o receptor do PC. Para retirar, use /baixar cancelar.")
                    }
                    var receipt = bridge.receipt(id)
                    while (receipt == null) {
                        delay(pollMs)
                        if (synchronized(state) { top.optJSONObject("pcRequest") !== job }) return@launch
                        receipt = bridge.receipt(id)
                    }
                    receipt
                } else {
                    work.withPermit { JSONObject().put("file", checkNotNull(archive).build(prepare(top, job))) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JSONObject().put("error", comboError(e))
            }
            val name = result.optString("file")
            synchronized(state) {
                if (top.optJSONObject("pcRequest") !== job) return@launch
                if (name.isNotBlank()) {
                    val done = top.optJSONObject("pcDone") ?: JSONObject()
                    val keys = job.getJSONArray("keys")
                    for (i in 0 until keys.length()) done.put(keys.getString(i), true)
                    top.put("pcDone", done)
                }
                top.remove("pcRequest")
                checkpoint()
            }
            if (remote) queue?.finish(id)
            update(if (name.isNotBlank()) "CBZ pronto no PC · $count capítulo(s)\n$name"
                else "Combo não concluído. ${result.optString("error")} Progresso mantido.")
        }
    }

    private fun prepare(top: JSONObject, job: JSONObject): JSONObject {
        val chat = top.getLong("chat")
        val topic = shortId("$chat:${top.getInt("thread")}")
        queue?.checkFolder()
        val rows = synchronized(state) {
            top.getJSONArray("sent").objects().associateBy { it.messages().firstOrNull() to it.optInt("slot") }
        }
        val shared by lazy { queue?.readIndex(synchronized(state) { state.getLong("uid") }) }
        val chapters = JSONArray()
        val ids = job.getJSONArray("messages")
        for (i in 0 until ids.length()) {
            val slot = job.optJSONArray("slots")?.optInt(i) ?: 0
            val row = rows[ids.getInt(i) to slot] ?: throw ComboProblem("Um capítulo saiu do registro do tópico.")
            val parts = row.messages()
            val label = job.getJSONArray("labels").getString(i)
            val bytes = row.optLong("bytes")
            if (parts.isEmpty() || parts.any { it <= 0 } || bytes <= 0 || row.optBoolean("removed"))
                throw ComboProblem("Registro incompleto no capítulo $label.")
            if (row.optLong("chunk") > 20 * MIB || bytes > parts.size * 20 * MIB)
                throw ComboProblem("O capítulo $label tem uma parte antiga acima de 20 MB. Use o Telegram Desktop para essa parte.")
            val files = JSONArray()
            for ((index, mid) in parts.withIndex()) {
                files.put(resolve(top, row, index, mid, label) { shared?.optString(indexKey(top, row, mid)).orEmpty() })
            }
            chapters.put(JSONObject().put("label", label).put("files", files).put("bytes", bytes)
                .put("id", shortId("$topic:${parts.joinToString(",")}:$bytes"))
                .apply { if (slot != 0) put("slot", slot) })
        }
        return JSONObject().put("topic", topic).put("title", top.optString("title", "Manga"))
            .put("isAdult", isAdult(top.optJSONObject("manga") ?: top)).put("chapters", chapters)
    }

    /** Pass only the current owner's visible group topics. A dry run never contacts Telegram. */
    fun index(topics: List<JSONObject>, confirm: Boolean): Int {
        val seen = mutableSetOf<Pair<Long, Int>>()
        // A VM may still have its original state even after the PC indexed the same messages.
        // The dry run counts only missing local entries and never needs the token.
        val shared by lazy {
            queue?.let {
                it.checkFolder()
                it.readIndex(synchronized(state) { state.getLong("uid") })
            }
        }
        var missing = 0
        var skipped = 0
        var imported = 0
        for (top in topics) {
            val chat = top.getLong("chat")
            require(chat < 0 && top.getInt("thread") > 0)
            for (row in top.optJSONArray("sent")?.objects().orEmpty()) {
                if (row.optBoolean("removed")) continue
                val parts = row.messages()
                val bytes = row.optLong("bytes")
                if (parts.isEmpty() || parts.any { it <= 0 } || bytes !in 1..(parts.size * 20 * MIB) ||
                    row.optLong("chunk") > 20 * MIB) {
                    skipped++
                    continue
                }
                for ((i, mid) in parts.withIndex()) {
                    if (!seen.add(chat to mid) || row.optJSONArray("fileIds")?.optString(i).orEmpty().isNotBlank()) continue
                    missing++
                    if (confirm) {
                        resolve(top, row, i, mid, row.optString("number")) {
                            shared?.optString(indexKey(top, row, mid)).orEmpty().also {
                                if (it.isNotBlank()) imported++
                            }
                        }
                        if (missing % 10 == 0) println("Indexados: $missing · reaproveitados do PC: $imported")
                    }
                }
            }
        }
        if (confirm) println("Importados do PC: $imported · recuperados pelo privado: ${missing - imported}")
        println("Documentos: ${seen.size} · ignorados por tamanho ou registro inválido: $skipped")
        return missing
    }

    private fun resolve(top: JSONObject, row: JSONObject, index: Int, mid: Int, label: String,
                        shared: () -> String): String {
        val cached = synchronized(state) { row.optJSONArray("fileIds")?.optString(index).orEmpty() }
        if (cached.isNotBlank()) return cached
        fun remember(id: String) = synchronized(state) {
            val members = if (row.has("slot")) top.getJSONArray("sent").objects()
                .filter { it.optInt("messageId") == mid } else listOf(row)
            for (member in members) {
                val files = member.optJSONArray("fileIds") ?: JSONArray()
                member.put("fileIds", files.put(index, id)).put("indexed", true)
            }
            checkpoint()
            id
        }
        val imported = shared()
        return if (imported.isNotBlank()) remember(imported)
            else recover(top.getLong("chat"), mid, row, label, ::remember)
    }

    /** Bot API has no message-history read. Only forward a registered document to the
     * configured owner's private chat. Never delete the original group message. */
    private fun recover(chat: Long, mid: Int, row: JSONObject, label: String, remember: (String) -> String): String {
        val owner = synchronized(state) { state.getLong("uid") }
        require(chat < 0 && owner > 0 && mid > 0)
        val response = api("forwardMessage", JSONObject().put("from_chat_id", chat).put("message_id", mid)
            .put("chat_id", owner).put("disable_notification", true).put("protect_content", true))
        val copy = response.optJSONObject("result")
        val copyId = copy?.optInt("message_id") ?: 0
        if (!response.optBoolean("ok") || copy == null || copyId <= 0 || copy.getJSONObject("chat").getLong("id") != owner)
            throw ComboProblem("Não consegui recuperar o cap. $label. Abra o privado do bot com /start e confira se o original permite encaminhamento.")
        try {
            val file = copy.optJSONObject("document")
            val id = file?.optString("file_id")?.takeIf { it.isNotBlank() }
                ?: throw ComboProblem("O cap. $label não tem documento acessível.")
            if (file.optLong("file_size") > 20 * MIB) throw ComboProblem("Parte do cap. $label acima de 20 MB. Use o Telegram Desktop.")
            if (row.messages().size == 1 && file.has("file_size") && file.getLong("file_size") != row.getLong("bytes"))
                throw ComboProblem("O tamanho do cap. $label não confere com o registro.")
            return remember(id)
        } finally {
            val deleted = api("deleteMessage", JSONObject().put("chat_id", owner).put("message_id", copyId))
            if (!deleted.optBoolean("ok")) throw ComboProblem("Falha ao limpar a cópia temporária do cap. $label no privado. Confira o chat.")
        }
    }
}
