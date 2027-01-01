package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.siloserver.silo.common.thememusic.ThemeMusicService
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Omniplay: themes for titles that have none on Silo or a connected server.
 *
 * ThemerrDB (github.com/LizardByte/ThemerrDB) is a community list that maps
 * TMDB IDs to the title's theme on YouTube. It needs no key.
 */
object OnlineThemes {
    private const val API = "https://themerr.lizardbyte.dev/ThemerrDB"

    /** TMDB path to YouTube video ID, "" for a title the list does not have. */
    private val known = ConcurrentHashMap<String, String>()

    private val VIDEO = Regex("(?:[?&]v=|youtu\\.be/|/embed/)([\\w-]{11})(?![\\w-])")

    /** The video in a ThemerrDB entry's link; null when there is none or YouTube would refuse to play it. */
    internal fun videoId(link: String, embeddable: Boolean = true, status: String = "available"): String? =
        if (embeddable && status == "available") VIDEO.find(link)?.groupValues?.get(1) else null

    private fun videoId(entry: JSONObject): String? {
        val availability = entry.optJSONObject("youtube_theme_availability") ?: JSONObject()
        return videoId(
            entry.optString("youtube_theme_url"),
            availability.optBoolean("embeddable", true),
            availability.optString("status", "available"),
        )
    }

    /** The YouTube ID of the title's theme, or null when there is none or the list did not answer. */
    suspend fun find(show: Boolean, tmdbId: String): String? {
        if (tmdbId.isEmpty() || !tmdbId.all { it in '0'..'9' }) return null
        val path = (if (show) "tv_shows" else "movies") + "/themoviedb/$tmdbId"
        known[path]?.let { return it.ifEmpty { null } }
        return withContext(Dispatchers.IO) {
            runCatching {
                val c = URL("$API/$path.json").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 8_000
                    c.readTimeout = 8_000
                    when (c.responseCode) {
                        200 -> videoId(JSONObject(c.inputStream.bufferedReader().use { it.readText() })).orEmpty()
                        404 -> ""
                        else -> null
                    }
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
        }?.also { known[path] = it }?.ifEmpty { null }
    }
}

/**
 * Omniplay: plays [theme] in YouTube's own player, in a corner of a title's
 * page. YouTube requires the player to stay visible and at least 200 by 200,
 * with nothing drawn over it. It goes away when the theme ends, when the page
 * leaves the screen, and when anything else starts playing. On TV it never
 * takes the remote's focus.
 */
@Composable
fun OnlineThemePlayer(service: ThemeMusicService, theme: OnlineTheme?, tv: Boolean, modifier: Modifier = Modifier) {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = state.isAtLeast(Lifecycle.State.STARTED)
    var playing by remember { mutableStateOf<OnlineTheme?>(null) }
    LaunchedEffect(visible, theme) {
        // Like every theme, it never starts over audio that is already playing.
        playing = theme?.takeIf { visible && (playing?.videoId == it.videoId || !service.otherAudioActive()) }
    }
    LaunchedEffect(service) { service.interruptions.collect { playing = null } }
    val current = playing ?: return

    Column(
        modifier
            .width(if (tv) 300.dp else 320.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF16181D)),
    ) {
        Row(Modifier.height(if (tv) 28.dp else 40.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                "♪  ${current.title}",
                Modifier.weight(1f).padding(horizontal = 12.dp),
                style = TextStyle(color = Color.White, fontSize = if (tv) 11.sp else 13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!tv) {
                Box(
                    Modifier.size(40.dp).clickable { playing = null }.semantics { contentDescription = "Stop theme music" },
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText("✕", style = TextStyle(color = Color.White, fontSize = 15.sp))
                }
            }
        }
        key(current) { ThemeWebPlayer(current, tv) { playing = null } }
    }
}

@SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
@Composable
private fun ThemeWebPlayer(theme: OnlineTheme, tv: Boolean, onDone: () -> Unit) {
    val done by rememberUpdatedState(onDone)
    AndroidView(
        modifier = Modifier.width(320.dp).height(200.dp),
        factory = { context ->
            val frame = FrameLayout(context).apply { setBackgroundColor(AndroidColor.BLACK) }
            val main = Handler(Looper.getMainLooper())
            // A device without a working WebView simply has no online themes.
            runCatching {
                val web = WebView(context).apply {
                    setBackgroundColor(AndroidColor.BLACK)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        // Links inside the player (YouTube's logo) open outside this page.
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            if (!tv) runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            return true
                        }
                    }
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onDone() {
                                main.post { done() }
                            }
                        },
                        "OmniplayTheme",
                    )
                    if (tv) {
                        isFocusable = false
                        isFocusableInTouchMode = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    }
                }
                if (tv) frame.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                frame.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                // YouTube refuses embeds that do not say which app they are in.
                val origin = "https://${context.packageName}"
                web.loadDataWithBaseURL("$origin/", themePlayerHtml(theme, origin), "text/html", "UTF-8", null)
            }.onFailure { main.post { done() } }
            frame
        },
        onRelease = { frame ->
            val web = frame.getChildAt(0) as? WebView
            frame.removeAllViews()
            web?.loadUrl("about:blank")
            web?.destroy()
        },
    )
}

/** About as loud as a title's own theme (ThemeMusicPlayer.TARGET_VOLUME). */
private const val VOLUME_PERCENT = 35

internal fun themePlayerHtml(theme: OnlineTheme, origin: String): String = """
    <!DOCTYPE html>
    <html><head>
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="strict-origin-when-cross-origin">
    <style>html,body{margin:0;height:100%;background:#000;overflow:hidden}
    iframe{position:absolute;inset:0;width:100%;height:100%;border:0}</style>
    </head><body>
    <iframe id="p" src="https://www.youtube.com/embed/${theme.videoId}?autoplay=1&playsinline=1&enablejsapi=1&rel=0&fs=0&origin=$origin${if (theme.loop) "&loop=1&playlist=${theme.videoId}" else ""}"
      allow="autoplay; encrypted-media"></iframe>
    <script>
      var loop = ${theme.loop};
      function onYouTubeIframeAPIReady() {
        new YT.Player('p', { events: {
          onReady: function(e) { e.target.setVolume($VOLUME_PERCENT); e.target.playVideo(); },
          onStateChange: function(e) {
            // A looping video starts over by itself (loop and playlist above).
            if (e.data === YT.PlayerState.ENDED && !loop) OmniplayTheme.onDone();
          },
          onError: function() { OmniplayTheme.onDone(); }
        }});
      }
    </script>
    <script src="https://www.youtube.com/iframe_api" onerror="OmniplayTheme.onDone()"></script>
    </body></html>
""".trimIndent()
