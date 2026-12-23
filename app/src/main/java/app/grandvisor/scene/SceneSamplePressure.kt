package app.grandvisor.scene

/** GL-looper only. Internal results describe the access decision. The
 * caller still receives null for contention, zero for no eligible image,
 * and the exact monotonic latch timestamp for a successful sample. */
internal class SceneSamplePressure {
    companion object {
        const val FENCE = -1L
        const val INGRESS = -2L
    }
    private var busy = 0
    private var fence = 0
    private var queued = 0
    private var ineligible = 0

    fun account(result: Long?): Long? {
        when (result) {
            null -> busy++
            FENCE -> fence++
            INGRESS -> queued++
            0L -> { ineligible++; return 0L }
            else -> return result
        }
        return null
    }

    fun drain(): String {
        val fields = "latchLockBusy=$busy sampleFencePending=$fence ingressPriority=$queued textureIneligible=$ineligible"
        busy = 0
        fence = 0
        queued = 0
        ineligible = 0
        return fields
    }
}
