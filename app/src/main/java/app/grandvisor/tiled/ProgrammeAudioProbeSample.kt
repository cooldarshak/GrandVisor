package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import java.io.File

/** Copy a bounded excerpt of the currently authorized commentary for the isolated A/B. */
internal object ProgrammeAudioProbeSample {
    private const val MAX_BYTES = 2_000_000
    private const val MAX_DURATION_US = 10_000_000L
    private const val MAX_CAPTURE_US = 20_000_000L

    fun copy(reader: CmafHttpReader, uri: Uri, startUs: Long, durationUs: Long,
             positionUs: Long, videoDurationUs: Long, destination: File): Long? {
        val response = reader.read(uri, MAX_BYTES)
        val playlist = try {
            HlsPlaylistParser().parse(response.uri, response.bytes.inputStream()) as? HlsMediaPlaylist
        } finally {
            response.bytes.fill(0)
        } ?: return null
        if (!playlist.hasEndTag || playlist.discontinuitySequence != 0 || !playlist.hasProgramDateTime ||
            !ArchiveAudioSelectionPlan.sameTimeline(playlist.startTimeUs,startUs,playlist.durationUs,durationUs) ||
            playlist.segments.isEmpty() || playlist.tags.any {
                it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE"
            }) return null

        // Both playlists have validated programme dates, but their first
        // media groups can start at different absolute times.
        val audioPositionUs = positionUs + (startUs - playlist.startTimeUs)
        val index = playlist.segments.indexOfLast { it.relativeStartTimeUs <= audioPositionUs }
        val first = playlist.segments.getOrNull(index) ?: return null
        if (audioPositionUs - first.relativeStartTimeUs >= first.durationUs || first.durationUs !in 1..MAX_DURATION_US)
            return null
        val init = first.initializationSegment ?: return null
        if (!clear(init)) return null
        val segments = mutableListOf(first)
        val endUs = audioPositionUs + videoDurationUs.coerceIn(2_000_000L, MAX_DURATION_US) + 100_000L
        for (nextIndex in index + 1 until minOf(playlist.segments.size,index + 5)) {
            val next = playlist.segments[nextIndex]
            val previous = segments.last()
            val previousEndUs = previous.relativeStartTimeUs + previous.durationUs
            if (previousEndUs >= endUs || next.relativeStartTimeUs != previousEndUs ||
                next.durationUs <= 0L || next.initializationSegment !== init ||
                next.relativeStartTimeUs + next.durationUs - first.relativeStartTimeUs > MAX_CAPTURE_US) break
            segments += next
        }
        if (segments.any { !clear(it) || it.relativeDiscontinuitySequence != first.relativeDiscontinuitySequence })
            return null

        fun read(segment: HlsMediaPlaylist.Segment, limit: Int) = reader.read(
            UriUtil.resolveToUri(playlist.baseUri, segment.url), limit, segment.byteRangeOffset,
            segment.byteRangeLength, validateContainerFraming = true
        ).bytes

        val initialization = read(init, MAX_BYTES)
        var copied = false
        try {
            val report = CmafBoxInspector.inspect(initialization)
            val track = report.tracks.singleOrNull()
            val trackId = track?.trackId ?: return null
            if (report.errors.isNotEmpty() || track.handler != "soun" || track.sampleEntry != "mp4a" ||
                track.encrypted || track.sampleDescriptionCount != 1 || initialization.size >= MAX_BYTES) return null
            destination.outputStream().use { output ->
                output.write(initialization)
                var remaining = MAX_BYTES - initialization.size
                for (segment in segments) {
                    val fragment = read(segment, remaining)
                    try {
                        val inspected = CmafBoxInspector.inspect(fragment, report)
                        if (inspected.errors.isNotEmpty() || inspected.fragments.isEmpty() ||
                            inspected.fragments.any { it.trackId != trackId || it.sampleEncryptionBoxPresent ||
                                it.sampleGroupEncryptionPresent || it.sampleAuxiliarySizesPresent || it.sampleAuxiliaryOffsetsPresent })
                            return null
                        output.write(fragment)
                        remaining -= fragment.size
                    } finally {
                        fragment.fill(0)
                    }
                }
                copied = true
            }
        } finally {
            initialization.fill(0)
            if (!copied) destination.delete()
        }
        return first.relativeStartTimeUs - audioPositionUs
    }

    private fun clear(segment: HlsMediaPlaylist.Segment) = !segment.hasGapTag &&
        segment.drmInitData == null && segment.fullSegmentEncryptionKeyUri == null
}
