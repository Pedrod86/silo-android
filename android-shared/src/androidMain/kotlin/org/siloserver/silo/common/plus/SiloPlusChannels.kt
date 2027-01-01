package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.common.plugins.GuideGridView
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.CatalogQueryGroup
import org.siloserver.silo.model.catalog.CatalogQueryRule
import org.siloserver.silo.model.catalog.CatalogResponse
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.CollectionContinuation
import org.siloserver.silo.network.apiv2.CatalogContinuationV2
import org.siloserver.silo.network.apiv2.CatalogFacetScopeV2
import org.siloserver.silo.playback.ChannelAiring
import org.siloserver.silo.playback.ChannelProgramme
import org.siloserver.silo.playback.LocalChannel
import org.siloserver.silo.playback.LocalChannels
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.viewmodel.HiddenTitles

/**
 * OmniPlay Media My Channels: always-on channels made from the viewer's own library
 * ([LocalChannel]). Off until switched on, up to [LocalChannel.MAX_CHANNELS]
 * per profile, and kept on this device.
 */
object SiloPlusChannels {
    @Serializable
    private data class Saved(val enabled: Boolean = false, val channels: List<LocalChannel> = emptyList())

    /** What the guide asked the app's own player to play. */
    data class Play(val contentId: String, val positionSeconds: Double, val playId: String)

    private val catalog: CatalogRepository by lazy { KoinJavaComponent.get<CatalogRepository>(CatalogRepository::class.java) }
    private val collections: CollectionRepository by lazy { KoinJavaComponent.get<CollectionRepository>(CollectionRepository::class.java) }
    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val plays = Channel<Play>(Channel.CONFLATED)
    private var loadedKey: String? = null

    val enabled = MutableStateFlow(false)

    private fun key(): String? = registry.activeAccount.value?.let { a -> a.profileId?.let { "${a.serverId}|${a.localAccountId}|$it" } }

    private fun file(context: Context, key: String) =
        File(File(context.applicationContext.filesDir, "channels").apply { mkdirs() }, UUID.nameUUIDFromBytes(key.toByteArray()).toString() + ".json")

    /**
     * Loads the active profile's channels, opens the player when the guide
     * picks something, and returns to the guide when that player closes.
     */
    @Composable
    fun Host(inPlayer: Boolean, onPlay: (Play) -> Unit) {
        val context = LocalContext.current
        val account by remember { registry.activeAccount }.collectAsState()
        val key = account?.let { a -> a.profileId?.let { "${a.serverId}|${a.localAccountId}|$it" } }
        LaunchedEffect(key) { load(context) }
        // 0: no channel playing; 1: its player is opening; 2: it is open.
        val stage = remember { intArrayOf(0) }
        LaunchedEffect(Unit) {
            plays.receiveAsFlow().collect {
                stage[0] = 1
                onPlay(it)
            }
        }
        LaunchedEffect(inPlayer) {
            if (inPlayer && stage[0] == 1) stage[0] = 2
            else if (!inPlayer && stage[0] == 2) {
                stage[0] = 0
                if (enabled.value && key() != null) ChannelsActivity.start(context)
            }
        }
    }

    /** Whether to show My Channels next to Live TV, as Compose state. */
    @Composable
    fun isOn(): Boolean {
        val on by enabled.collectAsState()
        return on
    }

    internal suspend fun load(context: Context) {
        val key = key()
        if (key == loadedKey) return
        enabled.value = false
        LocalChannels.channels.value = emptyList()
        loadedKey = key
        if (key == null) return
        val saved = withContext(Dispatchers.IO) {
            runCatching { json.decodeFromString<Saved>(file(context, key).readText()) }.getOrDefault(Saved())
        }
        if (loadedKey != key) return
        enabled.value = saved.enabled
        LocalChannels.channels.value = saved.channels
    }

    internal fun save(context: Context, on: Boolean = enabled.value, list: List<LocalChannel> = LocalChannels.channels.value) {
        val key = loadedKey ?: return
        enabled.value = on
        LocalChannels.channels.value = list
        scope.launch(Dispatchers.IO.limitedParallelism(1)) {
            runCatching {
                val target = file(context, key)
                val temp = File(target.path + ".new")
                temp.writeText(json.encodeToString(Saved.serializer(), Saved(on, list)))
                temp.renameTo(target)
            }
        }
    }

