package local.mangadl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import kotlin.math.abs

internal data class ChapterOrigin(val client: NovelClient, val id: String, val title: String)

/** A chapter without "from" belongs to the main book. */
internal fun chapterOrigin(
    row: JSONObject, client: NovelClient, id: String, title: String, clients: Map<String, NovelClient>,
): ChapterOrigin {
    val from = row.optJSONObject("from") ?: return ChapterOrigin(client, id, title)
    val other = requireNotNull(clients[from.optString("source")]) { "Fonte do capítulo indisponível" }
    require(from.optString("id").isNotBlank()) { "Obra do capítulo ausente" }
    return ChapterOrigin(other, from.getString("id"), from.optString("title"))
}

internal fun novelRetryPauses(source: String) =
    if (source == NovelSite.FREEWEBNOVEL.name) listOf(5, 15, 60, 120, 240) else listOf(30, 60, 120, 240)

/** A 429 is not a failure of the book. Give the source growing pauses before giving up. */
internal suspend fun <T> waitingForSource(
    onWait: (Int) -> Unit, pauses: List<Int>, block: suspend () -> T): T {
    for (seconds in pauses) {
        try {
            return block()
        } catch (_: NovelRateLimitException) {
            onWait(seconds)
            delay(seconds * 1000L)
        }
    }
    return block()
}

private val novelLabel = Regex("""(?i)\b(?:chapter|cap[ií]tulo|cap|ch|episode|epis[oó]dio|ep)[.\s:_#-]*(\d+(?:[.,]\d+)?)""")
private val leadingNumber = Regex("""^\s*#?(\d+(?:[.,]\d+)?)(?=\s*(?:[-–—:.]|$))""")

internal fun novelChapterNumber(row: JSONObject): BigDecimal? {
    val title = row.optString("title")
    val slug = row.optString("file").trimEnd('/').substringAfterLast('/')
    val text = (novelLabel.find(title) ?: leadingNumber.find(title) ?: novelLabel.find(slug))?.groupValues?.get(1)
    return text?.replace(',', '.')?.toBigDecimalOrNull()?.stripTrailingZeros()
}

