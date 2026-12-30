package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

/** Only messages suitable for the user. Do not forward HTTP exceptions, URLs or tokens. */
internal class ComboProblem(message: String) : Exception(message)
internal fun comboError(e: Exception) = (e as? ComboProblem)?.message
    ?: "Falha de conexão ou de disco. Confira o espaço e repita o pedido."

internal const val COMBO_USAGE = "No tópico use /baixar, /baixar 20, /baixar 30-50 ou /baixar ultimos 10."
internal fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal fun JSONObject.messages(): List<Int> {
    val array = optJSONArray("messageIds") ?: return listOf(optInt("messageId"))
    return (0 until array.length()).map { array.optInt(it) }
}

private val chapterLabel = Regex("""(?i)(?:^|\b)(?:chapter|cap[ií]tulo|cap|ch|ep(?:is[oó]dio)?)[.\s:_#-]*(\d+(?:[.,]\d+)?)""")
private val justNumber = Regex("""#?(\d+(?:[.,]\d+)?)""")
private val volumeLabel = Regex("""(?i)\bvol(?:ume)?[.\s:_#-]*(\d+)""")
private val interval = Regex("""(\d+(?:[.,]\d+)?)\s*-\s*(\d+(?:[.,]\d+)?)""")
private val recent = Regex("""[uú]ltimos\s+(\d+)""")
private fun decimal(value: String) = value.replace(',', '.').toBigDecimalOrNull()?.stripTrailingZeros()

internal data class SavedChapter(val row: JSONObject, val number: BigDecimal, val volume: Int, val position: Int) {
    val label = number.toPlainString()
    val key = "$volume:$label"
    val firstId get() = row.messages().firstOrNull() ?: 0
}

internal object ComboSelection {
    fun library(top: JSONObject): List<SavedChapter> {
        val sent = top.optJSONArray("sent") ?: return emptyList()
        // Old clients sometimes stored the 1-based position as "number" even for Chapter 0.
        val entries = sent.objects().mapIndexedNotNull { i, row ->
            if (row.optBoolean("removed")) return@mapIndexedNotNull null
            val file = row.optString("file").substringBeforeLast('.')
            val pos = file.substringBefore('_').toIntOrNull() ?: (i + 1)
            val name = row.optString("chapter").ifBlank { file.substringAfter('_') }.trim()
            val match = chapterLabel.find(name) ?: justNumber.matchEntire(name)
            val number = match?.let { decimal(it.groupValues[1]) } ?: decimal(row.optString("number"))
                ?.takeIf { it.signum() >= 0 } ?: pos.toBigDecimal()
            val volume = volumeLabel.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            SavedChapter(row, number, volume, pos)
        }
        // Prefer the most recent re-send, also across the old/new state formats.
        return entries.asReversed().distinctBy { it.row.optString("key").ifBlank { it.key } }
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.volume }, { it.number }, { it.position }))
    }

    fun select(top: JSONObject, raw: String): List<SavedChapter> {
        val cmd = raw.trim().lowercase()
        val all = library(top)
        if (all.isEmpty()) throw ComboProblem("Nenhum CBZ salvo neste tópico.")
        val range = interval.matchEntire(cmd)
        val last = recent.matchEntire(cmd)
        val n = cmd.toIntOrNull()
        val selected = when {
            cmd in setOf("", "todos", "tudo", "all") -> all
            range != null -> {
                val a = decimal(range.groupValues[1]) ?: throw ComboProblem(COMBO_USAGE)
                val b = decimal(range.groupValues[2]) ?: throw ComboProblem(COMBO_USAGE)
                if (b < a) throw ComboProblem("Faixa invertida. $COMBO_USAGE")
                all.filter { it.number in a..b }
            }
            last != null -> all.takeLast(last.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
                ?: throw ComboProblem(COMBO_USAGE))
            n != null && n > 0 -> {
                val done = top.optJSONObject("pcDone")
                all.filterNot { done?.optBoolean(it.key) == true }.take(n).ifEmpty {
                    throw ComboProblem("Você já baixou todos os capítulos salvos. Use /baixar para juntar tudo de novo.")
                }
            }
            else -> throw ComboProblem(COMBO_USAGE)
        }
        if (selected.isEmpty()) throw ComboProblem("Nenhum capítulo salvo nessa faixa.")
        if (selected.any { it.firstId <= 0 }) throw ComboProblem("Há capítulos sem registro de mensagem neste tópico.")
        return selected
    }
}