    /**
     * Plays [airing]: from where it is now when [live], else from its start.
     * What follows is the channel from there on.
     */
    internal suspend fun play(channel: LocalChannel, airing: ChannelAiring, live: Boolean) {
        var on = airing
        var position = if (live) (now() - airing.start).coerceAtLeast(0) else 0L
        if (live) {
            // The guide goes by the listed running time; a shorter file may already be over.
            val length = (catalog.getItemVersions(airing.programme.contentId) as? ApiResult.Success)?.data?.maxOfOrNull { it.duration }?.toLong() ?: 0
            if (length in 1..(position + 30)) {
                val next = (airing.index + 1) % channel.programmes.size
                on = airing.copy(index = next, programme = channel.programmes[next])
                position = 0
            }
        }
        plays.send(Play(on.programme.contentId, position.toDouble(), LocalChannels.playId(channel, on.index)))
    }

    internal fun now() = System.currentTimeMillis() / 1000

    /** The programmes of a channel, or null when the library couldn't be read. */
    internal suspend fun programmes(kind: String, ref: String, seed: Int): List<ChannelProgramme>? = withContext(Dispatchers.Default) {
        if (kind == "series") {
            return@withContext episodes(ref)?.let { LocalChannel.arrange(listOf(it), seed) }
        }
        val items = when (kind) {
            "collection" -> collectionItems(ref)
            "person" -> pages { catalog.getPersonItems(ref.toLong(), continuation = it, limit = 100) }
            else -> pages {
                catalog.browse(
                    continuation = it, limit = 100, sort = "title", order = "asc", skipTotal = true,
                    queryGroups = listOf(CatalogQueryGroup("all", listOf(CatalogQueryRule(kind, "is", JsonPrimitive(ref))))),
                )
            }
        } ?: return@withContext null
        val hidden = HiddenTitles.ids.value
        val shown = items.filter { it.contentId !in hidden && it.seriesId !in hidden }.distinctBy { it.contentId }
        val singles = shown.filter { it.type == "movie" || it.type == "episode" }.map { listOf(it.programme()) }
        val gate = Semaphore(4)
        val series = coroutineScope {
            shown.filter { it.type == "series" }.shuffled(kotlin.random.Random(seed)).take(MAX_SERIES)
                .map { async { gate.withPermit { episodes(it.contentId) } } }.awaitAll()
        }
        // A channel missing half its shows would look complete, so say it failed instead.
        if (series.any { it == null }) return@withContext null
        LocalChannel.arrange((singles + series.filterNotNull()).filter { it.isNotEmpty() }, seed)
    }

    private fun BrowseItem.programme(): ChannelProgramme {
        val episode = type == "episode"
        return ChannelProgramme(
            contentId = contentId,
            title = title,
            seconds = (runtime?.takeIf { it > 0 } ?: if (episode) EPISODE_MINUTES else MOVIE_MINUTES) * 60L,
            seriesTitle = if (episode) seriesTitle.orEmpty().ifBlank { "Episode" } else null,
            seasonNumber = seasonNumber ?: 0,
            episodeNumber = episodeNumber ?: 0,
            overview = overview.orEmpty().take(OVERVIEW),
        )
    }

    /** Every episode of a series that can play, in order, without specials. */
    private suspend fun episodes(seriesId: String): List<ChannelProgramme>? {
        val name = (catalog.getItemDetail(seriesId) as? ApiResult.Success)?.data?.title ?: return null
        val seasons = (catalog.getSeasons(seriesId) as? ApiResult.Success)?.data?.seasons ?: return null
        val out = mutableListOf<ChannelProgramme>()
        for (season in seasons.filter { !it.isSpecials }.sortedBy { it.seasonNumber }) {
            val list = (catalog.getEpisodes(seriesId, season.seasonNumber) as? ApiResult.Success)?.data?.episodes ?: return null
            list.filter { it.files.isNotEmpty() }.sortedBy { it.episodeNumber }.mapTo(out) {
                ChannelProgramme(
                    it.contentId, it.title.orEmpty(), (it.runtime.takeIf { m -> m > 0 } ?: EPISODE_MINUTES) * 60L,
                    name, it.seasonNumber, it.episodeNumber, it.overview.orEmpty().take(OVERVIEW),
                )
            }
        }
        return out
    }

