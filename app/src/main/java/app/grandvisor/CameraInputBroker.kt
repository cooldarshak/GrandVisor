package app.grandvisor

import kotlinx.coroutines.CoroutineScope

/** Confined to the playback looper. Request identity includes the authorized
 * resource and the window. The controller is only a subscriber. */
internal class CameraInputBroker(observe:(CameraRequest,String,Long)->Unit = { _,_,_ -> }) {
    private val workers = ParallelCameraPreparation<CameraRequest>(workers=3, foreground=CameraDeliveryPolicy.SHARED_FOREGROUND, observe=observe)
    private val interests = mutableMapOf<CameraRequest,MutableSet<Boolean>>()
    private fun identity(key:CameraRequest) = if (CameraDeliveryPolicy.SHARED_FOREGROUND) key.copy(director=false) else key
    private fun prune() = interests.keys.removeAll { !workers.active(it) }

    fun clear() { interests.clear(); workers.clear() }
    fun drained() = workers.drained()

    fun retain(keep:(CameraRequest)->Boolean) {
        prune()
        interests.forEach { (key,controllers) ->
            controllers.removeAll { !keep(key.copy(director=it)) }
        }
        interests.values.removeAll { it.isEmpty() }
        workers.retain { it in interests }
    }

    fun active(key:CameraRequest):Boolean {
        val resource=identity(key)
        if (!workers.active(resource)) return false
        interests.getOrPut(resource) { mutableSetOf() }.add(key.director)
        return true
    }

    fun submit(scope:CoroutineScope,key:CameraRequest,now:Long,limit:Int,
               failed:(Exception)->Unit,run:suspend ()->Unit):Boolean {
        prune()
        if (active(key)) return true
        val resource=identity(key)
        val accepted=workers.submit(scope,resource,now,limit,{ error ->
            if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                "A11_READ_FAILURE source=DISPATCH driver=${key.channel.racingNumber} parentUs=${key.parentUs} " +
                    CameraFailureEvidence.describe(error))
            failed(error)
        },run)
        if (accepted) interests[resource]=mutableSetOf(key.director)
        return accepted
    }
}
