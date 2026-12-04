package com.tensei.ytxtube

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Credentials rejected by the server (auth=0) — distinct from network failures. */
class XtreamAuthException : IOException("AUTH")

/** Xtream category (used for live, movies and series). */
data class XtCategory(val id: String, val name: String)

/** Live channel from get_live_streams. */
data class XtLive(
    val id: String,
    val name: String,
    val icon: String?,
    val categoryId: String,
)

/** VOD movie from get_vod_streams. */
data class XtMovie(
    val id: String,
    val name: String,
    val icon: String?,
    val categoryId: String,
    val extension: String,
    val rating: String?,
    val added: Long?,
)

/** Series entry from get_series. */
data class XtSeries(
    val id: String,
    val name: String,
    val cover: String?,
    val categoryId: String,
    val plot: String?,
    val rating: String?,
    val genre: String?,
)

/** One episode of a series. */
data class XtEpisode(
    val id: String,
    val title: String,
    val season: Int,
    val number: Int,
    val extension: String,
    val image: String?,
    val durationSecs: Long?,
    val plot: String?,
)

/** Result of get_series_info. */
data class XtSeriesInfo(
    val seasons: List<Int>,
    val episodes: Map<Int, List<XtEpisode>>,
)

/** Short EPG entry for a live channel from get_short_epg. */
data class XtEpgItem(
    val title: String,
    val startTimestampMs: Long,
    val stopTimestampMs: Long,
    val description: String? = null,
)

/**
 * Minimal Xtream Codes API client for مرناة.
 *
 * All three Xtream branches are supported:
 *  - live:      get_live_categories / get_live_streams  → {dns}/live/u/p/{id}.ts
 *  - movies:    get_vod_categories  / get_vod_streams   → {dns}/movie/u/p/{id}.{ext}
 *  - series:    get_series_categories/get_series/get_series_info → {dns}/series/u/p/{id}.{ext}
 */
