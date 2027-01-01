package org.siloserver.silo.playback

import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.shuffle.Shuffle
import org.siloserver.silo.model.shuffle.ShuffleScope
import org.siloserver.silo.network.ApiResult

/** One movie or episode in a [LocalChannel]'s loop. */
@Serializable
data class ChannelProgramme(
    val contentId: String,
    val title: String,
    /** How long the guide gives it. */
    val seconds: Long,
    val seriesTitle: String? = null,
    val seasonNumber: Int = 0,
    val episodeNumber: Int = 0,
    val overview: String = "",
) {
    /** "Friends · S2 E5 · The One…", or a movie's own title. */
    val label: String
        get() = seriesTitle?.let { "$it · S$seasonNumber E$episodeNumber" + if (title.isBlank()) "" else " · $title" } ?: title
}

/** A programme with its place in the loop and when it is on, in epoch seconds. */
data class ChannelAiring(val index: Int, val programme: ChannelProgramme, val start: Long, val stop: Long)

/**
 * OmniPlay Media My Channels: a channel made from the viewer's own library. It is a
 * loop of programmes that has been running since [anchor] (epoch seconds), so
 * what is on now follows from the clock alone and nothing has to keep running.
 */
@Serializable
data class LocalChannel(
    val id: String,
    val name: String,
    /** collection, series, studio, network or person. */
    val kind: String,
    /** The collection, series or person id, or the studio's name. */
    val ref: String,
    val anchor: Long,
    val programmes: List<ChannelProgramme> = emptyList(),
    /** When [programmes] was last checked against the library, epoch seconds. */
    val checkedAt: Long = 0,
) {
    private val loop: Long get() = programmes.sumOf { it.seconds }

    /** What is on at [time]; null for an empty channel. */
    fun at(time: Long): ChannelAiring? = between(time, time + 1).firstOrNull()

    /** Everything on air at some point from [from] until [to]. */
    fun between(from: Long, to: Long): List<ChannelAiring> {
        val total = loop
        if (total <= 0 || to <= from) return emptyList()
        var start = from - (from - anchor).mod(total)
        val out = mutableListOf<ChannelAiring>()
        while (start < to) {
            programmes.forEachIndexed { i, p ->
                val stop = start + p.seconds
                if (stop > from && start < to) out += ChannelAiring(i, p, start, stop)
                start = stop
            }
        }
        return out
    }

    /**
     * This channel with [fresh] programmes. The order only changes when the
     * library did, and what is on [now] stays on at the same point.
     */
    fun refreshed(fresh: List<ChannelProgramme>, now: Long): LocalChannel {
        if (fresh.isEmpty() || fresh.map { it.contentId }.toSet() == programmes.map { it.contentId }.toSet()) return copy(checkedAt = now)
        val on = at(now)
        val index = fresh.indexOfFirst { it.contentId == on?.programme?.contentId }
        val start = if (on != null && index >= 0) on.start - fresh.take(index).sumOf { it.seconds } else now
        return copy(programmes = fresh, anchor = start, checkedAt = now)
    }

    companion object {
        const val MAX_CHANNELS = 10
        const val MAX_PROGRAMMES = 400

        /**
         * One running order out of [sources]: each movie on its own, each
         * series as its episodes. The sources are mixed at random but every
         * series keeps its episodes in order; a lone series just plays through.
         */
        fun arrange(sources: List<List<ChannelProgramme>>, seed: Int): List<ChannelProgramme> {
            val random = Random(seed)
            val share = if (sources.isEmpty()) 0 else (MAX_PROGRAMMES / sources.size).coerceAtLeast(10)
            val parts = if (sources.size == 1) sources else sources.map { source ->
                // A long series gives a stretch of episodes, not always its first ones.
                if (source.size <= share) source else source.drop(random.nextInt(source.size - share + 1)).take(share)
            }
            val turns = parts.flatMapIndexed { i, part -> List(part.size) { i } }.let { if (parts.size == 1) it else it.shuffled(random) }
            val next = IntArray(parts.size)
            return turns.map { parts[it][next[it]++] }.distinctBy { it.contentId }.take(MAX_PROGRAMMES)
        }
    }
}

/** The channels of the active profile, for the players. The apps load and save them. */
object LocalChannels {
    val channels = MutableStateFlow<List<LocalChannel>>(emptyList())

    private const val PREFIX = "channel:"

    /**
     * The shuffle id a player is opened with to play [channel] from its
     * programme [index] on. The players then take what comes next from the
     * channel, and save no watch progress.
     */
    fun playId(channel: LocalChannel, index: Int): String = "$PREFIX${channel.id}:$index"

    fun isChannel(shuffleId: String?): Boolean = shuffleId?.startsWith(PREFIX) == true

    internal fun source(shuffleId: String): ShuffleSource {
        val id = shuffleId.removePrefix(PREFIX).substringBeforeLast(':')
        return ChannelSource(shuffleId, shuffleId.substringAfterLast(':').toIntOrNull() ?: 0) { channels.value.firstOrNull { it.id == id } }
    }
}

/** Plays a channel's loop through the same steps as a server shuffle. */
private class ChannelSource(private val playId: String, private var index: Int, private val find: () -> LocalChannel?) : ShuffleSource {
    // Kept from the first read, so a refresh of the channel can't move the place.
    private var channel: LocalChannel? = null
    private var skipped = 0

    override suspend fun get(id: String) = answer()

    override suspend fun advance(id: String, fromContentId: String): ApiResult<Shuffle> {
        val list = programmes()
        // A repeated press for the same programme plays the same next one.
        if (list.isNotEmpty() && list[index.mod(list.size)].contentId == fromContentId) {
            index += 1 + skipped
            skipped = 0
        }
        return answer()
    }

    override suspend fun skip(id: String, nextContentId: String): ApiResult<Shuffle> {
        // Never round to what is playing.
        if (skipped < programmes().size - 2) skipped++ else skipped = 0
        return answer()
    }

    override suspend fun delete(id: String): ApiResult<Unit> = ApiResult.Success(Unit)

    private fun programmes(): List<ChannelProgramme> = (channel ?: find()?.also { channel = it })?.programmes.orEmpty()

    private fun answer(): ApiResult<Shuffle> {
        val list = programmes()
        val from = channel
        if (from == null || list.isEmpty()) return ApiResult.Error(404, "not_found", "The channel is gone.")
        return ApiResult.Success(
            Shuffle(
                id = playId,
                scope = ShuffleScope(kind = "channel", id = from.id, title = from.name),
                current = list[index.mod(list.size)].card(),
                next = list[(index + 1 + skipped).mod(list.size)].card(),
            ),
        )
    }

    private fun ChannelProgramme.card() = SectionItem(
        contentId = contentId,
        type = if (seriesTitle != null) "episode" else "movie",
        title = title,
        seriesTitle = seriesTitle,
        seasonNumber = seasonNumber.takeIf { seriesTitle != null },
        episodeNumber = episodeNumber.takeIf { seriesTitle != null },
        runtime = (seconds / 60).toInt(),
        overview = overview.ifBlank { null },
    )
}
