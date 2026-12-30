package app.grandvisor

/** Main-looper state for one atomic masked HEVC picture (one or more new cameras).
 * Preparation and arm leave cameras hidden. Publication requires an admitted
 * picker selection and a matching decoder and swap receipt. */
internal class PickerPredecode(val choiceNs: Long, val tileId: Int) {
    enum class Phase { PREPARING, ARMED, INSTALLED, ADVANCING, RETIRED }
    var phase = Phase.PREPARING
        private set
    var armedNs: Long? = null
        private set
    var cutUs: Long? = null
        private set
    var installedNs: Long? = null
        private set
    private var lastSubmissionNs: Long? = null
    var appliedNs: Long? = null
        private set
    internal var firstPtsUs = -1L
        private set
    internal var advancingPtsUs = -1L
        private set
    var abandoned = false
        private set

    fun arm(startUs: Long, nowNs: Long) {
        check(phase == Phase.PREPARING && startUs >= 0 && nowNs >= choiceNs)
        cutUs = startUs
        armedNs = nowNs
        phase = Phase.ARMED
    }

    fun unclaimed() {
        check(phase == Phase.ARMED)
        phase = Phase.PREPARING
        cutUs = null
        armedNs = null
    }

    fun installed(ptsUs: Long, nowNs: Long) {
        check(phase == Phase.ARMED && ptsUs >= checkNotNull(cutUs) && nowNs >= checkNotNull(armedNs))
        firstPtsUs = ptsUs
        installedNs = nowNs
        lastSubmissionNs = nowNs
        phase = Phase.INSTALLED
    }

    fun observe(ptsUs: Long, nowNs: Long = installedNs ?: choiceNs) {
        if (phase != Phase.INSTALLED && phase != Phase.ADVANCING) return
        if (expired(nowNs) || ptsUs <= maxOf(firstPtsUs, advancingPtsUs)) return
        advancingPtsUs = ptsUs
        lastSubmissionNs = nowNs
        phase = Phase.ADVANCING
    }

    fun accept(handlerNs: Long, exact: Boolean): Boolean {
        if (abandoned || phase == Phase.RETIRED || !exact || appliedNs != null || handlerNs < choiceNs) return false
        if (expired(handlerNs)) return false
        appliedNs = handlerNs
        return true
    }

    fun abandon() { abandoned = true }

    fun keepCommitted(bufferMs: Long, current: Boolean): Boolean =
        current && !abandoned && bufferMs >= PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS &&
            (phase == Phase.ARMED || phase == Phase.INSTALLED || phase == Phase.ADVANCING)

    // Once the loader has claimed the stream, finishing the masked swap is
    // mandatory even when the picker closes. Never cancel the active reader.
    fun shouldPrepare(nowNs: Long, mustFinishMasked: Boolean): Boolean =
        phase != Phase.RETIRED && (mustFinishMasked || !abandoned && (appliedNs != null ||
            nowNs - choiceNs in 0..PickerWarmSelectionPolicy.PICKER_BUDGET_MS * 1_000_000L))

    // Apply must not restart the producer budget. An armed cut can still
    // complete behind its mask even after the foreground subscriber detaches.
    fun joinRemainingMs(nowNs: Long): Long {
        if (abandoned || appliedNs == null || phase == Phase.RETIRED || expired(nowNs)) return 0
        val elapsed = nowNs - choiceNs
        if (elapsed < 0) return 0
        return (PickerWarmSelectionPolicy.PICKER_BUDGET_MS - elapsed / 1_000_000L).coerceAtLeast(0)
    }

    suspend fun awaitSettlement(done: kotlinx.coroutines.Deferred<Unit>, nowNs: Long): Boolean {
        if (done.isCompleted) return true
        return kotlinx.coroutines.withTimeoutOrNull(joinRemainingMs(nowNs)) {
            done.await()
            true
        } == true || done.isCompleted
    }

    // A reader that has already taken a cut owns a separate output fence.
    // Subscribe to that exact producer without renewing its output deadline.
    suspend fun awaitClaimed(done: kotlinx.coroutines.Deferred<Unit>, nowNs: Long): Boolean {
        if (done.isCompleted) return true
        val start = armedNs ?: appliedNs ?: return false
        if (abandoned || nowNs < start || phase == Phase.RETIRED) return false
        val elapsed = (nowNs - start) / 1_000_000L
        val left = app.grandvisor.tiled.ArchiveCameraChange.outputLimitMs(0L) - elapsed
        return kotlinx.coroutines.withTimeoutOrNull(left) {
            done.await()
            true
        } == true || done.isCompleted
    }

    fun expired(nowNs: Long): Boolean {
        val installed = installedNs ?: return false
        val last = lastSubmissionNs ?: installed
        return nowNs - last !in 0..HOLD_MS * 1_000_000L ||
            nowNs - installed !in 0..MAX_MOVING_HOLD_MS * 1_000_000L
    }

    private fun advancing(nowNs: Long): Boolean = !abandoned && phase == Phase.ADVANCING && !expired(nowNs)

    fun mayReveal(nowNs: Long): Boolean = advancing(nowNs) && appliedNs?.let { nowNs >= it } == true

    fun retire() { phase = Phase.RETIRED }

    companion object {
        const val HOLD_MS = 3_000L
        const val MAX_MOVING_HOLD_MS = 12_000L
        const val MIN_BUFFER_MS = 12_000L

        fun eligible(adding: Int, removing: Int, room: Int, installed: Int, visible: Int,
                     decoderCount: Int, bufferMs: Long, speed: Float, lowRam: Boolean,
                     recovering: Boolean, programmeReads: Int, qualifiedLimit: Int = 1): Boolean =
            adding in 1..minOf(room, qualifiedLimit) && removing == 0 && visible >= 1 && installed == visible &&
                decoderCount == 1 && speed == 1f && bufferMs >= MIN_BUFFER_MS && !lowRam &&
                !recovering && !PickerWarmSelectionPolicy.metadataOnly(bufferMs, programmeReads, lowRam)
    }
}
