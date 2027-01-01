package app.grandvisor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/** Confined to the playback looper. Request identity includes the authorized
 * resource and the window. The controller is only a subscriber. */
internal class CameraInputBroker(observe:(CameraRequest,String,Long)->Unit = { _,_,_ -> }) {
    private val interests = mutableMapOf<CameraRequest,MutableSet<CameraRequest>>()
    private val workers = ParallelCameraPreparation<CameraRequest>(
        workers=3, foreground=CameraDeliveryPolicy.SHARED_FOREGROUND,
        retired={ interests.remove(it) }, observe=observe)
    private fun identity(key:CameraRequest) = key.copy(director=key.director && !CameraDeliveryPolicy.SHARED_FOREGROUND,draft=false)
    private fun prune() = interests.keys.removeAll { !workers.active(it) }

    // One playback owner supplies every foreground request. An observation
    // (active) may probe another key, only a newly admitted submit may move
    // authority. Keep neither the signed locator nor a controller in this stamp.
    private data class Owner(val content: Long, val clock: Long, val display: Long, val cast: Long,
                             val permission: Long, val network: Any, val transport: Any) {
        fun olderThan(previous: Owner): Boolean = clock < previous.clock ||
            display < previous.display || cast < previous.cast || permission < previous.permission ||
            network is DefaultNetworkEpochReducer.Snapshot &&
                previous.network is DefaultNetworkEpochReducer.Snapshot &&
                network.generation < previous.network.generation
    }
    private var owner: Owner? = null

    fun clear() { owner = null; interests.clear(); workers.clear() }
    fun drained(): Boolean {
        prune()
        return workers.drained()
    }

    fun retain(keep:(CameraRequest)->Boolean) {
        prune()
        interests.values.forEach { controllers ->
            controllers.removeAll { !keep(it) }
        }
        interests.values.removeAll { it.isEmpty() }
        workers.retain { it in interests }
    }

    fun active(key:CameraRequest):Boolean {
        val resource=identity(key)
        val subscribers = interests[resource] ?: return false
        if (!workers.active(resource)) {
            interests.remove(resource)
            return false
        }
        subscribers.add(key)
        return true
    }

    /** Scheduling inspection only. Speculation must not retain foreground
     * work or change its priority when the last real subscriber withdraws. */
    fun coversScheduledWork(key: CameraRequest, metadataOnly: Boolean): Boolean {
        val exact = identity(key)
        if (!metadataOnly) return key.hasMediaParent && exact in interests && workers.active(exact)
        val prerequisites = exact.prerequisites()
        return interests.keys.any { resource ->
            resource.prerequisites() == prerequisites && workers.active(resource)
        }
    }

    /** An offer can share metadata before its exact media window is known.
     * A different parent cannot displace an early read for the right window. */
    fun activePrerequisites(key: CameraRequest): Boolean {
        if (key.hasMediaParent) return active(key.prerequisites())
        val wanted = identity(key.prerequisites())
        val resource = interests.keys.firstOrNull { current ->
            identity(current.prerequisites()) == wanted && workers.active(current)
        } ?: return false
        interests.getValue(resource).add(key)
        return true
    }

    fun submit(scope:CoroutineScope,key:CameraRequest,now:Long,limit:Int,
               failed:(Exception)->Unit,run:suspend ()->Unit):Boolean {
        if (scope.coroutineContext[Job]?.isActive == false) return false
        val previous = owner
        val next = Owner(key.content,key.epoch,key.display,key.cast,key.permission,key.network,key.scope)
        if (previous != null && previous != next) {
            if (next.olderThan(previous)) return false
            owner = next
            interests.clear()
            workers.clear()
            // Main.immediate cancellation can re-enter the owner.
            if (owner !== next) return false
        } else if (previous == null) owner = next
        prune()
        if (active(key)) return true
        val resource=identity(key)
        // Register before starting a possibly synchronous child. A late
        // cancellation must not erase a new same-key generation after clear.
        val subscribers=mutableSetOf(key)
        interests[resource]=subscribers
        val priority = if (key.director) CameraDecision.ReadPriority.DIRECTOR else CameraDecision.ReadPriority.MANUAL
        var accepted=false
        try {
            accepted=workers.submit(scope,resource,now,limit,{ error ->
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "A11_READ_FAILURE source=DISPATCH driver=${key.channel.racingNumber} parentUs=${key.parentUs} " +
                        CameraFailureEvidence.describe(error))
                failed(error)
            }, priority, queuedPriority = {
                // Re-rank the existing waiter. Its original deadline and
                // network ownership survive a manual join or dismissal.
                if (subscribers.any { !it.director }) CameraDecision.ReadPriority.MANUAL
                else CameraDecision.ReadPriority.DIRECTOR
            }, run = run)
            return accepted
        } finally {
            if (!accepted && interests[resource] === subscribers) interests.remove(resource)
        }
    }
}
