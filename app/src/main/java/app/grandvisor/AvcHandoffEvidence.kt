package app.grandvisor

/** Main-looper ownership. A new attempt cannot claim a retiring decoder.
 * Count only the active playback engines. Parked Media3 objects still exist. */
internal class AvcHandoffEvidence {
    enum class Phase { PREPARING, OVERLAP, HANDOFF, SINGLE_ACTIVE, RETIRING }
    private var token: Any? = null
    var phase: Phase? = null
        private set

    fun begin(owner: Any): Boolean {
        if (token != null) return false
        token = owner
        phase = Phase.PREPARING
        return true
    }

    fun move(owner: Any, next: Phase): Boolean {
        if (token !== owner) return false
        val valid = when (phase) {
            Phase.PREPARING -> next == Phase.OVERLAP
            Phase.OVERLAP -> next == Phase.HANDOFF
            Phase.HANDOFF -> next == Phase.SINGLE_ACTIVE
            else -> false
        }
        if (!valid && next != Phase.RETIRING) return false
        phase = next
        return true
    }

    fun finish(owner: Any) {
        if (token === owner) {
            token = null
            phase = null
        }
    }
}
