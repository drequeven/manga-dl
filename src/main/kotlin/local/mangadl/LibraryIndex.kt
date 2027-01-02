package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.LocalDate

internal data class LibraryChapter(
    val id: String, val title: String, val label: String, val chat: Long,
    val messages: List<Int>, val files: List<String>, val bytes: Long, val slot: Int, val chunk: Long,
    val group: String = title, val source: String = "", val rating: String = "", val adult: Boolean = false,
) {
    fun metadata(): JSONObject = JSONObject().put("title", title).put("source", source)
        .put("contentRating", rating).put("isAdult", adult)
}

/** State writes replace the complete file atomically. Never interrupt delivery on backup failure. */
internal fun snapshotTelegramState(state: File, day: LocalDate = LocalDate.now()) {
    val dir = File(state.parentFile, "state-backups")
    val target = File(dir, "state-$day.json")
    try {
        if (target.isFile) return
        dir.mkdirs()
        val tmp = File.createTempFile(".snapshot-", ".tmp", dir)
        try {
            state.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.publishTo(target)
        } finally {
            tmp.delete()
        }
        val pattern = Regex("""state-\d{4}-\d{2}-\d{2}\.json""")
        dir.listFiles().orEmpty().filter { it.isFile && pattern.matches(it.name) }
            .sortedByDescending { it.name }.drop(7).forEach { Files.deleteIfExists(it.toPath()) }
    } catch (_: Exception) {
        AppLogger.warn("Telegram", "Falha na cópia diária do estado. Confira telegram-data/state-backups.")
    }
}

