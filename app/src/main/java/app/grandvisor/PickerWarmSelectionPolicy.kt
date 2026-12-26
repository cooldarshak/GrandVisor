package app.grandvisor

import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow

/** A validated source playlist/init is independent of the number of other
 * selected cameras, but not of the effective requested rendition or position. */
internal object PickerWarmSelectionPolicy {
    // A direct player has no splice queue. Without an exact programme
    // clock from its own finite playlist only prerequisites can be warmed.
    const val PICKER_BUDGET_MS = 2_500L
    private const val PLAYBACK_FLOOR_MS = 6_000L
    private const val MIN_COMPANION_MS = 500L

    /** The programme occupies the first lane. A replacement preserves every other lane's order. */
    fun <T> preparedOrder(incumbent: List<T>, incoming: List<T>, replacementIndex: Int?): List<T>? {
        if (incumbent.isEmpty() || incoming.isEmpty()) return null
        if (replacementIndex == null) return incumbent + incoming
        if (replacementIndex !in 1..incumbent.lastIndex || incoming.size != 1) return null
        return incumbent.toMutableList().apply { this[replacementIndex] = incoming.single() }
    }

    fun <T : Any> retainsPreparedTiles(incumbent: List<T>, selected: List<T>, expectedCount: Int,
                                       replacedIndex: Int? = null): Boolean =
        selected.size == expectedCount && incumbent.indices.all {
            it == replacedIndex || selected.getOrNull(it) === incumbent[it]
        }

    /** Clear local staging passes an exact height for every lane. The lead
     * height sizes preparation and never replaces a camera's explicit pin. */
    fun exactClearPreferredHeight(qualities: List<VideoQuality>, allPinned: Boolean): Int? {
        if (!allPinned || qualities.any { it.targetHeight <= 0 }) return null
        return qualities.firstOrNull()?.targetHeight
    }

    /** Leave time for an actual read. A closed picker always wakes the
     * listener sooner. The timeout is measured from the original choice. */
    fun companionWaitMs(elapsedMs: Long): Long =
        if (elapsedMs in 0 until PICKER_BUDGET_MS - MIN_COMPANION_MS)
            PICKER_BUDGET_MS - MIN_COMPANION_MS - elapsedMs else 0L

    // A low-RAM device with enough headroom may fetch the manifests and
    // init for an explicit pick. Never warm a video on that route.
    fun metadataOnly(reserveMs: Long, programmeReads: Int, lowRam: Boolean): Boolean =
        lowRam || reserveMs < PLAYBACK_FLOOR_MS || programmeReads > (if (reserveMs >= 12_000L) 2 else 1)

    // Media3 reports buffered media time, while the I/O budget is wall time.
    // A press can prepare metadata sooner than a speculative video read.
    fun allowDirectPress(visible:Int, reserveMs:Long, buffering:Boolean, recovery:Boolean,
                         playing:Boolean, live:Boolean, clear:Boolean, speed:Float):Boolean =
        visible==1 && !buffering && !recovery && playing && !live && clear &&
            (speed==1f || speed==1.5f) && reserveMs >= (PLAYBACK_FLOOR_MS * speed).toLong()

    // Never compete with an active programme read below the old 12 s margin.
    // At an idle origin leave six seconds even after the full picker budget.
    fun directVideoAllowed(reserveMs:Long, speed:Float, programmeReads:Int):Boolean {
        if (programmeReads !in 0..1 || (speed!=1f && speed!=1.5f)) return false
        val margin = if (programmeReads==0) PLAYBACK_FLOOR_MS + PICKER_BUDGET_MS else 12_000L
        return reserveMs >= (margin * speed).toLong()
    }

    // A direct replay has no decoder queue against which to validate
    // another parent. Only share the primary camera's exact media window.
    fun directCompanionWindow(primary: PickerMediaWindow, current: PickerMediaWindow?,
                              speed: Float, reserveMs: Long, programmeReads: Int,
                              remainingMs: Long): PickerMediaWindow? =
        current?.takeIf {
            it == primary && speed == 1f && reserveMs >= 12_000L &&
                programmeReads == 0 && remainingMs in MIN_COMPANION_MS..PICKER_BUDGET_MS
        }

