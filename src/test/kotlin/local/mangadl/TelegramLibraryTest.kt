package local.mangadl

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TelegramLibraryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun splitAcrossDocuments() {
        val c = LibraryChapter("x", "book", "1", -1, listOf(1,2,3), emptyList(), 8, 0, 0)
        val parts = listOf("abc", "def", "gh")
        for (chunk in listOf(0L, 3L)) {
            val d = DocumentRanges(c.copy(chunk = chunk), { check(chunk == 0L); 3L }) { i, start, n ->
                parts[i].substring(start.toInt(), start.toInt() + n).toByteArray()
            }
            for (i in 0..8) for (j in i..8)
                check(d.read(i.toLong(), j-i).decodeToString() == "abcdefgh".substring(i,j))
            check(runCatching { d.read(7,2) }.isFailure)
        }
        check(davRange("bytes=-5",8) == 3L..7L)
        check(davRange("bytes=7-",8) == 7L..7L)
        check(davRange("bytes=3-1",8) == null)
        check(davRange("bytes=0-2,5-6",8) == null)
    }

    @Test fun indexedBotReaderAndLocalDav() {
        val cbz = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("001.jpg"))
                zip.write("page one".toByteArray())
            }
        }.toByteArray()
        val dir = temp.root
        dir.resolve("state.json").writeText("""{"uid":123,"chat":-1001,"topics":{"t:-1001:source:1":{
            "chat":-1001,"thread":10,"title":"Demo","sent":[{"messageId":77,"number":1,
            "bytes":${cbz.size},"fileIds":["abc"]}]}}}""")
        var requests = 0
        val mock = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val body = when (chain.request().url.encodedPath) {
                "/botfake/getFile" -> """{"ok":true,"result":{"file_path":"docs/c.zip","file_size":${cbz.size}}}""".toByteArray()
                "/file/botfake/docs/c.zip" -> cbz
                else -> error("unexpected request")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(body.toResponseBody()).build()
        }.build()
        TelegramLibrary(dir, mock, "fake", emptyMap()).use { library ->
            library.index.refresh()
            val c = library.index.list().single()
            check(library.archive(c).page(0).decodeToString() == "page one")
            val dav = LibraryDav("pass", { library }) { true }
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/dav", dav::handle)
            server.start()
            try {
                val http = HttpClient.newHttpClient()
                fun request(method: String, path: String, auth: Boolean = true, range: String? = null): HttpResponse<ByteArray> {
                    val req = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}$path"))
                        .method(method, HttpRequest.BodyPublishers.noBody())
                    if (auth) req.header("Authorization", "Basic " + Base64.getEncoder().encodeToString("manga:pass".toByteArray()))
                    if (range != null) req.header("Range", range)
                    return http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray())
                }
                check(request("PROPFIND", "/dav/", false).statusCode() == 401)
                check(request("DELETE", "/dav/").statusCode() == 405)
                val index = request("PROPFIND", "/dav/")
                check(index.statusCode() == 207)
                val path = index.body().decodeToString().substringAfterLast("<D:href>").substringBefore("</D:href>")
                check(request("HEAD", path).headers().firstValue("Content-Length").get() == cbz.size.toString())
                val partial = request("GET", path, range = "bytes=1-8")
                check(partial.statusCode() == 206 && partial.body().contentEquals(cbz.copyOfRange(1,9)))
                check(request("GET", path, range = "bytes=99999-").statusCode() == 416)
                check(request("GET", path).body().contentEquals(cbz))
                check(requests == 2)
            } finally { server.stop(0) }
        }
        check(dir.resolve("reader-cache").listFiles().orEmpty().isEmpty())
    }
}
