package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.StreamKey
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist

/** Actual source master and selected variant, not a guessed subtitle endpoint. */
internal data class ArchiveCaptionRendition(val uri: Uri, val language: String, val label: String)

internal data class ArchiveCaptionSource(
    val masterUri: Uri,
    val streamKeys: List<StreamKey>,
    val renditions: List<ArchiveCaptionRendition>,
) {
    // F1HlsFeedCapture includes the chosen VIDEO variant before the verified
    // subtitle keys. The installed Media3 child is filtered to TEXT only.
    // Only that first variant index can change during a video-only splice.
    private fun hasVerifiedKeyShape(): Boolean =
        renditions.isNotEmpty() && streamKeys.size == renditions.size + 1 &&
            streamKeys.first().groupIndex == HlsMultivariantPlaylist.GROUP_INDEX_VARIANT &&
            streamKeys.all { it.periodIndex == 0 && it.streamIndex >= 0 } &&
            (1 until streamKeys.size).all {
                streamKeys[it].groupIndex == HlsMultivariantPlaylist.GROUP_INDEX_SUBTITLE
            }

    companion object {
        fun canRetain(current: ArchiveCaptionSource?, next: ArchiveCaptionSource?): Boolean {
            if (current == next) return true
            if (current == null || next == null || current.masterUri != next.masterUri ||
                current.renditions != next.renditions || !current.hasVerifiedKeyShape() ||
                !next.hasVerifiedKeyShape()) return false
            return (1 until current.streamKeys.size).all { current.streamKeys[it] == next.streamKeys[it] }
        }

        fun matchesTimeline(
            text: HlsMediaPlaylist, programme: HlsMediaPlaylist, clock: HlsMediaPlaylist,
        ): Boolean {
            fun agreesWith(video: HlsMediaPlaylist): Boolean {
                val segmentTolerance = video.targetDurationUs.coerceIn(1L, 20_000_000L)
                val compatibleOrigin = !text.hasProgramDateTime || !video.hasProgramDateTime ||
                    kotlin.math.abs(text.startTimeUs - video.startTimeUs) <= 250_000L
                return compatibleOrigin && kotlin.math.abs(text.durationUs - video.durationUs) <= segmentTolerance
            }
            return agreesWith(programme) && agreesWith(clock)
        }
    }
}