/** A rebuildable read model. The bot retains exclusive ownership of its live state. */
internal class LibraryIndex(
    dir: File, private val configuredOwner: String? = System.getenv("MANGA_DL_OWNER_ID"),
    private val botId: Long? = null,
) : AutoCloseable {
    private val state = File(dir, "state.json")
    private val forum = File(dir, "forum.json")
    private val db = DriverManager.getConnection("jdbc:sqlite:" + File(dir.apply { mkdirs() }, "library.sqlite").absolutePath)

    init {
        db.createStatement().use { sql ->
            sql.execute("CREATE TABLE IF NOT EXISTS snapshot (stamp TEXT NOT NULL, owner INTEGER NOT NULL)")
            sql.execute("""CREATE TABLE IF NOT EXISTS chapters (
                id TEXT PRIMARY KEY, title TEXT, label TEXT, chat INTEGER, messages TEXT, files TEXT,
                bytes INTEGER, slot INTEGER, chunk INTEGER, topic TEXT, source TEXT, rating TEXT, adult INTEGER)""")
        }
    }

    private fun checkOwner(owner: Long) {
        check(owner > 0 && (configuredOwner == null || configuredOwner.trim().toLongOrNull() == owner)) {
            "ID do dono diverge do estado existente"
        }
    }

    @Synchronized
    fun refresh() {
        // Include the identity of the file because a replacement can have exactly the same length.
        fun stampOf(file: File) = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).run {
            "${fileKey()}:${lastModifiedTime()}:${size()}"
        }
        val stamp = if (!state.isFile) "" else stampOf(state) +
            if (forum.isFile) ":forum-v1:$botId:${stampOf(forum)}" else ""
        db.createStatement().use { sql ->
            sql.executeQuery("SELECT stamp, owner, EXISTS(SELECT 1 FROM chapters) FROM snapshot").use { rs ->
                if (rs.next() && rs.getString(1) == stamp) {
                    if (stamp.isNotEmpty()) {
                        checkOwner(rs.getLong(2))
                        if (rs.getBoolean(3)) snapshotTelegramState(state)
                    }
                    return
                }
            }
        }
        val root = if (stamp.isEmpty()) null else JSONObject(state.readText())
        val owner = root?.getLong("uid") ?: 0L
        if (root != null) {
            checkOwner(owner)
            check(root.optLong("owner", owner) == owner) { "Dono inconsistente no estado do Telegram." }
            if (forum.isFile) mergeForum(root, JSONObject(forum.readText()), botId)
        }
        db.autoCommit = false
        try {
            db.createStatement().use {
                it.executeUpdate("DELETE FROM chapters")
                it.executeUpdate("DELETE FROM snapshot")
            }
            if (root != null) importTopics(root)
            db.prepareStatement("INSERT INTO snapshot VALUES (?, ?)").use {
                it.setString(1, stamp)
                it.setLong(2, owner)
                it.executeUpdate()
            }
            db.commit()
        } catch (e: Exception) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
        }
        if (root?.has("topics") == true) snapshotTelegramState(state)
    }

    private fun importTopics(root: JSONObject) {
        val chat = root.optLong("chat")
        if (chat >= 0 || !root.has("topics")) return
        val topics = root.getJSONObject("topics")
        db.prepareStatement("INSERT OR IGNORE INTO chapters VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").use { insert ->
            for (key in topics.keySet().sorted()) {
                if (!key.startsWith("t:$chat:")) continue
                val top = topics.optJSONObject(key) ?: continue
                val thread = top.optInt("thread")
                if (top.optLong("chat") != chat || thread <= 0 || top.optBoolean("removed")) continue
                val group = shortId("$chat:$thread")
                val manga = top.optJSONObject("manga") ?: top
                val title = top.optString("title").ifBlank { manga.optString("title", "Manga") }
                val source = manga.optString("source").ifBlank { top.optString("source") }
                val rating = manga.optString("contentRating")
                val adult = isAdult(manga) || isAdult(top)
                for ((row, label) in indexedChapters(top)) {
                    val messages = row.messages()
                    val bytes = row.optLong("bytes")
                    val slot = row.optInt("slot")
                    // Legacy multipart records omit the boundary. The reader queries each part's size.
                    val chunk = if (messages.size == 1) bytes else row.optLong("chunk")
                    if (messages.isEmpty() || messages.any { it <= 0 } || messages.distinct().size != messages.size ||
                        bytes < messages.size || chunk < 0 || (chunk > 0 && (bytes - 1) / chunk + 1 != messages.size.toLong()) ||
                        slot < 0 || (slot == 0 && (row.has("bundle") || row.has("slot"))) ||
                        (slot > 0 && messages.size != 1)) continue
                    val ids = row.optJSONArray("fileIds")
                    val files = messages.indices.map { ids?.optString(it).orEmpty() }
                    val id = shortId("$group:${messages.joinToString(",")}:$bytes:$slot")
                    insert.setString(1, id)
                    insert.setString(2, title)
                    insert.setString(3, label)
                    insert.setLong(4, chat)
                    insert.setString(5, JSONArray(messages).toString())
                    insert.setString(6, JSONArray(files).toString())
                    insert.setLong(7, bytes)
                    insert.setInt(8, slot)
                    insert.setLong(9, chunk)
                    insert.setString(10, group)
                    insert.setString(11, source)
                    insert.setString(12, rating)
                    insert.setBoolean(13, adult)
                    insert.executeUpdate()
                }
            }
        }
    }

    private fun ResultSet.chapter(): LibraryChapter {
        val mids = JSONArray(getString("messages"))
        val ids = JSONArray(getString("files"))
        return LibraryChapter(getString("id"), getString("title"), getString("label"), getLong("chat"),
            List(mids.length()) { mids.getInt(it) }, List(ids.length()) { ids.getString(it) },
            getLong("bytes"), getInt("slot"), getLong("chunk"), getString("topic"), getString("source"),
            getString("rating"), getBoolean("adult"))
    }

    @Synchronized
    fun list(): List<LibraryChapter> = db.createStatement().use { sql ->
        sql.executeQuery("SELECT * FROM chapters ORDER BY title COLLATE NOCASE, topic, rowid").use { rs ->
            buildList { while (rs.next()) add(rs.chapter()) }
        }
    }

    @Synchronized
    fun get(id: String): LibraryChapter? = db.prepareStatement("SELECT * FROM chapters WHERE id = ?").use { sql ->
        sql.setString(1, id)
        sql.executeQuery().use { if (it.next()) it.chapter() else null }
    }

    @Synchronized
    override fun close() = db.close()
}
