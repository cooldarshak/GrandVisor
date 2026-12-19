package app.grandvisor

/** A validated source playlist/init is independent of the number of other
 * selected cameras, but not of the effective requested rendition or position. */
internal object PickerWarmSelectionPolicy {
    // Forecast only the speculative read. A moving 1x picker normally
    // spends at least one metadata round trip before video can be read.
    // Never move the actual splice clock or add any delay to Apply.
    fun forecastMs(positionMs:Long,speed:Float,moving:Boolean):Long =
        if (moving && speed==1f && positionMs in 0..Long.MAX_VALUE-600L) positionMs+600L else positionMs

    // Observed full-HD VOD groups reached 4,429,962 bytes. Keep smaller
    // selections at the old bound and reserve space for both copies.
    fun videoLimit(height:Int):Int = (if(height>=1080) 5 else 4)*1024*1024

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
