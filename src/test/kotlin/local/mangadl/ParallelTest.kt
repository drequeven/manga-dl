package local.mangadl

import kotlinx.coroutines.*
import okio.Buffer
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koitharu.kotatsu.parsers.model.MangaChapter
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ParallelTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root
    private val time = AtomicLong(10000)
    private fun rate() = TelegramRate(File(dir, "rate.json"), time::get) { time.addAndGet(it) }
    private fun topic(id: Int = 1) = JSONObject().put("chat", -12L).put("thread", id)
    private fun response(id: Int) = JSONObject().put("ok", true).put("result", JSONObject().put("message_id", id))
    private fun rejected(code: Int) = JSONObject().put("ok", false).put("error_code", code)
    private fun flood() = rejected(429).put("parameters", JSONObject().put("retry_after", 47))
    private val shipment = Shipment("batch", "source:1", "Capítulo", 1.0)
    private fun sample() = folder.newFile("file.cbz").apply { writeText("0123456789") }

    @Test fun readyInReverseOrderAndSlowConsumer() = runBlocking {
        val items = (1..40).toList()
        val consumed = mutableListOf<Int>()
        var ahead = 0
        var peak = 0
        orderedWindow(items, 3, { true }, {
            peak = maxOf(peak, ++ahead)
            if (it % 3 == 1) delay(4)
            it
        }) { item, result ->
            delay(2)
            check(item == result)
            consumed += item
            ahead--
        }
        check(peak == 3 && consumed == items)
        orderedWindow(items, 3, { false }, { check(++ahead == 1); it }) { _, _ -> ahead-- }
        check(ahead == 0)
    }

    @Test fun boundedConnectionsAndDiskPressure() = runBlocking {
        val limits = WorkLimits(DownloadLimits(pages = 3, perHost = 2, reserve = MIB, aheadBytes = MIB))
        var active = 0
        var peak = 0
        val counts = IntArray(3)
        limitedEach((0..59).toList(), 12) { i ->
            val h = i % counts.size
            limits.fetch("h$h", "source$h") {
                peak = maxOf(peak, ++active)
                check(++counts[h] <= 2)
                delay(3)
                counts[h]--
                active--
            }
        }
        check(peak == 3)
        check(!limits.canPrefetch(0, 0, 0))
        check(!limits.canPrefetch(100 * MIB, MIB, 1))
        check(runCatching { limits.requireSpace(dir, Long.MAX_VALUE) }.isFailure)
        check(retryMillis("47") == 47000L)
        check(retryMillis("Thu, 1 Jan 1970 00:01:00 GMT", 30000) == 30000L)
        limits.throttle("hostA", "1", "sourceA")
        withTimeout(700) { limits.fetch("hostB", "sourceB") { check(true) } }
        check(withTimeoutOrNull(40) { limits.fetch("hostC", "sourceA") { true } } == null)
    }

    @Test fun rollingGroupBudgetCoversEditsPartsAndRestart() {
        val times = mutableListOf<Long>()
        var gate = rate()
        repeat(52) { i ->
            if (i == 11) gate = rate()
            gate.execute(-12L, document = i % 2 == 0) {
                times += time.get()
                response(i + 1)
            }
        }
        check(times.zipWithNext().all { (a, b) -> b - a >= 3400 })
        check(times.all { start -> times.count { it in start until start + 60000 } <= 18 })
        val before = time.get()
        gate.execute(null) { response(1) }
        check(time.get() == before)
    }

    @Test fun floodWaitLongerThanThirtyFiveSecondsAndRestart() {
        val starts = mutableListOf<Long>()
        val gate = rate()
        val result = gate.execute(-12, true) { starts += time.get(); flood() }
        check(starts.size == 4 && result.optInt("error_code") == 429)
        rate().execute(-13) { starts += time.get(); response(7) }
        check(starts.zipWithNext().all { (a, b) -> b - a > 47000 })
    }

    @Test fun interruptedMultipartStreamsOnlyMissingRanges() = runBlocking {
        val state = File(dir, "state.json")
        val file = sample()
        var top = topic()
        val received = Buffer()
        val attempts = mutableListOf<Int>()
        fun sender() = Delivery(top, { state.writeSafely(top.toString()) }, rate(), { _, part ->
            attempts += part.index
            when (attempts.size) {
                2 -> rejected(400)
                3 -> flood()
                else -> { part.body().writeTo(received); response(10 + part.index) }
            }
        }, maxFile = 4, partSize = 4)
        check(!sender().send(top, shipment, file))
        top = JSONObject(state.readText())
        check(top.getJSONObject("pending").getJSONObject(shipment.key).getJSONArray("ids").length() == 1)
        check(sender().send(top, shipment, file))
        check(sender().send(top, shipment, file))
        check(attempts == listOf(0, 1, 1, 1, 2))
        check(received.readByteArray().contentEquals(file.readBytes()))
        val row = top.getJSONArray("sent").getJSONObject(0)
        check(row.getJSONArray("messageIds").toString() == "[10,11,12]")
        check(dir.listFiles()!!.none { ".part" in it.name })
    }

    @Test fun uncertainDeliveryRequiresExplicitReplay() = runBlocking {
        val top = topic()
        val file = sample()
        var n = 0
        val sender = Delivery(top, {}, rate(), { _, _ -> if (++n == 1) JSONObject() else response(n) })
        repeat(2) { check(runCatching { sender.send(top, shipment, file) }.isFailure) }
        check(file.isFile && n == 1)
        check(sender.send(top, shipment.copy(job = "manual", replay = true), file))
        check(n == 2)
    }

    @Test fun failedConfirmationWriteLeavesPersistentUncertainty() = runBlocking {
        val file = sample()
        val top = topic()
        var snapshot = ""
        val sender = Delivery(top, {
            if (snapshot.isNotEmpty()) throw IOException("disk")
            snapshot = top.toString()
        }, rate(), { _, _ -> response(7) })
        check(runCatching { sender.send(top, shipment, file) }.exceptionOrNull() is IOException)
        check(file.exists() && JSONObject(snapshot).getJSONObject("pending").getJSONObject(shipment.key).getBoolean("sending"))
    }

    @Test fun twoConcurrentTopicsKeepOwnIdsAndOneSharedBudget() = runBlocking {
        val file = sample()
        val counter = AtomicInteger()
        val calls = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val gate = TelegramRate(File(dir, "shared.json"), time::get) {
            time.addAndGet(minOf(it, 100))
            Thread.yield()
        }
        val sender = Delivery(Any(), {}, gate, { target, part ->
            calls.add(time.get())
            counter.incrementAndGet()
            Thread.sleep(3)
            response(100 * target.thread + part.index)
        }, maxFile = 1, partSize = 1, parallel = 2)
        val topics = listOf(topic(1), topic(2))
        withTimeout(10000) {
            topics.map { top -> async(Dispatchers.IO) { sender.send(top, shipment, file) } }.awaitAll()
        }
        check(counter.get() == 20)
        topics.forEach { top ->
            val ids = top.getJSONArray("sent").getJSONObject(0).getJSONArray("messageIds")
            check((0..9).all { ids.getInt(it) == 100 * top.getInt("thread") + it })
        }
        check(calls.all { start -> calls.count { it in start until start + 60000 } <= 18 })
    }

    @Test fun persistedJobsOrderCleanupAndLocalLibrary() = runBlocking {
        val ctx = CliMangaLoaderContext()
        val manager = DownloadManager(ctx, dir)
        val book = manager.mangaFromJson(JSONObject().put("source", "ASURASCANS").put("id", "17")
            .put("title", "Teste").put("url", "/test"))
        val chapters = listOf(4, 1, 3).map { n ->
            IndexedChapter(n, MangaChapter(id = n.toLong(), title = "Cap $n", number = n.toFloat(),
                volume = 0, url = "/$n", scanlator = null, uploadDate = 0L, branch = null, source = book.source))
        }
        val job = manager.newDelivery(book, chapters, CompressionPreset.NONE, DeliveryTarget(-12, 1))
        val local = bookDirectory(dir, book.record()).apply { mkdirs() }
        check(local != job.outputDir)
        val original = File(local, manager.cbzNameFor(chapters.first())).apply { writeText("local") }
        for (item in chapters) {
            ZipOutputStream(File(job.outputDir, manager.cbzNameFor(item)).outputStream()).use {
                it.putNextEntry(ZipEntry("001.jpg"))
                it.write(item.orderIndex)
                it.closeEntry()
            }
        }
        val restored = DownloadManager(ctx, dir)
        val copy = restored.pendingDeliveries().single()
        val order = mutableListOf<Int>()
        restored.runDelivery(copy) { item, file ->
            check(file.exists())
            order += item.orderIndex
            true
        }
        check(order == listOf(1, 3, 4) && copy.status == "completed")
        check(original.readText() == "local" && copy.outputDir.listFiles()!!.none { it.extension == "cbz" })
        val done = DownloadManager(ctx, dir)
        check(done.pendingDeliveries().isEmpty())
        val row = done.listJobs().getJSONObject(0)
        check(row.getInt("completedChapters") == 3 && row.getInt("delivered") == 3)
        val retry = done.newDelivery(book, chapters.take(1), CompressionPreset.NONE, DeliveryTarget(-12, 1, true))
        val cbz = File(retry.outputDir, manager.cbzNameFor(chapters.first()))
        ZipOutputStream(cbz.outputStream()).use {
            it.putNextEntry(ZipEntry("001.jpg"))
            it.write(1)
            it.closeEntry()
        }
        var uploads = 0
        done.runDelivery(retry) { _, _ -> uploads++; false }
        check(uploads == 1 && cbz.isFile && retry.status == "error" && retry.delivered.isEmpty())
        val damaged = done.newDelivery(book, chapters.take(1), CompressionPreset.NONE, DeliveryTarget(-12, 1))
        cbz.writeText("interrompido")
        done.runDelivery(damaged) { _, _ -> uploads++; true }
        check(uploads == 1 && damaged.status == "error" && cbz.readText() == "interrompido")
    }
}
