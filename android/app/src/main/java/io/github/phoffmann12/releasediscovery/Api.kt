package io.github.phoffmann12.releasediscovery

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** A non-2xx answer from the service; [message] is its own error text. */
class ApiException(val status: Int, message: String) : Exception(message)

data class MatchItem(
    val id: String, val kind: String, val match: String, val title: String, val date: String,
    val url: String, val notified: Boolean, val seen: String,
    /** When the service announced it; empty for silently seeded items. */
    val notifiedAt: String,
    /** Bands of a release or acts of a concert — the names an override would apply to. */
    val artists: List<String>,
    val type: String, val genre: String, val city: String, val venue: String,
    val sources: List<String>,
    /** By a Favorite artist: one of the user's Spotify top artists. */
    val favorite: Boolean,
    /** Spotify artist ids of [artists], where the service knows them. */
    val spotify: Map<String, String>,
    val hidden: Boolean,
    /** A concert's start as Eventim gives it (ISO with offset); empty when Eventim has no time. */
    val start: String = "",
) {
    val isConcert get() = kind == "concert"
    val isDiscovery get() = match == "discovery"

    /** The start time of a concert, when Eventim knows it. */
    val startTime: OffsetDateTime? get() = try { OffsetDateTime.parse(start) } catch (e: Exception) { null }
}

/** How long a concert entry in the calendar lasts: Eventim gives the start, never the end. */
const val CONCERT_HOURS = 3L

/** Without a start time the calendar entry is the evening of the concert day, 19–20 h. */
const val FALLBACK_HOUR = 19

/** A concert's calendar entry as epoch millis (begin, end): its real start for [CONCERT_HOURS],
 *  else 19–20 h on its day in [zone]. Null when the date is unreadable. */
