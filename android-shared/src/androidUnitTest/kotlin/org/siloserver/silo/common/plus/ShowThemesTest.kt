package org.siloserver.silo.common.plus

import org.siloserver.silo.common.emby.SiloTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ShowThemesTest {

    private fun best(query: String, vararg shows: String) = ShowThemes.bestShow(query, shows.toList()) { it }

    @Test
    fun picksTheShowTheSearchMeans() {
        assertEquals("The Office", best("office", "Office Space", "The Office"))
        assertEquals("Breaking Bad", best("breaki", "Bad Breakups", "Breaking Bad"))
        assertEquals("Game of Thrones", best("thrones", "Dragons", "Game of Thrones"))
        assertEquals("Grey's Anatomy", best("greys anatomy", "Grey's Anatomy"))
        assertEquals("24", best("24", "24: Legacy", "24"))
    }

    @Test
    fun staysQuietWhileTheSearchIsTooShortOrMatchesNothing() {
        assertNull(best("b", "Breaking Bad"))
        assertNull(best("br", "Breaking Bad"))
        assertNull(best("lost", "Breaking Bad"))
        assertNull(ShowThemes.forSearch("", emptyList()))
    }

    @Test
    fun aSearchPlaysAShowNotAFilmOfTheSameName() {
        val film = SiloTitle("m", "Fargo", 1996, "movie", null)
        val show = SiloTitle("s", "Fargo", 2014, "series", null)
        assertEquals("s", ShowThemes.forSearch("fargo", listOf(film, show))?.siloId)
        // Not in Silo as a show: the connected servers are asked for it.
        assertEquals(ThemeTarget("fargo", typed = true), ShowThemes.forSearch("fargo", listOf(film)))
    }
}
