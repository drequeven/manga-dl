package local.mangadl

import org.json.JSONObject
import java.text.Normalizer

private val adultLabel = Regex(
    """(?<![\p{L}\d])(?:18\s*\+|\+\s*18|r[- ]?18|adult[oa]?s?|explicit|mature|nsfw|smut|porn[oô]?|xxx|erotic[oa]?s?|sexo explicito)(?![\p{L}\d])|hentai|pornograf|sexualmente explicito"""
)

fun isAdult(item: JSONObject): Boolean {
    if (item.optBoolean("isNsfw") || item.optBoolean("isAdult")) return true
    val labels = listOf("contentRating", "contentType", "title", "altTitle", "altTitles",
        "source", "name", "genre", "tags", "categoryNames").joinToString(" ") { item.optString(it) }
    val normalized = Normalizer.normalize(labels.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace('_', ' ')
    return adultLabel.containsMatchIn(normalized)
}
