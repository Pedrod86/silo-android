package org.siloserver.silo.common.plus

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.CollectionContinuation
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.viewmodel.HiddenTitles

/**
 * OmniPlay Media thumbs down: hides a movie or series from Home and For You.
 *
 * The list is a folder of the profile's own called [FOLDER], so it reaches
 * every device, and taking a title out of that folder brings it back. The last
 * list is kept on the device, so a hidden title doesn't flash up at launch.
 */
object SiloPlusNotInterested {
    const val FOLDER = "Not interested"

    private val repository: CollectionRepository by lazy { KoinJavaComponent.get<CollectionRepository>(CollectionRepository::class.java) }
    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var owner: String? = null

    private fun key(): String? = registry.activeAccount.value?.let { a -> a.profileId?.let { "${a.serverId}|${a.localAccountId}|$it" } }

    /** Loads the active profile's list, at launch and on every profile change. */
    @Composable
    fun Host() {
        val context = LocalContext.current.applicationContext
        val account by remember { registry.activeAccount }.collectAsState()
        val key = account?.let { a -> a.profileId?.let { "${a.serverId}|${a.localAccountId}|$it" } }
        LaunchedEffect(key) {
            owner = key
            HiddenTitles.set(key?.let { prefs(context).getStringSet(it, null)?.toSet() }.orEmpty())
            if (key != null) refresh(context)
        }
    }

    /** Whether [contentId] is hidden, as Compose state. */
    @Composable
    fun isHidden(contentId: String): Boolean {
        val ids by HiddenTitles.ids.collectAsState()
        return contentId in ids
    }

    /** Hides [contentId], or brings it back. Shows at once and is undone if the server refuses. */
    fun set(context: Context, contentId: String, title: String, hidden: Boolean) {
        val app = context.applicationContext
        val key = key() ?: return
        val before = HiddenTitles.ids.value
        publish(app, key, if (hidden) before + contentId else before - contentId)
        scope.launch {
            val saved = if (hidden) {
                val folder = folderId() ?: (repository.createCollection(FOLDER, "manual") as? ApiResult.Success)?.data?.id
                folder != null && repository.addItem(folder, contentId) is ApiResult.Success
            } else {
                val folder = folderId()
                folder == null || repository.removeItem(folder, contentId) is ApiResult.Success
            }
            if (!saved && key == key()) {
                val now = HiddenTitles.ids.value
                publish(app, key, if (hidden) now - contentId else now + contentId)
            }
            val message = when {
                !saved -> "Couldn't save that. Try again."
                hidden -> "$title won't show on Home. To undo, open Folders, then Manage."
                else -> "$title can show on Home again"
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }

    /** Reads the folder again, after it was changed from Folders. */
    suspend fun refresh(context: Context) {
        val app = context.applicationContext
        val key = key() ?: return
        val list = repository.listCollections() as? ApiResult.Success ?: return
        val folder = list.data.collections.firstOrNull(::isOurs)
        val ids = LinkedHashSet<String>()
        if (folder != null) {
            var next: CollectionContinuation? = null
            do {
                // Half a list would bring titles back, so a failed page keeps the last one.
                val page = repository.getItems(folder.id, next, 100) as? ApiResult.Success ?: return
                page.data.catalog.items.mapTo(ids) { it.contentId }
                next = page.data.continuation
            } while (next != null)
        }
        if (key == key()) publish(app, key, ids)
    }

    private suspend fun folderId(): String? =
        (repository.listCollections() as? ApiResult.Success)?.data?.collections?.firstOrNull(::isOurs)?.id

    private fun isOurs(c: org.siloserver.silo.model.personal.Collection): Boolean {
        val profile = registry.activeAccount.value?.profileId
        return c.name == FOLDER && c.collectionType == "manual" && (c.creatorProfileId == null || profile == null || c.creatorProfileId == profile)
    }

    private fun publish(context: Context, key: String, ids: Set<String>) {
        prefs(context).edit().putStringSet(key, ids).apply()
        if (owner == null || owner == key) HiddenTitles.set(ids)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("silo_plus_not_interested", Context.MODE_PRIVATE)
}
