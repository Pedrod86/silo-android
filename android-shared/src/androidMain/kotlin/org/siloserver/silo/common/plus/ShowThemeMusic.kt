package org.siloserver.silo.common.plus

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import org.siloserver.silo.common.BuildConfig
import org.siloserver.silo.common.R
import org.siloserver.silo.common.emby.EmbyClient
import org.siloserver.silo.common.emby.MediaApi
import org.siloserver.silo.common.emby.PlexClient
import org.siloserver.silo.common.emby.SiloTitle
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.thememusic.DetailThemeMusic
import org.siloserver.silo.common.thememusic.ThemeMusicService
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.ThemeSelection
import org.siloserver.silo.model.catalog.ThemeTrack
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.CatalogRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/** The title whose theme should play, and where it is known to be. */
data class ThemeTarget(
    val title: String,
    val year: Int = 0,
    val show: Boolean = true,
    val siloId: String? = null,
    /** Server kind to item ID, for the servers already known to have it. */
    val serverIds: Map<String, String> = emptyMap(),
    /** [title] is what was typed, not a title: any show it starts will do. */
    val typed: Boolean = false,
    /** The title's own TMDB ID, when its page has it. */
    val tmdbId: String? = null,
    /** The show's Silo ID, when the page is a season or an episode: their TMDB IDs are not the show's. */
    val showId: String? = null,
)

/**
 * OmniPlay Media: finds a title's theme music. Silo's own theme comes first, then
 * the one a connected Plex, Emby or Jellyfin server holds for the same title.
 */
object ShowThemes {

    private const val OWNER = "media-server:"
    private const val SERVER_WAIT_MS = 6_000L

    /** Where each server theme plays from. The URLs carry the server's token: never log or save them. */
    private val urls = ConcurrentHashMap<String, String>()
    private val known = ConcurrentHashMap<String, ThemeSelection>()

    /** Whether [ownerId] is a connected server's item, which Silo knows nothing about. */
    fun isMediaServer(ownerId: String) = ownerId.startsWith(OWNER)

    fun url(ownerId: String): String? = urls[ownerId]

    /** Lower case words without punctuation or a leading article, so "The Office" matches "office". */
    internal fun words(s: String): String = s.lowercase()
        .replace("&", " and ")
        .filterNot { it == '\'' || it == '’' }
        .map { if (it.isLetterOrDigit()) it else ' ' }
        .joinToString("")
        .split(' ').filter { it.isNotEmpty() }
        .let { if (it.size > 1 && it[0] in ARTICLES) it.drop(1) else it }
        .joinToString(" ")

    private val ARTICLES = setOf("the", "a", "an")

    /** The show [query] means: the exact title, else one it starts, else one that holds it. */
    internal fun <T> bestShow(query: String, shows: List<T>, title: (T) -> String): T? {
        val q = words(query)
        if (q.length < 2) return null
        val named = shows.map { it to words(title(it)) }
        named.firstOrNull { it.second == q }?.let { return it.first }
        if (q.length < 3) return null
        named.firstOrNull { it.second.startsWith(q) }?.let { return it.first }
        if (q.length < 4) return null
        return named.firstOrNull { " $q" in it.second }?.first
    }

    fun isShow(type: String) = type.lowercase() in setOf("series", "show", "tv")

    /** What a search should play: the show it found in Silo, else whatever a connected server finds. */
    internal fun forSearch(query: String, silo: List<SiloTitle>): ThemeTarget? {
        val best = bestShow(query, silo.filter { isShow(it.type) }) { it.title }
        return when {
            best != null -> ThemeTarget(best.title, best.year, siloId = best.id)
            words(query).length >= 3 -> ThemeTarget(query.trim(), typed = true)
            else -> null
        }
    }

