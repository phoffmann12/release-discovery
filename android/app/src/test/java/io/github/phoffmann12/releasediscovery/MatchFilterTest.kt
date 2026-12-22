package io.github.phoffmann12.releasediscovery

import org.junit.Assert.assertEquals
import org.junit.Test

/** Remembering the chips between app starts; runs without a server. */
class MatchFilterTest {
    @Test fun chipsSurviveARoundTrip() {
        val f = MatchFilter(kind = "concert", match = "favorite", upcoming = true, city = "Köln", within = 90, minSources = 3)
        assertEquals(f, MatchFilter.fromJson(f.toJson()))
    }

    @Test fun searchAndHiddenListAreNotRemembered() {
        val f = MatchFilter(kind = "release", query = "ghost", hidden = true)
        assertEquals(MatchFilter(kind = "release"), MatchFilter.fromJson(f.toJson()))
    }

    @Test fun nothingOrGarbageGivesTheUnfilteredList() {
        assertEquals(MatchFilter(), MatchFilter.fromJson(null))
        assertEquals(MatchFilter(), MatchFilter.fromJson("not json"))
        assertEquals(MatchFilter(kind = "concert"), MatchFilter.fromJson("""{"kind":"concert","future_key":1}"""))
    }

    @Test fun concertsSortByDateUnlessChangedByHand() {
        val concerts = MatchFilter(match = "known").withKind("concert")
        assertEquals(MatchFilter(kind = "concert", match = "known", upcoming = true), concerts)
        // switched off by hand, it stays off while on concerts
        val byHand = concerts.copy(upcoming = false)
        assertEquals(byHand, byHand.withKind("concert"))
        // leaving concerts goes back to newest-found first, windows included
        assertEquals(MatchFilter(kind = "release", match = "known"), concerts.copy(within = 30).withKind("release"))
        assertEquals(MatchFilter(match = "known"), concerts.withKind(""))
        // releases sorted by date by hand stay that way when switching between them and all
        assertEquals(MatchFilter(upcoming = true), MatchFilter(kind = "release", upcoming = true).withKind(""))
    }

    @Test fun manyNewMatchesGetOneTitle() {
        fun item(kind: String) = MatchItem("x", kind, "known", "t", "", "", true, "", "", listOf(), "", "", "", "",
            listOf(), false, mapOf(), false)
        assertEquals("4 neue Releases", bundleTitle(List(4) { item("release") }))
        assertEquals("5 neue Konzerte", bundleTitle(List(5) { item("concert") }))
        assertEquals("3 neue Releases, 1 neues Konzert", bundleTitle(List(3) { item("release") } + item("concert")))
    }
}
