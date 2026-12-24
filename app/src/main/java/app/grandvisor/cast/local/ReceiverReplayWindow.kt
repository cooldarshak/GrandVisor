package app.grandvisor.cast.local

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashSegmentIndex
import androidx.media3.exoplayer.dash.manifest.DashManifest

/** Starting coordinates for a frozen, explicit relay manifest with one period. */
@OptIn(UnstableApi::class)
internal object ReceiverReplayWindow {
    /** The native relay exposes explicit independent video segments. Only a
     * boundary also covered by programme audio can become a replacement cut. */
    fun nextNativeCutMs(manifest: DashManifest, originMs: Long, positionMs: Long,
                        actualWindowStartUs: Long, maxWaitMs: Long): Long? {
        if (maxWaitMs <= 0L || startPositionMs(manifest, originMs, positionMs, actualWindowStartUs) == null) return null
        val index = manifest.getPeriod(0).adaptationSets.singleOrNull { it.type == C.TRACK_TYPE_VIDEO }
            ?.representations?.singleOrNull()?.index ?: return null
        val durationUs = manifest.getPeriodDurationUs(0)
        val periodPositionUs = (positionMs - originMs) * 1_000L
        val next = index.getSegmentNum(periodPositionUs, durationUs) + 1L
        if (next - index.firstSegmentNum !in 0L until index.getSegmentCount(durationUs)) return null
        val boundaryMs = originMs + (index.getTimeUs(next) + 999L) / 1_000L
        if (boundaryMs - positionMs !in 1L..maxWaitMs ||
            startPositionMs(manifest, originMs, boundaryMs, actualWindowStartUs) == null) return null
        return boundaryMs
    }

    fun startPositionMs(manifest: DashManifest, originMs: Long, targetMs: Long,
                        actualWindowStartUs: Long? = null): Long? {
        if (originMs < 0 || targetMs < originMs || targetMs > 604_800_000L || manifest.periodCount != 1) return null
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

    private fun DashSegmentIndex.covers(positionUs: Long, periodDurationUs: Long): Boolean {
        val segment = getSegmentNum(positionUs, periodDurationUs)
        val startUs = getTimeUs(segment)
        val durationUs = getDurationUs(segment, periodDurationUs)
        return durationUs > 0 && positionUs >= startUs && positionUs < Math.addExact(startUs, durationUs)
    }
}
