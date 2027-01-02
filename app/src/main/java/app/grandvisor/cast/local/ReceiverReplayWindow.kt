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
    // Keep the UI-thread scan bounded even if a relay offers unusually short parts.
    private const val MAX_CUT_PROBES = 16
    private const val REPLAY_LIMIT_MS = 604_800_000L

    /** A validated new manual load may supersede an automatic one. An
     * automatic continuation may never take over a pending manual load. */
    fun mayReplace(automatic:Boolean,existingAutomatic:Boolean?) =
        app.grandvisor.CameraDecision.replace(automatic,existingAutomatic)

    /** The receiver never subtracts the phone's monotonic clock. Optional
     * work shares one local budget from receipt, including validation and
     * setup. Expiry cannot invalidate a safe cut already present in cache. */
    fun remainingOptionalMs(receivedMs:Long,nowMs:Long,maximumMs:Long):Long {
        if (receivedMs<0 || nowMs<receivedMs || maximumMs<=0) return 0L
        app.grandvisor.CameraDecision.receiverBudget(receivedMs,nowMs,maximumMs)?.let { return it }
        return minOf(maximumMs,(700L-(nowMs-receivedMs)).coerceAtLeast(0L))
    }

    // Search no more than one observed F1 group. The actual boundary always
    // comes from both explicit manifests and the selected programme audio.
    fun automaticCutWindowMs(bufferedMs: Long): Long =
        (bufferedMs.coerceAtLeast(0L) - app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
            .coerceIn(0L, 1_920L)

    // Searching the local index does not extend the optional LAN wait.
    // A written PCM edge can hide the next joint cut beyond two near windows.
    fun queuedCutWindowMs(bufferedMs: Long, automatic: Boolean, nearMs: Long): Long =
        if (automatic || bufferedMs >= 2L * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS)
            automaticCutWindowMs(bufferedMs)
        else minOf(nearMs, automaticCutWindowMs(bufferedMs))

    /** The renderer and the audible PCM sink can consume an edge while
     * the receiver validates a replacement. Never join an obsolete transfer
     * for a different edge or spend the portion already committed to audio.
     * Missing PCM is only a preparation estimate. Queueing requires proof. */
    fun stageWaitMs(stagedMs: Long?, desiredMs: Long, positionMs: Long, schedulingMs: Long,
                    pcmUs: Long?, capMs: Long): Long {
        if (stagedMs != desiredMs || positionMs !in 0..REPLAY_LIMIT_MS ||
            desiredMs !in 0..REPLAY_LIMIT_MS || capMs <= 0 || schedulingMs <= 0) return 0L
        app.grandvisor.CameraDecision.receiverWait(desiredMs,positionMs,schedulingMs,pcmUs ?: 0L,capMs)?.let { return it }
        val delta = desiredMs - positionMs
        if (delta <= schedulingMs) return 0L
        val runway = delta - schedulingMs
        val pcm = pcmUs ?: 0L
        if (pcm !in 0L until runway * 1_000L) return 0L
        return minOf(capMs, runway - (pcm + 999L) / 1_000L)
    }

    /** Manual picks may use the paired receiver's bounded two-lane reader
     * only for the same authorized programme and an unread joint cut. The
     * receiver still checks both manifests and the live PCM frontier again. */
    fun manualMotionReady(sameProgramme: Boolean, authorized: Boolean, bufferedMs: Long,
                          cutInMs: Long, schedulingMs: Long): Boolean =
        sameProgramme && authorized && (app.grandvisor.CameraDecision.receiverReady(bufferedMs,cutInMs,schedulingMs)
            ?: (schedulingMs > 0 && cutInMs > schedulingMs &&
            bufferedMs >= 2L * app.grandvisor.PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS &&
            cutInMs <= automaticCutWindowMs(bufferedMs)))

    data class AlignedCut(val programmeTimeUs: Long, val oldWindowEndUs: Long,
                          val oldPeriodEndUs: Long, val newWindowStartUs: Long) {
        val programmePositionMs: Long get() = (programmeTimeUs + 999L) / 1_000L
    }

    /** Queued periods use an exact whole-audio boundary and keep the installed track identity. */
    fun programmeEdgesMatch(incumbent: DashManifest, incumbentOriginUs: Long,
                            candidate: DashManifest, candidateOriginUs: Long,
                            cut: AlignedCut, programme: Int, positionUs: Long? = null): Boolean {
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
        val fromUs = positionUs?.minus(incumbentOriginUs) ?: (oldCutUs - 1L)
        return oldIndex.endsAt(fromUs, oldCutUs, oldDuration) &&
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
        wholeProgramme: Int? = null, consumedUs: Long = 0L,
    ): AlignedCut? {
        if (positionMs !in 0L..REPLAY_LIMIT_MS || consumedUs < 0L ||
            incumbentWindowStartUs < 0L || candidateWindowStartUs < 0L ||
            incumbentOriginUs !in 0L..REPLAY_LIMIT_MS * 1_000L || candidateOriginUs !in 0L..REPLAY_LIMIT_MS * 1_000L)
            return null
        val positionUs = positionMs * 1_000L
        val candidatePositionUs = positionUs - candidateOriginUs
        val candidateVideo = videoIndex(candidate) ?: return null
        val candidateDuration = candidate.getPeriodDurationUs(0)
        if (!candidateVideo.covers(candidatePositionUs, candidateDuration)) return null
        val incumbentVideo = videoIndex(incumbent) ?: return null
        val incumbentDuration = incumbent.getPeriodDurationUs(0)
        val count = candidateVideo.getSegmentCount(candidateDuration)
        var segment = candidateVideo.getSegmentNum(candidatePositionUs, candidateDuration)
        // A relay can expose several video edges per programme-audio segment.
        // A video-only edge or PCM already submitted to AudioTrack must not
        // hide the first complete, still writable A/V cut in the same window.
        val probes = if (wholeProgramme == null) 1 else MAX_CUT_PROBES
        for (attempt in 0 until probes) {
            if (segment - candidateVideo.firstSegmentNum !in 0L until (count - 1L)) return null
            val end = Math.addExact(candidateVideo.getTimeUs(segment),
                candidateVideo.getDurationUs(segment, candidateDuration))
            val candidateCutUs = candidateVideo.getTimeUs(++segment)
            if (end != candidateCutUs) return null
            val boundaryUs = Math.addExact(candidateCutUs, candidateOriginUs)
            val incumbentCut = boundaryUs - incumbentOriginUs
            val cut = AlignedCut(boundaryUs, incumbentCut - incumbentWindowStartUs, incumbentCut,
                candidateCutUs - candidateWindowStartUs)
            if (cut.programmePositionMs - positionMs !in 1L..maxWaitMs) return null
            if (boundaryUs - positionUs <= consumedUs || candidateCutUs < candidateWindowStartUs ||
                incumbentCut <= incumbentWindowStartUs) continue
            if (!incumbentVideo.endsAt(positionUs - incumbentOriginUs, incumbentCut, incumbentDuration)) continue
            if (wholeProgramme != null && !programmeEdgesMatch(incumbent, incumbentOriginUs,
                    candidate, candidateOriginUs, cut, wholeProgramme, positionUs)) continue
            if (startPositionMs(candidate, candidateOriginUs / 1_000L, cut.programmePositionMs,
                    candidateWindowStartUs) != null) return cut
        }
        return null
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

    /** Walking past an unusable cut must never bridge a gap in either incumbent track. */
    private fun DashSegmentIndex.endsAt(fromUs: Long, cutUs: Long, periodUs: Long): Boolean {
        if (fromUs < 0L || cutUs <= fromUs || getSegmentCount(periodUs) <= 0L ||
            !covers(cutUs - 1L, periodUs)) return false
        var segment = getSegmentNum(cutUs - 1L, periodUs)
        var endUs = cutUs
        repeat(MAX_CUT_PROBES) {
            if (segment < firstSegmentNum) return false
            val start = getTimeUs(segment)
            if (start >= endUs || Math.addExact(start, getDurationUs(segment, periodUs)) != endUs) return false
            if (start <= fromUs) return true
            endUs = start
            segment--
        }
        return false
    }

    private fun DashSegmentIndex.covers(positionUs: Long, periodDurationUs: Long): Boolean {
        if (positionUs < 0L) return false
        val segment = getSegmentNum(positionUs, periodDurationUs)
        val startUs = getTimeUs(segment)
        val durationUs = getDurationUs(segment, periodDurationUs)
        return durationUs > 0 && positionUs >= startUs && positionUs < Math.addExact(startUs, durationUs)
    }
}
