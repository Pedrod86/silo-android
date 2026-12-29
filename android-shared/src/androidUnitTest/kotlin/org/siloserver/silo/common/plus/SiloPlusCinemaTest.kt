package org.siloserver.silo.common.plus

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.profile.Profile
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SiloPlusCinemaTest {
    private val today = LocalDate.of(2026, 12, 29)

    private fun movie(id: Int, release: String, popularity: Double = 50.0, backdrop: Any = "/$id.jpg") =
        JSONObject().put("id", id).put("title", "Film $id").put("release_date", release)
            .put("popularity", popularity).put("backdrop_path", backdrop).put("poster_path", "/p$id.jpg")

    private fun videos(vararg v: JSONObject) = JSONArray(v.toList())
    private fun video(key: String, type: String, official: Boolean = false, site: String = "YouTube") =
        JSONObject().put("key", key).put("type", type).put("official", official).put("site", site)

    @Test
    fun alternatesFilmsThatAreOutWithFilmsToCome() {
        val picked = SiloPlusCinema.pick(
            videos(movie(1, "2026-12-16", 10.0), movie(2, "2026-12-18", 90.0), movie(3, "1946-12-20"), movie(6, "2026-12-01", 50.0, JSONObject.NULL)),
            videos(movie(4, "2027-01-15"), movie(5, "2026-12-29"), movie(7, "2027-01-02", 1.0)),
            today,
        )
        assertEquals(listOf(2, 4, 1), picked.map { it.id })
        assertEquals("In cinemas now", picked[0].label(today))
        assertTrue(picked[1].label(today).startsWith("In cinemas 15"))
    }

    @Test
    fun prefersTheOfficialTrailer() {
        assertEquals("b", SiloPlusCinema.trailer(videos(video("v", "Trailer", true, "Vimeo"), video("a", "Trailer"), video("b", "Trailer", true))))
        assertNull(SiloPlusCinema.trailer(videos(video("c", "Clip"))))
    }

    @Test
    fun childAndAgeLimitedProfilesDoNotGetTheBanner() {
        val adult = Profile(id = "1", name = "Sam")
        assertTrue(SiloPlusCinema.allowedFor(adult))
        assertFalse(SiloPlusCinema.allowedFor(adult.copy(isChild = true)))
        assertFalse(SiloPlusCinema.allowedFor(adult.copy(maxContentRating = "PG")))
        assertFalse(SiloPlusCinema.allowedFor(null))
    }

    @Test
    fun savedFilmsStayPerProfileAfterLeavingTheRow() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val film = SiloPlusCinema.pick(videos(), videos(movie(4, "2027-01-15")), today).single()
        app.getSharedPreferences("silo_plus_cinema", 0).edit().putString("movies", SiloPlusCinema.encode(listOf(film))).commit()
        SiloPlusCinema.flow(app)
        assertTrue(SiloPlusCinemaWatchlist.set(app, "a", "4", saved = true))
        assertFalse(SiloPlusCinemaWatchlist.set(app, "a", "99", saved = true))
        assertEquals(listOf(film), SiloPlusCinemaWatchlist.stored(app, "a"))
        assertTrue(SiloPlusCinemaWatchlist.list(app, "b").isEmpty())
        assertTrue(SiloPlusCinemaWatchlist.set(app, "a", "4", saved = false))
        assertTrue(SiloPlusCinemaWatchlist.stored(app, "a").isEmpty())
    }

    @Test
    fun emptyingTheCacheKeepsFoldersInUse() {
        val cache = Files.createTempDirectory("cache").toFile()
        val pictures = File(cache, "image_cache").apply { mkdirs() }
        File(pictures, "journal").writeText("x")
        File(cache, "readers/book").apply { parentFile!!.mkdirs() }.writeText("x")
        File(cache, "loose.tmp").writeText("x")
        SiloPlusCache.empty(listOf(cache, File(cache, "missing")), keep = setOf(pictures))
        assertEquals(listOf(pictures), cache.listFiles()!!.toList())
        assertTrue(File(pictures, "journal").exists())
    }
}
