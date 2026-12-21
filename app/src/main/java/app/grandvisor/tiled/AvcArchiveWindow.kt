package app.grandvisor.tiled

import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist

/** A video playlist can only nominate bytes. It cannot prove decoder admission.
 * Use programme UTC to locate the same interval even when media sequence numbers,
 * playlist start times and segment indexes differ. Never expose URIs in diagnostics. */
internal object AvcArchiveWindow {
    enum class Status {
        MISSING, GROWING, NO_CLOCK, OUTSIDE, GAP, PROTECTED, NO_MAP, DISCONTINUITY,
        MISALIGNED, INVALID, ALIGNED
    }

    class Lane(val playlist: HlsMediaPlaylist, val segment: HlsMediaPlaylist.Segment)
    class Result(val status: Status, val startUs: Long = -1, val endUs: Long = -1,
                 val lanes: List<Lane> = emptyList(), val transportStream: Boolean = false) {
        fun summary() = "avcHls=$status" +
            if (status == Status.ALIGNED) " segmentStartUs=$startUs segmentEndUs=$endUs" else ""
    }

    private fun protected(segment: HlsMediaPlaylist.Segment) =
        segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null ||
            segment.encryptionIV != null

    fun locate(playlists: List<HlsMediaPlaylist?>, positionUs: Long,
               allowTransportStream: Boolean = false): Result {
        if (playlists.size !in 2..8 || playlists.any { it == null }) return Result(Status.MISSING)
        if (positionUs < 0) return Result(Status.OUTSIDE)
        val origin = requireNotNull(playlists.first()).startTimeUs
        val lanes = ArrayList<Lane>(playlists.size)
        var start = -1L
        var end = -1L
        var transportStream = false
        try {
            val target = Math.addExact(origin, positionUs)
            for (candidate in playlists) {
                val p = requireNotNull(candidate)
                if (!p.hasEndTag) return Result(Status.GROWING)
                if (!p.hasProgramDateTime) return Result(Status.NO_CLOCK)
                if (p.protectionSchemes != null) return Result(Status.PROTECTED)
                val at = Math.subtractExact(target, p.startTimeUs)
                val hit = p.segments.binarySearchBy(at) { it.relativeStartTimeUs }
                val index = if (hit >= 0) hit else -hit - 2
                val segment = p.segments.getOrNull(index) ?: return Result(Status.OUTSIDE)
                val local = segment.relativeStartTimeUs
                if (local < 0 || segment.durationUs <= 0) return Result(Status.INVALID)
                val stop = Math.addExact(local, segment.durationUs)
                if (at !in local until stop) return Result(Status.OUTSIDE)
                if (segment.hasGapTag) return Result(Status.GAP)
                if (protected(segment)) return Result(Status.PROTECTED)
                val map = segment.initializationSegment
                if (map == null && !allowTransportStream) return Result(Status.NO_MAP)
                if (map != null && protected(map)) return Result(Status.PROTECTED)
                if (lanes.isNotEmpty() && transportStream != (map == null)) return Result(Status.MISALIGNED)
                transportStream = map == null
                if (segment.relativeDiscontinuitySequence != 0) return Result(Status.DISCONTINUITY)
                val from = Math.subtractExact(Math.addExact(p.startTimeUs, local), origin)
                val to = Math.addExact(from, segment.durationUs)
                if (lanes.isNotEmpty() && (from != start || to != end)) return Result(Status.MISALIGNED)
                start = from
                end = to
                lanes.add(Lane(p, segment))
            }
        } catch (_: ArithmeticException) {
            return Result(Status.INVALID)
        }
        return Result(Status.ALIGNED, start, end, lanes, transportStream)
    }
}
