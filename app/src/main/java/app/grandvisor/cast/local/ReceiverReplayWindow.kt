package app.grandvisor.cast.local

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashSegmentIndex
import androidx.media3.exoplayer.dash.manifest.DashManifest
import org.json.JSONObject

/** Starting coordinates for a frozen, explicit relay manifest with one period. */
@OptIn(UnstableApi::class)
internal object ReceiverReplayWindow {
    private const val REPLAY_LIMIT_MS = 604_800_000L

    // Search no more than one observed F1 group. The actual boundary always
    // comes from both explicit manifests and the selected programme audio.
    fun automaticCutWindowMs(bufferedMs: Long): Long =
        (bufferedMs.coerceAtLeast(0L) - app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
            .coerceIn(0L, 1_920L)

    data class AlignedCut(val programmeTimeUs: Long, val oldWindowEndUs: Long,
                          val oldPeriodEndUs: Long, val newWindowStartUs: Long) {
        val programmePositionMs: Long get() = (programmeTimeUs + 999L) / 1_000L
    }

    /** Queued periods use an exact whole-audio boundary and keep the installed track identity. */
    fun programmeEdgesMatch(incumbent: DashManifest, incumbentOriginUs: Long,
                            candidate: DashManifest, candidateOriginUs: Long,
                            cut: AlignedCut, programme: Int): Boolean {
        fun track(manifest: DashManifest) = manifest.getPeriod(0).adaptationSets.asSequence()
            .filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { it.representations.asSequence() }
            .singleOrNull { it.format.id == NativeAudioControl.representationId(programme) }
        if (incumbent.periodCount != 1 || candidate.periodCount != 1) return false
        val oldTrack = track(incumbent) ?: return false
        val newTrack = track(candidate) ?: return false
        if (oldTrack.format != newTrack.format) return false
        val oldIndex = oldTrack.index?.takeIf { it.isExplicit } ?: return false
        val oldCutUs = cut.programmeTimeUs - incumbentOriginUs
        val oldDuration = incumbent.getPeriodDurationUs(0)
        if (oldCutUs <= 0L || oldIndex.getSegmentCount(oldDuration) <= 0 ||
            !oldIndex.covers(oldCutUs - 1L, oldDuration)) return false
        val oldSegment = oldIndex.getSegmentNum(oldCutUs - 1L, oldDuration)
        return Math.addExact(oldIndex.getTimeUs(oldSegment), oldIndex.getDurationUs(oldSegment, oldDuration)) == oldCutUs &&
            programmeStartsAt(candidate, candidateOriginUs, cut, programme)
    }

    fun programmeStartsAt(manifest: DashManifest, originUs: Long, cut: AlignedCut, programme: Int): Boolean {
        if (manifest.periodCount != 1) return false
        val index = manifest.getPeriod(0).adaptationSets.asSequence().filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { it.representations.asSequence() }
            .singleOrNull { it.format.id == NativeAudioControl.representationId(programme) }
            ?.index?.takeIf { it.isExplicit } ?: return false
        val positionUs = cut.programmeTimeUs - originUs
        val duration = manifest.getPeriodDurationUs(0)
        return index.getSegmentCount(duration) > 0 && index.covers(positionUs, duration) &&
            index.getTimeUs(index.getSegmentNum(positionUs, duration)) == positionUs
    }

    /** Millisecond-only peers are valid normal loads, but cannot prove an exact common cut. */
    fun programmeOriginUs(stream: JSONObject?): Long? {
        stream ?: return null
        val origin = when (val value = stream.opt("originUs")) {
            is Long -> value
            is Int -> value.toLong()
            else -> return null
        }
        return origin.takeIf { it in 0L..REPLAY_LIMIT_MS * 1_000L &&
            it / 1_000L == stream.optLong("originMs", -1L) }
    }

    /** Both atlases must contain the same independently decodable boundary on
     * the programme clock. The old atlas must be able to play up to it. */
    fun nextAlignedNativeCut(
        incumbent: DashManifest, incumbentOriginUs: Long, candidate: DashManifest, candidateOriginUs: Long,
        positionMs: Long, incumbentWindowStartUs: Long, candidateWindowStartUs: Long, maxWaitMs: Long,
    ): AlignedCut? {
        if (positionMs !in 0L..REPLAY_LIMIT_MS ||
            incumbentWindowStartUs < 0L || candidateWindowStartUs < 0L ||
            incumbentOriginUs !in 0L..REPLAY_LIMIT_MS * 1_000L || candidateOriginUs !in 0L..REPLAY_LIMIT_MS * 1_000L)
            return null
        val positionUs = positionMs * 1_000L
        val candidatePositionUs = positionUs - candidateOriginUs
        val candidateVideo = videoIndex(candidate) ?: return null
        val candidateDuration = candidate.getPeriodDurationUs(0)
        if (!candidateVideo.covers(candidatePositionUs, candidateDuration)) return null
        val next = candidateVideo.getSegmentNum(candidatePositionUs, candidateDuration) + 1L
        if (next - candidateVideo.firstSegmentNum !in 0L until candidateVideo.getSegmentCount(candidateDuration)) return null
        val candidateCutUs = candidateVideo.getTimeUs(next)
        val boundaryUs = Math.addExact(candidateCutUs, candidateOriginUs)
        val incumbentVideo = videoIndex(incumbent) ?: return null
        val incumbentDuration = incumbent.getPeriodDurationUs(0)
        val incumbentCut = boundaryUs - incumbentOriginUs
        if (incumbentCut <= incumbentWindowStartUs || candidateCutUs < candidateWindowStartUs ||
            !incumbentVideo.covers(incumbentCut - 1L, incumbentDuration)) return null
        val previous = incumbentVideo.getSegmentNum(incumbentCut - 1L, incumbentDuration)
        val previousEnd = Math.addExact(incumbentVideo.getTimeUs(previous),
            incumbentVideo.getDurationUs(previous, incumbentDuration))
        val cut = AlignedCut(boundaryUs, incumbentCut - incumbentWindowStartUs, incumbentCut, candidateCutUs - candidateWindowStartUs)
        return cut.takeIf { previousEnd == incumbentCut && it.programmePositionMs - positionMs in 1L..maxWaitMs &&
            startPositionMs(candidate, candidateOriginUs / 1_000L, it.programmePositionMs, candidateWindowStartUs) != null }
    }

    fun startPositionMs(manifest: DashManifest, originMs: Long, targetMs: Long,
                        actualWindowStartUs: Long? = null): Long? {
        if (originMs < 0 || targetMs < originMs || targetMs > REPLAY_LIMIT_MS || manifest.periodCount != 1) return null
        val period = manifest.getPeriod(0)
        if (period.startMs != 0L) return null
        val tracks = period.adaptationSets.filter { it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO }
        if (tracks.count { it.type == C.TRACK_TYPE_VIDEO } != 1 || tracks.none { it.type == C.TRACK_TYPE_AUDIO }) return null
        val durationUs = manifest.getPeriodDurationUs(0)

        // Media3 derives its window start from the latest first segment of
        // the audio and video sets. The relay exposes one explicit rendition per set.
        val indexes = tracks.map { track ->
            track.representations.singleOrNull()?.index?.takeIf {
                it.isExplicit && it.getSegmentCount(durationUs) > 0
            } ?: return null
        }
        val firstCommonUs = indexes.maxOf { it.getTimeUs(it.firstSegmentNum) }.coerceAtLeast(0L)
        // Preflight estimates the common start from the manifest. At prepare,
        // Media3 supplies the actual offset, including any live-window trim.
        val windowStartUs = actualWindowStartUs ?: firstCommonUs
        if (windowStartUs < 0L) return null
        val targetUs = (targetMs - originMs) * 1_000L
        if (targetUs < maxOf(windowStartUs, firstCommonUs)) return null
        val startMs = (targetUs - windowStartUs + 999L) / 1_000L
        val actualUs = windowStartUs + startMs * 1_000L
        return startMs.takeIf { indexes.all { index -> index.covers(actualUs, durationUs) } }
    }

    private fun videoIndex(manifest: DashManifest): DashSegmentIndex? =
        if (manifest.periodCount != 1 || manifest.getPeriod(0).startMs != 0L) null else
            manifest.getPeriod(0).adaptationSets.singleOrNull { it.type == C.TRACK_TYPE_VIDEO }
                ?.representations?.singleOrNull()?.index?.takeIf {
                    it.isExplicit && it.getSegmentCount(manifest.getPeriodDurationUs(0)) > 0
                }

    private fun DashSegmentIndex.covers(positionUs: Long, periodDurationUs: Long): Boolean {
        if (positionUs < 0L) return false
        val segment = getSegmentNum(positionUs, periodDurationUs)
        val startUs = getTimeUs(segment)
        val durationUs = getDurationUs(segment, periodDurationUs)
        return durationUs > 0 && positionUs >= startUs && positionUs < Math.addExact(startUs, durationUs)
    }
}
