package local.mangadl

import com.sun.net.httpserver.HttpExchange
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Semaphore

internal fun HttpExchange.localLibraryRequest(): Boolean {
    val host = requestHeaders.getFirst("Host") ?: return false
    if (host !in setOf("127.0.0.1:${localAddress.port}", "localhost:${localAddress.port}")) return false
    val origin = requestHeaders.getFirst("Origin")
    return (origin == null || origin == "http://$host") &&
        requestHeaders.getFirst("Sec-Fetch-Site") !in setOf("cross-site", "same-site")
}

internal fun davRange(header: String?, size: Long): LongRange? {
    if (header == null) return 0 until size
    val match = Regex("""bytes=(\d*)-(\d*)""").matchEntire(header) ?: return null
    val (first, last) = match.destructured
    if (first.isEmpty()) {
        val n = last.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return maxOf(0L, size - n) until size
    }
    val start = first.toLongOrNull() ?: return null
    val end = if (last.isEmpty()) size - 1 else minOf(size - 1, last.toLongOrNull() ?: return null)
    return (start..end).takeUnless { it.isEmpty() }
}

/** A flat, read-only view of original Telegram archives. Never resolve client paths on disk. */
internal class LibraryDav(
    password: String, private val library: () -> TelegramLibrary,
    private val visible: (LibraryChapter) -> Boolean,
) {
    private val auth = ("Basic " + Base64.getEncoder().encodeToString("manga:$password".toByteArray())).toByteArray()
    private val transfers = Semaphore(2, true)

    private fun path(c: LibraryChapter): String {
        val label = if (c.slot > 0) "pacote" else c.label
        val title = c.title.replace(Regex("""[^\p{L}\p{N} ._-]"""), "_").take(60)
        return "/dav/$title - $label [${c.id}].cbz"
    }

    fun handle(ex: HttpExchange) {
        fun end(status: Int) = ex.sendResponseHeaders(status, -1)
        try {
            if (!ex.localLibraryRequest()) return end(403)
            ex.responseHeaders.set("DAV", "1")
            ex.responseHeaders.set("Allow", "OPTIONS, PROPFIND, HEAD, GET")
            ex.responseHeaders.set("Cache-Control", "private, no-store")
            if (ex.requestMethod == "OPTIONS") return end(200)
            if (!MessageDigest.isEqual(auth, ex.requestHeaders.getFirst("Authorization").orEmpty().toByteArray())) {
                ex.responseHeaders.set("WWW-Authenticate", "Basic realm=\"manga-dl\", charset=\"UTF-8\"")
                return end(401)
            }
            if (ex.requestMethod !in setOf("GET", "HEAD", "PROPFIND")) return end(405)
            val lib = library()
            lib.index.refresh()
            val uri = ex.requestURI.path
            val root = uri == "/dav/" || uri == "/dav"
            val rows = lib.index.list().filter(visible).distinctBy { it.chat to it.messages }
            val file = if (root) null else rows.find { path(it) == uri } ?: return end(404)
            if (ex.requestMethod == "PROPFIND") {
                val xml = buildString {
                    append("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
                    fun entry(c: LibraryChapter?) {
                        val href = if (c == null) "/dav/" else "/dav/" +
                            URLEncoder.encode(path(c).removePrefix("/dav/"), Charsets.UTF_8).replace("+", "%20")
                        append("<D:response><D:href>$href</D:href><D:propstat><D:prop>")
                        if (c == null) append("<D:resourcetype><D:collection/></D:resourcetype>")
                        else append("<D:resourcetype/><D:getcontentlength>${c.bytes}</D:getcontentlength>" +
                            "<D:getcontenttype>application/vnd.comicbook+zip</D:getcontenttype><D:getetag>\"${c.id}\"</D:getetag>")
                        append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>")
                    }
                    entry(file)
                    if (root && ex.requestHeaders.getFirst("Depth") != "0") rows.forEach { entry(it) }
                    append("</D:multistatus>")
                }.toByteArray()
                ex.responseHeaders.set("Content-Type", "application/xml; charset=utf-8")
                ex.sendResponseHeaders(207, xml.size.toLong())
                return ex.responseBody.use { it.write(xml) }
            }
            if (file == null) return end(if (ex.requestMethod == "HEAD") 200 else 405)
            val header = ex.requestHeaders.getFirst("Range")
            val range = davRange(header, file.bytes) ?: run {
                ex.responseHeaders.set("Content-Range", "bytes */${file.bytes}")
                return end(416)
            }
            val length = range.last - range.first + 1
            val status = if (header == null) 200 else 206
            ex.responseHeaders.set("Content-Type", "application/vnd.comicbook+zip")
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("ETag", "\"${file.id}\"")
            if (header != null) ex.responseHeaders.set("Content-Range", "bytes ${range.first}-${range.last}/${file.bytes}")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.set("Content-Length", length.toString())
                return end(status)
            }
            transfers.acquire()
            try {
                val doc = lib.document(file)
                var pos = range.first
                while (pos <= range.last) {
                    val bytes = doc.read(pos, minOf(MIB, range.last - pos + 1).toInt())
                    if (pos == range.first) ex.sendResponseHeaders(status, length)
                    ex.responseBody.write(bytes)
                    pos += bytes.size
                }
            } finally { transfers.release() }
        } catch (_: Exception) {
            if (ex.responseCode == -1) end(502)
        } finally { ex.close() }
    }
}