    /** Inspect the current Media3 snapshot only. This is an I/O hint,
     * never authority to splice or change the replay clock. */
    fun directWindow(playlist: HlsMediaPlaylist?,
                     windowStartMs: Long?, positionMs: Long, speed: Float): PickerMediaWindow? {
        if (playlist == null || !playlist.hasEndTag || !playlist.hasProgramDateTime ||
            playlist.protectionSchemes != null || playlist.segments.size !in 1..4096 ||
            playlist.startTimeUs <= 0 || playlist.startTimeUs / 1000 != windowStartMs ||
            (speed != 1f && speed != 1.5f) || positionMs < 0 || positionMs > Long.MAX_VALUE / 1000 - 2400) return null
        // Only the direct player uses a speed-scaled hint. Preserve the
        // existing archive queue policy for already composed playback.
        val target = (positionMs + (600L * speed).toLong()) * 1000
        var low = 0
        var high = playlist.segments.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (playlist.segments[mid].relativeStartTimeUs <= target) low = mid + 1 else high = mid
        }
        val segment = playlist.segments.getOrNull(low - 1) ?: return null
        val start = segment.relativeStartTimeUs
        val init = segment.initializationSegment ?: return null
        if (start < 0 || start > Long.MAX_VALUE - playlist.startTimeUs ||
            target - start !in 0L until segment.durationUs || segment.hasGapTag ||
            segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null ||
            init.drmInitData != null || init.fullSegmentEncryptionKeyUri != null) return null
        val startMs = start / 1000 + if (start % 1000 == 0L) 0L else 1L
        return PickerMediaWindow(startMs, playlist.startTimeUs + start, segment.durationUs)
    }

    // Forecast only the speculative read. A moving 1x picker normally
    // spends at least one metadata round trip before video can be read.
    // Never move the actual splice clock or add any delay to Apply.
    fun forecastMs(positionMs:Long,speed:Float,moving:Boolean,recentReadMs:Long=0L):Long {
        val lead = recentReadMs.coerceIn(600L,1_600L)
        return if (moving && speed==1f && positionMs in 0..Long.MAX_VALUE-lead) positionMs+lead else positionMs
    }

    // Missing HLS lengths and bitrates must not turn a multi-MiB read
    // into a one-byte reservation. Publication still checks actual size.
    fun earlyBytes(length: Long, bitrate: Int, durationUs: Long, limit: Int): Long {
        if (length > 0L) return length
        if (bitrate <= 0 || durationUs <= 0L || durationUs > Long.MAX_VALUE / bitrate)
            return limit.toLong()
        return ((durationUs * bitrate - 1L) / 8_000_000L + 1L).coerceAtMost(limit.toLong())
    }

    // Observed full-HD VOD groups reached 4,429,962 bytes. Keep smaller
    // selections at the old bound and reserve space for both copies.
    fun videoLimit(height:Int):Int = (if(height>=1080) 5 else 4)*1024*1024

    // Wake once at the next forecast boundary, or earlier on a new edit.
    // A seek, manifest jump or duration change must not repurpose a receipt.
    fun advanceWindow(startUs:Long,durationUs:Long,nextUs:Long):Boolean =
        startUs>=0L && durationUs>0L && startUs<=Long.MAX_VALUE-durationUs &&
            nextUs == startUs+durationUs

    // The same downloaded parent can supply a later independent cut. Keep
    // the stored media identity and let the live queue prove the actual cut.
    fun sameParent(prepared: PickerMediaWindow, current: PickerMediaWindow?): Boolean =
        current != null && prepared.positionMs == current.positionMs &&
            prepared.programmeStartUs == current.programmeStartUs && prepared.durationUs == current.durationUs

    fun wakeMs(boundaryMs:Long,forecastPositionMs:Long,speed:Float):Long {
        if (forecastPositionMs < 0 || boundaryMs < 0 || !speed.isFinite() || speed <= 0f) return 2500L
        // A forecast already at the cut needs a prompt recheck, not a stale-window sleep.
        val remaining = (boundaryMs - forecastPositionMs).coerceAtLeast(0L)
        return ((remaining / speed.toDouble()).toLong() -
            app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS).coerceIn(50L,2500L)
    }

    inline fun sameSourceWindow(sourceStillSelected:Boolean,sameContent:Boolean,sameTrial:Boolean,
                         originalHeight:Int,currentHeight:Int,originalPositionMs:Long,currentPositionMs:Long,
                         exactResidentParent: () -> Boolean = { false }):Boolean =
        sourceStillSelected&&sameContent&&sameTrial&&originalHeight>0&&originalHeight==currentHeight&&
            originalPositionMs>=0&&currentPositionMs>=0&&
            (kotlin.math.abs(currentPositionMs-originalPositionMs)<=PICKER_BUDGET_MS ||
                currentPositionMs>originalPositionMs && exactResidentParent())

    /** Never spend the queue lead waiting on speculative work. The picker
     * rounded the group start up to milliseconds. Reserve that rounding
     * and a foreground preparation interval before the queue deadline. */
    fun joinBudgetMs(groupStartMs: Long, positionMs: Long, speed: Float, progressingPair: Boolean = false): Long {
        if (positionMs < 0L || groupStartMs <= positionMs || !speed.isFinite() || speed <= 0f) return 0L
        val wallMs = ((groupStartMs - positionMs - 1L) / speed.toDouble()).toLong()
        val queueMs = app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS
        val normal = (wallMs - queueMs - 200L).coerceIn(0L, 200L)
        // Only extend a progressing 1x pair with two seconds left for foreground work.
        if (!progressingPair || speed != 1f) return normal
        return (wallMs - queueMs - 2_000L).coerceIn(normal, 600L)
    }
}
