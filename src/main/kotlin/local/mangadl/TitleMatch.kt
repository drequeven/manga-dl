package local.mangadl

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

// Chave de comparação de títulos: sem acento, sem pontuação, minúscula.
fun foldTitle(s: String): String = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

// Palavras que não distinguem uma obra de outra.
private val stopWords = setOf(
    "the", "a", "an", "of", "de", "da", "do", "das", "dos", "e", "no", "na", "em",
    "wa", "ga", "no", "ni", "wo", "to", "o", "os", "as", "um", "uma", "para", "por",
)

private fun tokens(title: String): Set<String> =
    foldTitle(title).split(' ').filter { it.length >= 2 && it !in stopWords }.toSet()

// Regra de união de versões entre fontes: mesma chave exata OU sobreposição forte de palavras
// (Jaccard >= 0.75) quando os títulos têm ao menos 2 palavras relevantes. Autores divergentes separam.
object TitleIndex {
    data class Entry(val names: Set<String>, val tokens: Set<String>, val author: String)

    fun namesOf(item: JSONObject): List<String> {
        val out = LinkedHashSet<String>()
        item.optString("title").takeIf { it.isNotBlank() }?.let { out.add(it) }
        val arr = item.optJSONArray("altTitles")
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        val alt = item.optString("altTitle").takeIf { it.isNotBlank() }
        if (alt != null) alt.split(Regex("\\s*[;|]\\s*|\\s*,\\s*")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.add(it) }
        return out.toList()
    }

    fun entryOf(item: JSONObject): Entry {
        val names = namesOf(item).map { foldTitle(it) }.filter { it.isNotEmpty() && it != "sem titulo" }.toSet()
        return Entry(names, names.flatMap { tokens(it) }.toSet(), foldTitle(item.optString("authors")))
    }

    fun sameWork(a: Entry, b: Entry): Boolean {
        if (a.author.isNotEmpty() && b.author.isNotEmpty() && a.author != b.author) return false
        if (a.names.any { it in b.names }) return true
        if (a.tokens.size < 2 || b.tokens.size < 2) return false
        val inter = a.tokens.count { it in b.tokens }
        val union = a.tokens.size + b.tokens.size - inter
        return inter.toDouble() / union >= 0.75
    }
}
