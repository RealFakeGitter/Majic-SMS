package dev.octoshrimpy.quik.feature.compose

import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class GifResult(
    val id: String,
    val title: String,
    val gifUrl: String,
    val previewUrl: String,
    val width: Int,
    val height: Int
)

/**
 * Searches Tenor's public web search pages and parses the embedded result cache.
 * No API key is required. Only public GIF preview/search pages are requested.
 */
object GifSearch {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val MAX_DOWNLOAD_BYTES = 12 * 1024 * 1024

    private val scriptPattern = Regex(
        "<script([^>]*)>(.*?)</script>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )

    fun search(query: String): List<GifResult> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.toString())
        val url = "https://tenor.com/search/$encoded-gifs"
        Timber.d("Searching Tenor for GIFs: %s", url)
        val html = get(url, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        Timber.d("Tenor returned %d chars for GIF search", html.length)

        val seen = HashSet<String>()
        val results = ArrayList<GifResult>()

        for (match in scriptPattern.findAll(html)) {
            val attrs = match.groupValues[1]
            val body = match.groupValues[2].trim()
            if (body.length < 200 || !body.startsWith("{")) continue
            if (!attrs.contains("store-cache", ignoreCase = true) &&
                !body.contains("\"universal\"") &&
                !body.contains("\"results\"")) continue

            try {
                val json = JSONObject(body)
                val search = json.optJSONObject("universal")?.optJSONObject("search")
                    ?: continue
                val keys = search.keys()
                while (keys.hasNext()) {
                    val value = search.optJSONObject(keys.next()) ?: continue
                    val array = value.optJSONArray("results") ?: continue
                    parseResults(array, trimmed, seen, results)
                }
            } catch (e: Exception) {
                // Try the next embedded cache script if this one wasn't valid JSON.
                Timber.w(e, "Could not parse Tenor cache script for GIF search")
            }

            if (results.isNotEmpty()) break
        }

        return results
    }

    private fun parseResults(
        array: JSONArray,
        query: String,
        seen: MutableSet<String>,
        out: MutableList<GifResult>
    ) {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val formats = item.optJSONObject("media_formats") ?: continue

            val sendFormat = formats.optJSONObject("mediumgif")
                ?: formats.optJSONObject("gif")
                ?: formats.optJSONObject("tinygif")
                ?: continue
            val previewFormat = formats.optJSONObject("tinygif")
                ?: formats.optJSONObject("gifpreview")
                ?: formats.optJSONObject("mediumgif")
                ?: sendFormat

            val gifUrl = sendFormat.optString("url")
            val previewUrl = previewFormat.optString("url").ifEmpty { gifUrl }
            if (gifUrl.isEmpty() || !gifUrl.startsWith("http", ignoreCase = true)) continue
            if (!seen.add(gifUrl)) continue

            val dims = sendFormat.optJSONArray("dims")
            val width = dims?.optInt(0, 200) ?: 200
            val height = dims?.optInt(1, 200) ?: 200
            if (width <= 0 || height <= 0) continue

            val title = item.optString("content_description").ifEmpty {
                item.optString("title").ifEmpty { query }
            }

            out.add(
                GifResult(
                    id = item.optString("id"),
                    title = title,
                    gifUrl = gifUrl,
                    previewUrl = previewUrl,
                    width = width,
                    height = height
                )
            )
            if (out.size >= 60) break
        }
    }

    fun download(url: String): ByteArray {
        Timber.d("Downloading GIF: %s", url)
        val bytes = getBytes(url, "image/gif,image/*;q=0.8,*/*;q=0.5", MAX_DOWNLOAD_BYTES)
        if (bytes.size < 6) throw IOException("Empty GIF response")
        val header = String(bytes, 0, 6, StandardCharsets.ISO_8859_1)
        if (!header.startsWith("GIF87a") && !header.startsWith("GIF89a")) {
            throw IOException("Response is not a GIF")
        }
        return bytes
    }

    private fun get(url: String, accept: String): String =
        openConnection(url, accept).use { connection ->
            val code = connection.responseCode
            if (code !in 200..299) {
                Timber.w("GIF request failed: HTTP %d for %s", code, url)
                throw IOException("HTTP $code")
            }
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }

    private fun getBytes(url: String, accept: String, maxBytes: Int): ByteArray =
        openConnection(url, accept).use { connection ->
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val contentLength = connection.contentLength.toLong()
            if (contentLength > maxBytes) {
                throw IOException("GIF is too large")
            }
            val output = ByteArrayOutputStream(
                if (contentLength > 0) contentLength.toInt().coerceAtMost(maxBytes) else 32 * 1024
            )
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw IOException("GIF is too large")
                    output.write(buffer, 0, read)
                }
            }
            output.toByteArray()
        }

    private fun openConnection(url: String, accept: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 15_000
        connection.readTimeout = 20_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        return connection
    }

    private inline fun <T> HttpURLConnection.use(block: (HttpURLConnection) -> T): T =
        try {
            block(this)
        } finally {
            disconnect()
        }
}
