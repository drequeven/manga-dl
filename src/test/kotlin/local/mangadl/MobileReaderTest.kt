package local.mangadl

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Base64

class MobileReaderTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun scopeAndAuthentication() {
        val password = mobilePassword(tmp.root)
        check(password.length >= 16 && mobilePassword(tmp.root) == password)
        val server = MobileReader(password) { it.sendResponseHeaders(204, -1) }.start(0)
        try {
            check(server.address.address.isLoopbackAddress)
            val http = HttpClient.newHttpClient()
            fun request(path: String, pass: String? = password, method: String = "GET"): HttpResponse<String> {
                val req = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}$path"))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                if (pass != null) req.header("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString("leitor:$pass".toByteArray()))
                return http.send(req.build(), HttpResponse.BodyHandlers.ofString())
            }
            for (path in listOf("/", "/mobile.js", "/preload.js", "/api/telegram/library", "/api/telegram/pages", "/api/telegram/image")) {
                check(request(path, null).statusCode() == 401)
                check(request(path, "wrong").statusCode() == 401)
                check(request(path, method = "POST").statusCode() == 405)
                val res = request(path)
                check(res.statusCode() == if (path.startsWith("/api")) 204 else 200)
                check(!res.body().contains(password))
                check(res.headers().firstValue("Cache-Control").get().contains("no-store"))
            }
            for (path in listOf("/index.html", "/api/telegram/sync", "/api/backup", "/api/download",
                "/api/logs", "/dav/", "/api/open-folder", "/api/telegram/image/../sync", "/.env")) {
                check(request(path).statusCode() == 404)
            }
        } finally { server.stop(0) }
    }
}