/** Completes the numbers missing in one source, and what comes after its end, from sources in the same language. */
internal class ChapterFill(
    private val clients: Collection<NovelClient>,
    private val root: File,
    private val allowed: (JSONObject) -> Boolean = { true },
) {
    private class Index(val rows: List<JSONObject>) {
        val numbers = rows.map(::novelChapterNumber)
        val byNumber = rows.indices.filter { numbers[it] != null }.groupBy({ numbers[it]!! }, { rows[it] })
        private val numbered = numbers.count { it != null }

        // If numbering restarts in each volume or is absent, a number does not identify a chapter.
        val usable get() = numbered > 0 && numbered * 10 >= rows.size * 8 && byNumber.size * 10 >= numbered * 9
    }

    fun complete(client: NovelClient, book: JSONObject, lang: String): JSONObject {
        val id = book.getString("id")
        val title = book.getString("title")
        val main = readIndex(client, id, title, lang)
        require(main.usable) { "Esta fonte não informa a numeração dos capítulos, então não dá para saber quais faltam." }
        val last = main.byNumber.keys.max().toInt()
        require(last <= 20000) { "Numeração de capítulos inválida nesta fonte." }
        fun absent(until: Int) = (1..until).map { it.toBigDecimal().stripTrailingZeros() }.filter { it !in main.byNumber }
        val gaps = absent(last)
        val found = HashMap<BigDecimal, List<JSONObject>>()
        val used = JSONArray()
        val notes = JSONArray()

        for ((other, result) in search(client, book, lang)) {
            val label = NovelSite.entries.find { it.name == other.source }?.label ?: other.source
            try {
                val match = result.getOrThrow() ?: continue
                val from = JSONObject().put("source", other.source).put("id", match.getString("id"))
                    .put("title", match.getString("title")).put("lang", lang).put("label", label)
                val index = readIndex(other, match.getString("id"), match.getString("title"), lang)
                if (!index.usable) { notes.put("$label não informa a numeração dos capítulos."); continue }
                val offered = (gaps.filter { it in index.byNumber } + continuation(index, last)).filter { it !in found }
                if (offered.isEmpty()) continue
                val accepted = confirm(offered, main, index, ChapterOrigin(client, id, title),
                    ChapterOrigin(other, match.getString("id"), match.getString("title")))
                if (accepted.size < offered.size) {
                    notes.put("$label: ${offered.size - accepted.size} capítulo(s) descartado(s) porque a numeração não corresponde.")
                }
                for (n in accepted) found[n] = index.byNumber.getValue(n).map { JSONObject(it.toString()).put("from", from) }
                if (accepted.isNotEmpty()) used.put(JSONObject().put("label", label).put("count", accepted.size))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.warn(other.source, "Não completou $title: ${e.message}")
                notes.put(if (e is NovelAccessException) e.message else "$label indisponível agora.")
            }
        }
        val end = maxOf(last, found.keys.maxOfOrNull { it.toInt() } ?: 0)
        val missing = absent(end).filter { it !in found }
        val chapters = JSONArray()
        merge(main, found).forEachIndexed { i, row ->
            novelChapterNumber(row)?.let { row.put("number", it) }
            chapters.put(row.put("index", i))
        }
        return JSONObject().put("chapters", chapters).put("gaps", gaps.size).put("filled", gaps.count { it in found })
            .put("extra", JSONArray(found.keys.filter { it.toInt() > last }.sorted().map { it.toInt() }))
            .put("used", used).put("notes", notes)
            .put("missing", JSONArray(missing.map { it.toInt() }))
    }

    /** Whole numbers after the end of the main source. A large jump is a typo or another numbering, not a continuation. */
    private fun continuation(index: Index, last: Int): List<BigDecimal> {
        var previous = last
        return index.byNumber.keys.filter { it.scale() <= 0 && it.toInt() > last }.sorted().takeWhile { n ->
            (n.toInt() - previous <= MAX_JUMP).also { previous = n.toInt() }
        }
    }

    /** Preserve the order of the source. Put each group after the closest earlier chapter. */
    private fun merge(main: Index, found: Map<BigDecimal, List<JSONObject>>): List<JSONObject> {
        val ordered = main.byNumber.keys.sorted()
        val after = found.keys.sorted().groupBy { n ->
            val at = ordered.binarySearch(n)
            ordered.getOrNull(-at - 2)?.let { main.numbers.lastIndexOf(it) } ?: -1
        }
        fun group(at: Int) = after[at].orEmpty().flatMap(found::getValue)
        // Chapter 1 follows a prologue, but precedes the first numbered chapter.
        val first = main.numbers.indexOf(ordered.first())
        return main.rows.flatMapIndexed { i, row ->
            (if (i == first) group(-1) else emptyList()) + row + group(i)
        }
    }

    private fun readIndex(client: NovelClient, id: String, title: String, lang: String): Index {
        val first = client.getChapters(id, title, root, lang)
        val rows = first.getJSONArray("chapters").objects().toMutableList()
        val pages = first.optInt("pages", 1).coerceAtMost(500)
        for (page in 2..pages) rows += client.chapterPage(id, title, root, lang, page).getJSONArray("chapters").objects()
        return Index(rows.distinctBy { it.getString("file") })
    }

    private fun search(main: NovelClient, book: JSONObject, lang: String) = runBlocking(Dispatchers.IO) {
        clients.filter { it !== main && lang in it.languages }.map { client ->
            async { client to runCatching { find(client, book, lang) } }
        }.awaitAll()
    }

    private fun find(client: NovelClient, book: JSONObject, lang: String): JSONObject? {
        for (query in searches(book)) {
            val match = client.listNovels(query, 1, lang).getJSONArray("items").objects()
                .firstOrNull { it.optString("lang", "en") == lang && sameNovel(book, it) } ?: continue
            return match.takeIf(allowed)
        }
        return null
    }

    /**
     * Translations differ, but the same chapter shares names and vocabulary. Check samples along the gaps:
     * equal numbers alone could insert the wrong chapter when a source splits or skips one.
     */
    private fun confirm(
        offered: List<BigDecimal>, main: Index, other: Index, mainOrigin: ChapterOrigin, otherOrigin: ChapterOrigin,
    ): List<BigDecimal> {
        val common = main.byNumber.keys.filter { it in other.byNumber }
        if (common.isEmpty()) return emptyList()
        fun nearest(n: BigDecimal) = common.minBy { abs(it.toDouble() - n.toDouble()) }
        val anchors = (0 until SAMPLES).map { nearest(offered[(offered.size - 1) * it / (SAMPLES - 1)]) }.distinct()
        val matches = anchors.associateWith { n ->
            sameChapter(text(mainOrigin, main.byNumber.getValue(n)), text(otherOrigin, other.byNumber.getValue(n)))
        }
        // Between two samples both must match, so a shift in the middle cannot pass unnoticed.
        return offered.filter { n ->
            val before = anchors.filter { it <= n }.maxOrNull()
            val following = anchors.filter { it >= n }.minOrNull()
            listOfNotNull(before, following).all(matches::getValue)
        }
    }

    private fun text(origin: ChapterOrigin, rows: List<JSONObject>) = rows.joinToString("\n") {
        origin.client.fetchChapterMarkdown(origin.id, it.getString("file"), origin.title, root).second
    }

    companion object {
        private const val SAMPLES = 4
        private const val MAX_JUMP = 50
        private val word = Regex("""\p{L}{5,}""")
        private val brackets = Regex("""\s*[(\[][^)\]]*[)\]]""")

        internal fun plainTitle(title: String) = title.replace(brackets, "").trim().ifEmpty { title }

        // Measured with two translations of one novel: the same chapter gives 0.36+, different ones at most 0.25.
        internal fun sameChapter(a: String, b: String): Boolean {
            val x = word.findAll(a.lowercase()).mapTo(HashSet()) { it.value }
            val y = word.findAll(b.lowercase()).mapTo(HashSet()) { it.value }
            if (x.isEmpty() || y.isEmpty()) return false
            val shared = x.count { it in y }
            return shared.toDouble() / (x.size + y.size - shared) >= 0.3
        }

        internal fun sameNovel(a: JSONObject, b: JSONObject): Boolean {
            val (x, y) = listOf(a, b).map {
                JSONObject().put("title", plainTitle(it.optString("title"))).put("altTitle", it.optString("altTitle"))
            }
            // Sequels often differ only by a number, which the general comparison ignores.
            val (p, q) = listOf(x, y).map { Regex("\\d+").findAll(it.getString("title")).map { n -> n.value }.toSet() }
            return p == q && TitleIndex.sameWork(TitleIndex.entryOf(x), TitleIndex.entryOf(y))
        }

        /** Site searches often require the exact phrase. Also try without the first word, where articles vary. */
        internal fun searches(book: JSONObject): List<String> {
            val title = plainTitle(book.getString("title"))
            val names = TitleIndex.namesOf(JSONObject().put("title", title).put("altTitle", book.optString("altTitle")))
            val words = title.split(Regex("\\s+"))
            val tail = words.drop(1).joinToString(" ").takeIf { words.size > 3 }
            return (names.take(3) + listOfNotNull(tail)).distinct()
        }
    }
}
