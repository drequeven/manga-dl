package local.mangadl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors

/** Independent read-only listener for an HTTPS reverse proxy on the same machine. */
internal class MobileReader(password: String, private val read: (HttpExchange) -> Unit) {
    private val expected = ("Basic " + Base64.getEncoder().encodeToString("leitor:$password".toByteArray())).toByteArray()
    private val routes = setOf("/api/telegram/library", "/api/telegram/pages", "/api/telegram/image")
    private val assets = mapOf("/" to "mobile.html", "/mobile.js" to "mobile.js", "/preload.js" to "preload.js")

    init { require(password.length >= 16) { "A senha móvel precisa ter pelo menos 16 caracteres." } }

    fun start(port: Int): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/", ::handle)
        server.start()
        return server
    }

    private fun handle(ex: HttpExchange) {
        try {
            val headers = ex.responseHeaders
            headers.set("Cache-Control", "private, no-store")
            headers.set("Referrer-Policy", "no-referrer")
            headers.set("X-Content-Type-Options", "nosniff")
            headers.set("Content-Security-Policy", "default-src 'self'; img-src 'self' blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
            if (ex.requestMethod != "GET") return ex.sendResponseHeaders(405, -1)
            val path = ex.requestURI.rawPath
            if (path !in routes && path !in assets) return ex.sendResponseHeaders(404, -1)
            if (ex.requestHeaders.getFirst("Sec-Fetch-Site") in setOf("cross-site", "same-site") && path != "/")
                return ex.sendResponseHeaders(403, -1)
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty().toByteArray()
            if (!MessageDigest.isEqual(expected, auth)) {
                headers.set("WWW-Authenticate", "Basic realm=\"Manga DL\", charset=\"UTF-8\"")
                return ex.sendResponseHeaders(401, -1)
            }
            val asset = assets[path] ?: return read(ex)
            val bytes = checkNotNull(javaClass.classLoader.getResourceAsStream("web/$asset")).use { it.readBytes() }
            headers.set("Content-Type", if (asset.endsWith(".js")) "text/javascript; charset=utf-8" else "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        } finally { ex.close() }
    }
}

internal fun mobilePassword(dir: File): String {
    dir.mkdirs()
    val file = dir.resolve("mobile-password.txt")
    if (!file.exists()) {
        val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
        val path = file.toPath()
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else Files.createFile(path)
        Files.writeString(path, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
    }
    return file.readText().trim()
}
