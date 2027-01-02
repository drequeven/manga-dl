package local.mangadl

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

class BotPipelineTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun twoBackupRequestsCreateOneTopicAndDeliverInOrder() = runBlocking {
        val fixture = ByteArrayOutputStream().apply {
            ImageIO.write(BufferedImage(2000, 200, BufferedImage.TYPE_INT_RGB), "png", this)
        }.toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger()
        server.createContext("/") { exchange ->
            exchange.use {
                if (hits.incrementAndGet() == 1) {
                    it.responseHeaders.set("Retry-After", "1")
                    it.sendResponseHeaders(429, -1)
                } else {
                    it.responseHeaders.set("Content-Type", "image/png")
                    it.sendResponseHeaders(200, fixture.size.toLong())
                    it.responseBody.write(fixture)
                }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val ctx = CliMangaLoaderContext()
            val dm = DownloadManager(ctx, folder.newFolder("downloads"))
            val record = JSONObject().put("source", "ASURASCANS").put("id", "19").put("url", base)
                .put("title", "Fixture").put("publicUrl", base).put("coverUrl","https://example.org/art.jpg")
            val manga = dm.mangaFromJson(record)
            val chapters = (1..4).map { i ->
                MangaChapter(i.toLong(), "Fixture $i", i.toFloat(), 0, "/$i", null, 0L, null, manga.source)
            }
            val parser = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MangaParser::class.java)) { _, method, args ->
                when (method.name) {
                    "getDetails" -> manga.copy(chapters = chapters)
                    "getPages" -> listOf(MangaPage(1, "$base/page", null, manga.source))
                    "getPageUrl" -> (args[0] as MangaPage).url
                    "getDomain" -> "127.0.0.1"
                    "getRequestHeaders" -> Headers.Builder().build()
                    "intercept" -> (args[0] as Interceptor.Chain).let { it.proceed(it.request()) }
                    else -> error(method.name)
                }
            } as MangaParser
            @Suppress("UNCHECKED_CAST")
            val cache = CliMangaLoaderContext::class.java.getDeclaredField("parserCache")
                .apply { isAccessible = true }.get(ctx) as MutableMap<String, MangaParser>
            cache[manga.source.name] = parser
            val data = folder.newFolder("bot")
            File(data, "backup-futon.json").writeText(JSONObject().put("items", JSONArray().put(record)).toString())
            val state = File(data, "state.json").apply { writeText(JSONObject().put("uid", 8).toString()) }
            val time = AtomicLong(1000)
            val rate = TelegramRate(File(data, "rate.json"), time::get) { time.addAndGet(it) }
            val topics = AtomicInteger()
            val photos = AtomicInteger()
            val documents = CopyOnWriteArrayList<String>()
            val attempts = AtomicInteger()
            val ids = AtomicInteger()
            // Stop all bot requests at the interceptor. No DNS, credentials or Telegram connection.
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val result = JSONObject().put("message_id", ids.incrementAndGet())
                var code = 200
                when (req.url.pathSegments.last()) {
                    "createForumTopic" -> result.put("message_thread_id", 20 + topics.incrementAndGet())
                    "sendPhoto" -> {
                        val json = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
                        check(json.getInt("message_thread_id") == 21 && json.getLong("chat_id") == -13L)
                        check(json.getString("photo") == "https://example.org/art.jpg")
                        check(json.getString("caption").startsWith("#MangaDLCapa"))
                        photos.incrementAndGet()
                    }
                    "sendDocument" -> {
                        val parts = (req.body as MultipartBody).parts
                        fun value(i: Int) = Buffer().also { parts[i].body.writeTo(it) }
                        check(value(1).readUtf8() == "-13" && value(2).readUtf8() == "21")
                        check(value(0).readShort().toInt() == 0x504b)
                        if (attempts.incrementAndGet() == 2) code = 429
                        else {
                            result.put("document", JSONObject().put("file_id", "f${ids.get()}"))
                            documents += value(3).readUtf8().substringBefore('_')
                        }
                    }
                    "sendMessage", "editMessageText" -> Unit
                    else -> error("Unexpected bot call")
                }
                val json = if (code == 429) JSONObject().put("parameters", JSONObject().put("retry_after", 50))
                    else JSONObject().put("ok", true).put("result", result)
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code)
                    .message("Fixture").body(json.toString().toResponseBody()).build()
            }.build()
            fun command(user: Long) = JSONObject().put("message", JSONObject()
                .put("from", JSONObject().put("id", user))
                .put("chat", JSONObject().put("id", -13).put("type", "supergroup"))
                .put("text", "/backup 1 1 4"))
            withTimeout(20000) {
                withContext(Dispatchers.IO) {
                    val bot = TelegramBot(ctx, dm, "fixture", data, client, rate, this)
                    bot.loadState()
                    bot.handleUpdate(command(9))
                    check(ids.get() == 0)
                    repeat(2) { bot.handleUpdate(command(8)) }
                }
            }
            check(topics.get() == 1 && rate.floods.get() == 1)
            check(documents.toList() == listOf("0001-0003", "0004")) { documents.toString() }
            check(hits.get() == 5 && ctx.downloadLimits.limited.get() == 1)
            val saved = JSONObject(state.readText()).getJSONObject("topics")
            val top = saved.getJSONObject(saved.keys().next())
            check(top.getInt("coverMessageId") > 0 && photos.get()==1)
            check(top.getJSONArray("sent").length() == 4 && top.getJSONObject("pending").length() == 0)
            val rows = top.getJSONArray("sent").objects()
            check(rows.map { it.optInt("number") } == listOf(1, 2, 3, 4))
            check(rows.map { it.optInt("slot") } == listOf(1, 2, 3, 0))
            check(rows.map { it.getInt("messageId") }.distinct().size == 2)
            check(rows.take(3).map { it.getJSONArray("fileIds").getString(0) }.distinct().size == 1)
            check(dm.listJobs().length() == 1 && dm.listJobs().getJSONObject(0).getInt("delivered") == 4)
            check(dm.rootDownloadsDir.walk().none { it.extension == "cbz" || it.extension == "tmp" })
        } finally {
            server.stop(0)
        }
    }
}
