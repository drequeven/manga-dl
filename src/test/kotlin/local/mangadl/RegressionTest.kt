package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RegressionTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root

    @Test fun separatesSourcesAndHomonyms() {
        val a = novelRecord("123", "Mesmo").put("source", "A")
        val b = novelRecord("123", "Mesmo").put("source", "B")
        val c = novelRecord("124", "Mesmo").put("source", "A")
        val legacy = folder.newFolder("Mesmo")
        check(bookDirectory(root, a) != legacy)
        File(legacy, "metadata.json").writeSafely(a.toString())
        check(bookDirectory(root, a) == legacy)
        val second = bookDirectory(root, b).apply { mkdirs() }
        check(second != legacy && second != bookDirectory(root, c) && bookDirectory(root, c) != legacy)
        check(bookDirectory(root, b.put("title", "Novo nome")) == second)
    }

    @Test fun preservesPreviousFileOnFailure() {
        val state = File(root, "queue.json")
        state.writeSafely("one")
        check(runCatching { File(root, "absent").publishTo(state) }.isFailure)
        check(state.readText() == "one")
        state.writeSafely("two")
        check(state.readText() == "two")
    }

    @Test fun contentLabels() {
        for (tag in listOf("R-18", "18+", "+18", "Adult", "HENTAI", "Smut", "Erótico", "NSFW")) {
            check(isAdult(JSONObject().put("tags", JSONArray().put(tag)))) { tag }
        }
        check(isAdult(JSONObject().put("contentRating", "ADULT")))
        check(!isAdult(JSONObject().put("title", "Capítulo 18 de 2018")))
    }

    @Test fun restoresNovelAndReusesCache() {
        val novel = novelRecord("42", "Teste")
        val progress = JSONObject().put("status", "downloading").put("id", "test")
        val chapters = JSONArray().put(JSONObject().put("file", "1.md").put("title", "Um"))
        val row = JSONObject().put("novel", novel).put("progress", progress).put("chapters", chapters)
        val state = File(root, "downloads-jobs.json")
        state.writeSafely(JSONArray().put(row).toString())
        val cache = File(bookDirectory(root, novel), ".novel_cache").apply { mkdirs() }
        File(cache, "1.md").writeSafely("Texto do capítulo")
        val context = CliMangaLoaderContext()
        val manager = DownloadManager(context, root)
        check(manager.listJobs().getJSONObject(0).getBoolean("canRetry"))
        check(manager.retryNovel("test", WntlClient(context)) != null)
        for (i in 1..100) {
            if (JSONArray(state.readText()).getJSONObject(0).getJSONObject("progress").getString("status") == "completed") break
            Thread.sleep(50)
        }
        check(DownloadManager(context, root).listJobs().getJSONObject(0).getString("status") == "completed")
        val epub = cache.parentFile.listFiles()!!.single { it.extension == "epub" }
        java.util.zip.ZipFile(epub).use { check(it.getEntry("mimetype") != null) }
        manager.removeJob("test")
        check(DownloadManager(context, root).listJobs().length() == 0)
    }
}
