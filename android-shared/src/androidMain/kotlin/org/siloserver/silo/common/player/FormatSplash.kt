package org.siloserver.silo.common.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * [FormatSplashView] for the Compose players. [shownFor] remembers the last
 * title announced; keep it outside anything that leaves the screen, so coming
 * back from picture-in-picture doesn't announce the title again.
 */
@Composable
fun FormatSplash(
    title: String,
    ready: Boolean,
    labels: List<String>,
    large: Boolean,
    shownFor: MutableState<String?>,
    modifier: Modifier = Modifier,
) {
    key(title) {
        val alreadyShown = remember { shownFor.value == title }
        if (!alreadyShown) {
            AndroidView(
                modifier = modifier,
                factory = { context -> FormatSplashView(context, large).apply { onShown = { shownFor.value = it } } },
                update = { view -> if (ready) view.offer(title, labels) },
            )
        }
    }
}
