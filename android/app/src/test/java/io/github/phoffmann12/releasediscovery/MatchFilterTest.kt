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
}
