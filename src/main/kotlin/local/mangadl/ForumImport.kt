package local.mangadl

import org.json.JSONArray
import org.json.JSONObject

private val splitSuffix = Regex("""(?i)\.part(\d+)$""")
private val orderPrefix = Regex("""^(\d+)(?:-(\d+))?_""")
private val chapterInName = Regex("""(?i)^(?:chapter|cap[ií]tulo|cap|ch|ep(?:is[oó]dio)?)[.\s:_#-]*(\d+(?:[.,]\d+)?)""")

/** Merge into the indexer's private copy only. The bot remains the authority on deletions and bundles. */
internal fun mergeForum(root: JSONObject, forum: JSONObject, botId: Long?) {
    val chat = root.optLong("chat")
    if (chat >= 0 || forum.optLong("chat") != chat || forum.optLong("uid") != root.getLong("uid") ||
        (botId != null && forum.optLong("bot") != botId)) return
    val topics = root.optJSONObject("topics") ?: JSONObject().also { root.put("topics", it) }
    val titles = forum.getJSONObject("titles")
    val byThread = topics.keySet().filter { it.startsWith("t:$chat:") }.mapNotNull { topics.optJSONObject(it) }
        .filter { it.optLong("chat") == chat }.associateBy { it.optInt("thread") }.toMutableMap()
    val known = byThread.values.flatMap { it.optJSONArray("sent")?.objects().orEmpty() }
        .flatMap { it.messages() }.toHashSet()
    val pending = mutableMapOf<Pair<Int, String>, MutableList<JSONArray>>()
    val docs = forum.getJSONArray("documents")
    for (i in 0 until docs.length()) {
        val doc = docs.getJSONArray(i)
        val thread = doc.getInt(0)
        val mid = doc.getInt(1)
        val name = doc.getString(3)
        val total = doc.getInt(4)
        if (thread <= 0 || mid <= 0 || total !in 1..1000 || doc.getLong(2) <= 0) continue
        val suffix = splitSuffix.find(name)
        val file = name.removeSuffix(suffix?.value.orEmpty())
        if (!file.endsWith(".cbz", true)) continue
        val parts = if (suffix == null) {
            if (total != 1) continue
            listOf(doc)
        } else {
            val part = suffix.groupValues[1].toIntOrNull() ?: continue
            val key = thread to file
            if (part == 1) pending[key] = mutableListOf()
            val list = pending[key] ?: continue
            if (part != list.size + 1 || total < 2 || part > total || list.firstOrNull()?.getInt(4)?.let { it != total } == true) {
                pending.remove(key)
                continue
            }
            list.add(doc)
            if (part < total) continue
            pending.remove(key)
            list
        }
        val ids = parts.map { it.getInt(1) }
        if (ids.any { it in known }) continue
        val top = byThread.getOrPut(thread) {
            JSONObject().put("chat", chat).put("thread", thread).put("source", "Telegram")
                .put("title", titles.optString(thread.toString()).ifBlank { "Tópico $thread" })
                .also { topics.put("t:$chat:forum:$thread", it) }
        }
        if (top.optBoolean("removed")) continue
        val sent = top.optJSONArray("forumSent") ?: JSONArray().also { top.put("forumSent", it) }
        val stem = file.dropLast(4)
        val prefix = orderPrefix.find(stem)
        val order = prefix?.groupValues?.get(1)?.toIntOrNull() ?: mid
        val end = prefix?.groupValues?.get(2)?.toIntOrNull()
        val title = stem.removePrefix(prefix?.value.orEmpty()).trim()
        val number = chapterInName.find(title)?.groupValues?.get(1)?.replace(',', '.')
            ?: title.takeWhile { it.isDigit() || it == '.' }.toBigDecimalOrNull()?.toPlainString()
            ?: order.toString()
        // A filename alone cannot establish the slots of a non-contiguous bundle.
        val row = JSONObject().put("file", file).put("chapter", if (end != null) "$order-$end" else number)
            .put("order", order).put("bytes", parts.sumOf { it.getLong(2) }).put("messageIds", JSONArray(ids))
        sent.put(row)
        known.addAll(ids)
    }
}

/** Different parts, extras and volumes can share the same chapter number. */
internal fun indexedChapters(top: JSONObject): List<Pair<JSONObject, String>> {
    val local = ComboSelection.library(top)
    val remote = top.optJSONArray("forumSent")?.objects()
        ?: return local.map { it.row to it.label }
    val files = local.map { it.row.optString("file") }.toHashSet()
    val rows = remote.asReversed().distinctBy { it.getString("file") }
        .filterNot { it.getString("file") in files }
    val repeated = rows.groupingBy { it.getString("chapter") }.eachCount()
    return (local.map { Triple(it.position, it.row, it.label) } + rows.map { row ->
        val label = row.getString("chapter")
        val order = row.getInt("order")
        val display = if (repeated.getValue(label) > 1) "$label (#$order)" else label
        Triple(order, row, display)
    }).sortedBy { it.first }.map { it.second to it.third }
}