    private suspend fun collectionItems(id: String): List<BrowseItem>? {
        val out = mutableListOf<BrowseItem>()
        var next: CollectionContinuation? = null
        repeat(MAX_PAGES) {
            val page = (collections.getItems(id, next, 100) as? ApiResult.Success)?.data ?: return null
            out += page.catalog.items
            next = page.continuation ?: return out
        }
        return out
    }

    private suspend fun pages(read: suspend (CatalogContinuationV2?) -> ApiResult<CatalogResponse>): List<BrowseItem>? {
        val out = mutableListOf<BrowseItem>()
        var next: CatalogContinuationV2? = null
        repeat(MAX_PAGES) {
            val page = (read(next) as? ApiResult.Success)?.data ?: return null
            out += page.items
            next = page.continuation ?: return out
        }
        return out
    }

    internal data class Choice(val kind: String, val ref: String, val name: String, val label: String = name)

    internal suspend fun ownCollections(): List<Choice>? =
        (collections.listCollections() as? ApiResult.Success)?.data?.collections
            ?.filter { it.name != SiloPlusNotInterested.FOLDER }?.sortedBy { it.name.lowercase() }
            ?.map { c -> Choice("collection", c.id, c.name, c.itemCount?.let { "${c.name} ($it)" } ?: c.name) }

    internal suspend fun search(kind: String, text: String): List<Choice>? = when (kind) {
        "series" -> (catalog.browse(query = text, mediaType = "series", limit = 25) as? ApiResult.Success)?.data?.items
            ?.map { Choice("series", it.contentId, it.title, if (it.year > 0) "${it.title} (${it.year})" else it.title) }
        "person" -> (catalog.searchPeople(text) as? ApiResult.Success)?.data?.take(25)?.map { Choice("person", it.id.toString(), it.name) }
        else -> {
            // The BBC and Netflix are networks to the library, but a viewer would look for them here too.
            val found = listOf("studio", "network").map { facet ->
                facet to (catalog.searchFacet(CatalogFacetScopeV2(), facet, text) as? ApiResult.Success)?.data?.matches
            }
            if (found.all { it.second == null }) null
            else found.flatMap { (facet, names) -> names.orEmpty().take(15).map { Choice(facet, it, it, if (facet == "network") "$it (TV network)" else it) } }
        }
    }

    private const val MAX_PAGES = 5
    private const val MAX_SERIES = 25
    private const val EPISODE_MINUTES = 40
    private const val MOVIE_MINUTES = 105
    private const val OVERVIEW = 240
}