    /** The show or film [detail] is, or is part of, by name: Silo's own themes are already on it. */
    internal fun ofDetail(detail: ItemDetail): ThemeTarget? = when (detail.type.lowercase()) {
        "series" -> ThemeTarget(detail.title, detail.year, tmdbId = detail.tmdbId)
        "season", "episode" -> detail.seriesTitle?.takeIf { it.isNotBlank() }?.let { ThemeTarget(it, showId = detail.seriesId) }
        "movie" -> ThemeTarget(detail.title, detail.year, show = false, tmdbId = detail.tmdbId)
        else -> null
    }

    /** The TMDB ID of the film or show [target] is, or is part of. */
    internal suspend fun tmdbId(catalog: CatalogRepository, target: ThemeTarget): String? =
        target.tmdbId ?: target.showId?.let { (catalog.warmItemDetail(it) as? ApiResult.Success)?.data?.tmdbId }

    /** [target]'s theme, or null when nothing has one or nothing answered. */
    suspend fun find(context: Context, catalog: CatalogRepository, target: ThemeTarget): ThemeSelection? {
        target.siloId?.let { id ->
            // The live copy, which the title's page then shares.
            val themes = (catalog.warmItemDetail(id) as? ApiResult.Success)?.data?.themes
            if (themes != null && themes.items.isNotEmpty()) return themes
        }
        return coroutineScope {
            val asked = EmbyClient.accounts(context).filter { it.kind != EmbyClient.TOFA }.map { a ->
                async { withTimeoutOrNull(SERVER_WAIT_MS) { onServer(context, a, target) } }
            }
            val found = asked.firstNotNullOfOrNull { it.await() }
            asked.forEach { it.cancel() }
            found
        }
    }

    private suspend fun onServer(context: Context, a: EmbyClient.Account, target: ThemeTarget): ThemeSelection? = try {
        val id = target.serverIds[a.kind] ?: search(context, a, target)
        id?.let { ofItem(context, a, it) }
    } catch (c: CancellationException) {
        throw c
    } catch (_: Throwable) {
        null // Themes are optional: a server that is off or too old has none.
    }

    private suspend fun search(context: Context, a: EmbyClient.Account, target: ThemeTarget): String? {
        val type = if (target.show) "Series" else "Movie"
        val list = MediaApi.search(context, a, target.title, episodes = false, limit = 20).filter { it.optString("Type") == type }
        val hit = if (target.typed) {
            bestShow(target.title, list) { it.optString("Name") }
        } else {
            val name = words(target.title)
            list.firstOrNull {
                val year = it.optInt("ProductionYear")
                words(it.optString("Name")) == name && (year == 0 || target.year == 0 || abs(year - target.year) <= 1)
            }
        }
        return hit?.optString("Id")?.takeIf { it.isNotEmpty() }
    }

    /** The theme server [a] holds for its item [id], or null when it has none. */
    suspend fun ofItem(context: Context, a: EmbyClient.Account, id: String): ThemeSelection? {
        if (a.kind == EmbyClient.TOFA || id.isEmpty()) return null
        val owner = "$OWNER${a.kind}:${a.serverId}:${a.userId}:$id"
        known[owner]?.let { return it }
        val (theme, url) = if (a.kind == EmbyClient.PLEX) {
            val path = PlexClient.get(context, a, "/library/metadata/$id").optJSONArray("Metadata")?.optJSONObject(0)
                ?.optString("theme")?.takeIf { it.startsWith("/") } ?: return null
            path to a.api + path + (if ('?' in path) "&" else "?") + "X-Plex-Token=" + EmbyClient.enc(a.token)
        } else {
            val song = EmbyClient.items(
                EmbyClient.get(context, a, "/Items/$id/ThemeSongs?UserId=${EmbyClient.enc(a.userId)}&InheritFromParent=true"),
            ).firstOrNull()?.optString("Id")?.takeIf { it.isNotEmpty() } ?: return null
            song to "${a.api}/Audio/$song/stream?Static=true&DeviceId=${EmbyClient.enc(EmbyClient.deviceId(context))}&api_key=${EmbyClient.enc(a.token)}"
        }
        urls[owner] = url
        return ThemeSelection(owner, listOf(ThemeTrack(theme))).also { known[owner] = it }
    }
}

