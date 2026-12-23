package local.mangadl

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object AppLogger {
    private val lock = Any()
    private val logsDir = File("logs").apply { mkdirs() }
    val logFile = File(logsDir, "manga-dl.log")
    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val buffer = ArrayDeque<String>(500)

    init {
        if (logFile.exists() && logFile.length() > 2 * 1024 * 1024) {
            val old = File(logsDir, "manga-dl.old.log")
            if (old.exists()) old.delete()
            logFile.renameTo(old)
        }
        if (logFile.exists()) {
            try {
                logFile.readLines(Charsets.UTF_8).takeLast(400).forEach { buffer.addLast(it) }
            } catch (_: Exception) {
            }
        }
    }

    fun info(tag: String, message: String) = write("INFO", tag, message, null)

    fun warn(tag: String, message: String, error: Throwable? = null) = write("WARN", tag, message, error)

    fun error(tag: String, message: String, error: Throwable? = null) = write("ERROR", tag, message, error)

    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        val ts = LocalDateTime.now().format(formatter)
        val sb = StringBuilder()
        sb.append("[$ts] [$level] [$tag] $message")
        if (error != null) {
            val sw = StringWriter()
            error.printStackTrace(PrintWriter(sw))
            val traceLines = sw.toString().lines().take(12).joinToString("\n")
            sb.append("\n").append(traceLines)
        }
        val entry = sb.toString()

        synchronized(lock) {
            if (buffer.size >= 500) buffer.removeFirst()
            buffer.addLast(entry)
            try {
                logFile.appendText(entry + "\n", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        if (level == "ERROR") {
            System.err.println(entry)
        } else {
            println(entry)
        }
    }

    fun getEntries(): List<String> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            try {
                if (logFile.exists()) logFile.writeText("", Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
    }
}
