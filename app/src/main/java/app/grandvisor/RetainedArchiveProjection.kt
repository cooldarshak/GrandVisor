package app.grandvisor

/** A layout-only clear replay removal keeps the installed Media3 source graph.
 * Bound unused source traffic and never use a larger atlas to skip a quality change. */
internal object RetainedArchiveProjection {
    // One non-renewing window for the whole burst, never a timer per tap.
    // Leave four seconds of buffered programme for graph retirement.
    const val UNDO_MS = 8_000L
    fun retirementDeadline(now:Long,deadline:Long?,visible:Int):Long? =
        if (visible==1 && deadline!=null && now in 0..Long.MAX_VALUE-80L)
            minOf(deadline,now+80L) else deadline
    fun undoDeadline(nowMs: Long, priorDeadline: Long?, bufferedMs: Long, speed: Float,
                     thermal: Int, sources: Int): Long? {
        if (speed != 1f || thermal !in 0..2 || sources !in 2..8 || nowMs < 0) return null
        // Larger atlases are costlier. Keep just a short burst, with the same reserve.
        val window = if (sources > 5) 3_000L else UNDO_MS
        // Split chunks can report less than a full window immediately after a
        // switch. Spend only the surplus, rounded down to whole seconds.
        if (bufferedMs < 4_001L || nowMs > Long.MAX_VALUE - window) return null
        val available = minOf(window, (bufferedMs - 4_000L) / 1000L * 1000L)
        val deadline = priorDeadline ?: (nowMs + available)
        val remaining = deadline - nowMs
        return deadline.takeIf { remaining in 1..window && bufferedMs >= remaining + 4_000L }
    }

    /** A null decision declines the edit. An accepted edit with no deadline
     * shows every installed source, so there is nothing left to retire. */
    data class Retention(val retireAtMs: Long?)

    /** Called after the current owner, offer, tile binding and quality checks.
     * The retirement clock budgets *hidden* sources. It does not establish
     * whether the decoder has actually stopped producing a camera. */
    fun adaptiveRetention(
        nowMs: Long, priorDeadline: Long?, bufferedMs: Long, speed: Float, thermal: Int,
        sources: Int, visibleAfter: Int, hiddenIds: List<Int>, restoredIds: List<Int>,
    ): Retention? {
        if (sources !in 2..8 || visibleAfter !in 1..sources || hiddenIds.size >= sources ||
            hiddenIds.isNotEmpty() && priorDeadline == null || hiddenIds.distinct().size != hiddenIds.size ||
            restoredIds.any { it !in hiddenIds } || restoredIds.distinct().size != restoredIds.size) return null
        if (visibleAfter == sources) {
            if (restoredIds.isEmpty() || hiddenIds.size != restoredIds.size) return null
            return Retention(null)
        }
        // A pure removal only hides already decoded slots. Under pressure
        // start retirement immediately without granting an undo window.
        if (restoredIds.isEmpty() && speed == 1f && thermal in 0..3 && nowMs >= 0 &&
            bufferedMs >= 0 && (bufferedMs < 5_000L || thermal == 3 ||
                (priorDeadline != null && priorDeadline in 0..nowMs &&
                    hiddenIds.isNotEmpty() && visibleAfter < sources-hiddenIds.size))) return Retention(nowMs)
        return undoDeadline(nowMs, priorDeadline, bufferedMs, speed, thermal, sources)?.let(::Retention)
    }

    /** Only exchange two identities in the same complete, disjoint installed set. */
    fun exchangeSlot(visible: List<Int>, hidden: List<Int>, outgoing: Int, incoming: Int,
                     sourceCount: Int): Int? {
        if (visible.size + hidden.size != sourceCount || (visible + hidden).toSet().size != sourceCount ||
            incoming !in hidden) return null
        return visible.indexOf(outgoing).takeIf { it >= 0 }
    }

    data class Feed(val tileId: Int, val label: String, val requestedHeight: Int, val actualHeight: Int?)

    fun admitted(
        binding: InstalledClearTileBinding,
        atlasSourceCount: Int,
        retained: List<Feed>,
        installedAutoHeight: Int,
        requestedAutoHeight: Int,
        restoring: Boolean = false,
        allowSingle: Boolean = false,
        maximumHidden: Int = 2,
    ): Boolean {
        val minimumHidden = if (restoring) 0 else 1
        val minimumVisible = if (allowSingle) 1 else 2
        if (retained.size < minimumVisible || atlasSourceCount - retained.size !in minimumHidden..maximumHidden) return false
        if (retained.map { it.tileId }.distinct().size != retained.size ||
            retained.map { it.label }.distinct().size != retained.size) return false
        return retained.all { feed ->
            binding.source(feed.tileId, feed.label) != null &&
                if (feed.requestedHeight > 0) feed.actualHeight == feed.requestedHeight
                else installedAutoHeight == requestedAutoHeight && feed.actualHeight == requestedAutoHeight
        }
    }
}
