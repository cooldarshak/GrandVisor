package app.grandvisor.tiled

import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist

/** Shares only the position-to-segment mapping. Each feed retains its own media and init. */
internal object FiniteHlsTimeline {
    fun canShareIndexes(reference: HlsMediaPlaylist, playlists: List<HlsMediaPlaylist>): Boolean {
        val segments = reference.segments
        if (playlists.isEmpty() || !reference.hasEndTag || !reference.hasProgramDateTime || segments.isEmpty() ||
            segments.indices.any { i ->
                segments[i].durationUs <= 0 || i > 0 && segments[i].relativeStartTimeUs <= segments[i - 1].relativeStartTimeUs
            }) return false
        return playlists.all { candidate ->
            candidate === reference || candidate.hasEndTag && candidate.hasProgramDateTime &&
                candidate.startTimeUs == reference.startTimeUs &&
                candidate.mediaSequence == reference.mediaSequence &&
                candidate.discontinuitySequence == reference.discontinuitySequence &&
                candidate.durationUs == reference.durationUs &&
                candidate.segments.size == segments.size &&
                segments.indices.all { index ->
                    val expected = segments[index]
                    val actual = candidate.segments[index]
                    actual.relativeStartTimeUs == expected.relativeStartTimeUs &&
                        actual.durationUs == expected.durationUs &&
                        actual.relativeDiscontinuitySequence == expected.relativeDiscontinuitySequence &&
                        actual.hasGapTag == expected.hasGapTag
                }
        }
    }
}
