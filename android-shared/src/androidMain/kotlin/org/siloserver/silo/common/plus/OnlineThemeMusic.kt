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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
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
 * OmniPlay Media: themes for titles that have none on Silo or a connected server.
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

/** A theme playing in a title page's banner (see [ThemeVideoPlayer]). */
@Stable
class ThemeVideo internal constructor(val theme: OnlineTheme, internal val tv: Boolean, internal val onDone: () -> Unit) {
    /** How far it has played, so it carries on when the banner scrolls back into view. */
    @Volatile
    internal var seconds = 0
}

/** The theme the title page's banner should play; null on pages without one. */
val LocalThemeVideo = compositionLocalOf<ThemeVideo?> { null }

/**
 * OmniPlay Media: [theme] while this page may play it. It ends when the theme does,
 * when the page leaves the screen, and when anything else starts playing.
 */
@Composable
fun rememberThemeVideo(service: ThemeMusicService, theme: OnlineTheme?, tv: Boolean): ThemeVideo? {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = state.isAtLeast(Lifecycle.State.STARTED)
    var playing by remember { mutableStateOf<ThemeVideo?>(null) }
    LaunchedEffect(visible, theme) {
        if (theme != null && visible && playing?.theme == theme) return@LaunchedEffect
        // Like every theme, it never starts over audio that is already playing.
        val start = theme != null && visible && (playing?.theme?.videoId == theme.videoId || !service.otherAudioActive())
        playing = if (start) ThemeVideo(theme!!, tv) { playing = null } else null
    }
    LaunchedEffect(service) { service.interruptions.collect { playing = null } }
    return playing
}

/**
 * OmniPlay Media: [video] in YouTube's own player, as part of a title page's banner.
 * YouTube requires the player to stay in view, at least 200 by 200, with
 * nothing drawn over it, so the banner gives it a place of its own. On TV it
 * never takes the remote's focus; on a phone it has a way to stop it.
 */
@Composable
fun ThemeVideoPlayer(video: ThemeVideo, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.End) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            key(video) { ThemeWebPlayer(video, Modifier.fillMaxWidth().height((maxWidth * 9f / 16f).coerceAtLeast(200.dp))) }
        }
        if (!video.tv) {
            Box(
                Modifier.height(THEME_STOP_HEIGHT).clickable { video.onDone() }.padding(horizontal = 14.dp)
                    .semantics { contentDescription = "Stop theme music" },
                contentAlignment = Alignment.Center,
            ) {
                BasicText("✕  Stop theme", style = TextStyle(color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp))
            }
        }
    }
}

/** The height a [ThemeVideoPlayer] of [width] takes up, its stop button included. */
fun themeVideoHeight(width: Dp, tv: Boolean): Dp = (width * 9f / 16f).coerceAtLeast(200.dp) + if (tv) 0.dp else THEME_STOP_HEIGHT

private val THEME_STOP_HEIGHT = 36.dp

@SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
@Composable
private fun ThemeWebPlayer(video: ThemeVideo, modifier: Modifier) {
    val tv = video.tv
    AndroidView(
        modifier = modifier,
        factory = { context ->
            // Chromium must not keep a drag from the page: it still has to scroll.
            val frame = object : FrameLayout(context) {
                override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
            }.apply { setBackgroundColor(AndroidColor.BLACK) }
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
                                main.post { video.onDone() }
                            }

                            @JavascriptInterface
                            fun onTime(seconds: Int) {
                                video.seconds = seconds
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
                web.loadDataWithBaseURL("$origin/", themePlayerHtml(video.theme, origin, video.seconds), "text/html", "UTF-8", null)
            }.onFailure { main.post { video.onDone() } }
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

internal fun themePlayerHtml(theme: OnlineTheme, origin: String, startSeconds: Int = 0): String = """
    <!DOCTYPE html>
    <html><head>
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <meta name="referrer" content="strict-origin-when-cross-origin">
    <style>html,body{margin:0;height:100%;background:#000;overflow:hidden}
    iframe{position:absolute;inset:0;width:100%;height:100%;border:0}</style>
    </head><body>
    <iframe id="p" src="https://www.youtube.com/embed/${theme.videoId}?autoplay=1&playsinline=1&enablejsapi=1&controls=0&disablekb=1&iv_load_policy=3&rel=0&fs=0&origin=$origin${if (startSeconds > 0) "&start=$startSeconds" else ""}${if (theme.loop) "&loop=1&playlist=${theme.videoId}" else ""}"
      allow="autoplay; encrypted-media"></iframe>
    <script>
      var loop = ${theme.loop};
      function onYouTubeIframeAPIReady() {
        new YT.Player('p', { events: {
          onReady: function(e) {
            e.target.setVolume($VOLUME_PERCENT); e.target.playVideo();
            setInterval(function() { OmniplayTheme.onTime(Math.floor(e.target.getCurrentTime() || 0)); }, 1000);
          },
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
