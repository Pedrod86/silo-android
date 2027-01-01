package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.request.Disposable
import coil3.request.ImageRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.net.URLEncoder
import java.text.NumberFormat
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.resolveArtworkUrl

/**
 * Who may open the OmniPlay Media [DashboardActivity], and how much of it. An admin on
 * their main profile sees the whole server. Anyone else on their account's main
 * profile sees only their own account's profiles. The server decides both, so
 * the menus ask it once per account and profile and remember the answer.
 */
object DashboardAccess {
    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }
    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }
    private enum class Scope { NONE, OWN_PROFILES, SERVER }

    private val answers = java.util.concurrent.ConcurrentHashMap<String, Scope>()

    /** True unless the server has said the active profile is an admin. */
    fun ownProfilesOnly(): Boolean =
        registry.activeAccount.value?.let { answers["${it.serverId}|${it.localAccountId}|${it.profileId}"] } != Scope.SERVER

    /** Whether to show Dashboard in a menu. False until the server has said yes. */
    @Composable
    fun allowed(): Boolean {
        val active by remember { registry.activeAccount }.collectAsState()
        val key = active?.let { "${it.serverId}|${it.localAccountId}|${it.profileId}" }
        val result by produceState(key != null && (answers[key] ?: Scope.NONE) != Scope.NONE, key) {
            value = key != null && check(key) != Scope.NONE
        }
        return result
    }

    private suspend fun check(key: String): Scope {
        answers[key]?.let { return it }
        return try {
            val me = client.get("/api/v2/account/me")
            if (!me.status.isSuccess()) return Scope.NONE
            val admin = JSONObject(me.bodyAsText()).optString("role") == "admin"
            // Only a clear yes or no is remembered; a server hiccup is asked again.
            val scope = when {
                admin && (may("/api/v2/admin/sessions?limit=1") ?: return Scope.NONE) -> Scope.SERVER
                !admin && (may(OWN_SESSIONS) ?: return Scope.NONE) -> Scope.OWN_PROFILES
                else -> Scope.NONE
            }
            answers[key] = scope
            scope
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            Scope.NONE
        }
    }

    private suspend fun may(path: String): Boolean? = client.get(path).status.let {
        when {
            it.isSuccess() -> true
            it.value == 403 || it.value == 404 -> false
            else -> null
        }
    }

    internal const val OWN_SESSIONS = "/api/v2/profiles/household/sessions"
}

/**
 * OmniPlay Media Dashboard (phone and TV): who is playing what right now, and for an
 * admin the server's headline numbers, from the same admin API as the web
 * dashboard. Without admin it covers the account's own profiles only. Read-only. Streams refresh every [SESSIONS_EVERY_MS] while the
 * screen is showing, and nothing is fetched while it isn't.
 */
