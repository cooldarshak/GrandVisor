package app.grandvisor

/** A layout-only clear replay removal keeps the installed Media3 source graph.
 * Bound unused source traffic and never use a larger atlas to skip a quality change. */
internal object RetainedArchiveProjection {
    // One non-renewing window for the whole burst, never a timer per tap.
    // Leave four seconds of buffered programme for graph retirement.
    /** Rebind only ordinary clear restores. The installed atlas and codec
     * continue to belong to the same FeedPlayer throughout this transaction. */
    fun compatibleRestore(previous: PlayInfo, next: PlayInfo, labels: List<String>): Boolean =
        previous.licenseUrl == null && next.licenseUrl == null &&
        previous.profileGroup == next.profileGroup && previous.profileLabel != next.profileLabel &&
        previous.profileLabel in labels && next.profileLabel in labels &&
        previous.allowHevcProfileProbe == next.allowHevcProfileProbe &&
        previous.requestedPlatform == next.requestedPlatform && previous.playerType == next.playerType &&
        previous.url.startsWith("https://") && next.url.startsWith("https://")

    fun survivingHost(host: Int, programme: Int, selected: List<Int>, removed: Set<Int>): Int? {
        if (host !in selected || programme !in selected || selected.distinct().size != selected.size ||
            !selected.containsAll(removed)) return null
        return when {
            host !in removed -> host
            programme !in removed -> programme
            else -> selected.firstOrNull { it !in removed }
        }
    }

    const val UNDO_MS = 8_000L
    fun retirementDeadline(now:Long,deadline:Long?,visible:Int):Long? =
        if (visible == 1 && deadline != null && now >= 0L) minOf(deadline,now) else deadline
    // Allow a second tap to supersede an unclaimed prune. This is one
    // non-renewing dispatch window, well inside the 650 ms retirement goal.
    // Unlike the optional multi-feed undo clock, it never waits for a refill.
    fun dispatchGraceMs(ageMs:Long, visible:Int, reserveMs:Long, recovering:Boolean,
                        speed:Float, underPressure:Boolean, cutAheadMs:Long?=null, recentReadMs:Long=0L):Long {
        // Don't spend the undo grace crossing a near cut. The splice still
        // needs the ordinary proof, clock and ownership checks.
        val lead = app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS
        // Allow one measured read for prerequisites and one for media.
        // A cache hit may save the second, but is not guaranteed at hide.
        val runway = maxOf(300L, 2 * recentReadMs.coerceIn(0L, 3_000L))
        if (cutAheadMs != null && cutAheadMs in (lead + 1)..(lead + runway)) return 0L
        if (visible!=1 || ageMs !in 0L until 150L || reserveMs<6_000L ||
            recovering || speed!=1f || underPressure) return 0L
        return 150L-ageMs
    }

    fun undoDeadline(nowMs: Long, priorDeadline: Long?, bufferedMs: Long, speed: Float,
                     thermal: Int, sources: Int): Long? {
        if (speed != 1f || thermal !in 0..2 ||
            sources !in 2..app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS || nowMs < 0) return null
        // Larger atlases are costlier. Keep just a short burst, with the same reserve.
        if (sources > 8 && bufferedMs < 12_000L) return null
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
        verifiedPartialReveal: Boolean = false, outgoingCount: Int = 0,
        retireWithoutUndo: Boolean = false,
    ): Retention? {
        if (sources !in 2..app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS ||
            visibleAfter !in 1..sources || hiddenIds.size >= sources ||
            hiddenIds.isNotEmpty() && priorDeadline == null || hiddenIds.distinct().size != hiddenIds.size ||
            restoredIds.any { it !in hiddenIds } || restoredIds.distinct().size != restoredIds.size) return null
        if (outgoingCount !in 0..(sources - hiddenIds.size) ||
            outgoingCount > 0 && visibleAfter != sources - hiddenIds.size + restoredIds.size - outgoingCount) return null
        if (visibleAfter == sources) {
            if (restoredIds.isEmpty() || hiddenIds.size != restoredIds.size) return null
            return Retention(null)
        }
        // An automatic close reduces work and has no viewer undo window.
        // Admit only a pure, fully checked removal. The existing retirement
        // transaction still owns the next safe decoder cut.
        if (retireWithoutUndo && outgoingCount > 0 && restoredIds.isEmpty() &&
            nowMs >= 0 && bufferedMs >= 0 && speed in 0.25f..2f) return Retention(nowMs)
        // A ten-camera layout may hide any tile immediately. Only park a
        // small number of hidden lanes, and retire promptly during refill.
        if (sources > 8 && (sources - visibleAfter > 2 || bufferedMs < 12_000L) &&
            nowMs >= 0 && bufferedMs >= 0 && speed in 0.25f..2f && thermal in 0..3) return Retention(nowMs)
        // Revealing a verified, still-moving slot removes hidden work. A
        // shrinking reserve must shorten the other slots' lifetime, never
        // force a refetch of this one or restart the original undo clock.
        if (verifiedPartialReveal && restoredIds.isNotEmpty() && nowMs >= 0 &&
            priorDeadline != null && priorDeadline >= 0 && bufferedMs >= 0 &&
            speed in 0.25f..2f && thermal in 0..3 &&
            visibleAfter == sources - hiddenIds.size + restoredIds.size - outgoingCount) {
            val affordable = undoDeadline(nowMs, null, bufferedMs, speed, thermal, sources)
            return Retention(minOf(priorDeadline, affordable ?: nowMs))
        }
        // A pure removal only hides already decoded slots. Under pressure
        // start retirement immediately without granting an undo window.
        if (restoredIds.isEmpty() && speed in 0.25f..2f && thermal in 0..3 && nowMs >= 0 &&
            bufferedMs >= 0 && (speed != 1f || bufferedMs < 5_000L || thermal == 3 ||
                (priorDeadline != null && priorDeadline in 0..nowMs &&
                    hiddenIds.isNotEmpty() && visibleAfter < sources-hiddenIds.size))) return Retention(nowMs)
        // A further hide must not rebuild the graph just because playback
        // consumed part of the original reserve. Shorten the existing lease.
        if (priorDeadline != null && priorDeadline > nowMs && nowMs >= 0 &&
            hiddenIds.isNotEmpty() && restoredIds.isEmpty() && outgoingCount > 0 &&
            visibleAfter == sources - hiddenIds.size - outgoingCount &&
            speed == 1f && thermal in 0..2 && bufferedMs >= 5000L) {
            val affordable = undoDeadline(nowMs, null, bufferedMs, speed, thermal, sources) ?: return null
            return Retention(minOf(priorDeadline,affordable))
        }
        return undoDeadline(nowMs, priorDeadline, bufferedMs, speed, thermal, sources)?.let(::Retention)
    }

