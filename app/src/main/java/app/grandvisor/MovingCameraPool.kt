package app.grandvisor

import app.grandvisor.tiled.HevcMixedArchiveAtlasPlan

/** Capacity belongs to one advancing video output. A request, downloaded
 * segment or prepared player is never proof of decoder headroom. */
internal class MovingCameraPool {
    enum class Route { PHONE, TV, GRANDVISOR, GOOGLE }
    data class Output(val route: Route, val protected: Boolean, val live: Boolean, val remote: Boolean)
    private var owner: Any? = null
    private var output: Output? = null
    private var epoch = Long.MIN_VALUE
    private var last = Long.MIN_VALUE
    private var started = Long.MIN_VALUE
    private var proof = 0
    private var backoffUntil = 0L
    private var nextShrink = 0L
    private var lastDrops: Int? = null
    private var lastFrames: Int? = null
    private var lastMoving = Long.MIN_VALUE
    private var counterOwner: Any? = null
    var target = 1
        private set

    fun reset() {
        owner = null
        output = null
        target = 1
        backoffUntil = 0L
        nextShrink = 0L
        last = Long.MIN_VALUE
        lastDrops = null
        lastFrames = null
        counterOwner = null
        lastMoving = Long.MIN_VALUE
        clearProof()
    }

    private fun clearProof() {
        proof = 0
        started = Long.MIN_VALUE
    }

    fun proved(count: Int) {
        clearProof()
        target = count.coerceAtLeast(1)
    }

    fun decline(now: Long, attempted: Int) {
        if (attempted <= 0) return
        clearProof()
        if (now >= nextShrink) {
            target = minOf(target, attempted).coerceAtLeast(2) / 2
            nextShrink = now + 3_000L
        }
        backoffUntil = now + 12_000L
    }

    /** Returns true only for an observed regression under load. A pause,
     * seek or clock gap invalidates the proof without increasing capacity. */
    fun sample(now: Long, player: Any, clock: Long, route: Output, moving: Int, healthy: Boolean,
               pressure: Boolean, counter: Any?, frames: Int?, drops: Int?, max: Int): Boolean {
        if (player !== owner || output != route || epoch != clock) {
            reset()
            owner = player
            output = route
            epoch = clock
        }
        val same = now - last in 1L..1_500L && counterOwner === counter
        val dropped = same && drops != null && lastDrops?.let { drops > it } == true
        val advanced = same && frames != null && lastFrames?.let { frames > it } == true
        if (!same) {
            clearProof()
            lastMoving = now
        } else if (advanced) lastMoving = now
        last = now
        counterOwner = counter
        lastDrops = drops
        lastFrames = frames
        target = minOf(target, max.coerceAtLeast(1))
        val regressed = moving > 0 && (pressure || dropped || healthy && frames != null && now-lastMoving > 1_500L)
        if (regressed) {
            decline(now, moving)
            return true
        }
        if (!healthy || !same || moving < target || !advanced || now < backoffUntil) {
            clearProof()
            return false
        }
        if (started == Long.MIN_VALUE || proof != moving) {
            started = now
            proof = moving
        } else if (now-started >= 5_000L && target < max) {
            target++
            clearProof()
        }
        return false
    }

    fun capacity(visible: Int, room: Int, reserve: Long, stable: Boolean, constrained: Boolean,
                 spare: Int, limit: Int = HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS): Int {
        if (visible <= 0 || reserve < PickerPredecode.MIN_BUFFER_MS || room < 1) return 0
        val measured = when {
            constrained -> minOf(1,spare)
            !stable || reserve < 2 * PickerPredecode.MIN_BUFFER_MS -> minOf(2,target)
            else -> target
        }
        return minOf(room,limit-visible,measured).coerceAtLeast(0)
    }

    companion object {
        /** Active fights keep their two sides. A pit arrival takes precedence
         * over another speculative battle when their lead times overlap. */
        fun priorities(active: List<DirectorShot>, pits: List<DirectorPitVisit>,
                       upcoming: List<DirectorShot>, enabled: Set<DirectorView>, now: Long?,
                       leadMs: Long = A7PreviewPool.MAX_LEAD_MS): List<String> {
            val order = linkedSetOf<String>()
            if (DirectorView.PIT_STOPS in enabled) pits.forEach { order.add(it.driver) }
            active.filter { it.view in enabled }.forEach { order.addAll(it.drivers) }
            if (now != null) upcoming.filter { it.view in enabled && it.utc-now in 1..leadMs }
                .sortedWith(compareBy<DirectorShot> { it.view != DirectorView.PIT_STOPS }.thenBy { it.utc })
                .forEach { order.addAll(it.drivers) }
            return order.toList()
        }
    }
}
