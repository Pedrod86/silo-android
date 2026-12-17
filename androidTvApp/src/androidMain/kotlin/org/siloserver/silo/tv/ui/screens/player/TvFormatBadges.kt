package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import org.siloserver.silo.common.player.formatBadges

/** "4K", "Dolby Vision", "Dolby Atmos": the stream playing now. */
@Composable
internal fun tvFormatBadges(state: TvPlayerViewModel.UiState): List<String> {
    val fileId = state.selectedFileId ?: state.mediaFileId
    val version = state.fileVersions.firstOrNull { it.fileId == fileId }
    val ordinal = state.playbackPlan?.selectedTracks?.audioIndex ?: state.desiredAudioOrdinal
    val badges = state.stats.formatBadges(
        plan = state.playbackPlan,
        audioTrack = ordinal?.let { version?.audioTracks?.getOrNull(it) },
        fileName = version?.let { it.fileName ?: it.filePath?.substringAfterLast('/') }?.takeIf { ordinal == 0 },
    )
    // The stats change every second or so; hand out a new list only when the labels do.
    return remember(badges) { badges }
}

@Composable
internal fun TvFormatBadge(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(TvPlayerChrome.Chip)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(text = text.uppercase(), style = TvPlayerType.Eyebrow.copy(color = TvPlayerChrome.Paper), maxLines = 1)
    }
}
