package app.grandvisor

/** A validated source playlist/init is independent of the number of other
 * selected cameras, but not of the effective requested rendition or position. */
internal object PickerWarmSelectionPolicy {
    // Direct playback has no splice clock yet. Start prerequisites only, and
    // only with surplus programme buffer. Never guess a fragment timestamp.
    fun allowDirectPress(visible:Int, reserveMs:Long, buffering:Boolean, recovery:Boolean,
                         playing:Boolean, live:Boolean, clear:Boolean):Boolean =
        visible==1 && reserveMs>=12_000L && !buffering && !recovery && playing && !live && clear

    // Forecast only the speculative read. A moving 1x picker normally
    // spends at least one metadata round trip before video can be read.
    // Never move the actual splice clock or add any delay to Apply.
    fun forecastMs(positionMs:Long,speed:Float,moving:Boolean,recentReadMs:Long=0L):Long {
        val lead = recentReadMs.coerceIn(600L,1_600L)
        return if (moving && speed==1f && positionMs in 0..Long.MAX_VALUE-lead) positionMs+lead else positionMs
    }

    // Observed full-HD VOD groups reached 4,429,962 bytes. Keep smaller
    // selections at the old bound and reserve space for both copies.
    fun videoLimit(height:Int):Int = (if(height>=1080) 5 else 4)*1024*1024

    // Wake once at the next forecast boundary, or earlier on a new edit.
    // A seek, manifest jump or duration change must not repurpose a receipt.
    fun advanceWindow(startUs:Long,durationUs:Long,nextUs:Long):Boolean =
        startUs>=0L && durationUs>0L && startUs<=Long.MAX_VALUE-durationUs &&
            nextUs == startUs+durationUs

    fun wakeMs(boundaryMs:Long,positionMs:Long,speed:Float):Long {
        if (positionMs<0 || boundaryMs<positionMs || !speed.isFinite() || speed<=0f) return 2500L
        val forecast = forecastMs(positionMs,speed,true)
        return (((boundaryMs-forecast)/speed.toDouble()).toLong() -
            app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS).coerceIn(50L,2500L)
    }

    fun sameSourceWindow(sourceStillSelected:Boolean,sameContent:Boolean,sameTrial:Boolean,
                         originalHeight:Int,currentHeight:Int,originalPositionMs:Long,currentPositionMs:Long):Boolean =
        sourceStillSelected&&sameContent&&sameTrial&&originalHeight>0&&originalHeight==currentHeight&&
            originalPositionMs>=0&&currentPositionMs>=0&&
            kotlin.math.abs(currentPositionMs-originalPositionMs)<=2_500L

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
