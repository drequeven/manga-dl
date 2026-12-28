package local.mangadl

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal fun limit(key: String, default: Int, max: Int) =
    System.getenv("MANGA_DL_$key")?.toIntOrNull()?.coerceIn(1, max) ?: default

internal const val MIB = 1024L * 1024
internal data class DownloadLimits(
    val jobs: Int = limit("JOB_PARALLEL", 2, 4),
    val chapters: Int = limit("CHAPTER_PARALLEL", 2, 6),
    val pages: Int = limit("PAGE_PARALLEL", 4, 12),
    val perHost: Int = limit("HOST_PARALLEL", 2, 6),
    val conversions: Int = limit("CONVERT_PARALLEL", 1, 2),
    val ahead: Int = limit("AHEAD_CHAPTERS", 3, 12),
    val aheadBytes: Long = limit("AHEAD_MIB", 256, 4096) * MIB,
    val reserve: Long = limit("MIN_FREE_MIB", 384, 8192) * MIB,
)

internal fun retryMillis(header: String?, now: Long = System.currentTimeMillis()): Long {
    val seconds = header?.trim()?.toLongOrNull()
    if (seconds != null) return seconds.coerceIn(1, Long.MAX_VALUE / 2000) * 1000
    return runCatching {
        (ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now)
            .coerceAtLeast(1000)
    }.getOrDefault(5000)
}

internal class WorkLimits(val config: DownloadLimits = DownloadLimits()) {
    private class Host(val slots: Semaphore) {
        val until = AtomicLong()
        val single = Semaphore(1)
        val slowUntil = AtomicLong()
    }
    private val hosts = ConcurrentHashMap<String, Host>()
    private fun host(name: String) = hosts.computeIfAbsent(name) { Host(Semaphore(config.perHost)) }
    private val network = Semaphore(config.pages)
    val conversion = Semaphore(config.conversions)
    val packing = Semaphore(minOf(config.jobs, Runtime.getRuntime().availableProcessors(), 2))
    val readyBytes = AtomicLong()
    val readyCount = AtomicInteger()
    val limited = AtomicInteger()

    fun throttle(name: String, header: String?, source: String? = null) {
        val until = System.currentTimeMillis() + retryMillis(header)
        for (key in setOfNotNull(name, source)) {
            val gate = host(key)
            gate.until.updateAndGet { maxOf(it, until) }
            gate.slowUntil.updateAndGet { maxOf(it, until + 60000) }
        }
        limited.incrementAndGet()
    }

    // Never hold the shared connection budget during cooldown, image conversion or retry.
    suspend fun <T> fetch(name: String, source: String? = null, block: suspend () -> T): T {
        val gates = setOfNotNull(name, source).sorted().map(::host)
        while (true) {
            val now = System.currentTimeMillis()
            val wait = gates.maxOf { it.until.get() } - now
            if (wait > 0) { delay(wait); continue }
            // Deterministic order for the host and the source, even across different CDNs.
            val slow = gates.filter { it.slowUntil.get() > now }
            val permits = slow.map { it.single } + gates.map { it.slots } + network
            var held = 0
            try {
                for (permit in permits) {
                    permit.acquire()
                    held++
                }
                val time = System.currentTimeMillis()
                if (gates.all { it.until.get() <= time && (it in slow || it.slowUntil.get() <= time) }) return block()
            } finally {
                while (held > 0) permits[--held].release()
            }
        }
    }

    fun canPrefetch(free: Long, temporaryBytes: Long, outstanding: Int): Boolean {
        val heap = Runtime.getRuntime()
        val room = heap.maxMemory() - (heap.totalMemory() - heap.freeMemory())
        return outstanding < config.ahead && free > config.reserve + 32 * MIB &&
            readyBytes.get() + temporaryBytes < config.aheadBytes && room > heap.maxMemory() / 6
    }

    fun requireSpace(dir: File, expected: Long = 0) {
        check(dir.usableSpace >= config.reserve + expected.coerceIn(0, Long.MAX_VALUE / 2)) {
            "Pouco espaço livre. Cache preservado para retomada."
        }
    }

    fun status(): String {
        val remaining = ((hosts.values.maxOfOrNull { it.until.get() } ?: 0) - System.currentTimeMillis()).coerceAtLeast(0)
        return "Obras ${config.jobs} · capítulos/obra ${config.chapters} · rede ${config.pages - network.availablePermits}/${config.pages} · por host ${config.perHost} · conversões ${config.conversions}\n" +
            "Prontos ${readyCount.get()} · ${readyBytes.get() / MIB} MiB · 429 das fontes ${limited.get()} · pausa máxima ${(remaining + 999) / 1000}s"
    }
}

// Sliding window. The oldest task is always admitted, even under backpressure.
// A slow upload cannot accumulate an entire book in memory or on disk.
internal suspend fun <A, B> orderedWindow(
    items: List<A>, width: Int, mayAdvance: (Int) -> Boolean,
    produce: suspend (A) -> B, consume: suspend (A, B) -> Unit,
) = coroutineScope {
    val queue = ArrayDeque<Pair<A, Deferred<B>>>()
    var next = 0
    while (next < items.size || queue.isNotEmpty()) {
        while (next < items.size && queue.size < width && (queue.isEmpty() || mayAdvance(queue.size))) {
            val item = items[next++]
            queue.addLast(item to async { produce(item) })
        }
        val (item, result) = queue.removeFirst()
        consume(item, result.await())
    }
}

internal suspend fun <A> limitedEach(items: List<A>, width: Int, work: suspend (A) -> Unit) = coroutineScope {
    val cursor = AtomicInteger()
    repeat(minOf(width, items.size)) {
        launch {
            while (true) {
                val i = cursor.getAndIncrement()
                if (i >= items.size) break
                work(items[i])
            }
        }
    }
}

internal class ChapterProgress(val title: String) {
    val done = AtomicInteger()
    @Volatile var total = 0
}

internal data class DeliveryTarget(val chat: Long, val thread: Int, val replay: Boolean = false)
internal typealias DeliverChapter = suspend (IndexedChapter, File) -> Boolean