class XtreamClient(
    private val dns: String,
    private val username: String,
    private val password: String,
    private val cacheDir: File? = null,
) {

    private val base = MirnahCodes.normalizeDns(dns)
    private val fp = MirnahCache.fingerprint(dns, username, password)
    val fingerprint: String get() = fp
    private val epgCache = ConcurrentHashMap<String, Pair<Long, List<XtEpgItem>>>()

    /** Verify credentials; throws [XtreamAuthException] when rejected. */
    suspend fun checkAuth() {
        val root = jsonGet(null).let { runCatching { JSONObject(it) }.getOrElse { throw IOException("BADRESPONSE") } }
        val userInfo = root.optJSONObject("user_info")
        val auth = userInfo?.optString("auth", "0") == "1"
        if (!auth) throw XtreamAuthException()
    }

    suspend fun liveCategories(fresh: Boolean = false): List<XtCategory> = categories("get_live_categories", fresh = fresh)
    suspend fun vodCategories(fresh: Boolean = false): List<XtCategory> = categories("get_vod_categories", fresh = fresh)
    suspend fun seriesCategories(fresh: Boolean = false): List<XtCategory> = categories("get_series_categories", fresh = fresh)

    /** Channels of one category (category_id filter) — avoids multi-MB full dumps. */
    suspend fun liveStreams(categoryId: String?, fresh: Boolean = false): List<XtLive> = withContext(Dispatchers.IO) {
        val arr = arrayGet(
            "get_live_streams",
            categoryId?.takeIf { it.isNotBlank() }?.let { mapOf("category_id" to it) } ?: emptyMap(),
            fresh,
        )
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("stream_id")
            if (id.isBlank()) null else XtLive(
                id = id,
                name = clean(o.optString("name")),
                icon = MirnahCodes.opt(o, "stream_icon", "icon"),
                categoryId = o.optString("category_id"),
            )
        }
    }

    /** Movies of one category (category_id filter) — avoids multi-MB full dumps. */
    suspend fun vodStreams(categoryId: String?, fresh: Boolean = false): List<XtMovie> = withContext(Dispatchers.IO) {
        val arr = arrayGet(
            "get_vod_streams",
            categoryId?.takeIf { it.isNotBlank() }?.let { mapOf("category_id" to it) } ?: emptyMap(),
            fresh,
        )
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("stream_id")
            if (id.isBlank()) null else XtMovie(
                id = id,
                name = clean(o.optString("name")),
                icon = MirnahCodes.opt(o, "stream_icon", "cover_big", "movie_image"),
                categoryId = o.optString("category_id"),
                extension = o.optString("container_extension", "mp4").ifBlank { "mp4" },
                rating = o.optString("rating", "").takeIf { it.isNotBlank() && it != "0" && it != "0.0" },
                added = o.optString("added").toLongOrNull(),
            )
        }
    }

    /** Series of one category (category_id filter) — avoids multi-MB full dumps. */
    suspend fun series(categoryId: String?, fresh: Boolean = false): List<XtSeries> = withContext(Dispatchers.IO) {
        val arr = arrayGet(
            "get_series",
            categoryId?.takeIf { it.isNotBlank() }?.let { mapOf("category_id" to it) } ?: emptyMap(),
            fresh,
        )
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("series_id")
            if (id.isBlank()) null else XtSeries(
                id = id,
                name = clean(o.optString("name")),
                cover = MirnahCodes.opt(o, "cover", "stream_icon"),
                categoryId = o.optString("category_id"),
                plot = o.optString("plot", "").takeIf { it.isNotBlank() },
                rating = o.optString("rating", "").takeIf { it.isNotBlank() && it != "0" && it != "0.0" },
                genre = o.optString("genre", "").takeIf { it.isNotBlank() },
            )
        }
    }

    suspend fun seriesInfo(seriesId: String, fresh: Boolean = false): XtSeriesInfo = withContext(Dispatchers.IO) {
        val text = jsonGet("get_series_info", mapOf("series_id" to seriesId), fresh)
        val root = runCatching { JSONObject(text) }.getOrElse { throw IOException("BADRESPONSE") }
        val episodesJson = root.optJSONObject("episodes")
        val grouped = linkedMapOf<Int, MutableList<XtEpisode>>()
        if (episodesJson != null) {
            val keys = episodesJson.keys().asSequence().toList()
            for (key in keys) {
                val season = key.toIntOrNull() ?: continue
                val arr = episodesJson.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank()) continue
                    val info = o.optJSONObject("info")
                    val seasonNum = o.optInt("season", season)
                    grouped.getOrPut(seasonNum) { mutableListOf() }.add(
                        XtEpisode(
                            id = id,
                            title = clean(o.optString("title")),
                            season = seasonNum,
                            number = o.optInt("episode_num", 0),
                            extension = o.optString("container_extension", "mp4").ifBlank { "mp4" },
                            image = info?.let { MirnahCodes.opt(it, "movie_image", "cover_big") },
                            durationSecs = info?.optLong("duration_secs", 0L)?.takeIf { it > 0 },
                            plot = info?.optString("plot", "")?.takeIf { it.isNotBlank() },
                        )
                    )
                }
            }
        }
        grouped.values.forEach { it.sortBy { e -> e.number } }
        XtSeriesInfo(seasons = grouped.keys.sorted(), episodes = grouped)
    }

    /** Fetch upcoming/current EPG entries for a live channel (5-minute in-memory cache). */
    suspend fun shortEpg(streamId: String, limit: Int = 2): List<XtEpgItem> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        epgCache[streamId]?.let { (ts, items) ->
            if (now - ts < 5 * 60_000L) return@withContext items
        }
        val parsed = runCatching {
            val builder = "$base/player_api.php".toHttpUrlOrNull()?.newBuilder() ?: return@runCatching emptyList()
            builder.addQueryParameter("username", username)
            builder.addQueryParameter("password", password)
            builder.addQueryParameter("action", "get_short_epg")
            builder.addQueryParameter("stream_id", streamId)
            builder.addQueryParameter("limit", limit.toString())
            val req = Request.Builder().url(builder.build()).header("User-Agent", Net.USER_AGENT).build()
            val body = Net.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching emptyList()
                resp.body?.string().orEmpty()
            }
            val arr = JSONObject(body).optJSONArray("epg_listings") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val rawTitle = o.optString("title").trim()
                if (rawTitle.isBlank()) return@mapNotNull null
                val title = decodeEpgText(rawTitle).ifBlank { return@mapNotNull null }
                val startSec = o.optString("start_timestamp").toLongOrNull()
                    ?: o.optLong("start_timestamp", 0L)
                val stopSec = o.optString("stop_timestamp").toLongOrNull()
                    ?: o.optLong("stop_timestamp", 0L)
                val desc = o.optString("description", "").takeIf { it.isNotBlank() }?.let(::decodeEpgText)
                XtEpgItem(
                    title = clean(title),
                    startTimestampMs = if (startSec > 0) startSec * 1000L else 0L,
                    stopTimestampMs = if (stopSec > 0) stopSec * 1000L else 0L,
                    description = desc?.takeIf { it.isNotBlank() },
                )
            }.sortedBy { it.startTimestampMs }
        }.getOrDefault(emptyList())
        epgCache[streamId] = now to parsed
        parsed
    }

    private fun decodeEpgText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val looksBase64 = trimmed.length >= 4 &&
            trimmed.length % 4 == 0 &&
            trimmed.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
        if (!looksBase64) return trimmed
        val decoded = runCatching {
            String(Base64.decode(trimmed, Base64.DEFAULT), Charsets.UTF_8).trim()
        }.getOrNull() ?: return trimmed
        val valid = decoded.isNotBlank() &&
            decoded.none { it == '\uFFFD' || (it.code in 0..31 && it != '\n' && it != '\r' && it != '\t') }
        return if (valid) decoded else trimmed
    }

    // ---- stream URLs ------------------------------------------------------

    /** Cheap API url used only to prewarm DNS+TCP to the IPTV host before playback. */
    fun prewarmUrl(): String = "$base/player_api.php?username=$username&password=$password"

    /** Full player_api url for an action (used by the bulk downloader). */
    fun apiUrl(action: String): String {
        val builder = "$base/player_api.php".toHttpUrlOrNull()?.newBuilder() ?: return ""
        builder.addQueryParameter("username", username)
        builder.addQueryParameter("password", password)
        builder.addQueryParameter("action", action)
        return builder.build().toString()
    }

    /** Live channels on this server are MPEG-TS (m3u8 is rejected with 403). */
    fun liveUrl(streamId: String, extension: String = "ts"): String =
        "$base/live/$username/$password/$streamId.$extension"

    fun movieUrl(streamId: String, extension: String): String =
        "$base/movie/$username/$password/$streamId.$extension"

    fun episodeUrl(episodeId: String, extension: String): String =
        "$base/series/$username/$password/$episodeId.$extension"

    // ---- plumbing ---------------------------------------------------------

    private suspend fun categories(action: String, fresh: Boolean = false): List<XtCategory> = withContext(Dispatchers.IO) {
        val arr = arrayGet(action, fresh = fresh)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("category_id")
            if (id.isBlank()) null else XtCategory(id = id, name = clean(o.optString("category_name")))
        }
    }

    private suspend fun arrayGet(action: String, params: Map<String, String> = emptyMap(), fresh: Boolean = false): JSONArray {
        val text = jsonGet(action, params, fresh)
        val trimmed = text.trim()
        if (!trimmed.startsWith("[")) {
            // Some servers answer errors as {"status":"Failed"...}
            throw IOException("BADRESPONSE")
        }
        return runCatching { JSONArray(trimmed) }.getOrElse { throw IOException("BADRESPONSE") }
    }

    /**
     * GET a player_api response. [action] == null (auth check) is always live;
     * every other response is cached to a .txt file under [cacheDir] and served
     * from disk while fresh ([MirnahCache.MAX_AGE_MS]) — so reopening the app
     * never re-downloads the same data. On network failure any cached copy,
     * even a stale one, is used before giving up.
     */
    private suspend fun jsonGet(
        action: String?,
        params: Map<String, String> = emptyMap(),
        fresh: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        val cacheKey = action?.let { MirnahCache.key(it, params) }
        if (!fresh && cacheKey != null && cacheDir != null) {
            MirnahCache.read(cacheDir, cacheKey, fp)?.let { return@withContext it.body }
        }
        val builder = "$base/player_api.php".toHttpUrlOrNull()?.newBuilder()
            ?: throw IOException("BADDNS")
        builder.addQueryParameter("username", username)
        builder.addQueryParameter("password", password)
        if (action != null) builder.addQueryParameter("action", action)
        params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        val request = Request.Builder()
            .url(builder.build())
            .header("User-Agent", Net.USER_AGENT)
            .build()
        val text = try {
            Net.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP${response.code}")
                response.body?.string() ?: throw IOException("BADRESPONSE")
            }
        } catch (e: IOException) {
            if (cacheKey != null && cacheDir != null) {
                MirnahCache.read(cacheDir, cacheKey, fp, maxAgeMs = Long.MAX_VALUE)
                    ?.let { return@withContext it.body }
            }
            throw e
        }
        if (cacheKey != null && cacheDir != null && text.isNotBlank()) {
            MirnahCache.write(cacheDir, cacheKey, fp, text)
        }
        text
    }

    private companion object {
        /** Tidy IPTV names: collapse blank runs and trim pipe/space noise. */
        fun clean(raw: String): String = raw
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim(' ', '|')
            .ifBlank { raw.trim() }
    }
}
