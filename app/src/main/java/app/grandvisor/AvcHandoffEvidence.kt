package app.grandvisor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Main-looper ownership. A new attempt cannot claim a retiring decoder.
 * Count only the active playback engines. Parked Media3 objects still exist. */
internal class AvcHandoffEvidence {
    enum class Phase { PREPARING, OVERLAP, HANDOFF, SINGLE_ACTIVE, RETIRING }
    private var token: Any? = null
    private var submitted by mutableStateOf<Map<String, Pair<Int,Int>>>(emptyMap())
    var phase by mutableStateOf<Phase?>(null)
        private set

    fun rendition(label: String): Pair<Int,Int>? =
        if (phase == Phase.HANDOFF || phase == Phase.SINGLE_ACTIVE) submitted[label] else null

    fun swapped(owner: Any, labels: List<String>, sizes: List<Pair<Int,Int>>) {
        if (token !== owner || phase == Phase.RETIRING || phase == Phase.PREPARING) return
        if (labels.size != sizes.size || labels.distinct().size != labels.size) return
        submitted = labels.zip(sizes).toMap()
    }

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
            submitted = emptyMap()
            token = null
            phase = null
        }
    }
}