class DashboardActivity : Activity() {
    private val scope = MainScope()
    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }
    private val registry: ServerRegistry by lazy { KoinJavaComponent.get<ServerRegistry>(ServerRegistry::class.java) }

    private lateinit var updated: TextView
    private lateinit var refresh: TextView
    private lateinit var error: TextView
    private lateinit var playingTitle: TextView
    private lateinit var streams: LinearLayout
    private lateinit var topTitles: LinearLayout
    private lateinit var topPeople: LinearLayout
    private val tiles = HashMap<String, TextView>()
    private val cards = LinkedHashMap<String, StreamCard>()
    private var loop: Job? = null
    private var lastStats = 0L
    private var ownOnly = true

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@DashboardActivity, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    /** Two cards side by side on a TV, tablet or phone on its side; one on a phone. */
    private val perRow get() = if (resources.configuration.screenWidthDp >= 720) 2 else 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        ownOnly = DashboardAccess.ownProfilesOnly()
        build()
    }

    /** The phone turning rebuilds the page for its new width; the data is fetched again. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        cards.clear()
        tiles.clear()
        lastStats = 0L
        build()
        if (loop != null) startLoop()
    }

    @SuppressLint("SetTextI18n")
    private fun build() {
        val col = column().apply {
            if (isTv) {
                val inset = SiloPlusThemes.insetFraction
                val dm = resources.displayMetrics
                val side = (dm.widthPixels * inset).toInt() + dp(48)
                setPadding(side, (dm.heightPixels * inset).toInt() + dp(28), side, dp(36))
            } else {
                setPadding(dp(18), dp(18), dp(18), dp(28))
            }
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })
        fun add(v: View, top: Int) = col.addView(
            v,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) },
        )

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val names = column()
        names.addView(text(if (isTv) 30f else 24f, bold = true).apply { text = if (ownOnly) "My profiles" else "Dashboard" })
        updated = text(14f, muted = true).apply { text = "Loading…" }
        names.addView(updated)
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        refresh = text(15f, bold = true).apply {
            text = "Refresh"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(20), 0, dp(20), 0)
            focusRing(this, p.surfaceElevated.toArgb(), 24)
            isClickable = true
            setOnClickListener {
                lastStats = 0L
                startLoop()
            }
        }
        head.addView(refresh)
        add(head, 0)

        error = text(15f).apply {
            visibility = View.GONE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(p.surfaceElevated.toArgb(), BAD, 14)
        }
        add(error, 14)

        val labels = if (ownOnly) listOf("Watching now", "Transcoding")
        else listOf("Watching now", "Transcoding", "Profiles, last 24h", "Users", "Movies", "Shows")
        for ((i, chunk) in labels.chunked(if (perRow == 2) 6 else 2).withIndex()) {
            val row = LinearLayout(this)
            chunk.forEachIndexed { n, label ->
                val value = text(if (isTv) 26f else 24f, bold = true).apply { text = "—"; maxLines = 1 }
                tiles[label] = value
                val tile = column().apply {
                    setPadding(dp(14), dp(12), dp(10), dp(12))
                    background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
                    addView(value)
                    addView(text(13f, muted = true).apply { text = label; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                }
                row.addView(tile, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (n > 0) leftMargin = dp(10) })
            }
            add(row, if (i == 0) 18 else 10)
        }

        playingTitle = text(18f, bold = true).apply { text = "Playing now" }
        add(playingTitle, 24)
        streams = column()
        add(streams, 0)

        if (ownOnly) {
            refresh.requestFocus()
            return
        }
        val tops = LinearLayout(this).apply { orientation = if (perRow == 2) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        fun top(title: String, first: Boolean): LinearLayout {
            val list = column()
            val box = column().apply {
                // Focusable on a TV so the remote can scroll down to it.
                if (isTv) focusRing(this, p.surfaceElevated.toArgb(), 14)
                else background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                addView(text(16f, bold = true).apply { text = title })
                addView(list)
            }
            val lp = if (perRow == 2) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (!first) leftMargin = dp(12) }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (!first) topMargin = dp(12) }
            }
            tops.addView(box, lp)
            return list
        }
        topTitles = top("Most played, last 7 days", true)
        topPeople = top("Most active, last 7 days", false)
        add(tops, 24)

        refresh.requestFocus()
    }

    private fun focusRing(v: View, fill: Int, radius: Int) {
        v.isFocusable = true
        v.background = rounded(fill, p.border.toArgb(), radius)
        v.setOnFocusChangeListener { view, focused ->
            (view.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else 1), if (focused) p.primary.toArgb() else p.border.toArgb())
        }
    }

    override fun onStart() {
        super.onStart()
        startLoop()
    }

    override fun onStop() {
        loop?.cancel()
        loop = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun startLoop() {
        loop?.cancel()
        loop = scope.launch {
            while (isActive) {
                load()
                delay(SESSIONS_EVERY_MS)
            }
        }
    }

    private class Refused(val status: Int) : Exception()

    private suspend fun fetch(path: String): JSONObject {
        val res = client.get(path)
        if (!res.status.isSuccess()) throw Refused(res.status.value)
        return JSONObject(res.bodyAsText())
    }

    @SuppressLint("SetTextI18n")
    private suspend fun load() {
        try {
            showStreams(allSessions())
            val server = registry.activeEntry.value?.displayName.orEmpty()
            val time = DateFormat.getTimeFormat(this).format(Date())
            updated.text = listOf(server, "updated $time").filter { it.isNotBlank() }.joinToString(" · ")
            error.visibility = View.GONE
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // The last good list stays up, with its own time beside it.
            error.text = when ((e as? Refused)?.status) {
                401 -> "You're signed out. Sign in again to see the dashboard."
                403 -> if (ownOnly) "Switch to your account's main profile to see this." else "The server won't show the dashboard to this profile. Use an admin account, on its main profile."
                404 -> "This server doesn't have the dashboard. Updating it adds it."
                null -> "Can't reach the server. Trying again every ${SESSIONS_EVERY_MS / 1000} seconds."
                else -> "The server couldn't load the dashboard (error ${(e as Refused).status}). Trying again."
            }
            error.visibility = View.VISIBLE
            return
        }
        if (ownOnly) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastStats != 0L && now - lastStats < STATS_EVERY_MS) return
        lastStats = now
        // Each is optional: one that fails keeps its dash and never hides who's playing.
        optional {
            val s = fetch("/api/v2/admin/stats")
            tiles["Users"]?.text = count(s.optLong("total_users"))
            tiles["Movies"]?.text = count(s.optLong("total_movies"))
            tiles["Shows"]?.text = count(s.optLong("total_shows"))
        }
        optional {
            tiles["Profiles, last 24h"]?.text = count(fetch("/api/v2/admin/stats/playback-activity?hours=24").optLong("profiles_active_24h"))
        }
        optional {
            val top = fetch("/api/v2/admin/stats/top-activity?days=7")
            showTop(topTitles, top.optJSONArray("titles")) { it.str("title") }
            showTop(topPeople, top.optJSONArray("profiles")) { o ->
                val user = o.str("username")
                val profile = o.str("profile_name")
                if (profile.isBlank() || profile.equals(user, ignoreCase = true)) user else "$profile ($user)"
            }
        }
    }

    private suspend fun optional(block: suspend () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
        }
    }

    private suspend fun allSessions(): List<JSONObject> {
        if (ownOnly) {
            val items = fetch(DashboardAccess.OWN_SESSIONS).optJSONArray("items") ?: JSONArray()
            // Same rows as the admin list, except that the session is "id".
            return (0 until items.length()).mapNotNull { items.optJSONObject(it) }
                .onEach { it.put("session_id", it.str("id")) }.distinctBy { it.str("session_id") }
        }
        val rows = LinkedHashMap<String, JSONObject>()
        var cursor = ""
        repeat(MAX_PAGES) {
            val body = fetch("/api/v2/admin/sessions?limit=100" + if (cursor.isEmpty()) "" else "&cursor=${URLEncoder.encode(cursor, "UTF-8")}")
            val items = body.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) items.optJSONObject(i)?.let { rows[it.str("session_id")] = it }
            val page = body.optJSONObject("page")
            val next = page?.str("next_cursor").orEmpty()
            if (page?.optBoolean("has_more") != true || next.isEmpty() || next == cursor) return rows.values.toList()
            cursor = next
        }
        return rows.values.toList()
    }

    @SuppressLint("SetTextI18n")
    private fun showStreams(sessions: List<JSONObject>) {
        tiles["Watching now"]?.text = count(sessions.size.toLong())
        tiles["Transcoding"]?.text = count(sessions.count { method(it) == "transcode" }.toLong())
        playingTitle.text = if (sessions.isEmpty()) "Playing now" else "Playing now (${sessions.size})"

        val ids = sessions.map { it.str("session_id") }
        // Same streams as before: refresh each card in place, so a TV remote keeps its place.
        if (ids.isEmpty() || ids != cards.keys.toList()) {
            val focused = cards.entries.firstOrNull { it.value.root.isFocused }?.key
            val kept = ids.associateWith { cards[it] ?: StreamCard() }
            cards.values.forEach { (it.root.parent as? ViewGroup)?.removeView(it.root) }
            streams.removeAllViews()
            cards.clear()
            cards.putAll(kept)
            if (ids.isEmpty()) {
                streams.addView(text(15f, muted = true).apply { text = "Nothing is playing right now." }, spaced(8))
            }
            for (chunk in kept.values.chunked(perRow)) {
                val row = LinearLayout(this)
                chunk.forEachIndexed { n, card ->
                    row.addView(card.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (n > 0) leftMargin = dp(12) })
                }
                // Keeps a last odd card the width of the others.
                repeat(perRow - chunk.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(12) })
                }
                streams.addView(row, spaced(10))
            }
            if (focused != null) (cards[focused]?.root ?: refresh).requestFocus()
        }
        sessions.forEach { cards[it.str("session_id")]?.show(it) }
    }

    private fun spaced(top: Int) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    @SuppressLint("SetTextI18n")
    private fun showTop(list: LinearLayout, items: JSONArray?, name: (JSONObject) -> String) {
        list.removeAllViews()
        val rows = (0 until (items?.length() ?: 0)).mapNotNull { items?.optJSONObject(it) }.take(5)
        if (rows.isEmpty()) {
            list.addView(text(14f, muted = true).apply { text = "Nothing played yet." }, spaced(8))
            return
        }
        for (o in rows) {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(
                text(15f).apply { text = name(o).ifBlank { "Unknown" }; maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val plays = o.optLong("plays")
            row.addView(text(13f, muted = true).apply {
                text = "${count(plays)} ${if (plays == 1L) "play" else "plays"} · ${watched(o.optLong("total_seconds"))}"
                setPadding(dp(12), 0, 0, 0)
            })
            list.addView(row, spaced(9))
        }
    }

    /** One stream: poster, title, who and where, how it plays, and how far in. */
    private inner class StreamCard {
        private val poster = ImageView(this@DashboardActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(p.surfaceVariant.toArgb())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
            }
        }
        private val title = text(17f, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        private val episode = text(14f, muted = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        private val who = text(15f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0) }
        private val where = text(13f, muted = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        private val how = text(13f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(6), 0, 0) }
        private val bar = ProgressBar(this@DashboardActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(p.primary.toArgb())
            progressBackgroundTintList = ColorStateList.valueOf(p.outline.toArgb())
        }
        private val time = text(13f, muted = true).apply { maxLines = 1 }
        private var posterUrl = ""
        private var posterLoad: Disposable? = null

        val root = LinearLayout(this@DashboardActivity).apply {
            setPadding(dp(12), dp(12), dp(14), dp(12))
            if (isTv) focusRing(this, p.surfaceElevated.toArgb(), 14)
            else background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
            addView(poster, LinearLayout.LayoutParams(dp(84), dp(126)))
            val info = column()
            listOf(title, episode, who, where, how).forEach { info.addView(it) }
            info.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(9); bottomMargin = dp(5) })
            info.addView(time)
            addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(14) })
        }

        @SuppressLint("SetTextI18n")
        fun show(s: JSONObject) {
            val series = s.str("series_name")
            val season = s.whole("season_number")
            val number = s.whole("episode_number")
            if (series.isNotBlank() && season != null && number != null) {
                title.text = series
                episode.text = listOf("S$season E$number", s.str("episode_name")).filter { it.isNotBlank() }.joinToString(" · ")
                episode.visibility = View.VISIBLE
            } else {
                title.text = s.str("media_title").ifBlank { "Unknown title" }
                episode.visibility = View.GONE
            }

            val user = s.str("username").ifBlank { "User ${s.str("user_id")}" }
            val profile = s.str("profile_name")
            who.text = if (profile.isBlank() || profile.equals(user, ignoreCase = true)) user else "$profile ($user)"
            where.text = listOf(
                device(s),
                when (s.str("stream_location")) { "local" -> "At home"; "remote" -> "Away"; else -> "" },
                ago(s.str("started_at")).let { if (it.isEmpty()) "" else "started $it" },
            ).filter { it.isNotBlank() }.joinToString(" · ")

            val method = method(s)
            val quality = s.str("target_resolution").takeIf { method == "transcode" && it.isNotBlank() } ?: s.str("source_video_resolution")
            val kbps = s.whole("stream_bitrate_kbps") ?: s.whole("target_bitrate_kbps").takeIf { method == "transcode" } ?: s.whole("source_bitrate_kbps")
            how.text = listOf(
                when (method) {
                    "direct" -> "Direct play"
                    "remux" -> "Remux"
                    "direct_stream" -> "Audio transcode"
                    "transcode" -> "Transcoding"
                    else -> ""
                },
                quality,
                kbps?.takeIf { it > 0 }?.let { String.format(Locale.getDefault(), "%.1f Mbps", it / 1000.0) }.orEmpty(),
            ).filter { it.isNotBlank() }.joinToString(" · ")
            how.setTextColor(if (method == "transcode") WARN else p.text.toArgb())
            how.visibility = if (how.text.isEmpty()) View.GONE else View.VISIBLE

            val at = s.optDouble("position_seconds", 0.0).takeIf { it.isFinite() }?.toLong()?.coerceAtLeast(0) ?: 0
            val length = s.whole("file_duration")?.takeIf { it > 0 }
            bar.visibility = if (length == null) View.GONE else View.VISIBLE
            if (length != null) bar.progress = (at.toDouble() / length * 1000).roundToInt().coerceIn(0, 1000)
            val paused = s.optBoolean("is_paused")
            time.text = (if (paused) "Paused · " else "") + clock(at) + (length?.let { " of ${clock(it)}" } ?: "")
            poster.alpha = if (paused) 0.5f else 1f
            root.contentDescription = listOf(title.text, episode.text.takeIf { episode.visibility == View.VISIBLE }, who.text, where.text, how.text, time.text)
                .filterNot { it.isNullOrBlank() }.joinToString(", ")
            showPoster(s.str("poster_url"))
        }

        private fun showPoster(raw: String) {
            // A signed link changes on every read; the part before "?" is the picture.
            val same = raw.substringBefore('?') == posterUrl.substringBefore('?')
            if (same && (raw.isBlank() || poster.drawable != null || posterLoad?.isDisposed == false)) return
            posterUrl = raw
            posterLoad?.dispose()
            poster.setImageDrawable(null)
            if (raw.isBlank()) return
            val request = ImageRequest.Builder(this@DashboardActivity)
                .data(resolveArtworkUrl(raw, registry.activeEntry.value?.url.orEmpty()))
                .size(dp(84), dp(126))
                .target(onSuccess = { poster.setImageDrawable(it.asDrawable(resources)) })
                .build()
            posterLoad = SingletonImageLoader.get(this@DashboardActivity).enqueue(request)
        }
    }

    companion object {
        private const val SESSIONS_EVERY_MS = 10_000L
        private const val STATS_EVERY_MS = 60_000L
        private const val MAX_PAGES = 10
        private const val WARN = 0xFFFFB74D.toInt()
        private const val BAD = 0xFFFF5A5F.toInt()

        /** The text of [key], or "" when it is missing or JSON null (which optString reads as "null"). */
        private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key).trim()

        private fun JSONObject.whole(key: String): Long? = if (isNull(key)) null else optLong(key)

        private fun count(n: Long): String = NumberFormat.getIntegerInstance().format(n)

        /** The server's own play method; older servers send only the raw one. */
        private fun method(s: JSONObject): String =
            s.str("effective_play_method").ifEmpty { if (s.str("play_method") == "hls") "transcode" else s.str("play_method") }

        private fun device(s: JSONObject): String =
            s.str("client_label").ifEmpty { listOf(s.str("client_name"), s.str("client_version")).filter { it.isNotEmpty() }.joinToString(" ") }

        private fun clock(seconds: Long): String {
            val h = seconds / 3600
            val m = seconds % 3600 / 60
            val s = seconds % 60
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
        }

        private fun watched(seconds: Long): String =
            if (seconds >= 3600) "${count(seconds / 3600)}h ${seconds % 3600 / 60}m" else "${seconds / 60}m"

        private fun ago(iso: String): String {
            val minutes = runCatching { Duration.between(OffsetDateTime.parse(iso).toInstant(), java.time.Instant.now()).toMinutes() }.getOrNull() ?: return ""
            return when {
                minutes < 1 -> "just now"
                minutes < 60 -> "$minutes min ago"
                minutes < 1440 -> "${minutes / 60}h ${minutes % 60}m ago"
                else -> "${minutes / 1440}d ago"
            }
        }

        fun start(context: Context) = context.startActivity(Intent(context, DashboardActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
