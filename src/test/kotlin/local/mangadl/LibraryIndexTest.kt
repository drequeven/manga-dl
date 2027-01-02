package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

class LibraryIndexTest {
    @get:Rule val tmp = TemporaryFolder()
    private val state get() = tmp.root.resolve("state.json")

    private fun fixture(sent: JSONArray): JSONObject {
        val topic = JSONObject().put("chat", -17).put("thread", 2).put("title", "Example")
            .put("source", "TEST").put("sent", sent)
            .put("manga", JSONObject().put("contentRating", "SAFE"))
        return JSONObject().put("uid", 88).put("chat", -17).put("topics", JSONObject()
            .put("t:-17:TEST:1", topic).put("t:-18:TEST:2", JSONObject(topic.toString()).put("chat", -18)))
    }

    private fun chapter(number: Int, msg: Int) = JSONObject().put("number", number)
        .put("messageId", msg).put("bytes", 100).put("fileIds", JSONArray().put("file$msg"))

    @Test fun preservesOrderPartsSlotsAndFilterMetadata() {
        val sent = JSONArray()
            .put(chapter(10, 30).put("slot", 2))
            .put(chapter(9, 30).put("slot", 1))
            .put(chapter(8, 29).put("removed", true))
            .put(chapter(7, 0))
            .put(chapter(6, 27).put("messageIds", JSONArray("[27,28]")).put("chunk", 10))
            .put(chapter(5, 25).put("messageIds", JSONArray("[25,26]")).put("chunk", 60))
            .put(chapter(4, 23).put("messageIds", JSONArray("[23,24]")))
            .put(chapter(3, 20)).put(chapter(3, 21))
        state.writeSafely(fixture(sent).toString())
        LibraryIndex(tmp.root, "88").use { db ->
            db.refresh()
            val rows = db.list()
            check(rows.map { it.label } == listOf("3", "4", "5", "9", "10"))
            check(rows[0].messages == listOf(21))
            check(rows[1].chunk == 0L)
            check(rows[2].messages == listOf(25, 26) && rows[2].files == listOf("file25", "") && rows[2].chunk == 60L)
            check(rows[3].id != rows[4].id && rows[3].slot == 1 && rows[4].slot == 2)
            check(rows.all { it == db.get(it.id) && it.source == "TEST" && it.metadata().getString("contentRating") == "SAFE" })
            check(db.get("' OR 1=1") == null)
        }
    }

    @Test fun refreshAfterRestartChecksOwnerAndReconcilesRemovedChapters() {
        val row = chapter(1, 12)
        val root = fixture(JSONArray().put(row))
        state.writeSafely(root.toString())
        val original = LibraryIndex(tmp.root, "88").use { it.refresh(); it.list().single() }
        LibraryIndex(tmp.root, "99").use { check(runCatching { it.refresh() }.isFailure) }
        LibraryIndex(tmp.root, "88").use { db ->
            db.refresh()
            check(db.list().single() == original)
            state.writeSafely("{")
            check(runCatching { db.refresh() }.isFailure)
            check(db.get(original.id) == original)
            state.writeSafely(root.toString())
            db.refresh()
            row.put("removed", true)
            state.writeSafely(root.toString())
            db.refresh()
            check(db.get(original.id) == null)
            val snapshot = tmp.root.resolve("state-backups").listFiles()!!.single()
            state.writeSafely(snapshot.readText())
            db.refresh()
            check(db.list().single() == original)
            check(state.delete())
            db.refresh()
            check(db.list().isEmpty())
        }
    }

    @Test fun snapshotsKeepFirstCopyEachDayAndRetainSeven() {
        val day = LocalDate.of(2026, 1, 1)
        repeat(9) { i ->
            state.writeSafely("first $i")
            snapshotTelegramState(state, day.plusDays(i.toLong()))
            state.writeSafely("second $i")
            snapshotTelegramState(state, day.plusDays(i.toLong()))
        }
        val copies = tmp.root.resolve("state-backups").listFiles()!!.sortedBy { it.name }
        check(copies.map { it.readText() } == (2..8).map { "first $it" })
    }
}