    // Count only time spent waiting for an attached track on an eligible
    // playing graph. A pause, PiP or surface handoff is not an audio failure.
    class AudioWait {
        private var last: Long? = null
        private var elapsed = 0L
        fun suspendClock() { last = null }
        fun expired(now: Long): Boolean {
            last?.let { elapsed += (now - it).coerceAtLeast(0L) }
            last = now
            return elapsed >= 2500L
        }
    }

    /** Only exchange two identities in the same complete, disjoint installed set. */
    fun exchangeSlot(visible: List<Int>, hidden: List<Int>, outgoing: Int, incoming: Int,
                     sourceCount: Int): Int? {
        if (visible.size + hidden.size != sourceCount || (visible + hidden).toSet().size != sourceCount ||
            incoming !in hidden) return null
        return visible.indexOf(outgoing).takeIf { it >= 0 }
    }

    /** An explicit selection may outlive the browsing grace. Its lifetime is
     * measured from the original removal, never from the last picker input.
     * Holding a window grants no playback permission. Apply must still resolve
     * its exact offer, owner, quality and geometry. */
    class PickerReservation(private val retirement:Any, private val current:()->Boolean) {
        fun remainingMs(owner:Any, now:Long, installed:Long, deadline:Long,
                        reserve:Long, speed:Float, underPressure:Boolean):Long {
            if (owner!==retirement || now<installed || installed<0 || deadline<0 ||
                underPressure || speed!=1f || reserve<6_000L) return 0L
            val age=now-minOf(installed,deadline)
            // Only an explicit matching selection can spend more of the
            // original reserve. Never extend from the most recent input.
            val window = if (reserve >= 12_000L) 3_000L else SELECTED_UNDO_MS
            if (age>=window || !current()) return 0L
            return window-age
        }
    }
    private const val SELECTED_UNDO_MS = 1_750L

    // A short grace only while the picker is actually open. No renewal by
    // focus changes or retirement retries, and never at the expense of audio.
    fun holdForPicker(now: Long, installed: Long, deadline: Long, reserve: Long, recovering: Boolean): Boolean =
        !recovering && now >= installed && now - installed < 500L && now - deadline < 500L &&
            reserve >= 4_500L

    /** Positions after removal of unpaired outgoing slots. Extra incoming
     * cameras append. All source identities must be disjoint and installed. */
    fun exchangeSlot(visible: List<Int>, hidden: List<Int>, outgoing: List<Int>, incoming: List<Int>,
                     sourceCount: Int): List<Int>? {
        if (sourceCount !in 2..app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS || outgoing.isEmpty() || incoming.isEmpty() ||
            outgoing.size >= visible.size || outgoing.distinct().size != outgoing.size ||
            incoming.distinct().size != incoming.size || !visible.containsAll(outgoing) ||
            !hidden.containsAll(incoming)) return null
        val removals = outgoing.drop(incoming.size)
        return outgoing.zip(incoming).map { (old, next) ->
            val original = exchangeSlot(visible, hidden, old, next, sourceCount) ?: return null
            original - removals.count { visible.indexOf(it) < original }
        }
    }

    data class Feed(val tileId: Int, val label: String, val requestedHeight: Int, val actualHeight: Int?)

    /** Packing a cold atlas may cap inherited 1080p to 540p. An installed
     * source already at its requested quality needs no such downgrade.
     * A tracked preview has already passed its individual override check. */
    fun projectedHeight(requested: Int, installed: Int?, packed: Int?, preview: Int?): Int =
        preview ?: requested.takeIf { it > 0 && it == installed } ?: packed ?: requested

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
