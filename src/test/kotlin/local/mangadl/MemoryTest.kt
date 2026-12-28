package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

class MemoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root

    private fun png(width: Int, height: Int, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        check(ImageIO.write(BufferedImage(width, height, type), "png", out))
        return out.toByteArray()
    }

    @Test fun convertsTransparentPngAndResizes() {
        val bytes = png(2400, 600, BufferedImage.TYPE_INT_ARGB)
        val page = ImageCompressor.cachePage(bytes.inputStream(), "png", CompressionPreset.HIGH, dir, 8)
        check(page.originalSize == bytes.size.toLong())
        check(dir.listFiles()!!.single().name == "008.jpg")
        val image = ImageIO.read(page.file)
        check(image.width == 1200 && image.height == 300)
        check(image.getRGB(10, 10) == java.awt.Color.WHITE.rgb)
    }

    @Test fun skipsVeryTallPageBeforeDecoding() {
        val bytes = png(1024, 21000, BufferedImage.TYPE_BYTE_BINARY)
        val page = ImageCompressor.cachePage(bytes.inputStream(), "png", CompressionPreset.BALANCED, dir, 1)
        check(page.file.name == "001.png" && bytes.contentEquals(page.file.readBytes()))
        check(dir.listFiles()!!.single() == page.file)
    }

    @Test fun originalModeKeepsExactBytes() {
        val bytes = png(1800, 30, BufferedImage.TYPE_INT_RGB)
        val page = ImageCompressor.cachePage(bytes.inputStream(), "png", CompressionPreset.NONE, dir, 3, bytes.size.toLong())
        check(page.file.name == "003.png" && bytes.contentEquals(page.file.readBytes()))
    }

    @Test fun truncatedPageDoesNotReplaceCache() {
        val original = File(dir, "001.jpg").apply { writeText("original") }
        for (data in listOf(byteArrayOf(), byteArrayOf(1, 2, 3))) {
            val failure = runCatching {
                ImageCompressor.cachePage(data.inputStream(), "jpg", CompressionPreset.NONE, dir, 1, 4)
            }
            check(failure.isFailure)
            check(dir.listFiles()!!.single() == original && original.readText() == "original")
        }
    }

    @Test fun interruptedQueueWriteIsAtomic() {
        val queue = File(dir, "queue.json").apply { writeText("[]") }
        val failure = runCatching {
            queue.writeUtf8Safely { it.write("["); throw IOException("interrompida") }
        }
        check(failure.isFailure && dir.listFiles()!!.single().readText() == "[]")
    }

    @Test fun streamsAndRestoresQueue() {
        val queue = File(dir, "downloads-jobs.json")
        val manga = JSONObject().put("source", "ASURASCANS").put("id", "123").put("title", "Ação")
        val chapters = JSONArray()
        for (i in 0 until 500) {
            chapters.put(JSONObject().put("id", (i + 1).toString()).put("orderIndex", i)
                .put("title", "Capítulo $i").put("url", "/cap/$i").put("number", i + 0.5))
        }
        val row = JSONObject().put("manga", manga).put("id", "keep").put("chapters", chapters)
            .put("failedChapterIds", JSONArray().put("4")).put("status", "partial")
        queue.writeText(JSONArray().put(row).put(JSONObject(row.toString()).put("id", "other")).toString())
        val context = CliMangaLoaderContext()
        check(DownloadManager(context, dir).removeJob("other"))
        val restored = JSONArray(queue.readText())
        check(restored.length() == 1)
        val saved = restored.getJSONObject(0).getJSONArray("chapters")
        check(saved.length() == 500 && saved.getJSONObject(499).getString("title") == "Capítulo 499")
        check(saved.getJSONObject(499).getDouble("number") == 499.5)
        val job = DownloadManager(context, dir).listJobs().getJSONObject(0)
        check(job.getString("title") == "Ação" && job.getInt("failedChaptersCount") == 1)
    }
}
