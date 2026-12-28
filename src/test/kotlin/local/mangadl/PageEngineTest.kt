package local.mangadl

import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

class PageEngineTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root

    @Test fun missingWorkerDoesNotBlockProcessing() {
        val go = GoPages(File(root, "missing-worker"))
        go.use {
            check(it.request(JSONObject().put("Op", "hello")) == null)
            check(!it.active)
            check(it.request(JSONObject().put("Op", "hello")) == null)
        }
    }

    @Test fun inspectionPreservesCompactJpegButKeepsResizingAvailable() {
        val raw = File(root, "página com espaços.tmp")
        val preset = CompressionPreset.BALANCED
        check(ImageIO.write(BufferedImage(800, 32, BufferedImage.TYPE_INT_RGB), "jpg", raw))
        val enabled = System.getProperty("mangadl.worker") != null && System.getenv("MANGA_DL_GO") != "0"
        check(PageEngine.keepOriginal(raw, "jpg", preset) == enabled)
        check(!PageEngine.keepOriginal(raw, "jpg", CompressionPreset.NONE))
        check(ImageIO.write(BufferedImage(1700, 32, BufferedImage.TYPE_INT_RGB), "jpg", raw))
        check(!PageEngine.keepOriginal(raw, "jpg", preset))
    }

    @Test fun anExitedWorkerDisablesThePipe() {
        val binary = System.getProperty("mangadl.worker") ?: return
        GoPages(File(binary)).use { go ->
            val hello = JSONObject().put("Op", "hello")
            val original = ProcessHandle.current().children().map { it.pid() }.toList()
            check(go.request(hello) != null)
            val helper = ProcessHandle.current().children().filter { child ->
                child.pid() !in original && child.info().command().orElse("") == File(binary).absolutePath
            }.findFirst().orElseThrow()
            check(helper.destroyForcibly())
            helper.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS)
            check(go.request(hello) == null)
            check(!go.active)
        }
    }

    @Test fun comparesDecompressedBytesAndPageOrder() {
        val files = listOf("001.jpg", "002.webp").mapIndexed { index, name ->
            File(root, name).apply { writeBytes(ByteArray(150_000) { (index + it).toByte() }) }
        }
        val tmp = File(root, "título.cbz.tmp")
        PageEngine.pack(tmp, files)
        check(PageEngine.matches(tmp, files))
        check(!PageEngine.matches(tmp, files.reversed()))
        files.first().writeBytes(ByteArray(150_000))
        check(!PageEngine.matches(tmp, files))
        check(files.all { it.exists() })
    }

    @Test fun kotlinTakesOverIfGoDeclinesAnEntry() {
        val page = File(root, "001.gif").apply { writeText("original") }
        val tmp = File(root, "test.cbz.tmp")
        PageEngine.pack(tmp, listOf(page))
        ZipFile(tmp).use { zip ->
            check(zip.getInputStream(zip.getEntry(page.name)).bufferedReader().use { it.readText() } == "original")
        }
        check(page.exists())
    }
}
