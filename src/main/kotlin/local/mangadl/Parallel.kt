package local.mangadl

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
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
    val jobs: Int = limit("JOB_PARALLEL", 4, 6),
    val chapters: Int = limit("CHAPTER_PARALLEL", 2, 6),
    val pages: Int = limit("PAGE_PARALLEL", 8, 12),
    val perHost: Int = limit("HOST_PARALLEL", 2, 6),
    val conversions: Int = limit("CONVERT_PARALLEL", 1, 2),
    val ahead: Int = limit("AHEAD_CHAPTERS", 5, 12),
    val aheadBytes: Long = limit("AHEAD_MIB", 256, 4096) * MIB,
    val reserve: Long = limit("MIN_FREE_MIB", 384, 8192) * MIB,
    val jobsPerSource: Int = minOf(jobs, limit("JOBS_PER_SOURCE", 2, 6)),
) {
    // A larger global budget should not launch more page workers for each individual chapter.
    val pageWorkers = minOf(pages, perHost * 2)
}

/** Acquire the source slot first. Waiting for a busy source must not occupy a global job. */
internal class SourceJobs(private val config: DownloadLimits) {
    private val global = Semaphore(config.jobs)
    private val bySource = ConcurrentHashMap<String, Semaphore>()
    val active get() = config.jobs - global.availablePermits

    suspend fun <T> withPermit(source: String, block: suspend () -> T): T {
        val local = bySource.computeIfAbsent(source) { Semaphore(config.jobsPerSource) }
        return local.withPermit { global.withPermit { block() } }
    }
}

internal fun retryMillis(header: String?, now: Long = System.currentTimeMillis()): Long {
    val seconds = header?.trim()?.toLongOrNull()
    if (seconds != null) return seconds.coerceIn(1, Long.MAX_VALUE / 2000) * 1000
    return runCatching {
        (ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - now)
            .coerceAtLeast(1000)
    }.getOrDefault(5000)
}

private class AdaptiveSemaphore(initial: Int, private val maximum: Int) {
    private val lock = Mutex()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    @Volatile private var ceiling = initial.coerceIn(1, maximum)
    @Volatile private var active = 0

    val currentLimit get() = ceiling
    val inUse get() = active

    suspend fun acquire() {
        var waiter: CompletableDeferred<Unit>? = null
        lock.withLock {
            if (active < ceiling) active++
            else CompletableDeferred<Unit>().also { waiters.addLast(it); waiter = it }
        }
        val queued = waiter ?: return
        try {
            queued.await()
        } catch (cancelled: CancellationException) {
            val ready = lock.withLock {
                if (!waiters.remove(queued)) active--
                grantLocked()
            }
            ready.forEach { it.complete(Unit) }
            throw cancelled
        }
    }

    suspend fun release() {
        val ready = lock.withLock {
            check(active > 0) { "Released adaptive permit that was not acquired" }
            active--
            grantLocked()
        }
        ready.forEach { it.complete(Unit) }
    }

    @Synchronized
    fun backOff(): Int {
        ceiling = maxOf(1, (ceiling + 1) / 2)
        return ceiling
    }

    private fun grantLocked(): List<CompletableDeferred<Unit>> {
        val ready = ArrayList<CompletableDeferred<Unit>>()
        while (active < ceiling && waiters.isNotEmpty()) {
            val next = waiters.removeFirst()
            if (!next.isCancelled) {
                active++
                ready += next
            }
        }
        return ready
    }
}

