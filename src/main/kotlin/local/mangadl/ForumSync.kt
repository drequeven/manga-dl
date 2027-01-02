package local.mangadl

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A single MTProto session serves scheduled and manual scans. Only one scan holds the directory lock. */
internal class ForumSync(
    private val dir: File = File("telegram-data"),
    private val env: Map<String, String> = readerEnvironment(),
    private val token: () -> String = ::telegramToken,
    private val launch: (String, String) -> Process = ::startTelegramWorker,
) : AutoCloseable {
    private val timer = ScheduledThreadPoolExecutor(1) { Thread(it, "forum-sync").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    @Volatile private var process: Process? = null
    @Volatile private var running = false
    @Volatile private var progress = ""
    @Volatile private var pausedUntil = 0L
    @Volatile private var automatic = false
    private var refresh: () -> Unit = {}

    fun revision() = listOf("state.json", "forum.json").joinToString("|") {
        val file = dir.resolve(it)
        "${file.lastModified()}:${file.length()}"
    }

    fun status() = JSONObject().put("running", running).put("message", progress)
        .put("automatic", automatic).put("revision", revision())

    fun watch(onChange: () -> Unit) {
        refresh = onChange
        if (env["MANGA_DL_AUTO_SYNC"] == "0" || env["MANGA_DL_API_ID"]?.toIntOrNull() == null ||
            env["MANGA_DL_API_HASH"].isNullOrBlank() || runCatching { token() }.getOrNull().isNullOrBlank()) return
        automatic = true
        timer.scheduleWithFixedDelay({
            if (dir.resolve("state.json").isFile) start(false)
        }, 0, 60, TimeUnit.SECONDS)
    }

    @Synchronized fun start(rebuild: Boolean) {
        if (running || timer.isShutdown || System.currentTimeMillis() < pausedUntil) return
        running = true
        progress = "Conectando ao grupo…"
        Thread.ofVirtual().start {
            try {
                RandomAccessFile(dir.resolve("forum.lock"), "rw").use { file ->
                    checkNotNull(file.channel.tryLock()).use { scan(rebuild) }
                }
                refresh()
                progress = "Sincronização concluída às " + java.time.LocalTime.now().withNano(0) + "."
            } catch (_: Exception) {
                process?.destroyForcibly()
                process = null
                progress = if (System.currentTimeMillis() < pausedUntil) "Pausa solicitada pelo Telegram."
                    else "Falha na sincronização. Confira o MTProto e o grupo." +
                        if (automatic) " O catálogo tentará novamente." else " Repita para retomar."
            } finally { running = false }
        }
    }

    @Synchronized private fun worker(): Process {
        check(!timer.isShutdown)
        process?.takeIf { it.isAlive }?.let { return it }
        val python = env["MANGA_DL_PYTHON"]?.takeIf { it.isNotBlank() }
            ?: if (File.separatorChar == '\\') "python" else "python3"
        val config = JSONObject().put("token", token())
            .put("id", checkNotNull(env["MANGA_DL_API_ID"]).trim().toInt())
            .put("hash", checkNotNull(env["MANGA_DL_API_HASH"]).trim())
        env["MANGA_DL_OWNER_ID"]?.let { config.put("owner", it.toLong()) }
        val worker = launch(python, "/sync_telegram.py")
        process = worker
        worker.outputStream.write(("$config\n").toByteArray())
        return worker
    }

    private fun scan(rebuild: Boolean) {
        val worker = worker()
        worker.outputStream.apply {
            write((if (rebuild) "rebuild\n" else "sync\n").toByteArray())
            flush()
        }
        val input = worker.inputReader()
        while (true) {
            // Allow a Telegram flood pause, but release a stalled process and lock.
            val timeout = timer.schedule({ worker.destroyForcibly(); Unit }, 240, TimeUnit.SECONDS)
            val line = try { checkNotNull(input.readLine()) } finally { timeout.cancel(false) }
            if (line == "done") return
            if (line.startsWith("wait ")) {
                pausedUntil = System.currentTimeMillis() + line.substringAfter(' ').toInt() * 1000L
                error("Flood wait")
            }
            val (current, limit, files) = line.split(' ').map { it.toInt() }
            progress = "Sincronizando até a mensagem $current de $limit · $files documentos · o Telegram pode solicitar pausas."
        }
    }

    @Synchronized override fun close() {
        timer.shutdownNow()
        process?.destroyForcibly()
    }
}
