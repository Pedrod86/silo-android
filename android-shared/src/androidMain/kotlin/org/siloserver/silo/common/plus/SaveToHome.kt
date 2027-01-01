package org.siloserver.silo.common.plus

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.apiv2.HomeRowQuery
import org.siloserver.silo.repository.SectionRepository

/**
 * OmniPlay Media: names a filtered library view and saves it as a Home row on the
 * Silo server, so it shows on every device the profile uses. Phone and TV draw
 * their own dialog while [row] is set.
 */
class SaveToHome(private val scope: CoroutineScope, private val repository: SectionRepository, private val notify: (String) -> Unit) {
    /** The view being named; null while no dialog is open. */
    var row by mutableStateOf<HomeRowQuery?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun start(query: HomeRowQuery) {
        error = null
        row = query
    }

    fun cancel() {
        if (!busy) row = null
    }

    fun save(title: String) {
        val query = row ?: return
        if (busy || title.isBlank()) return
        busy = true
        error = null
        scope.launch {
            try {
                when (val result = repository.saveHomeRow(title, query)) {
                    is ApiResult.Success -> {
                        row = null
                        notify("Added \"${title.trim()}\" to Home")
                    }
                    is ApiResult.Error -> error =
                        if (result.code == 403) "This server doesn't let your account add Home rows." else "Couldn't save. ${result.message.orEmpty()}".trim()
                    is ApiResult.NetworkError -> error = "Couldn't reach the server. Try again."
                }
            } finally {
                busy = false
            }
        }
    }

    companion object {
        const val LABEL = "Save to Home"
        const val NAME_LABEL = "Row name"
        const val HINT = "Adds this view as a row at the bottom of Home. It updates as your library changes."

        /** The media a library's own type limits a saved row to; null for mixed libraries. */
        fun mediaTypeFor(libraryType: String?): String? = when (libraryType?.lowercase()) {
            "movie", "movies" -> "movie"
            "series", "shows", "tv" -> "series"
            "audiobook", "audiobooks" -> "audiobook"
            "ebook", "ebooks" -> "ebook"
            "manga" -> "manga"
            else -> null
        }
    }
}

@Composable
fun rememberSaveToHome(repository: SectionRepository): SaveToHome {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    return remember(scope, repository) {
        SaveToHome(scope, repository) { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }
}
