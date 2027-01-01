package org.siloserver.silo.common.plus

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.text.InputType
import android.util.TypedValue
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.model.personal.Collection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.MembershipActions
import org.siloserver.silo.repository.port.MembershipPort

/**
 * OmniPlay Media folders ("Christmas movies"): the profile's own hand-picked Silo
 * collections, so they are on every device and on the web. Adding a title to
 * the Watchlist or Favorites offers to put it in one; the Folders button on
 * those lists opens and manages them.
 *
 * Plain Android dialogs, so one version serves touch and a TV remote.
 */
object SiloPlusFolders {
    data class Folder(val id: String, val name: String)

    private val repository: CollectionRepository by lazy { KoinJavaComponent.get<CollectionRepository>(CollectionRepository::class.java) }
    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }
    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val opened = Channel<Folder>(Channel.CONFLATED)

    /** Asks about a folder after each add, and opens the folders the viewer picks. */
    @Composable
    fun Host(memberships: MembershipActions, onOpen: (Folder) -> Unit) {
        val activity = LocalContext.current.activity()
        LaunchedEffect(memberships, activity) {
            memberships.confirmedAdds.collect { intent ->
                if (activity != null) offer(activity, intent.key.itemId, intent.key.kind)
            }
        }
        LaunchedEffect(Unit) { opened.receiveAsFlow().collect { onOpen(it) } }
    }

    private fun offer(activity: Activity, itemId: String, kind: MembershipPort.Kind) {
        val list = if (kind == MembershipPort.Kind.FAVORITE) "Favorites" else "Watchlist"
        scope.launch {
            // Saving to the list already worked, so a server that can't list folders stays quiet.
            val folders = (load() as? ApiResult.Success)?.data?.filter { it.name != SiloPlusNotInterested.FOLDER } ?: return@launch
            if (activity.gone()) return@launch
            val builder = dialog(activity)
            if (folders.isEmpty()) {
                builder.setTitle("Added to $list")
                    .setMessage("Want to put it in a folder too, like Christmas movies?")
                    .setPositiveButton("New folder") { _, _ -> create(activity, itemId) }
            } else {
                val picked = BooleanArray(folders.size)
                builder.setTitle("Added to $list. Put it in a folder?")
                    .setMultiChoiceItems(folders.map { it.name }.toTypedArray(), picked) { _, i, on -> picked[i] = on }
                    .setPositiveButton("Save") { _, _ -> put(activity, itemId, folders.filterIndexed { i, _ -> picked[i] }) }
                    .setNeutralButton("New folder") { _, _ ->
                        // Folders ticked before choosing New folder still count.
                        val chosen = folders.filterIndexed { i, _ -> picked[i] }
                        if (chosen.isNotEmpty()) put(activity, itemId, chosen)
                        create(activity, itemId)
                    }
            }
            builder.setNegativeButton("Not now", null).show()
        }
    }

    /** The Folders button: pick one to open, or manage them. */
    fun browse(context: Context) {
        val activity = context.activity() ?: return
        scope.launch {
            val folders = when (val result = load()) {
                is ApiResult.Success -> result.data
                else -> return@launch toast(activity, "Couldn't load your folders. Try again.")
            }
            if (activity.gone()) return@launch
            val builder = dialog(activity).setTitle("Folders")
            if (folders.isEmpty()) {
                builder.setMessage("No folders yet. Make one, then choose it whenever you add something to your Watchlist or Favorites.")
            } else {
                builder.setItems(folders.map { it.label() }.toTypedArray()) { _, i -> opened.trySend(Folder(folders[i].id, folders[i].name)) }
                    .setPositiveButton("Manage") { _, _ -> manage(activity, folders) }
            }
            builder.setNeutralButton("New folder") { _, _ -> create(activity, null) }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    /** The New folder button: names a folder, then picks what goes in it. */
    fun newFolder(context: Context) {
        create(context.activity() ?: return, null)
    }

    private fun fill(activity: Activity, folder: Collection) {
        if (activity.gone()) return
        dialog(activity).setTitle("Add titles to ${folder.name}")
            .setItems(arrayOf("From my Watchlist", "From my Favorites")) { _, i ->
                if (i == 0) addFrom(activity, folder, "watchlist", "Watchlist") else addFrom(activity, folder, "favorites", "Favorites")
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun manage(activity: Activity, folders: List<Collection>) {
        dialog(activity).setTitle("Manage which folder?")
            .setItems(folders.map { it.label() }.toTypedArray()) { _, i ->
                val folder = folders[i]
                dialog(activity).setTitle(folder.name)
                    .setItems(arrayOf("Add from Watchlist", "Add from Favorites", "Take titles out", "Delete folder")) { _, action ->
                        when (action) {
                            0 -> addFrom(activity, folder, "watchlist", "Watchlist")
                            1 -> addFrom(activity, folder, "favorites", "Favorites")
                            2 -> takeOut(activity, folder)
                            else -> confirmDelete(activity, folder)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Puts titles saved before there were folders into one. */
    private fun addFrom(activity: Activity, folder: Collection, source: String, list: String) {
        scope.launch {
            val saved = runCatching { savedTitles(source) }.getOrElse {
                if (it is CancellationException) throw it
                return@launch toast(activity, "Couldn't load your $list. Try again.")
            }
            if (activity.gone()) return@launch
            if (saved.isEmpty()) return@launch toast(activity, "Your $list is empty.")
            val picked = BooleanArray(saved.size)
            dialog(activity).setTitle("Add to ${folder.name}")
                .setMultiChoiceItems(saved.map { it.second }.toTypedArray(), picked) { _, i, on -> picked[i] = on }
                .setPositiveButton("Add") { _, _ ->
                    val chosen = saved.filterIndexed { i, _ -> picked[i] }
                    if (chosen.isNotEmpty()) scope.launch {
                        val failed = chosen.count { repository.addItem(folder.id, it.first) !is ApiResult.Success }
                        toast(activity, if (failed == 0) "Added to ${folder.name}" else "Couldn't add $failed of ${chosen.size}. Try again.")
                        SiloPlusNotInterested.refresh(activity)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /** Id and title of up to [PAGE] x [MAX_PAGES] titles on the Watchlist or Favorites. */
    private suspend fun savedTitles(source: String): List<Pair<String, String>> {
        val out = LinkedHashMap<String, String>()
        var cursor = ""
        repeat(MAX_PAGES) {
            val res = client.get("/api/v2/catalog") {
                parameter("source", source)
                parameter("limit", PAGE)
                if (cursor.isNotEmpty()) parameter("cursor", cursor)
            }
            check(res.status.isSuccess()) { "HTTP ${res.status.value}" }
            val body = JSONObject(res.bodyAsText())
            val items = body.optJSONArray("items") ?: return out.toList()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val id = item.optString("content_id")
                if (id.isNotEmpty()) out[id] = item.optString("title").ifBlank { "Unknown title" }
            }
            val page = body.optJSONObject("page")
            val next = page?.takeIf { it.optBoolean("has_more") && !it.isNull("next_cursor") }?.optString("next_cursor").orEmpty()
            if (next.isEmpty() || next == cursor) return out.toList()
            cursor = next
        }
        return out.toList()
    }

    private fun takeOut(activity: Activity, folder: Collection) {
        scope.launch {
            val items = when (val result = repository.getItems(folder.id, limit = PAGE)) {
                is ApiResult.Success -> result.data.catalog.items
                else -> return@launch toast(activity, "Couldn't load ${folder.name}. Try again.")
            }
            if (activity.gone()) return@launch
            if (items.isEmpty()) return@launch toast(activity, "${folder.name} is empty.")
            val picked = BooleanArray(items.size)
            dialog(activity).setTitle("Take out of ${folder.name}")
                .setMultiChoiceItems(items.map { it.title }.toTypedArray(), picked) { _, i, on -> picked[i] = on }
                .setPositiveButton("Take out") { _, _ ->
                    val chosen = items.filterIndexed { i, _ -> picked[i] }
                    if (chosen.isNotEmpty()) scope.launch {
                        val failed = chosen.count { repository.removeItem(folder.id, it.contentId) !is ApiResult.Success }
                        toast(activity, if (failed == 0) "Taken out of ${folder.name}" else "Couldn't take out $failed of ${chosen.size}. Try again.")
                        SiloPlusNotInterested.refresh(activity)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun confirmDelete(activity: Activity, folder: Collection) {
        dialog(activity).setTitle("Delete ${folder.name}?")
            .setMessage("The folder goes from all your devices. The titles in it stay in your library, Watchlist and Favorites.")
            .setPositiveButton("Delete") { _, _ ->
                scope.launch {
                    val editor = (repository.getCollection(folder.id) as? ApiResult.Success)?.data
                    val done = editor != null && repository.deleteCollection(folder.id, editor) is ApiResult.Success
                    toast(activity, if (done) "Deleted ${folder.name}" else "Couldn't delete ${folder.name}. Try again.")
                    SiloPlusNotInterested.refresh(activity)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun create(activity: Activity, itemId: String?) {
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()
        val name = EditText(activity).apply {
            hint = "Christmas movies"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        val box = FrameLayout(activity).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(name)
        }
        val shown = dialog(activity).setTitle("New folder").setView(box)
            .setPositiveButton("Create") { _, _ ->
                val title = name.text.toString().trim()
                if (title.isEmpty()) toast(activity, "Give the folder a name.")
                else scope.launch { save(activity, title, itemId) }
            }
            .setNegativeButton("Cancel", null)
            .create()
        shown.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        shown.show()
        name.requestFocus()
    }

    private suspend fun save(activity: Activity, title: String, itemId: String?) {
        // A second folder with the same name would be impossible to tell apart, so use the first.
        val same = (load() as? ApiResult.Success)?.data?.firstOrNull { it.name.equals(title, ignoreCase = true) }
        val folder = same ?: when (val made = repository.createCollection(name = title, collectionType = MANUAL)) {
            is ApiResult.Success -> made.data
            else -> return toast(activity, "Couldn't make the folder. Try again.")
        }
        if (itemId != null) put(activity, itemId, listOf(folder))
        else fill(activity, folder)
    }

    private fun put(activity: Activity, itemId: String, folders: List<Collection>) {
        if (folders.isEmpty()) return
        scope.launch {
            val failed = folders.filter { repository.addItem(it.id, itemId) !is ApiResult.Success }
            toast(
                activity,
                if (failed.isEmpty()) "Saved to ${folders.joinToString { it.name }}"
                else "Couldn't save to ${failed.joinToString { it.name }}. You can add it from Folders, then Manage.",
            )
        }
    }

    /** The active profile's own hand-picked collections; rule-based and other people's can't take a title. */
    private suspend fun load(): ApiResult<List<Collection>> {
        val profile = registry.activeAccount.value?.profileId
        return when (val result = repository.listCollections()) {
            is ApiResult.Success -> ApiResult.Success(
                result.data.collections
                    .filter { it.collectionType == MANUAL && (it.creatorProfileId == null || profile == null || it.creatorProfileId == profile) }
                    .sortedBy { it.name.lowercase() },
            )
            is ApiResult.Error -> result
            is ApiResult.NetworkError -> result
        }
    }

    private fun Collection.label() = itemCount?.let { "$name ($it)" } ?: name
    private fun dialog(activity: Activity) = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private fun toast(activity: Activity, message: String) = Toast.makeText(activity.applicationContext, message, Toast.LENGTH_SHORT).show()
    private fun Activity.gone() = isFinishing || isDestroyed

    private fun Context.activity(): Activity? {
        var c: Context? = this
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    private const val MANUAL = "manual"
    private const val PAGE = 100
    private const val MAX_PAGES = 5
}