internal class WorkLimits(
    val config: DownloadLimits = DownloadLimits(),
    private val adaptiveFile: File? = null,
) {
    private val adaptiveLock = Any()
    private val adaptiveState = runCatching {
        adaptiveFile?.takeIf { it.isFile }?.let { JSONObject(it.readText(Charsets.UTF_8)) }
            ?.optJSONObject("limits") ?: JSONObject()
    }.getOrDefault(JSONObject())

    private fun learnedLimit(key: String) = synchronized(adaptiveLock) {
        adaptiveState.optInt(key, config.perHost).coerceIn(1, config.perHost)
    }

    private fun saveLimit(key: String, limit: Int) = synchronized(adaptiveLock) {
        adaptiveState.put(key, limit)
        adaptiveFile?.let { file -> runCatching {
            file.absoluteFile.parentFile?.mkdirs()
            file.writeUtf8Safely { writer ->
                JSONObject().put("version", 1).put("limits", adaptiveState).write(writer)
            }
        }.onFailure { AppLogger.warn("HTTP", "Não consegui salvar os limites aprendidos (${it.javaClass.simpleName})") } }
    }

    private class Host(val slots: AdaptiveSemaphore) {
        val until = AtomicLong()
        val single = Semaphore(1)
        val slowUntil = AtomicLong()
        val lastBackOff = AtomicLong()
    }
    private val hosts = ConcurrentHashMap<String, Host>()
    private fun host(name: String) = hosts.computeIfAbsent(name) {
        Host(AdaptiveSemaphore(learnedLimit("host:$name"), config.perHost))
    }
    private val network = Semaphore(config.pages)
    val jobs = SourceJobs(config)
    val conversion = Semaphore(config.conversions)
    val packing = Semaphore(minOf(config.jobs, Runtime.getRuntime().availableProcessors(), 2))
    val readyBytes = AtomicLong()
    val readyCount = AtomicInteger()
    val limited = AtomicInteger()

    fun throttle(name: String, header: String?, source: String? = null) {
        val now = System.currentTimeMillis()
        val until = now + retryMillis(header)
        for (key in setOfNotNull(name, source)) {
            val gate = host(key)
            gate.until.updateAndGet { maxOf(it, until) }
            gate.slowUntil.updateAndGet { maxOf(it, until + 60000) }
            var shouldBackOff = false
            while (true) {
                val last = gate.lastBackOff.get()
                if (now - last < 60000) break
                if (gate.lastBackOff.compareAndSet(last, now)) {
                    shouldBackOff = true
                    break
                }
            }
            if (shouldBackOff) {
                val previous = gate.slots.currentLimit
                val learned = gate.slots.backOff()
                saveLimit("host:$key", learned)
                if (learned < previous) AppLogger.warn("HTTP", "429 em $key; concorrência reduzida para $learned")
            }
        }
        limited.incrementAndGet()
    }

    // Never hold the shared connection budget during cooldown, image conversion or retry.
    private val freeWebNovelLock = Mutex()
    private var nextNovelRequest = System.nanoTime()

    suspend fun <T> fetch(name: String, source: String? = null, block: suspend () -> T): T {
        if (name != NovelSite.FREEWEBNOVEL.host) return fetchLimited(name, source, block)
        // Share pacing across jobs without occupying a global network slot during the pause.
        return freeWebNovelLock.withLock {
            val remaining = nextNovelRequest - System.nanoTime()
            if (remaining > 0) delay((remaining + 999_999) / 1_000_000)
            try {
                fetchLimited(name, source, block)
            } finally {
                nextNovelRequest = System.nanoTime() + 300_000_000L
            }
        }
    }

    private suspend fun <T> fetchLimited(name: String, source: String?, block: suspend () -> T): T {
        val gates = setOfNotNull(name, source).sorted().map(::host)
        while (true) {
            val now = System.currentTimeMillis()
            val wait = gates.maxOf { it.until.get() } - now
            if (wait > 0) { delay(wait); continue }
            // Deterministic order for the host and the source, even across different CDNs.
            val slow = gates.filter { it.slowUntil.get() > now }
            val heldSingle = ArrayList<Host>()
            val heldSlots = ArrayList<Host>()
            var heldNetwork = false
            try {
                for (gate in slow) {
                    gate.single.acquire()
                    heldSingle += gate
                }
                for (gate in gates) {
                    gate.slots.acquire()
                    heldSlots += gate
                }
                network.acquire()
                heldNetwork = true
                val time = System.currentTimeMillis()
                if (gates.all { it.until.get() <= time && (it in slow || it.slowUntil.get() <= time) }) return block()
            } finally {
                if (heldNetwork) network.release()
                heldSlots.asReversed().forEach { it.slots.release() }
                heldSingle.asReversed().forEach { it.single.release() }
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
        val learned = synchronized(adaptiveLock) {
            adaptiveState.keys().asSequence()
                .filter { adaptiveState.optInt(it, config.perHost) < config.perHost }
                .map { "$it=${adaptiveState.optInt(it)}" }.toList()
        }
        val learnedText = learned.takeIf { it.isNotEmpty() }?.joinToString(", ")
            ?.let { "\nLimites aprendidos: $it" }.orEmpty()
        return "Obras ${jobs.active}/${config.jobs} · até ${config.jobsPerSource} por fonte · capítulos/obra ${config.chapters}\n" +
            "Rede ${config.pages - network.availablePermits}/${config.pages} · até ${config.perHost} por fonte e servidor · conversões ${config.conversions}\n" +
            "Prontos ${readyCount.get()} · ${readyBytes.get() / MIB} MiB · 429 das fontes ${limited.get()} · pausa máxima ${(remaining + 999) / 1000}s" + learnedText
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
internal data class ReadyChapter(val item: IndexedChapter, val file: File)
/** Return the length of the confirmed prefix. An uncertain result throws and stops the topic. */
internal class DeliveryBatch(val width: Int, val send: suspend (List<ReadyChapter>) -> Int)
