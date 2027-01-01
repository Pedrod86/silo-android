package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * OmniPlay Media YouTube (phone and TV): play YouTube live streams, videos and
 * playlists inside OmniPlay Media.
 *
 * Playback uses YouTube's own embedded player (the IFrame player) in a
 * full-screen WebView, so it follows YouTube's rules: ads play as YouTube
 * decides, and a video whose owner turned off embedding offers "Open in
 * YouTube" instead. Accepts video, live, Shorts, playlist and channel links,
 * @handles and bare IDs. A channel plays its current live stream.
 */
object SiloPlusYouTube {
    sealed class Target {
        abstract val key: String
        abstract val kind: String

        data class Video(val id: String, val start: Int = 0) : Target() {
            override val key get() = "v:$id"
            override val kind get() = "Video"
        }
        data class Playlist(val id: String) : Target() {
            override val key get() = "p:$id"
            override val kind get() = "Playlist"
        }
        data class ChannelLive(val channelId: String) : Target() {
            override val key get() = "c:$channelId"
            override val kind get() = "Channel live stream"
        }
        data class Handle(val handle: String) : Target() {
            override val key get() = "h:$handle"
            override val kind get() = "Channel live stream"
        }
    }

    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val CHANNEL_ID = Regex("^UC[A-Za-z0-9_-]{22}$")
    private val HANDLE = Regex("^@[A-Za-z0-9._-]{3,30}$")
    private val PLAYLIST_ID = Regex("^(PL|UU|LL|FL|OL|RD)[A-Za-z0-9_-]{10,}$")

    /** Reads a link, ID or @handle; null when it isn't anything YouTube. */
    fun parse(raw: String): Target? {
        val input = Regex("https?://\\S+").find(raw)?.value ?: raw.trim()
        if (input.isEmpty()) return null
        if (VIDEO_ID.matches(input)) return Target.Video(input)
        if (CHANNEL_ID.matches(input)) return Target.ChannelLive(input)
        if (HANDLE.matches(input)) return Target.Handle(input.drop(1))
        if (PLAYLIST_ID.matches(input)) return Target.Playlist(input)

        val uri = runCatching {
            Uri.parse(if (input.contains("://")) input else "https://$input")
        }.getOrNull() ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("music.") ?: return null
        val segs = uri.pathSegments.orEmpty()
        val start = parseStart(uri.getQueryParameter("t") ?: uri.getQueryParameter("start"))
        val list = uri.getQueryParameter("list")

        if (host == "youtu.be") {
            val id = segs.firstOrNull()?.takeIf { VIDEO_ID.matches(it) } ?: return null
            return Target.Video(id, start)
        }
        if (host != "youtube.com" && host != "youtube-nocookie.com") return null

        uri.getQueryParameter("v")?.takeIf { VIDEO_ID.matches(it) }?.let { return Target.Video(it, start) }
        val first = segs.firstOrNull() ?: return null
        val second = segs.getOrNull(1)
        return when {
            first in setOf("live", "shorts", "embed", "v", "e") && second != null -> when {
                second == "live_stream" -> uri.getQueryParameter("channel")?.takeIf { CHANNEL_ID.matches(it) }?.let { Target.ChannelLive(it) }
                second == "videoseries" -> list?.let { Target.Playlist(it) }
                VIDEO_ID.matches(second) -> Target.Video(second, start)
                else -> null
            }
            first == "playlist" -> list?.let { Target.Playlist(it) }
            first == "channel" && second != null && CHANNEL_ID.matches(second) -> Target.ChannelLive(second)
            first.startsWith("@") && HANDLE.matches(first) -> Target.Handle(first.drop(1))
            (first == "c" || first == "user") && second != null -> Target.Handle(second)
            list != null -> Target.Playlist(list)
            else -> null
        }
    }

    private fun parseStart(t: String?): Int {
        if (t.isNullOrBlank()) return 0
        t.toIntOrNull()?.let { return it }
        val m = Regex("(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s?)?").matchEntire(t) ?: return 0
        val (h, mi, s) = m.destructured
        return (h.toIntOrNull() ?: 0) * 3600 + (mi.toIntOrNull() ?: 0) * 60 + (s.toIntOrNull() ?: 0)
    }

