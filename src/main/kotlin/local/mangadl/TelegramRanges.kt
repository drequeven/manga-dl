package local.mangadl

import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Never execute .env or enable bot command polling from it. */
internal fun readerEnvironment(root: File = File("."), env: Map<String, String> = System.getenv()): Map<String, String> {
    val config = env.toMutableMap()
    val file = root.resolve(".env")
    if (file.isFile) file.forEachLine { line ->
        val entry = line.removePrefix("\uFEFF").trim().removePrefix("export ").trimStart()
        val name = entry.substringBefore('=').trim()
        if ('=' in entry && name in setOf("MANGA_DL_API_ID", "MANGA_DL_API_HASH", "MANGA_DL_AUTO_SYNC")) {
            val value = entry.substringAfter('=').substringBefore('#').trim()
                .removeSurrounding("\"").removeSurrounding("'")
            config.putIfAbsent(name, value)
        }
    }
    val python = root.resolve("telegram-data/venv").resolve(
        if (File.separatorChar == '\\') "Scripts/python.exe" else "bin/python"
    )
    if (python.isFile) config.putIfAbsent("MANGA_DL_PYTHON", python.absolutePath)
    return config
}

internal fun startTelegramWorker(python: String, resource: String): Process {
    // Keep the -c argument free of double quotes and newlines on Windows.
    val script = checkNotNull(TelegramRanges::class.java.getResourceAsStream(resource))
        .use { Base64.getEncoder().encodeToString(it.readBytes()) }
    // Isolated mode ignores PYTHONPATH and the current directory. Credentials travel over stdin.
    // Never use Windows' current-directory executable search for a process receiving the token.
    val executable = if (File(python).isAbsolute) python else {
        val name = if (File.separatorChar == '\\') "python.exe" else "python3"
        require(python == name.removeSuffix(".exe"))
        System.getenv("PATH").orEmpty().split(File.pathSeparator).asSequence()
            .map { File(it) }.filter { it.isAbsolute }.map { File(it, name) }
            .first { it.isFile && it.canExecute() }.absolutePath
    }
    val builder = ProcessBuilder(executable, "-I", "-c", "import base64;exec(base64.b64decode('$script'))")
        .redirectError(ProcessBuilder.Redirect.DISCARD)
    builder.environment().keys.removeIf {
        it.uppercase() !in setOf("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "TMPDIR", "LANG", "PATH")
    }
    return builder.start()
}

/** Read-only MTProto access. Each bot has its own pipe, session, watchdog and flood deadline. */
internal class TelegramRanges(
    token: String,
    env: Map<String, String> = System.getenv(),
    private val launch: (String) -> Process = { startTelegramWorker(it, "/telegram_ranges.py") },
) : AutoCloseable {
    private val apiId = env["MANGA_DL_API_ID"]?.trim()?.toIntOrNull() ?: 0
    private val hash = env["MANGA_DL_API_HASH"].orEmpty().trim()
    private val python = env["MANGA_DL_PYTHON"]?.trim().orEmpty().ifEmpty {
        if (File.separatorChar == '\\') "python" else "python3"
    }
    private val workers = (listOf(token) + env["MANGA_DL_TRANSFER_BOTS"].orEmpty().split(','))
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(4).map { Worker(it) }
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "telegram-range-timeout").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    @Volatile private var closed = false
    val available: Boolean get() = !closed && apiId > 0 && hash.isNotEmpty() && workers.isNotEmpty()

    fun size(chat: Long, message: Int): Long = request(chat, message, 0, null)

    /** One metadata lookup for the reading window. No file payloads in this response. */
    fun prime(chat: Long, messages: List<Int>) {
        if (!available || messages.isEmpty()) return
        require(chat != 0L && messages.size <= 100 && messages.all { it > 0 })
        val line = "warm $chat ${messages.joinToString(" ")}\n".toByteArray()
        workers.minByOrNull { it.pending.get() }?.exchange(line, null)
    }

    fun read(chat: Long, message: Int, offset: Long, length: Int): ByteArray {
        require(length in 0..(8 * 1024 * 1024) && offset in 0..(Long.MAX_VALUE - length))
        val bytes = ByteArray(length)
        if (length > 0) request(chat, message, offset, bytes)
        return bytes
    }

    private fun request(chat: Long, message: Int, offset: Long, bytes: ByteArray?): Long {
        require(chat != 0L && message > 0)
        if (!available) throw IOException("MTProto desativado.")
        val line = "$chat $message $offset ${bytes?.size ?: 0}\n".toByteArray()
        for (worker in workers.sortedBy { it.pending.get() }) {
            worker.pending.incrementAndGet()
            try {
                worker.exchange(line, bytes)?.let { return it }
            } finally {
                worker.pending.decrementAndGet()
            }
        }
        throw IOException("Documento indisponível. Confira o acesso do bot e a configuração do MTProto.")
    }

    private inner class Worker(private val token: String) {
        val pending = AtomicInteger()
        private var child: Process? = null
        private var until = 0L

        @Synchronized
        fun exchange(line: ByteArray, bytes: ByteArray?): Long? {
            if (closed || until > System.currentTimeMillis()) return null
            try {
                val fresh = child == null
                val process = child ?: launch(python).also { child = it }
                val timeout = timer.schedule({ process.destroyForcibly(); Unit }, 90, TimeUnit.SECONDS)
                try {
                    val out = process.outputStream
                    if (fresh) {
                        val auth = JSONObject().put("id", apiId).put("hash", hash).put("token", token)
                        out.write(("$auth\n").toByteArray())
                    }
                    out.write(line)
                    out.flush()
                    val input = DataInputStream(process.inputStream)
                    val count = input.readLong()
                    if (count <= 0) {
                        if (count < 0) until = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(
                            (-count).coerceIn(1, Int.MAX_VALUE.toLong()))
                        return null
                    }
                    if (bytes != null) {
                        if (count != bytes.size.toLong()) throw IOException()
                        input.readFully(bytes)
                    }
                    return count
                } finally {
                    timeout.cancel(false)
                }
            } catch (_: Exception) {
                stop()
                until = System.currentTimeMillis() + 30_000
                return null
            }
        }

        @Synchronized
        fun stop() {
            child?.destroyForcibly()
            child = null
        }
    }

    override fun close() {
        closed = true
        workers.forEach { it.stop() }
        timer.shutdownNow()
    }
}
