package app.grandvisor

/** Preserve the viewer's original event while a protected replacement is
 * prepared. Never apply a cooldown to a new event that inherited the tile. */
internal class DirectorDismissal(
    private val epoch: Long, events: Map<Int, Pair<DirectorShot, String>>,
) {
    private val pending = events.toMutableMap()

    fun commit(current: Long, retired: Collection<Int>, utc: Long, cooldown: DirectorEventCooldown) {
        if (current != epoch) return
        for (tileId in retired) {
            val (shot, driver) = pending.remove(tileId) ?: continue
            if (driver in shot.drivers) cooldown.release(shot, driver, utc)
        }
    }
}
