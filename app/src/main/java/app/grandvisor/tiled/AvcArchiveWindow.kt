package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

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
                 val lanes: List<Lane> = emptyList(), val transportStream: Boolean = false,
                 val startDeltaUs: Long? = null, val endDeltaUs: Long? = null) {
        fun summary() = "avcHls=$status" + when (status) {
            Status.ALIGNED -> " segmentStartUs=$startUs segmentEndUs=$endUs mapless=$transportStream"
            Status.MISALIGNED -> if (startDeltaUs == null) "" else " startDeltaUs=$startDeltaUs endDeltaUs=$endDeltaUs"
            else -> ""
        }
    }

    private fun protected(segment: HlsMediaPlaylist.Segment) =
        segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null ||
            segment.encryptionIV != null

    // Transport PTS is a 33-bit 90 kHz counter. Conversion at each end can
    // lose one microsecond. An interval between fractional ticks can also
    // straddle one tick. Never move the programme cut to hide clock drift.
    internal fun continuesTransportClock(previousStartUs: Long, previousPtsUs: Long,
                                         startUs: Long, ptsUs: Long): Boolean {
        if (previousStartUs < 0L || startUs <= previousStartUs) return false
        val wrapUs = (1L shl 33) * 1_000_000L / 90_000L
        val expectedUs = startUs - previousStartUs
        if (expectedUs >= wrapUs) return false
        val observedUs = Math.floorMod(Math.floorMod(ptsUs, wrapUs) -
            Math.floorMod(previousPtsUs, wrapUs), wrapUs)
        val tolerance = if (expectedUs % 100L == 0L) 1L else AvcCadence.CLOCK_TOLERANCE_US
        return observedUs in expectedUs - tolerance..expectedUs + tolerance
    }

    /** A mismatched current transport parent can be followed by matching
     * manifest intervals. Only consider the next programme
     * boundary, and leave a further matching window for lookahead. */
    internal fun nextCommonTransportWindow(playlists: List<HlsMediaPlaylist>, positionUs: Long,
                                           bufferedUntilUs: Long): Result? {
        val programme = playlists.firstOrNull() ?: return null
        val at = programme.segments.binarySearchBy(positionUs) { it.relativeStartTimeUs }
        val index = if (at >= 0) at + 1 else -at - 1
        val nextStart = programme.segments.getOrNull(index)?.relativeStartTimeUs ?: return null
        if (nextStart <= positionUs || nextStart >= bufferedUntilUs) return null
        val next = locate(playlists, nextStart, allowTransportStream = true)
        if (next.status != Status.ALIGNED || !next.transportStream || next.endUs > bufferedUntilUs) return null
        val follow = locate(playlists, next.endUs, allowTransportStream = true)
        if (follow.status != Status.ALIGNED || !follow.transportStream || follow.startUs != next.endUs) return null
        return next
    }

    /** Search only playlist headers. A short interval may be followed by several
     * more camera boundaries before a usable window. The transport still verifies
     * each actual pair of parents, IDRs and PTS before any decoder changes hands. */
    internal fun phasedStart(playlists: List<HlsMediaPlaylist>, earliestUs: Long,
                             horizonUs: Long, runwayUs: Long,
                             programmeOriginUs: Long? = null): Long? {
        if (playlists.size !in 2..MAX_AVC_FEEDS || earliestUs < 0 || horizonUs <= earliestUs || runwayUs <= 0) return null
        val origin = programmeOriginUs ?: playlists.first().startTimeUs
        if (playlists.any { !it.hasProgramDateTime || !it.hasEndTag || it.protectionSchemes != null ||
                it.startTimeUs <= 0 || it.segments.size < 2 || !AvcManifestBootstrap.usesTransportStream(it) }) return null
        var cursor = earliestUs
        try {
            while (cursor < horizonUs) {
                var frontier = Long.MAX_VALUE
                var ready = true
                for (playlist in playlists) {
                    val offset = Math.subtractExact(playlist.startTimeUs, origin)
                    val local = Math.subtractExact(cursor, offset)
                    if (local < 0) {
                        frontier = minOf(frontier, offset)
                        ready = false
                        continue
                    }
                    val hit = playlist.segments.binarySearchBy(local) { it.relativeStartTimeUs }
                    val index = if (hit >= 0) hit else -hit - 2
                    if (index !in 0 until playlist.segments.lastIndex) return null
                    val segment = playlist.segments[index]
                    if (segment.hasGapTag || protected(segment) || segment.relativeDiscontinuitySequence != 0 ||
                        segment.initializationSegment != null || segment.durationUs <= 0L) return null
                    val from = Math.addExact(offset, segment.relativeStartTimeUs)
                    val stop = Math.addExact(from, segment.durationUs)
                    if (cursor !in from until stop) return null
                    if (from < 0) ready = false
                    frontier = minOf(frontier, stop)
                }
                if (ready && frontier - cursor >= runwayUs) return cursor
                if (frontier <= cursor) return null
                cursor = frontier
            }
        } catch (_: ArithmeticException) { return null }
        return null
    }

    fun locate(playlists: List<HlsMediaPlaylist?>, positionUs: Long,
               allowTransportStream: Boolean = false): Result {
        if (playlists.size !in 2..MAX_AVC_FEEDS || playlists.any { it == null }) return Result(Status.MISSING)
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
                if (lanes.isNotEmpty() && (from != start || to != end))
                    return Result(Status.MISALIGNED, startDeltaUs = Math.subtractExact(from, start),
                        endDeltaUs = Math.subtractExact(to, end))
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