fun calendarSpan(item: MatchItem, zone: ZoneId): Pair<Long, Long>? {
    item.startTime?.let { s ->
        val begin = s.toInstant().toEpochMilli()
        return begin to begin + CONCERT_HOURS * 3600_000
    }
    val day = try { LocalDate.parse(item.date) } catch (e: Exception) { return null }
    val begin = day.atTime(FALLBACK_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
    return begin to begin + 3600_000
}

/**
 * What the match list shows. Empty strings and zeros mean "no restriction".
 * [upcoming]: dated items from today on, soonest first — instead of newest-seen first.
 * [city]: only concerts in that city (as the concert carries it, see [Api.cities]).
 * [within]: dated from today to that many days ahead.
 * [minSources]: known matches, plus discoveries similar to at least that many of the user's artists.
 * [match]: "known", "discovery", or "favorite" (known, by a Favorite artist).
 * [query]: artist, title, venue, city or album contains it. [hidden]: only the hidden matches.
 */
data class MatchFilter(
    val kind: String = "", val match: String = "", val upcoming: Boolean = false,
    val city: String = "", val within: Int = 0, val minSources: Int = 0,
    val query: String = "", val hidden: Boolean = false,
) {
    /**
     * Switch the kind chip to [to] ("" = both). Concerts are about what's coming, so
     * switching to them sorts by date; switching away goes back to newest-found first.
     */
    fun withKind(to: String): MatchFilter = when {
        to == kind -> this
        to == "concert" -> copy(kind = to, upcoming = true)
        kind == "concert" -> copy(kind = to, upcoming = false, within = 0)
        else -> copy(kind = to)
    }

    /** The chips, to remember between app starts; a search and the hidden list are left out. */
    fun toJson(): String = JSONObject()
        .put("kind", kind).put("match", match).put("upcoming", upcoming)
        .put("city", city).put("within", within).put("min_sources", minSources)
        .toString()

    companion object {
        /** What [toJson] wrote; anything unreadable gives the unfiltered list. */
        fun fromJson(text: String?): MatchFilter = try {
            val o = JSONObject(text ?: "")
            MatchFilter(
                o.optString("kind"), o.optString("match"), o.optBoolean("upcoming"),
                o.optString("city"), o.optInt("within"), o.optInt("min_sources"),
            )
        } catch (e: JSONException) {
            MatchFilter()
        }
    }
}

/** The Release playlist on Spotify (ADR-0017); [needsAuth]: the service must be re-authorized first. */
data class Playlist(val enabled: Boolean, val url: String, val tracks: Int, val releases: Int, val needsAuth: Boolean)

data class Status(
    /** The service's clock — cursors are compared against its timestamps, not the phone's. */
    val now: String,
    val running: Boolean, val nextScan: String, val lastCycle: String, val tasteRefreshed: String,
    val lastError: String, val concertLastError: String, val spotifyReauthNeeded: Boolean,
    val lastLog: String, val releasesEnabled: Boolean, val concertCities: List<String>,
    val genreFilter: Boolean, val counts: Map<String, Int>,
    val playlist: Playlist?, val spotifyError: String,
)

data class Artist(
    val name: String, val role: String, val verdict: String, val sources: List<String>,
    val tags: List<String>, val override: String?,
    /** One of the user's Spotify top artists (ADR-0014). */
    val favorite: Boolean,
)

data class ArtistPage(val total: Int, val artists: List<Artist>)

data class Override(val name: String, val mode: String)

data class SettingsValues(
    val releasesEnabled: Boolean, val leadDays: Int,
    val concertCities: List<String>, val concertLookahead: Int,
    val genreFilter: Boolean, val genreAllow: List<String>, val genreBlock: List<String>,
    val genreLookalike: List<String>, val genreMinWeight: Int,
    val scoreMin: Double, val consensus: Int, val consensusScoreMin: Double,
    /** "all", "strong" or "favorites": which new matches are announced. */
    val notifyFilter: String, val releasePlaylist: Boolean,
) {
    private fun asMap(): Map<String, Any> = mapOf(
        "releases_enabled" to releasesEnabled, "lead_days" to leadDays,
        "concert_cities" to concertCities, "concert_lookahead" to concertLookahead,
        "genre_filter" to genreFilter, "genre_allow" to genreAllow, "genre_block" to genreBlock,
        "genre_lookalike" to genreLookalike, "genre_min_weight" to genreMinWeight,
        "score_min" to scoreMin, "consensus" to consensus, "consensus_score_min" to consensusScoreMin,
        "notify_filter" to notifyFilter, "release_playlist" to releasePlaylist,
    )

    /** Only what differs from [saved] — the service keeps env defaults for everything else. */
    fun diff(saved: SettingsValues): JSONObject {
        val old = saved.asMap()
        val out = JSONObject()
        for ((k, v) in asMap()) if (v != old[k]) out.put(k, if (v is List<*>) JSONArray(v) else v)
        return out
    }

    companion object {
        fun from(o: JSONObject) = SettingsValues(
            o.getBoolean("releases_enabled"), o.getInt("lead_days"),
            o.getJSONArray("concert_cities").strings(), o.getInt("concert_lookahead"),
            o.getBoolean("genre_filter"), o.getJSONArray("genre_allow").strings(),
            o.getJSONArray("genre_block").strings(), o.getJSONArray("genre_lookalike").strings(),
            o.getInt("genre_min_weight"), o.getDouble("score_min"), o.getInt("consensus"),
            o.getDouble("consensus_score_min"),
            o.optString("notify_filter", "all"), o.optBoolean("release_playlist", true),
        )
    }
}

data class SettingsState(val values: SettingsValues, val defaults: SettingsValues, val overridden: Set<String>)

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { getString(it) }

private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

/** Blocking client for the service's companion API. Call it off the main thread. */
class Api(baseUrl: String, private val token: String) {
    private val base = baseUrl.trim().trimEnd('/').let {
        if (it.startsWith("http://") || it.startsWith("https://")) it else "http://$it"
    }

    private fun request(method: String, path: String, body: JSONObject? = null): JSONObject {
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Authorization", "Bearer ${token.trim()}")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try { JSONObject(text) } catch (e: JSONException) { JSONObject() }
            if (status !in 200..299) throw ApiException(status, json.optString("error", "HTTP $status"))
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun query(vararg pairs: Pair<String, Any?>): String =
        pairs.filter { it.second != null && it.second.toString().isNotEmpty() }
            .joinToString("&") { "${it.first}=${URLEncoder.encode(it.second.toString(), "UTF-8")}" }
            .let { if (it.isEmpty()) "" else "?$it" }

    fun status(): Status {
        val o = request("GET", "/api/status")
        val c = o.getJSONObject("counts")
        return Status(
            o.str("now"), o.getBoolean("running"), o.str("next_scan"), o.str("last_cycle"), o.str("taste_refreshed"),
            o.str("last_error"), o.str("concert_last_error"), o.optBoolean("spotify_reauth_needed"),
            o.str("last_log"), o.getBoolean("releases_enabled"), o.getJSONArray("concert_cities").strings(),
            o.getBoolean("genre_filter"), c.keys().asSequence().associateWith { c.getInt(it) },
            o.optJSONObject("playlist")?.let {
                Playlist(it.optBoolean("enabled"), it.str("url"), it.optInt("tracks"), it.optInt("releases"), it.optBoolean("needs_auth"))
            },
            o.str("spotify_error"),
        )
    }

    /** The query part a [MatchFilter] shares between the match list and the city counts. */
    private fun MatchFilter.params(): Array<Pair<String, Any?>> = arrayOf(
        "kind" to kind, "match" to match, "order" to if (upcoming) "date" else "seen",
        "within" to within.takeIf { it > 0 }, "min_sources" to minSources.takeIf { it > 0 },
        "q" to query.trim(), "hidden" to if (hidden) 1 else null,
    )

    fun matches(filter: MatchFilter, offset: Int, limit: Int = 50): List<MatchItem> =
        matchList("/api/matches" + query(*filter.params(), "city" to filter.city, "offset" to offset, "limit" to limit))

    /** Concert cities with their number of matches under the rest of [filter], most first. */
    fun cities(filter: MatchFilter): List<Pair<String, Int>> {
        val a = request("GET", "/api/cities" + query(*filter.copy(kind = "concert").params())).getJSONArray("cities")
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("city") to o.getInt("count") } }
    }

    /** What the service announced after [since] (a `notified_at`), oldest first. */
    fun matchesSince(since: String): List<MatchItem> = matchList("/api/matches" + query("since" to since, "limit" to 200))

    private fun matchList(path: String): List<MatchItem> {
        val items = request("GET", path).getJSONArray("items")
        return (0 until items.length()).map { i ->
            val o = items.getJSONObject(i)
            MatchItem(
                o.getString("id"), o.getString("kind"), o.getString("match"), o.getString("title"),
                o.str("date"), o.str("url"), o.optBoolean("notified"), o.str("seen"), o.str("notified_at"),
                (o.optJSONArray("bands") ?: o.optJSONArray("acts")).strings(),
                o.str("type"), o.str("genre"), o.str("city"), o.str("venue"),
                o.optJSONArray("sources").strings(), o.optBoolean("favorite"),
                o.optJSONObject("spotify")?.let { s -> s.keys().asSequence().associateWith { s.getString(it) } } ?: emptyMap(),
                o.optBoolean("hidden"),
                o.str("start"),
            )
        }
    }

    private fun settingsState(o: JSONObject) = SettingsState(
        SettingsValues.from(o.getJSONObject("values")), SettingsValues.from(o.getJSONObject("defaults")),
        o.getJSONArray("overridden").strings().toSet(),
    )

    fun settings(): SettingsState = settingsState(request("GET", "/api/settings"))

    fun saveSettings(changes: JSONObject): SettingsState = settingsState(request("PUT", "/api/settings", changes))

    /** Back to the env defaults of the container for every key the app has overridden. */
    fun resetSettings(keys: Set<String>): SettingsState =
        saveSettings(JSONObject().apply { keys.forEach { put(it, JSONObject.NULL) } })

    fun artists(role: String, verdict: String, q: String, offset: Int, limit: Int = 100): ArtistPage {
        val o = request("GET", "/api/artists" + query(
            "role" to role, "verdict" to verdict, "q" to q, "offset" to offset, "limit" to limit))
        val list = o.getJSONArray("artists")
        return ArtistPage(o.getInt("total"), (0 until list.length()).map { i ->
            val a = list.getJSONObject(i)
            Artist(
                a.getString("name"), a.getString("role"), a.getString("verdict"),
                a.optJSONArray("sources").strings(), a.optJSONArray("tags").strings(),
                a.str("override").ifEmpty { null }, a.optBoolean("favorite"),
            )
        })
    }

    private fun overrideList(o: JSONObject): List<Override> {
        val list = o.getJSONArray("overrides")
        return (0 until list.length()).map { i ->
            list.getJSONObject(i).let { Override(it.getString("name"), it.getString("mode")) }
        }
    }

    fun overrides(): List<Override> = overrideList(request("GET", "/api/overrides"))

    /** [mode]: "allow", "block", or null to go back to the automatic verdict. */
    fun setOverride(name: String, mode: String?): List<Override> = overrideList(
        request("PUT", "/api/override", JSONObject().put("name", name).put("mode", mode ?: JSONObject.NULL)))

    /** Hides a match from the list, or shows it again. */
    fun hide(id: String, hidden: Boolean) {
        request("PUT", "/api/hide", JSONObject().put("id", id).put("hidden", hidden))
    }

    fun scan(refreshTaste: Boolean) {
        request("POST", "/api/scan", JSONObject().put("refresh", refreshTaste))
    }

    fun log(): List<String> = request("GET", "/api/log").getJSONArray("lines").strings()
}
