package local.mangadl

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.model.Manga
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaSource
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.IDN
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class JvmBitmap(val image: BufferedImage) : Bitmap {
    private val graphics: Graphics2D by lazy { image.createGraphics() }

    override val width: Int
        get() = image.width

    override val height: Int
        get() = image.height

    override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) {
        val srcImg = (sourceBitmap as JvmBitmap).image
        graphics.drawImage(
            srcImg,
            dst.left,
            dst.top,
            dst.right,
            dst.bottom,
            src.left,
            src.top,
            src.right,
            src.bottom,
            null,
        )
    }

    fun disposeGraphics() {
        try {
            graphics.dispose()
        } catch (_: Exception) {
        }
    }
}

class InMemoryCookieJar : CookieJar {
    private val store = mutableMapOf<String, MutableList<Cookie>>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val list = store.getOrPut(url.host) { mutableListOf() }
        cookies.forEach { cookie ->
            list.removeAll { it.name == cookie.name }
            list.add(cookie)
        }
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return store[url.host]?.filter { it.expiresAt >= now } ?: emptyList()
    }
}

class CliMangaLoaderContext : MangaLoaderContext() {
    override val cookieJar: CookieJar = InMemoryCookieJar()
    private val parserCache = ConcurrentHashMap<String, MangaParser>()
    internal val downloadLimits = WorkLimits(adaptiveFile = File("telegram-data/parallel.json"))

    private val sourceInterceptor = Interceptor { chain ->
        val request = chain.request()
        val source = request.tag(MangaSource::class.java)
        val parser = source?.let {
            runCatching { parserFor(it) }.getOrNull()
        }

        val headersBuilder = request.headers.newBuilder()
        parser?.getRequestHeaders()?.let { parserHeaders ->
            for (i in 0 until parserHeaders.size) {
                val name = parserHeaders.name(i)
                val value = parserHeaders.value(i)
                if (headersBuilder[name] == null) {
                    headersBuilder.add(name, value)
                }
            }
        }
        if (headersBuilder["User-Agent"] == null) {
            headersBuilder["User-Agent"] = getDefaultUserAgent()
        }
        if (headersBuilder["Referer"] == null && parser != null) {
            runCatching {
                val idn = IDN.toASCII(parser.domain)
                headersBuilder["Referer"] = "https://$idn/"
            }
        }

        val newRequest = request.newBuilder().headers(headersBuilder.build()).build()
        val response = if (parser != null) {
            try {
                parser.intercept(ProxyChain(chain, newRequest))
            } catch (e: IOException) {
                AppLogger.error("HTTP", "Erro IO em ${source?.name ?: "unknown"} (${newRequest.url}): ${e.message}", e)
                throw e
            } catch (e: Throwable) {
                AppLogger.error("HTTP", "Erro interceptor em ${source?.name ?: "unknown"} (${newRequest.url}): ${e.message}", e)
                throw IOException("Erro no interceptor da fonte: ${e.message}", e)
            }
        } else {
            chain.proceed(newRequest)
        }

        if (response.code == 429) {
            downloadLimits.throttle(newRequest.url.host, response.header("Retry-After"), source?.name)
        }
        if (!response.isSuccessful) {
            AppLogger.warn("HTTP", "Status ${response.code} em [${source?.name ?: "-"}] ${newRequest.url}")
        }
        response
    }

    override val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .addInterceptor(sourceInterceptor)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override val parsers: ParsersBundle by lazy {
        Class.forName("org.koitharu.kotatsu.parsers.core.ParsersBundleImpl")
            .getField("INSTANCE")
            .get(null) as ParsersBundle
    }

    override fun getConfig(source: MangaSource): MangaSourceConfig = object : MangaSourceConfig {
        override fun <T> get(key: ConfigKey<T>): T = key.defaultValue
    }

