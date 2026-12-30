package local.mangadl

import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun comboPath(name: String) = System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it) }

/** A synced directory is transport only. Bind content to the job ID and direction.
 * The receiver and the bot already have the same high-entropy bot token. */
internal class ComboQueue(private val directory: File, token: String) {
    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256")
        .digest("manga-dl/pc-queue/v1\u0000$token".toByteArray()), "AES")
    private val random = SecureRandom()
    private val jobName = Regex("""[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.(?:job|pack)""")

    private fun cipher(mode: Int, name: String, iv: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(name.toByteArray())
        }

    private fun write(file: File, value: JSONObject) {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val body = cipher(Cipher.ENCRYPT_MODE, file.name, iv).doFinal(value.toString().toByteArray())
        val encoded = Base64.getEncoder().encodeToString(iv + body)
        if (encoded.length > 16 * MIB) throw ComboProblem("Pedido grande demais. Use uma faixa menor.")
        file.writeSafely(encoded)
    }

    private fun read(file: File): JSONObject {
        require(file.length() in 40..(16 * MIB))
        val body = Base64.getDecoder().decode(file.readText())
        val cipher = cipher(Cipher.DECRYPT_MODE, file.name, body.copyOfRange(0, 12))
        return JSONObject(String(cipher.doFinal(body, 12, body.size - 12), Charsets.UTF_8))
    }

    fun checkFolder() {
        if (!directory.isDirectory || !directory.canWrite())
            throw ComboProblem("Pasta compartilhada indisponível. Confira MANGA_DL_PC_QUEUE.")
    }

    // Only the encrypted mapping travels with the private queue. No titles, commands or bot state.
    private fun indexFile(owner: Long) = File(directory, "pc-${shortId("owner:$owner")}.idx")

    fun readIndex(owner: Long): JSONObject {
        val file = indexFile(owner)
        if (!file.isFile) return JSONObject()
        return runCatching { read(file) }.getOrElse {
            throw ComboProblem("Índice do PC ilegível. Confira a sincronização e o token.")
        }
    }

    fun publishIndex(state: JSONObject) {
        val owner = state.getLong("uid")
        require(owner > 0)
        val ids = readIndex(owner)
        var added = 0
        val topics = state.getJSONObject("topics")
        for (key in topics.keySet()) {
            val top = topics.getJSONObject(key)
            for (row in top.optJSONArray("sent")?.objects().orEmpty()) {
                if (!row.optBoolean("indexed") || row.optBoolean("removed")) continue
                for ((i, mid) in row.messages().withIndex()) {
                    val id = row.optJSONArray("fileIds")?.optString(i).orEmpty()
                    val entry = indexKey(top, row, mid)
                    if (id.isNotBlank() && ids.optString(entry) != id) {
                        ids.put(entry, id)
                        added++
                    }
                }
            }
        }
        if (added > 0) write(indexFile(owner), ids)
    }

    fun submit(id: String, job: JSONObject) {
        require(jobName.matches("$id.job"))
        checkFolder()
        // Old receivers only scan .job. They must never output every page for a single slice.
        if (File(directory, "$id.job").exists() || File(directory, "$id.pack").exists()) return
        val bundled = job.getJSONArray("chapters").objects().any { it.has("slot") }
        write(File(directory, if (bundled) "$id.pack" else "$id.job"), job)
    }

    fun receipt(id: String): JSONObject? {
        require(jobName.matches("$id.job"))
        val file = File(directory, "$id.ack")
        return if (file.isFile) runCatching { read(file) }.getOrNull() else null
    }

    fun finish(id: String) {
        require(jobName.matches("$id.job"))
        for (extension in listOf("job", "pack")) {
            val file = File(directory, "$id.$extension")
            if (file.exists() && !file.delete()) return
        }
        File(directory, "$id.ack").delete()
    }

    fun receive(archive: ComboArchive): Int {
        val files = directory.listFiles()?.filter { it.isFile && jobName.matches(it.name) }
            ?: throw ComboProblem("Fila do PC indisponível. Confira a pasta sincronizada.")
        var processed = 0
        for (file in files.sortedBy { it.lastModified() }) {
            val ack = File(directory, file.nameWithoutExtension + ".ack")
            if (ack.exists()) continue
            val job = runCatching { read(file) }.getOrElse {
                println("Pedido ilegível. Confirme a sincronização e se o token é do mesmo bot.")
                continue
            }
            val result = try {
                val name = archive.build(job)
                println("CBZ pronto: $name")
                JSONObject().put("file", name)
            } catch (e: Exception) {
                println(comboError(e))
                JSONObject().put("error", comboError(e))
            }
            if (file.exists()) write(ack, result)
            processed++
        }
        return processed
    }
}

internal fun telegramToken(): String {
    val token = System.getenv("TELEGRAM_BOT_TOKEN")?.trim().orEmpty().ifBlank {
        val file = comboPath("TELEGRAM_BOT_TOKEN_FILE")
        if (file != null && file.isFile) file.readText().trim() else ""
    }
    check(token.isNotEmpty()) { "Defina TELEGRAM_BOT_TOKEN ou TELEGRAM_BOT_TOKEN_FILE" }
    return token
}

internal fun runPcReceiver(once: Boolean) {
    val token = telegramToken()
    val folder = checkNotNull(comboPath("MANGA_DL_PC_QUEUE")) { "Defina MANGA_DL_PC_QUEUE no PC." }
    val out = comboPath("MANGA_DL_PC_DIR") ?: File("downloads")
    val cache = File(out, ".combos").apply { mkdirs() }
    val queue = ComboQueue(folder, token)
    val http = OkHttpClient.Builder().readTimeout(90, TimeUnit.SECONDS).build()
    val archive = ComboArchive(out, TelegramFiles(token, http, TelegramRate(File(cache, "rate.json"))))
    RandomAccessFile(File(cache, "receiver.lock"), "rw").use { lock ->
        checkNotNull(lock.channel.tryLock()) { "Já existe um receptor ativo." }
        val local = File("telegram-data/state.json")
        if (local.isFile) {
            val state = JSONObject(local.readText())
            if (state.has("topics") && state.optLong("uid") > 0L) queue.publishIndex(state)
        }
        println("Receptor do PC · até ${archive.parallel} arquivos simultâneos · destino ${out.absolutePath}")
        do {
            try {
                val n = queue.receive(archive)
                if (once) println("Pedidos processados: $n")
            } catch (e: Exception) {
                if (once) error(comboError(e))
                println(comboError(e))
            }
            if (!once) Thread.sleep(10000L)
        } while (!once)
    }
}
