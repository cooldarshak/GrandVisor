package app.grandvisor.scene

/** A failure belongs to the exact binding that encountered it. */
internal fun sceneFailureIsCurrent(failed: Boolean, failedEpoch: Long, currentEpoch: Long): Boolean =
    failed && failedEpoch >= 0L && failedEpoch == currentEpoch

/**
 * Scene-surface epoch gate. A queued GL callback from an old SurfaceTexture/EGL
 * surface must never mark a newly recreated or newly mapped scene as visible.
 * This gate deliberately means *successful EGL output submission*, not a
 * SurfaceFlinger physical presentation acknowledgement.
 */
internal class SceneOutputReadiness {
    private var generation = 0L
    private var ready = false
    private var preparedInputGeneration = -1L

    @Synchronized fun invalidate(): Long {
        generation += 1L
        ready = false
        return generation
    }

    @Synchronized fun generation(): Long = generation

    /** GL calls this only after configuring the consumer and retiring old
     * atlas eligibility. An old queued initialization cannot open a new
     * generation's Media3 producer gate. */
    @Synchronized fun prepareInput(candidate:Long):Boolean {
        if(candidate!=generation)return false
        preparedInputGeneration=candidate
        return true
    }

    @Synchronized fun canAttachInput():Boolean=preparedInputGeneration==generation

    /** True only for the first successfully submitted frame of the current surface. */
    @Synchronized fun acknowledgeSubmittedFrame(submittedGeneration: Long): Boolean {
        if (submittedGeneration != generation || ready) return false
        ready = true
        return true
    }

    @Synchronized fun matches(candidate: Long): Boolean = candidate == generation

    @Synchronized fun isReady(): Boolean = ready
}
