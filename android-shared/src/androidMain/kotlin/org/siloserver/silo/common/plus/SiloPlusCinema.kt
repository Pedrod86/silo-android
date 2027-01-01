package org.siloserver.silo.common.plus

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.section.COLLECTION_POSTERS_SECTION_TYPE
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * OmniPlay Media: Home's banner. It shows films in cinemas now and coming soon, from
 * TMDB rather than the library, so it works whichever server is signed in.
 * Opening one plays its trailer; on TV it first offers the trailer or the Watchlist.
 */
object SiloPlusCinema {

    const val SECTION_ID = "silo-plus-cinema"
    const val SOURCE = "silo-plus-cinema"

    private const val PREFS = "silo_plus_cinema"
    private const val API = "https://api.themoviedb.org/3"
    private const val IMAGES = "https://image.tmdb.org/t/p"

    // Silo's public project key, the one the server uses.
    private const val KEY = "4ef0d7355d9ffb5151e987764708ce96"
    private const val REFRESH_MS = 6 * 60 * 60 * 1000L
    private const val PER_LIST = 6

    // Cinemas re-run old films; those are not news.
    private const val MAX_AGE_DAYS = 120L
    private const val MIN_POPULARITY = 5.0

    data class Movie(
        val id: Int,
        val title: String,
        val overview: String,
        val poster: String,
        val backdrop: String,
        /** YYYY-MM-DD in the viewer's country. */
        val release: String,
    ) {
        /** "In cinemas now" or "In cinemas 15 January". */
        fun label(today: LocalDate = LocalDate.now()): String {
            val day = runCatching { LocalDate.parse(release) }.getOrNull()
            if (day == null || !day.isAfter(today)) return "In cinemas now"
            return "In cinemas " + day.format(DateTimeFormatter.ofPattern("d MMMM", Locale.getDefault()))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow<List<Movie>>(emptyList())
    @Volatile private var loaded = false
    @Volatile private var refreshing = false

    /** The films carry no age rating, so child and age-limited profiles don't get them. */
    fun allowedFor(profile: Profile?): Boolean =
        profile != null && !profile.isChild && profile.maxContentRating.isNullOrBlank()

    fun flow(context: Context): StateFlow<List<Movie>> {
        val app = context.applicationContext
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    state.value = decode(prefs(app).getString("movies", null))
                    loaded = true
                }
            }
        }
        return state.asStateFlow()
    }

    /** Fetches the list again when it is a few hours old; the last one keeps showing meanwhile. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        flow(app)
        val now = System.currentTimeMillis()
        val age = now - prefs(app).getLong("at", 0)
        if (refreshing || (state.value.isNotEmpty() && age in 0 until REFRESH_MS)) return
        refreshing = true
        scope.launch {
            try {
                val movies = pick(list("now_playing"), list("upcoming"), LocalDate.now())
                if (movies.isNotEmpty()) {
                    prefs(app).edit().putString("movies", encode(movies)).putLong("at", now).apply()
                    state.value = movies
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: keep the last list.
            } finally {
                refreshing = false
            }
        }
    }

    /** Alternates what is out with what is coming, most popular first. */
    internal fun pick(nowPlaying: JSONArray, upcoming: JSONArray, today: LocalDate): List<Movie> {
        val seen = HashSet<Int>()
        fun take(from: JSONArray, wanted: (LocalDate) -> Boolean): List<Movie> =
            (0 until from.length()).mapNotNull { from.optJSONObject(it) }
                .filter { it.optDouble("popularity", 0.0) >= MIN_POPULARITY }
                .sortedByDescending { it.optDouble("popularity", 0.0) }
                .mapNotNull { m ->
                    val day = runCatching { LocalDate.parse(m.optString("release_date")) }.getOrNull() ?: return@mapNotNull null
                    val backdrop = path(m, "backdrop_path") ?: return@mapNotNull null
                    val title = m.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    if (!wanted(day) || !seen.add(m.optInt("id"))) return@mapNotNull null
                    Movie(
                        id = m.optInt("id"),
                        title = title,
                        overview = m.optString("overview"),
                        poster = path(m, "poster_path")?.let { "$IMAGES/w500$it" }.orEmpty(),
                        backdrop = "$IMAGES/w1280$backdrop",
                        release = day.toString(),
                    )
                }
                .take(PER_LIST)
        val out = take(nowPlaying) { !it.isAfter(today) && !it.isBefore(today.minusDays(MAX_AGE_DAYS)) }
        val soon = take(upcoming) { it.isAfter(today) }
        return (0 until maxOf(out.size, soon.size)).flatMap { listOfNotNull(out.getOrNull(it), soon.getOrNull(it)) }
    }

    /** The first row on TV; its cards fill the big picture at the top of Home. */
    fun section(movies: List<Movie>): ResolvedSection? {
        if (movies.isEmpty()) return null
        return ResolvedSection(
            id = SECTION_ID,
            sectionType = COLLECTION_POSTERS_SECTION_TYPE,
            title = "In cinemas & coming soon",
            totalCount = movies.size,
            collections = movies.map(::card),
        )
    }

    fun card(movie: Movie): SectionCollectionCard = SectionCollectionCard(
        id = movie.id.toString(),
        source = SOURCE,
        title = movie.title,
        posterUrl = movie.poster.takeIf { it.isNotBlank() },
        backdropUrl = movie.backdrop,
    )

    /** A film on the row now, by its card's id. */
    internal fun movie(id: String): Movie? = state.value.firstOrNull { it.id.toString() == id }

    fun isCard(card: SectionCollectionCard): Boolean = card.source == SOURCE

    /** What the TV banner says under the title. */
    fun description(card: SectionCollectionCard): String? {
        if (!isCard(card)) return null
        val movie = movie(card.id) ?: return null
        return listOf(movie.label(), movie.overview).filter { it.isNotBlank() }.joinToString(" · ")
    }

    fun open(context: Context, card: SectionCollectionCard) {
        card.id.toIntOrNull()?.let { playTrailer(context, it, card.title) }
    }

    fun playTrailer(context: Context, movieId: Int, title: String) {
        scope.launch {
            val result = runCatching { trailer(get("/movie/$movieId/videos", "include_video_language" to "en,null").optJSONArray("results") ?: JSONArray()) }
            withContext(Dispatchers.Main) {
                val video = result.getOrNull()
                when {
                    context is Activity && (context.isFinishing || context.isDestroyed) -> Unit
                    video != null -> YouTubePlayerActivity.start(context, SiloPlusYouTube.Target.Video(video), "$title trailer", remember = false)
                    result.isFailure -> Toast.makeText(context, "The trailer couldn't be loaded. Check the connection and try again.", Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(context, "There's no trailer for $title yet.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    internal fun trailer(videos: JSONArray): String? {
        val youtube = (0 until videos.length()).mapNotNull { videos.optJSONObject(it) }.filter { it.optString("site") == "YouTube" }
        val best = youtube.firstOrNull { it.optString("type") == "Trailer" && it.optBoolean("official") }
            ?: youtube.firstOrNull { it.optString("type") == "Trailer" }
            ?: youtube.firstOrNull { it.optString("type") == "Teaser" }
        return best?.optString("key")?.takeIf { it.isNotBlank() }
    }

    private fun path(o: JSONObject, name: String): String? = if (o.isNull(name)) null else o.optString(name).takeIf { it.startsWith("/") }

    private fun list(name: String): JSONArray {
        val locale = Locale.getDefault()
        val region = locale.country.takeIf { it.length == 2 } ?: "GB"
        return get("/movie/$name", "region" to region, "language" to locale.toLanguageTag(), "page" to "1").getJSONArray("results")
    }

    private fun get(path: String, vararg query: Pair<String, String>): JSONObject {
        val url = Uri.parse(API + path).buildUpon().appendQueryParameter("api_key", KEY)
        query.forEach { (k, v) -> url.appendQueryParameter(k, v) }
        val connection = URL(url.build().toString()).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            check(connection.responseCode == 200) { "TMDB answered ${connection.responseCode}" }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun encode(movies: List<Movie>): String = JSONArray().apply {
        movies.forEach {
            put(
                JSONObject().put("id", it.id).put("title", it.title).put("overview", it.overview)
                    .put("poster", it.poster).put("backdrop", it.backdrop).put("release", it.release),
            )
        }
    }.toString()

    internal fun decode(raw: String?): List<Movie> {
        val arr = raw?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map {
            Movie(it.optInt("id"), it.optString("title"), it.optString("overview"), it.optString("poster"), it.optString("backdrop"), it.optString("release"))
        }
    }
}
