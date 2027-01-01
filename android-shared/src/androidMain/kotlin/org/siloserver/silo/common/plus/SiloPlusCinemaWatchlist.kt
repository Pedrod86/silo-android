package org.siloserver.silo.common.plus

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.ServerRegistry

/**
 * OmniPlay Media: films from Home's cinema row that a profile saved to its Watchlist.
 *
 * The server's Watchlist only takes titles in its library, and these films are
 * not in it yet, so they are kept on this device, one list per profile. The
 * whole film is stored: it stays after it has left the cinema row.
 */
object SiloPlusCinemaWatchlist {
    private const val PREFS = "silo_plus_cinema_watchlist"

    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }
    private val lists = MutableStateFlow<Map<String, List<SiloPlusCinema.Movie>>>(emptyMap())

    private fun key(account: AccountEntry?): String? =
        account?.let { a -> a.profileId?.let { "${a.serverId}|${a.localAccountId}|$it" } }

    /** The active profile's saved films, newest first, as Compose state. */
    @Composable
    fun movies(): List<SiloPlusCinema.Movie> {
        val context = LocalContext.current.applicationContext
        val account by remember { registry.activeAccount }.collectAsState()
        val all by lists.collectAsState()
        val key = key(account) ?: return emptyList()
        return all[key] ?: remember(key) { stored(context, key) }
    }

    /** Saves or removes a film for the active profile. False when the film is unknown or nobody is signed in. */
    fun set(context: Context, movieId: String, saved: Boolean): Boolean {
        val key = key(registry.activeAccount.value) ?: return false
        return set(context.applicationContext, key, movieId, saved)
    }

    internal fun set(context: Context, key: String, movieId: String, saved: Boolean): Boolean {
        val current = list(context, key)
        val others = current.filter { it.id.toString() != movieId }
        val next = if (saved) {
            val movie = SiloPlusCinema.movie(movieId) ?: current.firstOrNull { it.id.toString() == movieId } ?: return false
            listOf(movie) + others
        } else {
            others
        }
        prefs(context).edit().putString(key, SiloPlusCinema.encode(next)).apply()
        lists.value = lists.value + (key to next)
        return true
    }

    internal fun list(context: Context, key: String): List<SiloPlusCinema.Movie> = lists.value[key] ?: stored(context, key)

    internal fun stored(context: Context, key: String): List<SiloPlusCinema.Movie> =
        SiloPlusCinema.decode(prefs(context).getString(key, null))

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
