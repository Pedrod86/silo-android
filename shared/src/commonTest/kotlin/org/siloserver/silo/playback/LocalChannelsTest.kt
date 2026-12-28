package org.siloserver.silo.playback

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class LocalChannelsTest {
    private fun p(id: String, seconds: Long, series: String? = null) = ChannelProgramme(id, id, seconds, series)
    private val channel = LocalChannel("c1", "Christmas", "collection", "x", anchor = 1000, programmes = listOf(p("a", 100), p("b", 200), p("c", 300)))

    @Test
    fun followsTheClockAndLoops() {
        assertEquals("a", channel.at(1000)?.programme?.contentId)
        assertEquals("b", channel.at(1100)?.programme?.contentId)
        val on = channel.at(1000 + 600 * 50 + 250)!!
        assertEquals("b", on.programme.contentId)
        assertEquals(150, 1000 + 600 * 50 + 250 - on.start)
        // Before it was made, the loop still runs.
        assertEquals("c", channel.at(999)?.programme?.contentId)
        assertNull(channel.copy(programmes = emptyList()).at(5))
    }

    @Test
    fun guideHasNoGapsOrOverlaps() {
        val guide = channel.between(1050, 5000)
        assertTrue(guide.first().start <= 1050 && guide.last().stop >= 5000)
        guide.zipWithNext { x, y -> assertEquals(x.stop, y.start) }
    }

    @Test
    fun newTitlesDoNotInterruptWhatIsOn() {
        val now = 1000L + 600 + 150
        val fresh = channel.refreshed(listOf(p("n", 500), p("c", 300), p("b", 200), p("a", 100)), now)
        assertEquals("b", fresh.at(now)?.programme?.contentId)
        assertEquals(channel.at(now)?.start, fresh.at(now)?.start)
        // The same library keeps the running order.
        assertEquals(channel.programmes, channel.refreshed(channel.programmes.reversed(), now).programmes)
    }

    @Test
    fun mixesSourcesButKeepsEpisodesInOrder() {
        val show = (1..30).map { p("e$it", 60, "Show") }
        val mixed = LocalChannel.arrange(listOf(show, listOf(p("m1", 1)), listOf(p("m2", 1))), 7)
        assertEquals(32, mixed.size)
        assertEquals(show, mixed.filter { it.seriesTitle != null })
        assertEquals(show, LocalChannel.arrange(listOf(show), 3))
    }

    @Test
    fun playsOnFromWhereItWasTunedIn() = runTest {
        LocalChannels.channels.value = listOf(channel)
        val id = LocalChannels.playId(channel, 1)
        assertTrue(LocalChannels.isChannel(id))
        val playing = ShufflePlayback(LocalChannels.source(id), id)
        playing.refresh()
        assertEquals("c", playing.nextPickAfter("b")?.contentId)
        playing.advance("b")
        assertEquals("c", playing.latest?.current?.contentId)
        assertEquals("a", playing.nextPickAfter("c")?.contentId)
        // A repeated press stays put; skipping announces the one after, never the one playing.
        playing.advance("b")
        assertEquals("c", playing.latest?.current?.contentId)
        playing.pickAnother()
        assertEquals("b", playing.nextPickAfter("c")?.contentId)
        playing.pickAnother()
        assertEquals("a", playing.nextPickAfter("c")?.contentId)
        playing.pickAnother()
        playing.advance("c")
        assertEquals("b", playing.latest?.current?.contentId)
    }
}
