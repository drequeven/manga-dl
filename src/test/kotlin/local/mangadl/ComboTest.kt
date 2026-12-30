package local.mangadl

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class ComboTest {
    @get:Rule val tmp = TemporaryFolder()
    private val root get() = tmp.root
    private val out get() = File(root, "downloads")
    private val storage get() = File(root, "state.json")
    private val time = AtomicLong(100L)
    private val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val texts = mutableListOf<String>()
    private val blobs = mutableMapOf<String, ByteArray>()
    private val topicKey = "t:-17:TEST:3"

    private fun rate() = TelegramRate(File(root, "pause.json"), time::get) { time.addAndGet(it) }

    private fun png(rgb: Int) = ByteArrayOutputStream().apply {
        val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, rgb)
        ImageIO.write(image, "png", this)
    }.toByteArray()

    private fun cbz(num: Int) = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { z ->
            for (i in listOf(10, 2)) {
                z.putNextEntry(ZipEntry("../../folder/$i.png"))
                z.write(png(num * 100 + i))
                z.closeEntry()
            }
            z.putNextEntry(ZipEntry("ComicInfo.xml"))
            z.write("<test/>".toByteArray())
            z.closeEntry()
        }
    }.toByteArray()

    private fun row(n: Int, legacy: Boolean = false, mid: Int = 100 + n): JSONObject {
        val source = cbz(n)
        blobs["f$mid"] = source
        return JSONObject().put("messageId", mid).put("number", n + 1)
            .put("chapter", "Chapter $n").put("file", "%04d_Chapter %d.cbz".format(n + 1, n))
            .put("bytes", source.size).apply {
                if (!legacy) put("key", "TEST:$n").put("fileIds", JSONArray().put("f$mid"))
            }
    }

    private fun topic(vararg rows: JSONObject) = JSONObject().put("title", "Obra")
        .put("manga", JSONObject().put("title", "Obra").put("source", "TEST"))
        .put("chat", -17).put("thread", 3).put("num", 1).put("sent", JSONArray(rows.toList()))

    private fun save(top: JSONObject) {
        storage.writeText(JSONObject().put("uid", 8).put("topics", JSONObject().put(topicKey, top))
            .put("contentMode", "all").toString())
    }

    private fun saved() = JSONObject(storage.readText()).getJSONObject("topics").getJSONObject(topicKey)

    private fun command(text: String, mid: Int, uid: Int = 8) = JSONObject().put("message", JSONObject()
        .put("chat", JSONObject().put("id", -17).put("type", "supergroup"))
        .put("from", JSONObject().put("id", uid)).put("text", text)
        .put("message_thread_id", 3).put("message_id", mid))

    private fun client(onRead: (String) -> Unit = {}) = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val method = req.url.pathSegments.last()
        calls += method
        val payload = req.body?.let { body -> JSONObject(Buffer().also { body.writeTo(it) }.readUtf8()) }
        val result = JSONObject()
        val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
        when (method) {
            "sendMessage", "editMessageText" -> {
                check(payload!!.getInt("chat_id") == -17)
                texts += payload.getString("text")
                result.put("message_id", 900 + calls.size)
            }
            "forwardMessage" -> {
                check(payload!!.getInt("chat_id") == 8 && payload.getInt("from_chat_id") == -17)
                check(payload.getBoolean("disable_notification") && payload.getBoolean("protect_content"))
                result.put("chat", JSONObject().put("id", 8)).put("message_id", 707)
                    .put("document", JSONObject().put("file_id", "f" + payload.getInt("message_id")))
            }
            "deleteMessage" -> {
                check(payload!!.getInt("chat_id") == 8 && payload.getInt("message_id") == 707)
            }
            "getFile" -> {
                val id = payload!!.getString("file_id")
                result.put("file_path", "documents/$id.cbz").put("file_size", blobs.getValue(id).size)
            }
            else -> {
                check(req.method == "GET" && req.url.encodedPath.startsWith("/file/botfixture/documents/"))
                onRead(method)
                val bytes = blobs.getValue(method.substringBefore(".cbz"))
                return@addInterceptor response.body(bytes.toResponseBody()).build()
            }
        }
        response.body(JSONObject().put("ok", true).put("result", result).toString().toResponseBody()).build()
    }.build()

    private fun dispatch(vararg updates: JSONObject) = runBlocking {
        val ctx = CliMangaLoaderContext()
        val bot = TelegramBot(ctx, DownloadManager(ctx, out), "fixture", root, client(), rate(), this)
        bot.loadState()
        updates.forEach { bot.handleUpdate(it) }
    }

    private fun archive() = ComboArchive(out, TelegramFiles("fixture", client(), rate()))
    private fun files() = out.listFiles().orEmpty().filterNot { it.name.startsWith(".") }
        .flatMap { it.listFiles().orEmpty().asList() }.filter { it.extension == "cbz" }

    @Test fun legacyZeroBasedLabelsWinAndReplaysDoNotDuplicate() {
        val top = topic(row(4), row(1, true), row(3), row(0, true), row(2), row(1, mid = 550),
            row(5).put("removed", true), row(6).put("chapter", "Capítulo 2,5"))
        fun selected(arg: String) = ComboSelection.select(top, arg).map { it.label }
        check(selected("") == listOf("0", "1", "2", "2.5", "3", "4"))
        check(ComboSelection.select(top, "1-1").single().firstId == 550)
        check(selected("2 - 3") == listOf("2", "2.5", "3"))
        check(selected("últimos 2") == listOf("3", "4"))
        check(selected("ultimos 10") == selected(""))
        top.put("pcDone", JSONObject().put("0:0", true).put("0:2", true))
        check(selected("2") == listOf("1", "2.5"))
        for (arg in listOf("0", "2 9", "-1", "4-0", "5-9", "ultimos 0", "xxx", "999999999999")) {
            check(runCatching { selected(arg) }.exceptionOrNull() is ComboProblem)
        }
    }

    @Test fun topicCommandMigratesOnceAndConfirmsOnlyAfterPublishing() {
        save(topic(row(1), row(0, true), row(2)))
        dispatch(command("/baixar", 3, 9))
        check(calls.isEmpty())
        dispatch(command("/baixar@meubot 2", 4), command("/baixar 2", 5))
        check(calls.count { it == "forwardMessage" } == 1 && calls.count { it == "deleteMessage" } == 1)
        check(calls.count { it == "getFile" } == 2)
        check(saved().getJSONArray("sent").getJSONObject(1).getJSONArray("fileIds").getString(0) == "f100")
        check(saved().getJSONObject("pcDone").length() == 2 && !saved().has("pcRequest"))
        val combo = files().single()
        ZipFile(combo).use { zip ->
            val pages = zip.entries().asSequence().toList()
            check(pages.map { it.name } == pages.map { it.name }.sorted() && pages.size == 4)
            check(pages.none { it.name.contains('/') })
            check(pages.map { p -> zip.getInputStream(p).use { ImageIO.read(it).getRGB(0, 0) and 0xffffff } }
                == listOf(2, 10, 102, 110))
        }
        dispatch(command("/baixar 2", 4))
        check(files().size == 1)
        dispatch(command("/baixar 2", 6))
        check(files().size == 2 && saved().getJSONObject("pcDone").length() == 3)
        dispatch(command("/baixar", 7))
        dispatch(command("/baixar 0-2", 8))
        check(files().size == 3 && calls.count { it == "getFile" } == 3)
        check(calls.count { it == "forwardMessage" } == 1)
        check(out.walk().none { it.extension == "tmp" })
    }

    @Test fun truncatedAndCorruptDownloadsNeverCommitAndReuseGoodChapters() {
        save(topic(row(10), row(11)))
        val bytes = blobs.getValue("f111")
        blobs["f111"] = bytes.copyOf(10)
        dispatch(command("/baixar 2", 11))
        check(!saved().has("pcDone") && files().isEmpty() && !saved().has("pcRequest"))
        blobs["f111"] = ByteArray(bytes.size)
        dispatch(command("/baixar 2", 12))
        check(!saved().has("pcDone") && files().isEmpty() && out.walk().none { it.extension == "tmp" })
        blobs["f111"] = bytes
        dispatch(command("/baixar 2", 13))
        check(saved().getJSONObject("pcDone").length() == 2 && files().size == 1)
        check(calls.count { it == "f110.cbz" } == 1 && calls.count { it == "f111.cbz" } == 3)
    }

    @Test fun splitUploadsRecordAllFileIdsAndReassembleWithoutForwarding() = runBlocking {
        val top = topic()
        val file = File(root, "part-test.cbz").apply { writeBytes(cbz(5)) }
        val delivery = Delivery(top, {}, rate(), { _, part ->
            val id = "part" + part.index
            blobs[id] = Buffer().also { part.body().writeTo(it) }.readByteArray()
            JSONObject().put("ok", true).put("result", JSONObject().put("message_id", part.index + 10)
                .put("document", JSONObject().put("file_id", id)))
        }, maxFile = 100, partSize = 100)
        check(delivery.send(top, Shipment("job", "TEST:5", "Capítulo 5", 5.0), file))
        val row = top.getJSONArray("sent").getJSONObject(0)
        check(row.getJSONArray("fileIds").length() == blobs.size && blobs.size > 1)
        save(top)
        dispatch(command("/baixar", 123))
        check(PageEngine.validArchive(files().single()))
        check(calls.count { it == "getFile" } == blobs.size && "forwardMessage" !in calls)
    }

    @Test fun missingAndOversizedOldFilesDoNotCauseSiteLookups() {
        save(topic(row(5, true).put("bytes", 23 * MIB), row(1).put("removed", true)))
        dispatch(command("/baixar 1", 1))
        check(texts.last().contains("20 MB") && !saved().has("pcDone"))
        check("forwardMessage" !in calls && "getFile" !in calls)
        dispatch(command("/baixar 1-1", 2))
        check(texts.last().contains("Nenhum capítulo"))
    }

    @Test fun repliesToSearchKeepOriginalResultAndNonTopicsKeepSearch() {
        save(topic(row(1)))
        val state = JSONObject(storage.readText()).put("msgs", JSONObject().put("70",
            JSONObject().put("kind", "search").put("thread", 3).put("chat", -17)))
        state.put("res:70", JSONArray()).put("lastRes:-17", JSONArray().put(JSONArray().put(JSONObject().put("source", "X"))))
        storage.writeText(state.toString())
        val reply = command("/baixar 1", 23)
        reply.getJSONObject("message").put("reply_to_message", JSONObject().put("message_id", 70))
        val general = command("/baixar 20", 24)
        general.getJSONObject("message").remove("message_thread_id")
        dispatch(reply, general)
        check(texts.size == 2 && texts.all { "Índice" in it })
        check(calls.none { it == "getFile" })
    }

    @Test fun privateQueueWaitsForPcAndResumesAcrossVmRestart() = runBlocking {
        val folder = tmp.newFolder("bridge")
        val vm = ComboQueue(folder, "fixture")
        val top = topic(row(3))
        val state = JSONObject().put("uid", 8).put("top", top)
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        fun service(snapshot: JSONObject, worker: CoroutineScope) =
            TopicCombos(snapshot, worker, null, vm, { storage.writeSafely(snapshot.toString()) },
                { _, _ -> error("unexpected Telegram write") }, { _, _, _ -> 7 }, { _, _, s -> texts.add(s) }, 10L)
        val controller = service(state, scope)
        controller.request(top, "1", 121)
        withTimeout(5000) {
            while (!synchronized(state) { top.getJSONObject("pcRequest").optBoolean("waiting") }) delay(10)
        }
        scope.coroutineContext.job.cancelAndJoin()
        val job = folder.listFiles()!!.single()
        check("f103" !in job.readText() && "Obra" !in job.readText() && "fixture" !in job.readText())
        check(ComboQueue(folder, "wrong").receive(archive()) == 0 && calls.isEmpty())
        val duplicate = File(folder, UUID.randomUUID().toString() + ".job")
        job.copyTo(duplicate)
        val pc = ComboQueue(folder, "fixture")
        check(pc.receive(archive()) == 1 && pc.receive(archive()) == 0)
        check(files().size == 1 && calls == listOf("getFile", "f103.cbz"))
        val restored = JSONObject(storage.readText())
        check(!restored.getJSONObject("top").has("pcDone"))
        withTimeout(5000) { service(restored, this).resume(restored.getJSONObject("top")) }
        check(!job.exists() && duplicate.exists())
        check(restored.getJSONObject("top").getJSONObject("pcDone").getBoolean("0:3"))
        check(texts.last().contains("pronto no PC"))
    }

    @Test fun cancellationAndNegativeReceiptDoNotAdvanceTheCursor() = runBlocking {
        val folder = tmp.newFolder("queue")
        val vm = ComboQueue(folder, "fixture")
        val top = topic(row(9))
        val state = JSONObject().put("uid", 8)
        val controller = TopicCombos(state, this, null, vm, {}, { _, _ -> error("unexpected") },
            { _, _, _ -> 2 }, { _, _, s -> texts += s }, 10L)
        controller.request(top, "1", 1)
        yield()
        controller.request(top, "cancelar", 2)
        check(!top.has("pcDone") && !top.has("pcRequest") && folder.listFiles()!!.isEmpty())
        controller.request(top, "1", 3)
        yield()
        blobs["f109"] = ByteArray(1)
        check(vm.receive(archive()) == 1)
        withTimeout(5000) { while (top.has("pcRequest")) delay(10) }
        check(!top.has("pcDone") && texts.last().contains("Progresso mantido"))
        check(folder.listFiles()!!.isEmpty() && files().isEmpty())
    }

    private fun batch(n: Int = 3) = (1..n).map {
        OutgoingChapter(Shipment("one", "TEST:$it", "Chapter $it", it.toDouble()),
            File(root, "%04d_Chapter %d.cbz".format(it, it)).apply { writeBytes(cbz(it)) })
    }

    private fun colors(file: File) = ZipFile(file).use { zip ->
        zip.entries().asSequence().map { page ->
            zip.getInputStream(page).use { ImageIO.read(it).getRGB(0, 0) and 0xffffff }
        }.toList()
    }

    private suspend fun bundled(): JSONObject {
        val top = topic()
        val sender = Delivery(top, {}, rate(), { _, part ->
            check(part.name.startsWith("0001-0003_") && part.length <= 19 * MIB)
            check("pack" !in blobs)
            blobs["pack"] = Buffer().also { part.body().writeTo(it) }.readByteArray()
            JSONObject().put("ok", true).put("result", JSONObject().put("message_id", 700)
                .put("document", JSONObject().put("file_id", "pack")))
        })
        val input = batch()
        check(sender.sendBatch(top, input, 0) == 3)
        // Crash after Telegram confirmation but before local queue confirmation.
        check(sender.sendBatch(top, input, 0) == 1)
        check(top.getJSONArray("sent").length() == 3)
        check(top.getJSONObject("pending").isEmpty && root.walk().none { it.extension == "tmp" })
        return top
    }

    @Test fun singleSelectionFromBundleThenWholeUsesOneTransfer() = runBlocking {
        save(bundled())
        dispatch(command("/baixar 2-2", 81))
        check(colors(files().single()) == listOf(202, 210))
        check(saved().getJSONObject("pcDone").keySet() == setOf("0:2"))
        dispatch(command("/baixar 2", 82))
        check(colors(files().single { it.name.contains("1-3") }) == listOf(102, 110, 302, 310))
        dispatch(command("/baixar", 83))
        check(files().map(::colors).contains(listOf(102, 110, 202, 210, 302, 310)))
        check(calls.count { it == "getFile" } == 1 && calls.count { it == "pack.cbz" } == 1)
        check("forwardMessage" !in calls)
    }

    @Test fun sharedQueuePinsSlotAndProtectsOldReceivers() = runBlocking {
        val top = bundled()
        val folder = tmp.newFolder("packed")
        val queue = ComboQueue(folder, "fixture")
        val controller = TopicCombos(JSONObject().put("uid", 8), this, null, queue, {},
            { _, _ -> error("no forwarding") }, { _, _, _ -> 7 }, { _, _, _ -> }, 5)
        controller.request(top, "1-2", 1)
        yield()
        check(folder.listFiles()!!.single().extension == "pack")
        check(queue.receive(archive()) == 1)
        withTimeout(3000) { while (top.has("pcRequest")) delay(10) }
        check(colors(files().single()) == listOf(102, 110, 202, 210))
        check(folder.listFiles()!!.isEmpty())
    }

    @Test fun preindexIsIdempotentAndTheVmReusesItWithoutForwarding() = runBlocking {
        val data = topic(row(1, true), row(2, true), row(3, true).put("removed", true), row(4))
        save(data)
        storage.writeText(JSONObject(storage.readText()).put("chat", -17).toString())
        val ctx = CliMangaLoaderContext()
        fun bot() = TelegramBot(ctx, DownloadManager(ctx, out), "fixture", root, client(), rate(), this)
        check(bot().indexSaved(false) == 2 && calls.isEmpty())
        check(bot().indexSaved(true) == 2 && bot().indexSaved(true) == 0)
        check(calls == listOf("forwardMessage", "deleteMessage", "forwardMessage", "deleteMessage"))
        check(!saved().has("pcDone"))
        val folder = tmp.newFolder("index")
        val queue = ComboQueue(folder, "fixture")
        queue.publishIndex(JSONObject(storage.readText()))
        check(folder.listFiles()!!.single().readText().let { "f101" !in it && "Obra" !in it })
        check(queue.readIndex(99).isEmpty)
        check(runCatching { ComboQueue(folder, "wrong").readIndex(8) }.isFailure)
        val controller = TopicCombos(JSONObject().put("uid", 8), this, null, queue, {},
            { _, _ -> error("no forwarding") }, { _, _, _ -> 7 }, { _, _, _ -> }, 5)
        controller.request(data, "1-2", 10)
        yield()
        check(queue.receive(archive()) == 1)
        withTimeout(3000) { while (data.has("pcRequest")) delay(5) }
        check(data.getJSONObject("pcDone").length() == 2)
        check(data.getJSONArray("sent").getJSONObject(0).getJSONArray("fileIds").getString(0) == "f101")
    }

    @Test fun vmBulkIndexReusesTheSyncedPcIndexWithoutNewCopies() = runBlocking {
        val folder = tmp.newFolder("synced")
        val queue = ComboQueue(folder, "fixture")
        val pc = topic(row(1).put("indexed", true), row(2).put("indexed", true))
        queue.publishIndex(JSONObject().put("uid", 8).put("topics", JSONObject().put(topicKey, pc)))
        val vm = JSONObject(pc.toString())
        for (row in vm.getJSONArray("sent").objects()) {
            row.remove("fileIds")
            row.remove("indexed")
        }
        var saves = 0
        val indexer = TopicCombos(JSONObject().put("uid", 8), this, null, queue, { saves++ },
            { _, _ -> error("unexpected Telegram call") }, { _, _, _ -> error("no status") }, { _, _, _ -> })
        check(indexer.index(listOf(vm), false) == 2 && saves == 0)
        check(indexer.index(listOf(vm), true) == 2 && saves == 2)
        check(indexer.index(listOf(vm), true) == 0 && saves == 2)
        check(vm.similar(pc))
    }

    @Test fun indexStopsAfterCleanupErrorAndDoesNotForwardTheSameDocumentTwice() = runBlocking {
        val top = topic(row(1, true), row(2, true))
        var copies = 0
        var deletes = 0
        val indexer = TopicCombos(JSONObject().put("uid", 8), this, null, null, {}, { method, payload ->
            check(payload.getInt("chat_id") == 8)
            if (method == "forwardMessage") {
                copies++
                JSONObject().put("ok", true).put("result", JSONObject().put("message_id", 700)
                    .put("chat", JSONObject().put("id", 8)).put("document", JSONObject().put("file_id", "f101")))
            } else {
                check(method == "deleteMessage" && payload.getInt("message_id") == 700)
                JSONObject().put("ok", ++deletes > 1)
            }
        }, { _, _, _ -> error("no status") }, { _, _, _ -> })
        check(runCatching { indexer.index(listOf(top), true) }.exceptionOrNull() is ComboProblem)
        check(copies == 1 && deletes == 1)
        check(indexer.index(listOf(top), false) == 1 && copies == 1)
    }

    @Test fun boundedParallelDownloadsPreserveOrderEvenWhenFirstIsLast() {
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val both = java.util.concurrent.CountDownLatch(2)
        val http = client { name ->
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            both.countDown()
            check(both.await(3, java.util.concurrent.TimeUnit.SECONDS))
            if (name == "f1.cbz") Thread.sleep(100)
            active.decrementAndGet()
        }
        val entries = (1..6).map {
            val bytes = cbz(it)
            blobs["f$it"] = bytes
            JSONObject().put("label", it.toString()).put("id", shortId("id$it"))
                .put("bytes", bytes.size).put("files", JSONArray().put("f$it"))
        }
        ComboArchive(out, TelegramFiles("fixture", http, rate()), parallel = 2)
            .build(JSONObject().put("title", "Teste").put("topic", shortId("one")).put("chapters", JSONArray(entries)))
        check(peak.get() == 2 && calls.count { it == "getFile" } == 6)
        check(colors(files().single()) == (1..6).flatMap { listOf(100 * it + 2, 100 * it + 10) })
    }

    @Test fun bundleRespectsSizeAndAmbiguousDeliveryRetriesAutomatically() = runBlocking {
        val input = batch()
        val one = ZipFile(input[0].file).use { z -> comicPages(z, input[0].file.length()).sumOf { it.size + 128 } }
        check(ChapterBundle.count(input, 2 * one + 40) == 2)
        check(ChapterBundle.count(input, 1) == 0)
        var attempts = 0
        val top = topic()
        val delivery = Delivery(top, {}, rate(), { _, _ ->
            attempts++
            if (attempts == 1) JSONObject() else JSONObject().put("ok", true).put("result",
                JSONObject().put("message_id", attempts).put("document", JSONObject().put("file_id", "f$attempts")))
        })
        check(runCatching { delivery.sendBatch(top, input, 0) }.isFailure)
        check(input.all { it.file.exists() })
        check(delivery.sendBatch(top, input, 0) == 3)
        check(attempts == 2 && top.getJSONObject("pending").isEmpty)
        check(top.getJSONArray("sent").length() == 3)
        check(root.walk().none { it.extension == "tmp" })
    }

    @Test fun fileEndpointWaitsOn429WithoutCopyingTheErrorIntoTheZip() {
        val gate = rate()
        val bytes = cbz(4)
        var attempts = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            if (request.method == "POST") {
                response.body("""{"ok":true,"result":{"file_path":"files/c.cbz"}}""".toResponseBody())
            } else if (++attempts == 1) {
                response.code(429).header("Retry-After", "37").body("busy".toResponseBody())
            } else response.body(bytes.toResponseBody())
            response.build()
        }.build()
        val file = File(root, "result.cbz")
        TelegramFiles("fixture", client, gate).download(
            JSONObject().put("files", JSONArray().put("x")).put("bytes", bytes.size), file)
        check(attempts == 2 && time.get() >= 37100 && gate.floods.get() == 1)
        check(file.readBytes().contentEquals(bytes))
    }

    @Test fun removingGroupedRowsTargetsTheSingleSharedMessageOnce() = runBlocking {
        save(bundled())
        var deletions = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.pathSegments.last() == "deleteMessage") {
                val body = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                check(body.getInt("chat_id") == -17 && body.getInt("message_id") == 700)
                deletions++
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"ok":true,"result":true}""".toResponseBody()).build()
        }.build()
        val ctx = CliMangaLoaderContext()
        val bot = TelegramBot(ctx, DownloadManager(ctx, out), "fixture", root, client, rate(), this)
        bot.loadState()
        bot.handleUpdate(command("/apagar 1 tudo", 80))
        check(deletions == 1 && saved().getJSONArray("sent").isEmpty)
    }

    @Test fun hundredAndFourSmallChaptersUseThirtyFiveMessages() = runBlocking {
        val entries = batch(104)
        val top = topic()
        var sent = 0
        val sender = Delivery(top, {}, rate(), { _, part ->
            check(part.length <= 19 * MIB)
            JSONObject().put("ok", true).put("result", JSONObject().put("message_id", ++sent)
                .put("document", JSONObject().put("file_id", "group$sent")))
        })
        for (chunk in entries.chunked(3)) check(sender.sendBatch(top, chunk, 0) == chunk.size)
        check(sent == 35)
        val saved = ComboSelection.select(top, "todos")
        check(saved.map { it.label } == (1..104).map(Int::toString))
        check(saved.map { it.firstId }.distinct().size == 35)
        check(ComboSelection.select(top, "30-50").size == 21)
    }
}
