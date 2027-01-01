package org.siloserver.silo.common.player

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlaybackExecutionPlan

/**
 * What a server or file name says about the audio track playing. Only refines
 * the format the player reports: a Matroska file doesn't mark its E-AC3 or
 * TrueHD track as Atmos, but the server's track title usually does.
 */
data class AudioFormatHint(val codec: String?, val description: String)

/**
 * OmniPlay Media: the short labels the players show for what is playing, such as
 * "4K", "Dolby Vision", "Dolby Atmos" or "Dolby Digital+", "5.1".
 *
 * They describe the stream as it plays, not the file on the server: a Dolby
 * Vision file played through its HDR10 layer says HDR10, and a track the
 * server converted to AAC says AAC.
 */
object PlaybackFormatBadges {

    fun labels(
        width: Int?,
        height: Int?,
        range: DecodedVideoDynamicRange,
        audioFormat: String?,
        audioChannels: Int?,
        hint: AudioFormatHint? = null,
    ): List<String> = buildList {
        resolution(width, height)?.let { add(it) }
        rangeLabel(range)?.let { add(it) }
        val audio = audioLabel(audioFormat, hint)
        audio?.let { add(it) }
        // Object audio has no fixed layout; the count is only its core's.
        if (audio != null && audio != ATMOS && audio != DTS_X) channelsLabel(audioChannels)?.let { add(it) }
    }

    /** By width first, so a widescreen film cropped to 3840×1600 is still 4K. */
    fun resolution(width: Int?, height: Int?): String? {
        val w = maxOf(width ?: 0, height ?: 0)
        val h = minOf(width ?: 0, height ?: 0)
        return when {
            w <= 0 || h <= 0 -> null
            w >= 7000 || h >= 4000 -> "8K"
            w >= 3200 || h >= 2000 -> "4K"
            w >= 2400 || h >= 1400 -> "1440p"
            w >= 1800 || h >= 1000 -> "1080p"
            w >= 1200 || h >= 700 -> "720p"
            else -> "SD"
        }
    }

    fun rangeLabel(range: DecodedVideoDynamicRange): String? = when (range) {
        DecodedVideoDynamicRange.DolbyVision -> "Dolby Vision"
        DecodedVideoDynamicRange.Hdr10Plus -> "HDR10+"
        DecodedVideoDynamicRange.Hdr10 -> "HDR10"
        DecodedVideoDynamicRange.Hlg -> "HLG"
        DecodedVideoDynamicRange.Sdr, DecodedVideoDynamicRange.Unknown -> null
    }

    /** [format] is the playing track's MIME type or RFC 6381 codec string. */
    @OptIn(UnstableApi::class)
    fun audioLabel(format: String?, hint: AudioFormatHint? = null): String? {
        val family = family(format) ?: return null
        // A hint about another codec describes the original, not this stream.
        val said = hint?.takeIf { family(it.codec) == family }?.description.orEmpty()
        return when (family) {
            Family.EAC3 -> if (isJoc(format) || ATMOS_WORD.containsMatchIn(said)) ATMOS else "Dolby Digital+"
            Family.TRUEHD -> if (ATMOS_WORD.containsMatchIn(said)) ATMOS else "Dolby TrueHD"
            Family.AC4 -> "Dolby AC-4"
            Family.AC3 -> "Dolby Digital"
            Family.DTS -> when {
                format.equals(MimeTypes.AUDIO_DTS_X, ignoreCase = true) || DTS_X_WORD.containsMatchIn(said) -> DTS_X
                format.equals(MimeTypes.AUDIO_DTS_HD, ignoreCase = true) || DTS_HD_WORD.containsMatchIn(said) -> "DTS-HD"
                else -> "DTS"
            }
            Family.AAC -> "AAC"
            Family.FLAC -> "FLAC"
            Family.ALAC -> "ALAC"
            Family.OPUS -> "Opus"
            Family.VORBIS -> "Vorbis"
            Family.MP3 -> "MP3"
            Family.MPEG -> "MPEG audio"
            Family.PCM -> "PCM"
        }
    }

