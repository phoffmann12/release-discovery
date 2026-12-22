package io.github.phoffmann12.releasediscovery

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs the real client against a real service instance (tools/api_fixture.py seeds it).
 * Skipped unless RD_TEST_URL is set:  RD_TEST_URL=http://127.0.0.1:8787 gradle test
 */
class ApiTest {
    private val url = System.getenv("RD_TEST_URL") ?: ""
    private val api get() = Api(url, "sekrit")

    @Test fun wrongTokenIsRejected() {
        assumeTrue(url.isNotEmpty())
        try {
            Api(url, "wrong").status(); throw AssertionError("accepted a wrong token")
        } catch (e: ApiException) {
            assertEquals(401, e.status)
        }
    }

    @Test fun statusAndMatches() {
        assumeTrue(url.isNotEmpty())
        val s = api.status()
        assertEquals(listOf("Köln"), s.concertCities)
        assertEquals(3, s.counts["taste"])
        assertEquals(4, s.counts["similar"])
        assertEquals(2, s.counts["untagged"])
        assertEquals(3, s.counts["dropped"])
        val matches = api.matches(MatchFilter(kind = "concert"), 0)
        val slayer = matches.single { it.artists == listOf("Slayer") }
        assertTrue(slayer.isConcert && slayer.isDiscovery && slayer.notified)
        assertEquals(listOf("Metallica"), slayer.sources)
        assertEquals("Köln", slayer.city)
        assertEquals("2099-02-10", slayer.date)
        assertEquals("", slayer.start)
        assertEquals(20, matches.single { it.artists == listOf("Metallica") }.startTime?.hour)
        assertEquals(listOf("Ghost", "Tribulation"), matches.single { it.venue == "Lanxess Arena" }.artists)
        val dortmund = api.matches(MatchFilter(kind = "concert", city = "Dortmund"), 0)
        assertEquals(listOf(listOf("Megadeth")), dortmund.map { it.artists })
        assertTrue(api.matches(MatchFilter(city = "Köln"), 0).all { it.isConcert && it.city == "Köln" })
        val cities = api.cities(MatchFilter())
        assertEquals(listOf("Köln", "Dortmund"), cities.map { it.first })
        assertEquals(matches.size, cities.sumOf { it.second })
        assertEquals(listOf("Dortmund" to 1), api.cities(MatchFilter(match = "discovery")).filter { it.first == "Dortmund" })
        // the next 30 days: only the show 10 days out; a window sorts by date and ignores 2099
        assertEquals(listOf(listOf("Megadeth")), api.matches(MatchFilter(kind = "concert", upcoming = true, within = 30), 0).map { it.artists })
        // strong only: every fixture discovery is similar to just one taste artist, so known ones remain
        val strong = api.matches(MatchFilter(kind = "concert", minSources = 2), 0)
        assertEquals(matches.filter { !it.isDiscovery }.map { it.id }.toSet(), strong.map { it.id }.toSet())
        assertEquals(listOf(listOf("Megadeth")), api.matches(MatchFilter(kind = "concert", minSources = 1, within = 30), 0).map { it.artists })
        assertEquals(1, api.cities(MatchFilter(within = 30)).single().second)
        val upcoming = api.matches(MatchFilter(match = "known", upcoming = true), 0)
        assertEquals(listOf("2099-01-01", "2099-01-05", "2099-01-20", "2099-02-14", "2099-03-05"), upcoming.map { it.date })
        val demo = api.matches(MatchFilter(kind = "release"), 0).single { it.type == "Demo" }
        assertEquals("Raw Black Metal", demo.genre)
        assertTrue(!demo.isConcert && !demo.isDiscovery)
        assertTrue(api.log().any { "genre gate" in it })
    }

    @Test fun announcedSince() {
        assumeTrue(url.isNotEmpty())
        val all = api.matchesSince("2000-01-01T00:00:00+00:00")
        assertTrue(all.isNotEmpty() && all.all { it.notified && it.notifiedAt.isNotEmpty() })
        assertEquals(all.map { it.notifiedAt }.sorted(), all.map { it.notifiedAt })
        assertEquals(emptyList<MatchItem>(), api.matchesSince(all.last().notifiedAt))
        assertTrue(api.status().now > all.last().notifiedAt)
        assertTrue(api.matches(MatchFilter(), 0).any { !it.notified && it.notifiedAt.isEmpty() })
    }

