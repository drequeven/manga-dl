package local.mangadl

import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ForumImportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val state = """{"uid":17,"chat":-111,"topics":{"t:-111:test:1":{
        "thread":2,"title":"Local","chat":-111,"sent":[
        {"messageId":3,"number":1,"bytes":50,"fileIds":["existing"]},
        {"messageId":4,"number":2,"bytes":80,"removed":true}]}}}"""
    private val forum = """{"uid":17,"chat":-111,"bot":24,"titles":{"2":"Another","10":"New"},
        "documents":[[2,3,50,"0001_Cap 1.cbz",1],[2,4,80,"0002_Cap 2.cbz",1],
        [2,5,49,"0003_Cap 3.cbz",1],[10,11,50,"0001_Ch_0.5.cbz.part01",2],
        [10,12,30,"0001_Ch_0.5.cbz.part02",2],[10,13,10,"0002_Cap 1.cbz.part01",3],
        [10,14,30,"0002_Cap 1.cbz.part03",3],[10,15,70,"0003-0005_Cap 3 a Cap 5.cbz",1],
        [10,16,50,"0006_Cap 6.cbz",1],[10,17,50,"0007_Cap 6 extra.cbz",1]]}"""

    @Test fun importsNewTopicsAndPreservesLocalHistory() {
        val source = tmp.root.resolve("state.json").also { it.writeText(state) }
        val manifest = tmp.root.resolve("forum.json")
        LibraryIndex(tmp.root, "17", 24).use { index ->
            index.refresh()
            check(index.list().size == 1)
            manifest.writeSafely(forum)
            index.refresh()
            val rows = index.list()
            check(rows.map { it.label } == listOf("1", "3", "0.5", "3-5", "6 (#6)", "6 (#7)"))
            check(rows.first().files.single() == "existing")
            check(rows[2].title == "New" && rows[2].messages == listOf(11,12) && rows[2].bytes == 80L)
            check(rows[3].slot == 0)
            check(source.readText() == state)
            for (key in listOf("uid","chat","bot")) {
                manifest.writeSafely(JSONObject(forum).put(key, 99).toString())
                index.refresh()
                check(index.list().single().title == "Local")
            }
        }
    }
}
