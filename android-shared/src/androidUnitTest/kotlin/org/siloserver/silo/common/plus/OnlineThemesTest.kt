package org.siloserver.silo.common.plus

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnlineThemesTest {

    @Test
    fun takesOnlyVideosYouTubeWillPlay() {
        val url = "https://www.youtube.com/watch?v=ilfYnhXD-bE"
        assertEquals("ilfYnhXD-bE", OnlineThemes.videoId(url))
        assertNull(OnlineThemes.videoId(url, embeddable = false))
        assertNull(OnlineThemes.videoId(url, status = "unavailable"))
        // Nothing else from the list may reach the player's page.
        assertNull(OnlineThemes.videoId("https://example.com/theme.mp3"))
        assertNull(OnlineThemes.videoId("https://www.youtube.com/watch?v=\"><script>"))
    }

    @Test
    fun aThemeRepeatsOnlyWhenLoopIsOn() {
        fun html(loop: Boolean) = themePlayerHtml(OnlineTheme("ilfYnhXD-bE", "Breaking Bad", loop), "https://app")
        assertTrue("&loop=1&playlist=ilfYnhXD-bE\"" in html(true) && "var loop = true;" in html(true))
        assertFalse("&loop=1" in html(false) || "&start=" in html(false))
        assertTrue("&controls=0" in html(false))
    }
}