    @Test fun favoritesSearchSpotifyAndHiding() {
        assumeTrue(url.isNotEmpty())
        val s = api.status()
        assertEquals(1, s.counts["favorites"])
        // the fixture's token may write playlists: Metallica (MA) and Ghost (Spotify) fill it
        assertEquals(Playlist(true, "https://open.spotify.com/playlist/pl1", 4, 2, false), s.playlist)
        assertEquals("", s.spotifyError)
        // Ghost is the Favorite artist: its concert and its release, nothing else
        val fav = api.matches(MatchFilter(match = "favorite"), 0)
        assertEquals(setOf("Ghost live in Köln", "Ghost – Skeletá Live", "Ghost – Lachryma"), fav.map { it.title }.toSet())
        assertTrue(fav.all { it.favorite && !it.isDiscovery })
        assertEquals(mapOf("Ghost" to "sp-ghost", "Tribulation" to "sp-tribulation"), fav.single { it.isConcert }.spotify)
        assertEquals(mapOf("Megadeth" to "sp-megadeth"),
            api.matches(MatchFilter(kind = "concert", within = 30, upcoming = true), 0).single().spotify)
        assertTrue(api.artists("taste", "", "ghost", 0).artists.single().favorite)
        // search: a support act, a venue, an umlaut-free spelling of a city
        assertEquals(setOf("Ghost live in Köln", "Tribulation – Hamartia II"), api.matches(MatchFilter(query = "tribul"), 0).map { it.title }.toSet())
        assertEquals(listOf("Megadeth live in Dortmund"), api.matches(MatchFilter(query = "Westfalen"), 0).map { it.title })
        assertTrue(api.matches(MatchFilter(query = "koln", kind = "concert"), 0).isNotEmpty())
        // hiding: out of the list and the city counts, into the hidden list, and back
        val slayer = api.matches(MatchFilter(kind = "concert"), 0).single { it.artists == listOf("Slayer") }
        val köln = api.cities(MatchFilter()).toMap()["Köln"]!!
        api.hide(slayer.id, true)
        try {
            assertTrue(api.matches(MatchFilter(kind = "concert"), 0).none { it.id == slayer.id })
            assertEquals(köln - 1, api.cities(MatchFilter()).toMap()["Köln"])
            assertEquals(listOf(slayer.id), api.matches(MatchFilter(hidden = true), 0).map { it.id })
            assertTrue(api.matches(MatchFilter(hidden = true), 0).single().hidden)
        } finally {
            api.hide(slayer.id, false)
        }
        assertTrue(api.matches(MatchFilter(kind = "concert"), 0).any { it.id == slayer.id })
        try {
            api.hide("nope", true); throw AssertionError("hid a match that does not exist")
        } catch (e: ApiException) {
            assertEquals(404, e.status)
        }
    }

    @Test fun blockingTakesMatchesAway() {
        assumeTrue(url.isNotEmpty())
        fun concerts() = api.matches(MatchFilter(kind = "concert"), 0).map { it.artists }
        val köln = api.cities(MatchFilter()).toMap()["Köln"]!!
        try {
            // Slayer's show was matched on Slayer alone: blocked, it leaves the list and the counts
            api.setOverride("Slayer", "block")
            assertTrue(listOf("Slayer") !in concerts())
            assertEquals(köln - 1, api.cities(MatchFilter()).toMap()["Köln"])
            // a blocked support act doesn't take away a show whose headliner still matches
            api.setOverride("Tribulation", "block")
            assertTrue(listOf("Ghost", "Tribulation") in concerts())
        } finally {
            api.setOverride("Slayer", null)
            api.setOverride("Tribulation", null)
        }
        assertTrue(listOf("Slayer") in concerts())
    }

    @Test fun artistsAndOverrides() {
        assumeTrue(url.isNotEmpty())
        val dropped = api.artists("", "drop", "swift", 0)
        assertEquals(3, api.artists("", "drop", "", 0).total)
        assertEquals(1, dropped.total)
        assertEquals("Taylor Swift", dropped.artists[0].name)
        assertEquals(listOf("pop", "country", "pop rock"), dropped.artists[0].tags)
        assertEquals(null, dropped.artists[0].override)
        assertEquals(listOf(Override("Taylor Swift", "block")), api.setOverride("Taylor Swift", "block"))
        assertEquals("block", api.artists("", "", "taylor", 0).artists.single().override)
        assertEquals(emptyList<Override>(), api.setOverride("Taylor Swift", null))
    }

    @Test fun settingsRoundTrip() {
        assumeTrue(url.isNotEmpty())
        val before = api.settings()
        assertEquals("all", before.values.notifyFilter)
        assertTrue(before.values.releasePlaylist)
        val edited = before.values.copy(genreMinWeight = 45, concertCities = listOf("Köln", "Essen"), scoreMin = 0.7,
            notifyFilter = "favorites", releasePlaylist = false)
        val changes = edited.diff(before.values)
        val keys = setOf("genre_min_weight", "concert_cities", "score_min", "notify_filter", "release_playlist")
        assertEquals(keys, changes.keys().asSequence().toSet())
        val after = api.saveSettings(changes)
        assertEquals(edited, after.values)
        assertEquals(keys, after.overridden)
        try {
            api.saveSettings(JSONObject().put("notify_filter", "loud")); throw AssertionError("accepted loud")
        } catch (e: ApiException) {
            assertEquals(400, e.status)
        }
        assertEquals(before.defaults, after.defaults)
        try {
            api.saveSettings(JSONObject().put("genre_min_weight", 500)); throw AssertionError("accepted 500")
        } catch (e: ApiException) {
            assertEquals(400, e.status)
        }
        assertEquals(before.defaults, api.resetSettings(after.overridden).values)
    }
}