/** The My Channels guide (phone and TV), with adding, renaming and removing. */
class ChannelsActivity : Activity() {
    private val scope = MainScope()
    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private lateinit var grid: GuideGridView
    private lateinit var info: TextView
    private lateinit var add: TextView
    private var gridRow = 0
    private var ticker: Job? = null
    private var tuning = false
    private val timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT)

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val channels get() = LocalChannels.channels.value

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        scope.launch {
            SiloPlusChannels.load(this@ChannelsActivity)
            build()
            refreshStale()
        }
    }

    override fun onStart() {
        super.onStart()
        // Moves the guide on with the clock.
        ticker = scope.launch {
            while (isActive) {
                delay(60_000)
                if (::grid.isInitialized && channels.isNotEmpty()) fillGuide()
            }
        }
    }

    override fun onStop() {
        ticker?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The grid keeps Up for itself; from the first channel it reaches the buttons.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && gridRow == 0 && ::grid.isInitialized && grid.isFocused) {
            if (event.action == KeyEvent.ACTION_DOWN) add.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@ChannelsActivity, bold) ?: typeface
    }

    private fun button(label: String, onClick: () -> Unit) = text(15f, bold = true).apply {
        text = label
        gravity = Gravity.CENTER
        minHeight = dp(48)
        maxLines = 1
        setPadding(dp(18), 0, dp(18), 0)
        val shape = GradientDrawable().apply {
            setColor(p.surfaceElevated.toArgb())
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), p.border.toArgb())
        }
        background = shape
        isFocusable = true
        isClickable = true
        setOnFocusChangeListener { _, on -> shape.setStroke(dp(if (on) 3 else 1), if (on) p.primary.toArgb() else p.border.toArgb()) }
        setOnClickListener { onClick() }
    }

    @SuppressLint("SetTextI18n")
    private fun build() {
        val on = SiloPlusChannels.enabled.value
        val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
        val dm = resources.displayMetrics
        val side = (dm.widthPixels * inset).toInt() + dp(if (isTv) 32 else 14)
        val top = (dm.heightPixels * inset).toInt() + dp(if (isTv) 22 else 14)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.page.toArgb())
            setPadding(side, top, side, top)
        }
        col.addView(text(if (isTv) 28f else 24f, bold = true).apply { text = "My Channels" })
        val buttons = LinearLayout(this)
        fun place(b: View) = buttons.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) })
        info = text(14f, muted = true).apply {
            maxLines = if (on && channels.isNotEmpty()) 2 else 12
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, dp(12))
        }
        if (!on) {
            info.text = "Turn your own library into channels that are always on. Pick a folder, a TV series, a studio or an actor, " +
                "and press play to drop straight into the middle of something. You can start it over, or jump to anything coming up.\n\n" +
                "Watching a channel leaves Continue Watching and your history alone. You can have up to ${LocalChannel.MAX_CHANNELS} channels."
            add = button("Turn on My Channels") {
                SiloPlusChannels.save(this, on = true)
                build()
                if (channels.isEmpty()) addChannel()
            }
            place(add)
        } else {
            add = button("Add channel") { addChannel() }
            place(add)
            if (channels.isNotEmpty()) place(button("Edit") { edit() })
            place(button("Turn off") {
                SiloPlusChannels.save(this, on = false)
                build()
            })
            if (channels.isEmpty()) info.text = "No channels yet. Add one from a folder, a TV series, a studio or an actor."
        }
        // Buttons first, so the text about the focused programme sits right above the guide.
        col.addView(
            HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(buttons)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
        )
        col.addView(info)
        grid = GuideGridView(this, isTv)
        if (on && channels.isNotEmpty()) {
            grid.onFocus = { row, prog ->
                gridRow = row
                info.text = prog?.let { "${it.title}\n${it.desc}" } ?: channels.getOrNull(row)?.name.orEmpty()
            }
            grid.onPick = { row, prog -> pick(row, prog) }
            fillGuide()
            grid.setChannels(channels.mapIndexed { i, c -> GuideGridView.Channel(c.id, c.name, i + 1L) }, 2, GUIDE_HOURS, gridRow.coerceAtMost(channels.size - 1))
            col.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })
        if (on && channels.isNotEmpty()) grid.requestFocus() else add.requestFocus()
    }

    private fun fillGuide() {
        val now = SiloPlusChannels.now()
        for (c in channels) {
            grid.setProgrammes(c.id, c.between(now - 2 * 3600, now + GUIDE_HOURS * 3600L).map {
                GuideGridView.Programme(it.programme.label, it.programme.overview, it.start, it.stop, archive = true)
            })
        }
    }

    private fun pick(row: Int, prog: GuideGridView.Programme?) {
        val channel = channels.getOrNull(row) ?: return
        val airing = channel.at(prog?.start ?: SiloPlusChannels.now()) ?: return toast("Nothing on this channel yet.")
        val now = SiloPlusChannels.now()
        val live = now in airing.start until airing.stop
        val times = "${timeFormat.format(Date(airing.start * 1000))} – ${timeFormat.format(Date(airing.stop * 1000))}"
        val builder = dialog().setTitle(airing.programme.label)
            .setMessage(listOf("${channel.name} · $times", airing.programme.overview).filter { it.isNotBlank() }.joinToString("\n\n"))
            .setNegativeButton("Cancel", null)
        if (live) {
            builder.setPositiveButton("Watch now") { _, _ -> tune(channel, airing, true) }
                .setNeutralButton("Start over") { _, _ -> tune(channel, airing, false) }
        } else {
            builder.setPositiveButton(if (airing.start > now) "Jump to this" else "Play this") { _, _ -> tune(channel, airing, false) }
        }
        val shown = builder.show()
        shown.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    private fun tune(channel: LocalChannel, airing: ChannelAiring, live: Boolean) {
        if (tuning) return
        tuning = true
        scope.launch {
            SiloPlusChannels.play(channel, airing, live)
            finish()
        }
    }

    private fun addChannel() {
        if (channels.size >= LocalChannel.MAX_CHANNELS) {
            return toast("You have ${LocalChannel.MAX_CHANNELS} channels, which is the most you can have. Remove one first.")
        }
        dialog().setTitle("Make a channel from")
            .setItems(arrayOf("A folder or collection", "A TV series", "A studio or network", "An actor or director")) { _, i ->
                when (i) {
                    0 -> scope.launch {
                        val list = SiloPlusChannels.ownCollections() ?: return@launch toast("Couldn't load your folders. Try again.")
                        if (list.isEmpty()) toast("You have no folders yet. Make one from your Watchlist first.")
                        else choose("Which folder?", list)
                    }
                    1 -> ask("Which TV series?", "Friends", "series")
                    2 -> ask("Which studio or network?", "Pixar", "studio")
                    else -> ask("Which actor or director?", "Tom Hanks", "person")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun ask(title: String, example: String, kind: String) = type(title, example, "", "Search") { words ->
        scope.launch {
            val found = SiloPlusChannels.search(kind, words) ?: return@launch toast("Couldn't search. Try again.")
            if (found.isEmpty()) toast("Nothing found for \"$words\".") else choose(title, found)
        }
    }

    private fun type(title: String, example: String, value: String, ok: String, onText: (String) -> Unit) {
        val field = EditText(this).apply {
            hint = example
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(field)
        }
        val shown = dialog().setTitle(title).setView(box)
            .setPositiveButton(ok) { _, _ -> field.text.toString().trim().let { if (it.isNotEmpty()) onText(it) } }
            .setNegativeButton("Cancel", null)
            .create()
        shown.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        shown.show()
        field.requestFocus()
    }

    private fun choose(title: String, list: List<SiloPlusChannels.Choice>) {
        if (isFinishing) return
        dialog().setTitle(title)
            .setItems(list.map { it.label }.toTypedArray()) { _, i -> make(list[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun make(choice: SiloPlusChannels.Choice) {
        if (channels.any { it.kind == choice.kind && it.ref == choice.ref }) return toast("You already have that channel.")
        toast("Making ${choice.name}…")
        scope.launch {
            val id = UUID.randomUUID().toString()
            val list = SiloPlusChannels.programmes(choice.kind, choice.ref, id.hashCode()) ?: return@launch toast("Couldn't make ${choice.name}. Try again.")
            if (list.isEmpty()) return@launch toast("${choice.name} has nothing in your library to play.")
            if (channels.size >= LocalChannel.MAX_CHANNELS) return@launch
            val now = SiloPlusChannels.now()
            // Starts part-way through its loop, so it is already on when first opened.
            val anchor = now - kotlin.random.Random(id.hashCode()).nextLong(list.sumOf { it.seconds })
            SiloPlusChannels.save(this@ChannelsActivity, list = channels + LocalChannel(id, choice.name, choice.kind, choice.ref, anchor, list, now))
            gridRow = channels.size - 1
            build()
        }
    }

    private fun edit() {
        val list = channels
        dialog().setTitle("Edit which channel?")
            .setItems(list.map { it.name }.toTypedArray()) { _, i ->
                val channel = list[i]
                dialog().setTitle(channel.name)
                    .setItems(arrayOf("Rename", "Check for new titles", "Remove channel")) { _, action ->
                        when (action) {
                            0 -> type("Rename ${channel.name}", channel.name, channel.name, "Save") { name ->
                                SiloPlusChannels.save(this, list = channels.map { if (it.id == channel.id) it.copy(name = name) else it })
                                build()
                            }
                            1 -> scope.launch {
                                toast(if (refresh(channel.id)) "${channel.name} is up to date" else "Couldn't check ${channel.name}. Try again.")
                                build()
                            }
                            else -> {
                                SiloPlusChannels.save(this, list = channels.filter { it.id != channel.id })
                                build()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private suspend fun refresh(id: String): Boolean {
        val channel = channels.firstOrNull { it.id == id } ?: return false
        val fresh = SiloPlusChannels.programmes(channel.kind, channel.ref, id.hashCode()) ?: return false
        SiloPlusChannels.save(this, list = channels.map { if (it.id == id) it.refreshed(fresh, SiloPlusChannels.now()) else it })
        return true
    }

    /** Picks up new episodes and films once a day, quietly. */
    private suspend fun refreshStale() {
        if (!SiloPlusChannels.enabled.value) return
        val old = channels.filter { SiloPlusChannels.now() - it.checkedAt > 24 * 3600 }
        for (c in old) if (refresh(c.id)) fillGuide()
    }

    private fun dialog() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
    private fun toast(message: String) = Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val GUIDE_HOURS = 24

        fun start(context: Context) = context.startActivity(Intent(context, ChannelsActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