    /**
     * Turns a @handle (or old /c/ or /user/ name) into its channel ID by
     * reading the channel's public page. Null when YouTube doesn't answer.
     */
    fun resolveHandle(handle: String): String? = runCatching {
        val conn = (URL("https://www.youtube.com/@$handle").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            // Skips the cookie-consent page YouTube shows in the UK and EU.
            setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+1")
            setRequestProperty("Accept-Language", "en-GB,en;q=0.8")
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            val html = conn.inputStream.bufferedReader().use { r ->
                val buf = CharArray(600_000)
                val n = r.read(buf, 0, buf.size)
                if (n > 0) String(buf, 0, n) else ""
            }
            Regex("\"externalId\":\"(UC[A-Za-z0-9_-]{22})\"").find(html)?.groupValues?.get(1)
                ?: Regex("youtube\\.com/channel/(UC[A-Za-z0-9_-]{22})").find(html)?.groupValues?.get(1)
                ?: Regex("\"channelId\":\"(UC[A-Za-z0-9_-]{22})\"").find(html)?.groupValues?.get(1)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /** The link to open the same thing in the YouTube app or a browser. */
    fun watchUrl(t: Target): String = when (t) {
        is Target.Video -> "https://www.youtube.com/watch?v=${t.id}" + if (t.start > 0) "&t=${t.start}s" else ""
        is Target.Playlist -> "https://www.youtube.com/playlist?list=${t.id}"
        is Target.ChannelLive -> "https://www.youtube.com/channel/${t.channelId}/live"
        is Target.Handle -> "https://www.youtube.com/@${t.handle}/live"
    }

    fun encode(t: Target): JSONObject = JSONObject().apply {
        when (t) {
            is Target.Video -> { put("type", "video"); put("id", t.id); put("start", t.start) }
            is Target.Playlist -> { put("type", "playlist"); put("id", t.id) }
            is Target.ChannelLive -> { put("type", "channel"); put("id", t.channelId) }
            is Target.Handle -> { put("type", "handle"); put("id", t.handle) }
        }
    }

    fun decode(o: JSONObject): Target? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        return when (o.optString("type")) {
            "video" -> Target.Video(id, o.optInt("start", 0))
            "playlist" -> Target.Playlist(id)
            "channel" -> Target.ChannelLive(id)
            "handle" -> Target.Handle(id)
            else -> null
        }
    }

    // ---- Your streams: kept on this device, most recently played first. ----

    private const val PREFS = "silo_plus_youtube"
    private const val KEY_ITEMS = "items"
    private const val MAX_ITEMS = 40

    data class Saved(val target: Target, val title: String, val renamed: Boolean, val lastPlayed: Long)

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(c: Context): List<Saved> {
        val arr = runCatching { JSONArray(prefs(c).getString(KEY_ITEMS, "[]")) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val t = decode(o.optJSONObject("target") ?: return@mapNotNull null) ?: return@mapNotNull null
            Saved(t, o.optString("title"), o.optBoolean("renamed"), o.optLong("lastPlayed"))
        }.sortedByDescending { it.lastPlayed }
    }

    private fun store(c: Context, items: List<Saved>) {
        val arr = JSONArray()
        items.sortedByDescending { it.lastPlayed }.take(MAX_ITEMS).forEach { s ->
            arr.put(JSONObject().apply {
                put("target", encode(s.target))
                put("title", s.title)
                put("renamed", s.renamed)
                put("lastPlayed", s.lastPlayed)
            })
        }
        prefs(c).edit().putString(KEY_ITEMS, arr.toString()).apply()
    }

    fun remember(c: Context, t: Target, title: String?) {
        val items = load(c).toMutableList()
        val old = items.firstOrNull { it.target.key == t.key }
        items.removeAll { it.target.key == t.key }
        val name = when {
            old?.renamed == true -> old.title
            !title.isNullOrBlank() -> title
            old != null && old.title.isNotBlank() -> old.title
            else -> ""
        }
        items.add(Saved(t, name, old?.renamed == true, System.currentTimeMillis()))
        store(c, items)
    }

    /** Updates the name from the player without moving the item. */
    fun updateTitle(c: Context, t: Target, title: String) {
        val items = load(c)
        val old = items.firstOrNull { it.target.key == t.key } ?: return
        if (old.renamed || old.title == title) return
        store(c, items.map { if (it.target.key == t.key) it.copy(title = title) else it })
    }

    fun rename(c: Context, t: Target, title: String) =
        store(c, load(c).map { if (it.target.key == t.key) it.copy(title = title, renamed = title.isNotBlank()) else it })

    fun remove(c: Context, t: Target) = store(c, load(c).filterNot { it.target.key == t.key })

    fun label(s: Saved): String = s.title.ifBlank {
        when (val t = s.target) {
            is Target.Video -> "YouTube video ${t.id}"
            is Target.Playlist -> "YouTube playlist"
            is Target.ChannelLive -> "Channel ${t.channelId}"
            is Target.Handle -> "@${t.handle}"
        }
    }

    fun openInYouTube(activity: Activity, t: Target) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl(t)))
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            AlertDialog.Builder(activity)
                .setTitle("YouTube isn't installed")
                .setMessage("Install the YouTube app on this device, or open ${watchUrl(t)} on another one.")
                .setPositiveButton("OK", null)
                .show()
        }
    }
}