    override fun getDefaultUserAgent(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"

    @Suppress("OVERRIDE_DEPRECATION")
    override suspend fun evaluateJs(script: String): String? {
        AppLogger.warn("JS", "Parser solicitou evaluateJs(script) sem WebView disponível")
        return null
    }

    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): String? {
        AppLogger.warn("JS", "Parser solicitou evaluateJs em $baseUrl sem WebView disponível")
        return null
    }

    override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response {
        val rawBytes = response.body.bytes()
        val decoded = ImageIO.read(ByteArrayInputStream(rawBytes))
        if (decoded == null) {
            val ct = response.header("Content-Type") ?: "application/octet-stream"
            AppLogger.warn("BITMAP", "ImageIO não conseguiu decodificar resposta ($ct, ${rawBytes.size} bytes) para redrawImageResponse")
            return response.newBuilder()
                .body(rawBytes.toResponseBody(ct.toMediaType()))
                .build()
        }
        val inputBitmap = JvmBitmap(decoded)
        val outputBitmap = redraw(inputBitmap) as JvmBitmap
        outputBitmap.disposeGraphics()
        val baos = ByteArrayOutputStream()
        ImageIO.write(outputBitmap.image, "png", baos)
        return response.newBuilder()
            .body(baos.toByteArray().toResponseBody("image/png".toMediaType()))
            .build()
    }

    override fun createBitmap(width: Int, height: Int): Bitmap =
        JvmBitmap(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))

    override fun encodeBase64(data: ByteArray): String =
        Base64.getEncoder().encodeToString(data)

    override fun decodeBase64(data: String): ByteArray =
        Base64.getDecoder().decode(data)

    @Deprecated("Deprecated in MangaLoaderContext")
    override fun getPreferredLocales(): List<Locale> = listOf(
        Locale.forLanguageTag("pt-BR"),
        Locale.forLanguageTag("pt"),
        Locale.ENGLISH,
    )

    override fun requestBrowserAction(parser: MangaParser, url: String): Nothing {
        AppLogger.error("BROWSER_ACTION", "Fonte [${parser.source.name}] exigiu verificação no navegador (Cloudflare/Captcha) em: $url")
        error("Fonte exigiu ação de navegador (Cloudflare/Captcha) para: $url")
    }

    fun parserFor(source: MangaSource): MangaParser {
        val resolved = (source as? ParserMangaSource)
            ?: parsers.findSource(source.name)
            ?: error("Fonte '${source.name}' não encontrada")
        return parserCache.getOrPut(resolved.name) {
            newParserInstance(resolved)
        }
    }

    suspend fun fetchDetailsWithFallback(manga: Manga): Manga {
        val parser = parserFor(manga.source)
        val source = manga.source.name
        return try {
            downloadLimits.fetch(source) { parser.getDetails(manga) }
        } catch (primaryErr: Exception) {
            if (primaryErr is kotlinx.coroutines.CancellationException) throw primaryErr
            AppLogger.warn("DETAILS", "getDetails falhou para '${manga.title}' [${manga.source.name}] (${manga.url}): ${primaryErr.message}. Tentando buscar URL atualizada pelo título...")
            val candidates = try {
                val order = parser.availableSortOrders.firstOrNull() ?: SortOrder.POPULARITY
                downloadLimits.fetch(source) { parser.getList(0, order, MangaListFilter(query = manga.title)) }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                emptyList()
            }
            val normTarget = manga.title.lowercase().replace(Regex("[^a-z0-9]"), "")
            val match = candidates.find { it.title.equals(manga.title, ignoreCase = true) }
                ?: candidates.find { it.title.lowercase().replace(Regex("[^a-z0-9]"), "") == normTarget }
                ?: candidates.firstOrNull()

            if (match != null && match.url != manga.url) {
                AppLogger.info("DETAILS", "URL atualizada encontrada para '${manga.title}': ${match.url}")
                downloadLimits.fetch(source) { parser.getDetails(match) }
            } else {
                throw primaryErr
            }
        }
    }

    private class ProxyChain(
        private val delegate: Interceptor.Chain,
        private val req: Request,
    ) : Interceptor.Chain by delegate {
        override fun request(): Request = req
    }
}
