package org.siloserver.silo.common.ui.components

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.AudioManager
import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.RawResourceDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import org.siloserver.silo.common.R

/**
 * Initial app-loading animation shown before the root navigation graph is ready.
 *
 * [minVisibleMillis] keeps the splash up at least that long after playback
 * starts; [maxVisibleMillis] (0 = uncapped) force-completes even if the video
 * is still playing or stalled — mirroring StartupSplashView's 4s
 * `maximumDisplayDuration` on Apple, where the splash never outlives the cap.
 */
@OptIn(UnstableApi::class)
@Composable
fun StartupSplashVideo(
    modifier: Modifier = Modifier,
    resizeMode: StartupSplashResizeMode = StartupSplashResizeMode.Fit,
    backgroundColor: Color = Color.Black,
    minVisibleMillis: Long = 0L,
    maxVisibleMillis: Long = 0L,
    portrait: Boolean = false,
    onPlaybackComplete: () -> Unit = {},
) {
    val context = LocalContext.current
    val currentOnPlaybackComplete = rememberUpdatedState(onPlaybackComplete)
    val completionDispatched = remember { AtomicBoolean(false) }
    val playbackStarted = remember { AtomicBoolean(false) }
    var playbackFinished by remember { mutableStateOf(false) }
    var playbackVisibleStartedAt by remember { mutableStateOf(0L) }
    var videoAspectRatio by remember { mutableStateOf<Float?>(null) }
    // Tier the asset to what this device's decoder actually sustains — a 4K60
    // splash decoded into garbled half-frames on an onn 4K stick. See
    // [startupSplashRes].
    val splashRes = remember { startupSplashRes(context, portrait) }
    val player = remember(context, splashRes) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
            // OmniPlay Media: the splash has sound. It never takes audio focus, so it
            // can't stop what another app is playing; see [splashVolume].
            volume = splashVolume(context)
            setMediaItem(
                MediaItem.fromUri(
                    RawResourceDataSource.buildRawResourceUri(splashRes),
                ),
            )
            prepare()
            playWhenReady = false
        }
    }

    LaunchedEffect(playbackFinished, minVisibleMillis) {
        if (!playbackFinished) return@LaunchedEffect
        val elapsed = (SystemClock.elapsedRealtime() - playbackVisibleStartedAt).coerceAtLeast(0L)
        val remaining = (minVisibleMillis - elapsed).coerceAtLeast(0L)
        if (remaining > 0L) delay(remaining)
        completionDispatched.dispatchOnce(currentOnPlaybackComplete.value)
    }

    // Hard cap: complete even if the video is still playing (or never started —
    // a stalled prepare must not hold the app hostage). Re-anchors to the
    // playback-visible timestamp once playback actually starts.
    LaunchedEffect(maxVisibleMillis, playbackVisibleStartedAt) {
        if (maxVisibleMillis <= 0L) return@LaunchedEffect
        val elapsed = if (playbackVisibleStartedAt == 0L) {
            0L
        } else {
            (SystemClock.elapsedRealtime() - playbackVisibleStartedAt).coerceAtLeast(0L)
        }
        val remaining = (maxVisibleMillis - elapsed).coerceAtLeast(0L)
        if (remaining > 0L) delay(remaining)
        completionDispatched.dispatchOnce(currentOnPlaybackComplete.value)
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            private var fallbackTried = false
            private var firstFrameShown = false

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    playbackFinished = true
                }
            }

            // OmniPlay Media: the display cap counts from the first picture, so a slow
            // start doesn't cut off the name, which is only complete near the end.
            override fun onRenderedFirstFrame() {
                if (firstFrameShown) return
                firstFrameShown = true
                playbackVisibleStartedAt = SystemClock.elapsedRealtime()
            }

            // OmniPlay Media: a phone that can't decode the tall video gets the
            // smallest one instead of no splash.
            override fun onPlayerError(error: PlaybackException) {
                if (fallbackTried || splashRes == R.raw.startup_splash) {
                    playbackFinished = true
                    return
                }
                fallbackTried = true
                val fallback = RawResourceDataSource.buildRawResourceUri(R.raw.startup_splash)
                player.setMediaItem(MediaItem.fromUri(fallback))
                player.prepare()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                videoAspectRatio = videoSize.aspectRatioOrNull()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
    ) {
        // A bare SurfaceView in an AspectRatioFrameLayout, not a PlayerView:
        // PlayerView inflates its whole control bar from XML even with
        // useController = false, which cost ~70 ms on a Shield's first frame.
        AndroidView(
            factory = { ctx ->
                AspectRatioFrameLayout(ctx).apply {
                    this.resizeMode = resizeMode.toPlayerViewResizeMode()
                    setBackgroundColor(AndroidColor.TRANSPARENT)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    val surface = SurfaceView(ctx)
                    addView(
                        surface,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    player.setVideoSurfaceView(surface)
                    post {
                        if (playbackStarted.compareAndSet(false, true)) {
                            playbackVisibleStartedAt = SystemClock.elapsedRealtime()
                            player.seekTo(0)
                            player.playWhenReady = true
                            player.play()
                        }
                    }
                }
            },
            update = { view ->
                videoAspectRatio?.let { ratio ->
                    // Omniplay: the wide fallback video on an upright phone is
                    // shown whole; filling the screen would cut off the name.
                    if (portrait && ratio > 1f) {
                        view.resizeMode = StartupSplashResizeMode.Fit.toPlayerViewResizeMode()
                    }
                    view.setAspectRatio(ratio)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

enum class StartupSplashResizeMode {
    Fit,
    Crop,
}

@OptIn(UnstableApi::class)
private fun StartupSplashResizeMode.toPlayerViewResizeMode(): Int =
    when (this) {
        StartupSplashResizeMode.Fit -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        StartupSplashResizeMode.Crop -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    }

/**
 * OmniPlay Media: full, or silent when another app is playing or a phone is on silent
 * or vibrate. The box's or phone's own media volume sets how loud it is.
 */
private fun splashVolume(context: Context): Float {
    val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0f
    val tv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    val silenced = !tv && audio.ringerMode != AudioManager.RINGER_MODE_NORMAL
    return if (silenced || audio.isMusicActive) 0f else 1f
}

private fun AtomicBoolean.dispatchOnce(block: () -> Unit) {
    if (compareAndSet(false, true)) block()
}

private fun VideoSize.aspectRatioOrNull(): Float? =
    if (width > 0 && height > 0) width * pixelWidthHeightRatio / height else null