/** This module has no Compose injection, so its composables read the app's instances directly. */
@Composable
private inline fun <reified T : Any> app(): T = remember { GlobalContext.get().get<T>() }

/** A theme on YouTube (see [OnlineThemes]). */
data class OnlineTheme(val videoId: String, val title: String, val loop: Boolean)

/** The line under the Theme Music setting: it mentions YouTube only in builds that use it. */
val themeMusicFooter: Int
    get() = if (BuildConfig.ONLINE_THEMES) R.string.settings_themeMusic_footer else R.string.omniplay_themeMusic_footer_servers

/** What a title's page plays: [audio] in the background, else [online] in YouTube's player. */
data class TitleTheme(val audio: ThemeSelection? = null, val online: OnlineTheme? = null)

/**
 * OmniPlay Media: [own], the theme Silo sent for the [detail] on screen, else the one
 * a connected Plex, Emby or Jellyfin server has for the same show or film, else
 * the one YouTube has (not in the Google Play build).
 */
@Composable
fun rememberTitleTheme(own: ThemeSelection?, detail: ItemDetail?): TitleTheme {
    val catalog: CatalogRepository = app()
    val settings: PlayerSettingsStore = app()
    val context = LocalContext.current.applicationContext
    val enabled by settings.themeMusicEnabledFlow.collectAsState(initial = false)
    val loop by settings.themeMusicLoopFlow.collectAsState(initial = false)
    val target = remember(detail) { detail?.let(ShowThemes::ofDetail) }
    var found by remember { mutableStateOf(TitleTheme()) }
    val hasOwn = own != null && own.items.isNotEmpty()
    LaunchedEffect(enabled, loop, target, hasOwn) {
        found = TitleTheme()
        if (!enabled || target == null || hasOwn) return@LaunchedEffect
        val fromServer = ShowThemes.find(context, catalog, target)
        found = if (fromServer != null) {
            TitleTheme(audio = fromServer)
        } else if (!BuildConfig.ONLINE_THEMES) {
            TitleTheme()
        } else {
            TitleTheme(online = ShowThemes.tmdbId(catalog, target)?.let { OnlineThemes.find(target.show, it) }?.let { OnlineTheme(it, target.title, loop) })
        }
    }
    return if (hasOwn) TitleTheme(audio = own) else found
}

/** How long a search or a highlighted title must hold still before its theme plays. */
private const val SETTLE_MS = 800L

/**
 * OmniPlay Media: plays the theme of the show being searched for. On TV that is the
 * highlighted title when there is one ([focused]). Obeys the Theme Music
 * setting, and fades out when the search page leaves the screen.
 */
@Composable
fun SearchThemeMusic(query: String, titles: List<SiloTitle>, searching: Boolean, focused: ThemeTarget? = null) {
    val service: ThemeMusicService = app()
    val catalog: CatalogRepository = app()
    val settings: PlayerSettingsStore = app()
    val context = LocalContext.current.applicationContext
    val enabled by settings.themeMusicEnabledFlow.collectAsState(initial = false)
    var target by remember { mutableStateOf<ThemeTarget?>(null) }
    var selection by remember { mutableStateOf<ThemeSelection?>(null) }
    val next = remember(query, titles, focused) { focused ?: ShowThemes.forSearch(query, titles) }
    // Results for the last few letters are still on their way: keep what plays.
    val waiting = searching && focused == null && query.isNotBlank()
    LaunchedEffect(next, waiting) {
        if (!waiting) target = next
    }
    LaunchedEffect(enabled, target) {
        selection = null
        val wanted = target
        if (!enabled || wanted == null) return@LaunchedEffect
        delay(SETTLE_MS)
        selection = ShowThemes.find(context, catalog, wanted)
    }
    DetailThemeMusic(service, selection)
}
