package org.siloserver.silo.common.plugins

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.siloserver.silo.common.emby.MediaServerResume
import org.siloserver.silo.common.plus.SiloPlusCinema
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard

/**
 * OmniPlay Media's own rows at the top of Home on phone and TV: Live TV · Recently
 * watched, then Continue watching on your Emby, Jellyfin and Plex servers.
 */
object SiloPlusHome {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastMedia = 0L

    /** Fetches both rows again; call when Home comes into view. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        SiloPlusCinema.refresh(app)
        scope.launch { runCatching { LiveTvRecents.sync(app) } }
        val now = System.currentTimeMillis()
        if (now - lastMedia < 3_000) return
        lastMedia = now
        scope.launch { runCatching { MediaServerResume.refresh(app) } }
    }

    /** The rows to put above Silo's own; [showLive] is off while Live TV is hidden. */
    fun sections(live: List<LiveTvRecents.Recent>, media: List<MediaServerResume.Entry>, showLive: Boolean): List<ResolvedSection> =
        listOfNotNull(if (showLive) LiveTvRecents.section(live) else null, MediaServerResume.section(media))

    fun isSection(id: String): Boolean = id == LiveTvRecents.SECTION_ID || id == MediaServerResume.SECTION_ID || id == SiloPlusCinema.SECTION_ID

    /** Cards that show no item count. */
    fun isCardSource(source: String): Boolean = source == LiveTvRecents.SOURCE || source == MediaServerResume.SOURCE || source == SiloPlusCinema.SOURCE

    /** Opens a OmniPlay Media card; false when it's one of Silo's own. */
    fun open(context: Context, card: SectionCollectionCard): Boolean = when {
        LiveTvRecents.isRecentCard(card) -> { LiveTvRecents.open(context, card); true }
        MediaServerResume.isCard(card) -> { MediaServerResume.open(context, card); true }
        SiloPlusCinema.isCard(card) -> { SiloPlusCinema.open(context, card); true }
        else -> false
    }
}
