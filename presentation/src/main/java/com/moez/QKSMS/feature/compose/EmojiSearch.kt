package dev.octoshrimpy.quik.feature.compose

import android.content.Context
import org.json.JSONArray
import java.util.Locale

data class EmojiSearchEntry(
    val emoji: String,
    val name: String,
    val shortNames: String,
    val searchText: String
) {
    val normalizedName: String = normalizeEmojiSearchText(name)
    val normalizedShortNames: String = normalizeEmojiSearchText(shortNames)
}

private fun normalizeEmojiSearchText(text: String): String =
    text.lowercase(Locale.ROOT)
        .replace('_', ' ')
        .replace('-', ' ')
        .replace(':', ' ')

/**
 * Offline emoji keyword search backed by the bundled emoji_search.json asset.
 * The asset is generated from Unicode emoji metadata + emojilib aliases, so short names and
 * common keywords such as "shrug", "thumbs up", "joy", "happy", etc. all match.
 */
object EmojiSearch {

    @Volatile
    private var cachedEntries: List<EmojiSearchEntry>? = null

    fun load(context: Context): List<EmojiSearchEntry> {
        cachedEntries?.let { return it }
        synchronized(this) {
            cachedEntries?.let { return it }
            val entries = ArrayList<EmojiSearchEntry>(1900)
            context.applicationContext.assets.open("emoji_search.json").bufferedReader().use { reader ->
                val array = JSONArray(reader.readText())
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val emoji = obj.optString("e")
                    if (emoji.isEmpty()) continue
                    val name = obj.optString("n")
                    val shortNames = obj.optString("s")
                    val keywords = obj.optString("k")
                    entries.add(
                        EmojiSearchEntry(
                            emoji = emoji,
                            name = name,
                            shortNames = shortNames,
                            searchText = normalizeEmojiSearchText("$shortNames $name $keywords")
                        )
                    )
                }
            }
            cachedEntries = entries
            return entries
        }
    }

    fun search(context: Context, query: String): List<EmojiSearchEntry> {
        val entries = load(context)
        val normalized = normalizeEmojiSearchText(query).trim()
        if (normalized.isEmpty()) return entries

        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return entries

        return entries.mapNotNull { entry ->
            if (!tokens.all { token -> entry.searchText.contains(token) }) return@mapNotNull null

            val shortText = entry.normalizedShortNames
            val nameText = entry.normalizedName
            var score = 0
            if (shortText == normalized || nameText == normalized) score += 100
            if (shortText.split(' ').any { it == normalized } ||
                nameText.split(' ').any { it == normalized }) score += 60
            if (shortText.startsWith(normalized) || nameText.startsWith(normalized)) score += 40
            if (shortText.contains(normalized) || nameText.contains(normalized)) score += 20
            entry to score
        }
            .sortedByDescending { it.second }
            .map { it.first }
    }

}
