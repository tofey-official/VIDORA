package com.tensei.ytxtube

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import java.util.Locale

enum class MirnahItemKind(val prefix: String) {
    LIVE("live"),
    VOD("vod"),
    SERIES("ser"),
}

/**
 * Persists Mirnah favorites (live/vod/series) and recently-played item keys per code,
 * backed by SharedPreferences and a Compose snapshot counter for instant UI updates.
 */
object MirnahLibraryStore {
    private const val PREFS = "mirnah_library"
    private const val MAX_RECENT = 24

    var revision by mutableIntStateOf(0)
        private set

    fun itemKey(kind: MirnahItemKind, id: String): String = "${kind.prefix}:$id"

    private fun codeKey(code: String): String =
        code.trim().uppercase(Locale.ROOT).ifBlank { "DEFAULT" }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun readList(context: Context, key: String): List<String> {
        val raw = prefs(context).getString(key, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    private fun writeList(context: Context, key: String, items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        prefs(context).edit().putString(key, arr.toString()).apply()
        revision++
    }

    fun favoriteKeys(context: Context, code: String): Set<String> {
        @Suppress("UNUSED_VARIABLE")
        val tick = revision
        return readList(context, "fav_${codeKey(code)}").toSet()
    }

    fun isFavorite(context: Context, code: String, kind: MirnahItemKind, id: String): Boolean =
        itemKey(kind, id) in favoriteKeys(context, code)

    fun toggleFavorite(context: Context, code: String, kind: MirnahItemKind, id: String): Boolean {
        val storeKey = "fav_${codeKey(code)}"
        val k = itemKey(kind, id)
        val list = readList(context, storeKey).toMutableList()
        val added = if (k in list) {
            list.removeAll { it == k }
            false
        } else {
            list.add(0, k)
            true
        }
        writeList(context, storeKey, list)
        return added
    }

    fun recentKeys(context: Context, code: String): List<String> {
        @Suppress("UNUSED_VARIABLE")
        val tick = revision
        return readList(context, "rec_${codeKey(code)}")
    }

    fun recordRecent(context: Context, code: String, kind: MirnahItemKind, id: String) {
        val storeKey = "rec_${codeKey(code)}"
        val k = itemKey(kind, id)
        val list = readList(context, storeKey).filterNot { it == k }.toMutableList()
        list.add(0, k)
        if (list.size > MAX_RECENT) {
            writeList(context, storeKey, list.take(MAX_RECENT))
        } else {
            writeList(context, storeKey, list)
        }
    }
}
