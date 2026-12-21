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

    private var offered by mutableStateOf<Map<String, List<Pair<Int,Int>>>>(emptyMap())

    fun offers(owner: Any, labels: List<String>, sizes: List<List<Pair<Int,Int>>>) {
        if (owner === token && phase == Phase.OVERLAP && labels.size == sizes.size)
            offered = labels.zip(sizes).toMap()
    }

    fun available(label: String) = offered[label]

    fun rendition(label: String): Pair<Int,Int>? =
        if (phase == Phase.HANDOFF || phase == Phase.SINGLE_ACTIVE) submitted[label] else null

    fun swapped(owner: Any, labels: List<String>, sizes: List<Pair<Int,Int>>) {
        if (token !== owner || phase == Phase.RETIRING || phase == Phase.PREPARING) return
        if (labels.size != sizes.size || labels.distinct().size != labels.size) return
        submitted = labels.zip(sizes).toMap()
    }

    private var lateRows: java.util.concurrent.atomic.AtomicLong? = null

    fun observeDrops(owner: Any, late: java.util.concurrent.atomic.AtomicLong) {
        if (owner === token) lateRows = late
    }

    data class Window(val updates: Long, val dropped: Long, val gaps: Long, val feeds: Int)

    fun resourceWindow(): Window? {
        if (phase != Phase.SINGLE_ACTIVE || movingUpdates < 2) return null
        return Window(movingUpdates, lateRows?.get() ?: return null, gaps, channels.size)
    }

    private var channels = emptyList<Int>()
    private var installed: List<AvcCamera>? = null
    private var visible = emptyList<AvcCamera>()
    private var surfaceEpoch = 0L
    private var surfaceSpeed = 0f

    fun bind(owner: Any, cameras: List<AvcCamera>, epoch: Long, speed: Float) {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE) return
        installed = cameras
        visible = cameras
        surfaceEpoch = epoch
        surfaceSpeed = speed
    }

    /** Only retain a subset in the current order, with the same programme,
     * player objects and channel ids. An expansion always gets fresh admission. */
    fun surfaceKey(next: List<AvcCamera>, epoch: Long, speed: Float): List<AvcCamera> {
        val prior = installed ?: return next
        if (phase != Phase.SINGLE_ACTIVE || surfaceEpoch != epoch || speed != surfaceSpeed ||
            next.size < 2 || next.first() != visible.first() || visible.filter { it in next } != next) return next
        return prior
    }

    fun shrink(owner: Any, next: List<AvcCamera>): Boolean {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE || next.size >= visible.size ||
            surfaceKey(next, surfaceEpoch, surfaceSpeed) !== installed) return false
        visible = next
        resetMotion(next.map { it.channel }, System.nanoTime())
        return true
    }

    private var startedNs = 0L
    private var lastTextureNs = -1L
    private var lastMediaUs = -1L
    private var firstMotionNs = 0L
    private var movingUpdates = 0L
    private var gaps = 0L
    private var lastMotionNs = 0L

    // Count distinct TextureView updates and advancing submitted rows together.
    // This proves a moving consumer, never physical panel scan-out.
    fun updated(owner: Any, textureNs: Long, mediaUs: Long, nowNs: Long, cadenceUs: Long) {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE || textureNs <= 0 || mediaUs < 0 ||
            cadenceUs <= 0 || nowNs <= lastMotionNs || nowNs < startedNs) return
        if (textureNs <= lastTextureNs || mediaUs <= lastMediaUs) return
        if (lastMediaUs >= 0 && mediaUs - lastMediaUs > 2 * cadenceUs) gaps++
        if (movingUpdates == 0L) firstMotionNs = nowNs
        movingUpdates++
        lastTextureNs = textureNs
        lastMediaUs = mediaUs
        lastMotionNs = nowNs
    }

    fun moving(ids: List<Int>, afterNs: Long, nowNs: Long): Boolean =
        phase == Phase.SINGLE_ACTIVE && ids.size >= 2 && channels == ids &&
            startedNs >= afterNs && movingUpdates >= 2 && nowNs - lastMotionNs in 0..250_000_000L

    fun recordMotion(trace: SelectionPresentationTrace, generation: Long, labels: Set<String>, proof: AvcSwapPair.PairProof): Boolean {
        if (phase == Phase.SINGLE_ACTIVE && movingUpdates >= 2 && startedNs >= trace.startNs &&
            lastMotionNs >= proof.confirmedNs && lastMediaUs >= proof.confirmedUs)
            trace.avcMotion(labels, generation, proof, lastMotionNs)
        return trace.observedMovement()
    }

    fun motionReport() = "updates=$movingUpdates gaps=$gaps firstUpdateNs=$firstMotionNs lastUpdateNs=$lastMotionNs"

    fun begin(owner: Any, ids: List<Int> = emptyList(), nowNs: Long = System.nanoTime()): Boolean {
        if (token != null) return false
        token = owner
        resetMotion(ids, nowNs)
        phase = Phase.PREPARING
        return true
    }

    private fun resetMotion(ids: List<Int>, nowNs: Long) {
        channels = ids.toList()
        startedNs = nowNs
        lastTextureNs = -1L
        lastMediaUs = -1L
        firstMotionNs = 0L
        lastMotionNs = 0L
        movingUpdates = 0L
        gaps = 0L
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
            lateRows = null
            installed = null
            visible = emptyList()
            offered = emptyMap()
            submitted = emptyMap()
            token = null
            phase = null
        }
    }
}
