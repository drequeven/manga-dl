package local.mangadl

import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Apply the same pause to uploads, commands and downloads, even for a plain HTTP 429. */
internal fun Response.telegramResult(): JSONObject {
    val json = runCatching { JSONObject(body.string()) }.getOrElse {
        JSONObject().put("ok", false).put("description", "HTTP $code")
    }
    if (!isSuccessful) json.put("ok", false).put("error_code", code)
    if (code == 429) {
        header("Retry-After")?.let { value ->
            val params = json.optJSONObject("parameters") ?: JSONObject()
            val seconds = (retryMillis(value) + 999) / 1000
            json.put("parameters", params.put("retry_after", maxOf(params.optLong("retry_after"), seconds)))
        }
    }
    return json
}

/** One queue for all writes by a bot. Topics in a forum share the same chat ID.
 * 3158 ms spacing limits a group to at most 19 starts in any rolling minute.
 * Reserve before dispatch so a restart can't reset the budget. */
internal class TelegramRate(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    private val lock = Any()
    private val deadlines = if (file.exists()) JSONObject(file.readText()) else JSONObject()
    private class Ticket(val chat: Long, val document: Boolean)
    private val tickets = ArrayList<Ticket>()
    private var priorityRuns = 0
    val floods = AtomicInteger()
    private val groupBudget = limit("TG_PER_MINUTE", 19, 19)
    private val groupInterval = (60000L + groupBudget - 1) / groupBudget
    private fun persist() {
        deadlines.keys().asSequence().toList().filter { deadlines.optLong(it) <= now() }.forEach { deadlines.remove(it) }
        file.writeSafely(deadlines.toString())
    }
    private fun next(chat: Long) = maxOf(deadlines.optLong("all"), deadlines.optLong("pause"), deadlines.optLong(chat.toString()))

    private fun acquire(chat: Long, document: Boolean) {
        val ticket = Ticket(chat, document)
        synchronized(lock) { tickets.add(ticket) }
        try {
            while (true) {
                val wait = synchronized(lock) {
                    val time = now()
                    val due = next(chat) - time
                    if (due > 0) return@synchronized due
                    val first = tickets.first { next(it.chat) <= time }
                    val selected = if (priorityRuns >= 2) first else
                        tickets.firstOrNull { !it.document && next(it.chat) <= time } ?: first
                    if (selected !== ticket) return@synchronized 40L
                    tickets.remove(ticket)
                    priorityRuns = if (document) 0 else priorityRuns + 1
                    deadlines.put("all", time + 45)
                    deadlines.put(chat.toString(), time + if (chat < 0) groupInterval else 1100L)
                    persist()
                    return
                }
                sleep(wait.coerceIn(1L, 1000L))
            }
        } finally {
            synchronized(lock) { tickets.remove(ticket) }
        }
    }

    private fun pause(seconds: Long) = synchronized(lock) {
        floods.incrementAndGet()
        val until = now() + seconds.coerceIn(1, Long.MAX_VALUE / 2000) * 1000 + Random.nextLong(150, 551)
        deadlines.put("pause", maxOf(deadlines.optLong("pause"), until))
        persist()
    }

    fun status() = synchronized(lock) {
        val remaining = (deadlines.optLong("pause") - now()).coerceAtLeast(0)
        "Telegram · ${tickets.size} aguardando · grupo $groupBudget/min · intervalo de grupo ${groupInterval} ms · " +
            "429 ${floods.get()} · pausa ${(remaining + 999) / 1000}s"
    }

    fun execute(chat: Long?, document: Boolean = false,
                onFlood: () -> Unit = {}, request: () -> JSONObject): JSONObject {
        repeat(4) { attempt ->
            if (chat != null) acquire(chat, document)
            else {
                // Polling does not consume message slots. Respect a bot-wide flood wait.
                while (true) {
                    val delay = synchronized(lock) { deadlines.optLong("pause") - now() }
                    if (delay <= 0) break
                    sleep(delay.coerceAtMost(1000))
                }
            }
            val result = request()
            if (result.optInt("error_code") != 429) return result
            pause(result.optJSONObject("parameters")?.optLong("retry_after")?.takeIf { it > 0 }
                ?: (5L shl attempt))
            onFlood()
            if (attempt == 3) return result
        }
        error("unreachable")
    }
}
