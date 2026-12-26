/*
 * Copyright (C) 2025
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.feature.compose

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * Small local store for GIFs the user has favourited or recently attached. Persisted as JSON in
 * SharedPreferences so both lists survive app restarts without adding a Realm schema migration.
 */
object GifStore {
    private const val PREFS_NAME = "majic_gif_store"
    private const val KEY_RECENTS = "recent_gifs"
    private const val KEY_FAVORITES = "favorite_gifs"
    private const val MAX_RECENTS = 24
    private const val MAX_FAVORITES = 100

    fun favorites(context: Context): List<GifResult> =
        read(context, KEY_FAVORITES).distinctBy { it.gifUrl }

    fun recents(context: Context): List<GifResult> =
        read(context, KEY_RECENTS).distinctBy { it.gifUrl }

    fun isFavorite(context: Context, gif: GifResult): Boolean =
        favorites(context).any { it.gifUrl == gif.gifUrl }

    /** Toggles [gif] in favourites and returns true when it was added. */
    fun toggleFavorite(context: Context, gif: GifResult): Boolean {
        val current = favorites(context)
        val wasFavorite = current.any { it.gifUrl == gif.gifUrl }
        val updated = if (wasFavorite) {
            current.filterNot { it.gifUrl == gif.gifUrl }
        } else {
            listOf(gif) + current
        }
        write(context, KEY_FAVORITES, updated.take(MAX_FAVORITES))
        return !wasFavorite
    }

    fun addRecent(context: Context, gif: GifResult) {
        val updated = listOf(gif) + recents(context).filterNot { it.gifUrl == gif.gifUrl }
        write(context, KEY_RECENTS, updated.take(MAX_RECENTS))
    }

    /** Favourites first, then recently sent GIFs that aren't already favourited. */
    fun startupGifs(context: Context): List<GifResult> {
        val favorites = favorites(context)
        val favoriteUrls = favorites.map { it.gifUrl }.toSet()
        return favorites + recents(context).filterNot { it.gifUrl in favoriteUrls }
    }

    private fun read(context: Context, key: String): List<GifResult> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, null)
            ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.toGifResult()
            }
        } catch (e: Exception) {
            Timber.w(e, "Could not read GIF store entry %s", key)
            emptyList()
        }
    }

    private fun write(context: Context, key: String, gifs: List<GifResult>) {
        val array = JSONArray()
        gifs.forEach { array.put(it.toJson()) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, array.toString())
            .apply()
    }

    private fun GifResult.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("gifUrl", gifUrl)
        .put("previewUrl", previewUrl)
        .put("width", width)
        .put("height", height)

    private fun JSONObject.toGifResult(): GifResult? {
        val gifUrl = optString("gifUrl")
        if (gifUrl.isBlank()) return null
        val previewUrl = optString("previewUrl").ifBlank { gifUrl }
        return GifResult(
            id = optString("id"),
            title = optString("title"),
            gifUrl = gifUrl,
            previewUrl = previewUrl,
            width = optInt("width", 200),
            height = optInt("height", 200),
        )
    }
}