    private fun channelsLabel(channels: Int?): String? = when (channels) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        else -> null
    }

    private enum class Family { EAC3, TRUEHD, AC4, AC3, DTS, AAC, FLAC, ALAC, OPUS, VORBIS, MP3, MPEG, PCM }

    private fun isJoc(format: String?): Boolean =
        format != null && (format.contains("joc", ignoreCase = true) || format.contains("ec+3", ignoreCase = true))

    private fun family(format: String?): Family? {
        val id = format?.trim()?.lowercase()?.substringAfterLast('/')?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            id.startsWith("eac3") || id.startsWith("e-ac-3") || id.startsWith("ec-3") || id.startsWith("ec+3") -> Family.EAC3
            id.startsWith("true-hd") || id.startsWith("truehd") || id.startsWith("mlp") -> Family.TRUEHD
            id.startsWith("ac4") || id.startsWith("ac-4") -> Family.AC4
            id.startsWith("ac3") || id.startsWith("ac-3") -> Family.AC3
            id.startsWith("vnd.dts") || id.startsWith("dts") || id.startsWith("dca") -> Family.DTS
            id == "mp4a.6b" || id == "mp4a.69" || id == "mpeg" || id.startsWith("mp3") -> Family.MP3
            id.startsWith("mp4a") || id.startsWith("aac") -> Family.AAC
            id.startsWith("flac") -> Family.FLAC
            id.startsWith("alac") -> Family.ALAC
            id.startsWith("opus") -> Family.OPUS
            id.startsWith("vorbis") -> Family.VORBIS
            id.startsWith("mpeg-l") || id == "mp2" -> Family.MPEG
            id.startsWith("raw") || id.startsWith("pcm") || id.startsWith("wav") -> Family.PCM
            else -> null
        }
    }

    private const val ATMOS = "Dolby Atmos"
    private const val DTS_X = "DTS:X"
    private val ATMOS_WORD = Regex("""(?i)(?<![a-z])atmos(?![a-z])""")
    private val DTS_X_WORD = Regex("""(?i)dts[ :._-]?x(?![a-z0-9])""")
    private val DTS_HD_WORD = Regex("""(?i)dts[ ._-]?hd""")
}

/**
 * The badges for a title in Silo's own player. [audioTrack] is the server's
 * entry for the track in force; [fileName] counts only for a file's first
 * track, which is the one a release name describes.
 */
fun PlayerStatsSnapshot.formatBadges(
    plan: PlaybackExecutionPlan?,
    audioTrack: AudioTrack?,
    fileName: String? = null,
): List<String> {
    val planned = plannedVideoDynamicRange(plan?.source?.hdrFormat)
    val range = when (hdrMode) {
        "Dolby Vision" -> DecodedVideoDynamicRange.DolbyVision
        "HDR10" ->
            if (planned == DecodedVideoDynamicRange.Hdr10Plus) planned else DecodedVideoDynamicRange.Hdr10
        "HLG" -> DecodedVideoDynamicRange.Hlg
        "SDR" -> DecodedVideoDynamicRange.Sdr
        // The decoder hasn't said; nothing is claimed before there is a picture.
        else -> if (videoWidth != null) planned else DecodedVideoDynamicRange.Unknown
    }
    val hint = audioTrack?.let { track ->
        AudioFormatHint(
            codec = track.codec,
            description = listOfNotNull(
                track.title, track.embeddedTitle, track.channelLayout, fileName,
                "Atmos".takeIf { plan?.claims?.audio?.atmosPreserved == true },
                plan?.claims?.audio?.dtsVariant,
            ).joinToString(" "),
        )
    }
    return PlaybackFormatBadges.labels(
        width = videoWidth,
        height = videoHeight,
        range = range,
        audioFormat = audioMimeType ?: audioCodec,
        audioChannels = audioChannels,
        hint = hint,
    )
}