/** The YouTube page: paste a link, then play it or pick one from Your streams. */
class YouTubeActivity : Activity() {
    private val scope = MainScope()
    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }

    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var list: LinearLayout

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@YouTubeActivity, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun focusRing(v: View, normalStroke: Int) {
        v.isFocusable = true
        v.isClickable = true
        v.setOnFocusChangeListener { view, focused ->
            view.scaleX = if (focused) 1.03f else 1f
            view.scaleY = if (focused) 1.03f else 1f
            (view.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else 1), if (focused) p.text.toArgb() else normalStroke)
        }
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = text(17f, bold = true).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(if (primary) p.onPrimary.toArgb() else p.text.toArgb())
        setPadding(dp(20), dp(13), dp(20), dp(13))
        val fill = if (primary) p.primary.toArgb() else p.surfaceElevated.toArgb()
        val stroke = if (primary) p.primary.toArgb() else p.border.toArgb()
        background = rounded(fill, stroke, 26)
        focusRing(this, stroke)
        setOnClickListener { onClick() }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isTv) {
                val inset = SiloPlusThemes.insetFraction
                val dm = resources.displayMetrics
                val side = (dm.widthPixels * inset).toInt() + dp(64)
                setPadding(side, (dm.heightPixels * inset).toInt() + dp(28), side, dp(28))
            } else {
                setPadding(dp(18), dp(18), dp(18), dp(24))
            }
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })
        fun add(v: View, top: Int = 12) = col.addView(
            v,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) },
        )

        add(text(if (isTv) 30f else 24f, bold = true).apply { text = "YouTube" }, 0)
        add(text(15f, muted = true).apply {
            text = "Play a YouTube live stream, video or playlist in OmniPlay Media. Paste a link, a video ID, " +
                "or a channel's link or @handle to watch that channel live." +
                if (isTv) "" else " You can also share a video from the YouTube app to OmniPlay Media."
        }, 6)

        input = EditText(this).apply {
            hint = "youtube.com/watch?v=…, youtu.be/…, @channel"
            setHintTextColor(p.secondaryText.toArgb())
            setTextColor(p.text.toArgb())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
            setOnFocusChangeListener { v, focused ->
                (v.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else 1), if (focused) p.primary.toArgb() else p.border.toArgb())
            }
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    playInput(); true
                } else false
            }
        }
        add(input, 18)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val play = button("Play", primary = true) { playInput() }
        row.addView(play, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!isTv) {
            val paste = button("Paste", primary = false) {
                val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager)
                    ?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
                if (clip.isNullOrBlank()) showStatus("Nothing to paste. Copy a YouTube link first.", error = true)
                else { input.setText(clip.trim()); input.setSelection(input.text.length) }
            }
            row.addView(paste, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        }
        add(row, 12)

        spinner = ProgressBar(this).apply { visibility = View.GONE }
        add(spinner, 8)
        status = text(15f, muted = true).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        add(status, 4)

        add(text(17f, bold = true).apply { text = "Your streams" }, 22)
        add(text(13f, muted = true).apply {
            text = if (isTv) "Press and hold OK on one to rename or remove it." else "Touch and hold one to rename or remove it."
        }, 2)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(list, 6)

        add(text(13f, muted = true).apply {
            text = "Plays with YouTube's own player, so YouTube's ads and rules apply. Some owners only let their videos " +
                "play on YouTube; for those, OmniPlay Media offers to open the YouTube app."
        }, 22)

        handleShare(intent)
        if (isTv) input.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        showList()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun handleShare(intent: Intent?) {
        val shared = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> intent?.getStringExtra(EXTRA_LINK)
        } ?: return
        input.setText(shared.trim())
        playInput()
    }

    private fun showStatus(message: String, error: Boolean = false) {
        status.visibility = View.VISIBLE
        status.text = message
        status.setTextColor(if (error) 0xFFFF6B6B.toInt() else p.secondaryText.toArgb())
    }

    private fun playInput() {
        val raw = input.text.toString()
        if (raw.isBlank()) {
            showStatus("Paste a YouTube link first.", error = true)
            return
        }
        val target = SiloPlusYouTube.parse(raw)
        if (target == null) {
            showStatus("That doesn't look like a YouTube link, video ID or @handle.", error = true)
            return
        }
        play(target)
    }

    private fun play(target: SiloPlusYouTube.Target, title: String? = null) {
        if (target !is SiloPlusYouTube.Target.Handle) {
            status.visibility = View.GONE
            YouTubePlayerActivity.start(this, target, title)
            return
        }
        spinner.visibility = View.VISIBLE
        showStatus("Finding @${target.handle}…")
        scope.launch {
            val id = withContext(Dispatchers.IO) { SiloPlusYouTube.resolveHandle(target.handle) }
            spinner.visibility = View.GONE
            if (id == null) {
                showStatus("Couldn't find @${target.handle}. Check the name, or paste the channel's link instead.", error = true)
                return@launch
            }
            status.visibility = View.GONE
            val channel = SiloPlusYouTube.Target.ChannelLive(id)
            // Keep the handle's entry pointing at the channel from now on.
            val old = SiloPlusYouTube.load(this@YouTubeActivity).firstOrNull { it.target.key == target.key }
            if (old != null) SiloPlusYouTube.remove(this@YouTubeActivity, target)
            YouTubePlayerActivity.start(this@YouTubeActivity, channel, old?.title?.takeIf { it.isNotBlank() } ?: title ?: "@${target.handle}")
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showList() {
        list.removeAllViews()
        val items = SiloPlusYouTube.load(this)
        if (items.isEmpty()) {
            list.addView(text(15f, muted = true).apply { text = "Streams you play show up here." })
            return
        }
        items.forEach { s ->
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 14)
                focusRing(this, p.border.toArgb())
                addView(text(16f, bold = true).apply { text = SiloPlusYouTube.label(s); maxLines = 2 })
                addView(text(13f, muted = true).apply { text = s.target.kind })
                setOnClickListener { play(s.target, s.title.takeIf { it.isNotBlank() }) }
                setOnLongClickListener { manage(s); true }
            }
            list.addView(
                rowView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
            )
        }
    }

    private fun manage(s: SiloPlusYouTube.Saved) {
        AlertDialog.Builder(this)
            .setTitle(SiloPlusYouTube.label(s))
            .setItems(arrayOf("Play", "Rename", "Open in YouTube", "Remove")) { _, which ->
                when (which) {
                    0 -> play(s.target, s.title.takeIf { it.isNotBlank() })
                    1 -> {
                        val field = EditText(this).apply {
                            setText(s.title)
                            isSingleLine = true
                            setSelection(text.length)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Rename")
                            .setView(FrameLayout(this).apply {
                                setPadding(dp(20), dp(8), dp(20), 0)
                                addView(field)
                            })
                            .setPositiveButton("Save") { _, _ ->
                                SiloPlusYouTube.rename(this, s.target, field.text.toString().trim())
                                showList()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    2 -> SiloPlusYouTube.openInYouTube(this, s.target)
                    3 -> {
                        SiloPlusYouTube.remove(this, s.target)
                        showList()
                    }
                }
            }
            .show()
    }

    companion object {
        const val EXTRA_LINK = "org.siloserver.silo.plus.youtube.LINK"

        fun start(context: Context) = context.startActivity(Intent(context, YouTubeActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

/**
 * Full-screen YouTube player. On TV the remote drives it: OK or Play/Pause
 * pauses, Left/Right and Rewind/Fast-forward skip 10 seconds, Back leaves.
 * On a phone, YouTube's own on-screen controls work as usual.
 */
class YouTubePlayerActivity : Activity() {
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var hint: TextView
    private lateinit var overlay: LinearLayout
    private lateinit var target: SiloPlusYouTube.Target
    private var ready = false
    private val hideHint = Runnable { hint.visibility = View.GONE }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        val decoded = intent.getStringExtra(EXTRA_TARGET)?.let { runCatching { SiloPlusYouTube.decode(JSONObject(it)) }.getOrNull() }
        if (decoded == null) {
            finish()
            return
        }
        target = decoded
        if (intent.getBooleanExtra(EXTRA_REMEMBER, true)) SiloPlusYouTube.remember(this, target, intent.getStringExtra(EXTRA_TITLE))

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                // Links inside the player (the YouTube logo, end screens) go to the YouTube app.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame) return false
                    val url = request.url.toString()
                    if (url.startsWith(origin())) return false
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                    return true
                }
            }
            addJavascriptInterface(Bridge(), "SiloPlus")
            isFocusable = !isTv
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 22f else 16f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { setColor(0xB0000000.toInt()); cornerRadius = dp(20).toFloat() }
            visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xE6000000.toInt())
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
        }
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
        immersive()
        web.loadDataWithBaseURL("${origin()}/", playerHtml(), "text/html", "UTF-8", null)
        if (isTv) showHint("OK: pause · ◀ ▶: skip 10 s · Back: exit", 3500)
    }

    // YouTube's embedded player wants to know which app embeds it (it refuses
    // anonymous WebView embeds), so the page's origin is the app's ID.
    private fun origin() = "https://$packageName"

    private fun embedSrc(): String {
        val common = "autoplay=1&playsinline=1&enablejsapi=1&rel=0&fs=0&iv_load_policy=3&modestbranding=1&origin=${Uri.encode(origin())}"
        return when (val t = target) {
            is SiloPlusYouTube.Target.Video -> "https://www.youtube.com/embed/${t.id}?$common" + if (t.start > 0) "&start=${t.start}" else ""
            is SiloPlusYouTube.Target.Playlist -> "https://www.youtube.com/embed/videoseries?list=${Uri.encode(t.id)}&$common"
            is SiloPlusYouTube.Target.ChannelLive -> "https://www.youtube.com/embed/live_stream?channel=${t.channelId}&$common"
            is SiloPlusYouTube.Target.Handle -> "https://www.youtube.com/embed/live_stream?channel=&$common"
        }
    }

    private fun playerHtml(): String = """
        <!DOCTYPE html>
        <html><head>
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta name="referrer" content="strict-origin-when-cross-origin">
        <style>html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}
        iframe{position:absolute;inset:0;width:100%;height:100%;border:0}</style>
        </head><body>
        <iframe id="p" src="${embedSrc()}" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe>
        <script>
          var player = null;
          function onYouTubeIframeAPIReady() {
            player = new YT.Player('p', { events: {
              onReady: function(e) {
                SiloPlus.onReady();
                try { e.target.playVideo(); } catch (x) {}
                sendTitle();
              },
              onStateChange: function(e) { SiloPlus.onState(e.data); if (e.data === 1) sendTitle(); },
              onError: function(e) { SiloPlus.onError(e.data); }
            }});
          }
          function sendTitle() {
            try { var d = player.getVideoData(); if (d && d.title) SiloPlus.onTitle(d.title, d.author || ''); } catch (x) {}
          }
          function toggle() {
            if (!player) return '';
            var s = player.getPlayerState();
            if (s === 1 || s === 3) { player.pauseVideo(); return 'paused'; }
            player.playVideo(); return 'playing';
          }
          function skip(sec) {
            if (!player) return;
            var t = player.getCurrentTime() + sec;
            player.seekTo(Math.max(0, t), true);
          }
          function step(n) { if (!player) return; if (n > 0) player.nextVideo(); else player.previousVideo(); }
        </script>
        <script src="https://www.youtube.com/iframe_api"></script>
        </body></html>
    """.trimIndent()

    private inner class Bridge {
        @JavascriptInterface
        fun onReady() = main.post { ready = true }

        @JavascriptInterface
        fun onState(state: Int) = main.post {
            if (state == 1) overlay.visibility = View.GONE
        }

        @JavascriptInterface
        fun onTitle(title: String, author: String) = main.post {
            val name = if (target is SiloPlusYouTube.Target.ChannelLive && author.isNotBlank()) "$author · $title" else title
            SiloPlusYouTube.updateTitle(this@YouTubePlayerActivity, target, name)
        }

        @JavascriptInterface
        fun onError(code: Int) = main.post { showError(code) }
    }

    @SuppressLint("SetTextI18n")
    private fun showError(code: Int) {
        val message = when (code) {
            2 -> "YouTube says this link isn't valid."
            5 -> "This device's web player can't play this video. Update Android System WebView and try again."
            100 -> "This video was removed or is private."
            101, 150, 152, 153 -> "The owner of this video only lets it play on YouTube."
            else -> "YouTube couldn't play this (error $code)."
        }
        overlay.removeAllViews()
        val p = SiloPlusThemes.p
        overlay.addView(TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 24f else 18f)
        })
        fun action(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(p.onPrimary.toArgb())
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply { setColor(p.primary.toArgb()); cornerRadius = dp(24).toFloat() }
            isFocusable = true
            isClickable = true
            setOnFocusChangeListener { v, f -> v.scaleX = if (f) 1.06f else 1f; v.scaleY = v.scaleX; v.alpha = if (f) 1f else 0.8f }
            setOnClickListener { onClick() }
        }
        val open = action("Open in YouTube") {
            SiloPlusYouTube.openInYouTube(this, target)
            finish()
        }
        overlay.addView(open, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(24) })
        overlay.addView(action("Back") { finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        overlay.visibility = View.VISIBLE
        open.requestFocus()
    }

    private fun showHint(message: String, ms: Long = 1200) {
        hint.text = message
        hint.visibility = View.VISIBLE
        main.removeCallbacks(hideHint)
        main.postDelayed(hideHint, ms)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::overlay.isInitialized || overlay.visibility == View.VISIBLE || !ready) return super.dispatchKeyEvent(event)
        val handled = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_SPACE,
            -> isTv || event.keyCode != KeyEvent.KEYCODE_DPAD_CENTER
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> isTv
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            -> true
            else -> false
        }
        if (!handled) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { web.evaluateJavascript("skip(-10)", null); showHint("⏪ 10 s") }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { web.evaluateJavascript("skip(10)", null); showHint("10 s ⏩") }
            KeyEvent.KEYCODE_MEDIA_NEXT -> web.evaluateJavascript("step(1)", null)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> web.evaluateJavascript("step(-1)", null)
            KeyEvent.KEYCODE_MEDIA_PLAY -> web.evaluateJavascript("player && player.playVideo()", null)
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { web.evaluateJavascript("player && player.pauseVideo()", null); showHint("Paused") }
            else -> if (event.repeatCount == 0) web.evaluateJavascript("toggle()") { r ->
                if (r?.contains("paused") == true) showHint("Paused") else if (r?.contains("playing") == true) showHint("▶")
            }
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onPause() {
        super.onPause()
        if (::web.isInitialized) {
            web.evaluateJavascript("player && player.pauseVideo()", null)
            web.onPause()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.onResume()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            web.loadUrl("about:blank")
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_TARGET = "org.siloserver.silo.plus.youtube.TARGET"
        private const val EXTRA_TITLE = "org.siloserver.silo.plus.youtube.TITLE"
        private const val EXTRA_REMEMBER = "org.siloserver.silo.plus.youtube.REMEMBER"

        /** [remember] off keeps it out of the saved YouTube list (trailers). */
        fun start(context: Context, target: SiloPlusYouTube.Target, title: String? = null, remember: Boolean = true) =
            context.startActivity(Intent(context, YouTubePlayerActivity::class.java).apply {
                putExtra(EXTRA_TARGET, SiloPlusYouTube.encode(target).toString())
                if (!title.isNullOrBlank()) putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_REMEMBER, remember)
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
    }
}
