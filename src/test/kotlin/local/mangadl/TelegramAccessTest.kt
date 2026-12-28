package local.mangadl

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TelegramAccessTest {
    @get:Rule val folder = TemporaryFolder()
    private val state get() = File(folder.root, "state.json")

    private fun bot(): TelegramBot {
        val context = CliMangaLoaderContext()
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpected Telegram request") }.build()
        return TelegramBot(context, DownloadManager(context, File(folder.root, "queue")), "fixture", folder.root, client)
    }

    private fun message(user: Int) = JSONObject()
        .put("from", JSONObject().put("id", user))
        .put("chat", JSONObject().put("id", -13).put("type", "supergroup"))

    @Test fun firstSenderCannotClaimAnUnconfiguredBot() = runBlocking {
        val bot = bot()
        for (id in listOf(null, "", "0", "-9", "wrong")) {
            check(runCatching { bot.loadState(id) }.exceptionOrNull() is IllegalStateException)
        }
        bot.handleUpdate(JSONObject().put("message", message(8).put("text", "/start")))
        check(!state.exists())
    }

    @Test fun ownerPersistsAndCannotBeReplacedByOtherSendersOrConfig() = runBlocking {
        val first = bot()
        first.loadState("8")
        check(JSONObject(state.readText()).getLong("uid") == 8L)
        val saved = state.readText()
        val second = bot()
        check(runCatching { second.loadState("9") }.exceptionOrNull() is IllegalStateException)
        second.loadState()
        second.handleUpdate(JSONObject().put("my_chat_member", message(9).apply {
            getJSONObject("chat").put("title", "Another group")
        }))
        second.handleUpdate(JSONObject().put("message", message(9).put("text", "/status")))
        check(state.readText() == saved)
        second.handleUpdate(JSONObject().put("message", message(8)))
        check(JSONObject(state.readText()).getLong("chat") == -13L)
    }

    @Test fun ignoresUnrelatedDocuments() = runBlocking {
        val bot = bot()
        bot.loadState("8")
        val doc = JSONObject().put("file_name", "memo.txt")
        bot.handleUpdate(JSONObject().put("message", message(8).put("document", doc)))
        check(!File(folder.root, "backup-futon.json").exists())
    }

    @Test fun unrelatedZipCannotReplaceFutonBackup() {
        val before = BackupImporter.loadCached().toString()
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use {
                it.putNextEntry(ZipEntry("other.json"))
                it.write("[]".toByteArray())
                it.closeEntry()
            }
        }
        val result = runCatching { BackupImporter.importZip(zip.toByteArray()) }
        check(result.exceptionOrNull() is IllegalArgumentException)
        check(BackupImporter.loadCached().toString() == before)
    }
}
