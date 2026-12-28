package app.grandvisor

/** Main-looper state for one atomic masked HEVC picture (one or more new cameras).
 * Preparation and arm leave cameras hidden. Publication requires an admitted
 * user or Director selection and a matching decoder and swap receipt. */
internal class PickerPredecode(val choiceNs: Long, val tileId: Int,
                               val persistent: Boolean = false, val holdMs: Long = HOLD_MS,
                               private val preparationMs: Long = PickerWarmSelectionPolicy.PICKER_BUDGET_MS) {
    enum class Phase { PREPARING, ARMED, INSTALLED, ADVANCING, RETIRED }
    var phase = Phase.PREPARING
        private set
    var armedNs: Long? = null
        private set
    var cutUs: Long? = null
        private set
    var installedNs: Long? = null
        private set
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
        phase = Phase.INSTALLED
    }

    fun observe(ptsUs: Long) {
        if (phase == Phase.INSTALLED && ptsUs > firstPtsUs) {
            advancingPtsUs = ptsUs
            phase = Phase.ADVANCING
        }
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
            nowNs - choiceNs in 0..preparationMs * 1_000_000L))

    fun expired(nowNs: Long): Boolean = installedNs?.let { nowNs - it !in 0..holdMs * 1_000_000L } ?: false

    private fun advancing(nowNs: Long): Boolean = !abandoned && phase == Phase.ADVANCING && !expired(nowNs)

    fun mayReveal(nowNs: Long): Boolean = advancing(nowNs) && appliedNs?.let { nowNs >= it } == true

    // The caller still needs an explicit feed selection, the matching
    // installed atlas and a currently authorized offer to publish a tile.
    fun readyForSelection(nowNs: Long): Boolean = persistent && advancing(nowNs)

    fun retire() { phase = Phase.RETIRED }

    companion object {
        const val HOLD_MS = 3_000L
        const val MIN_BUFFER_MS = 12_000L

        fun eligible(adding: Int, removing: Int, room: Int, installed: Int, visible: Int,
                     decoderCount: Int, bufferMs: Long, speed: Float, lowRam: Boolean,
                     recovering: Boolean, programmeReads: Int, qualifiedLimit: Int = 1): Boolean =
            adding in 1..minOf(room, qualifiedLimit) && removing == 0 && visible >= 1 && installed == visible &&
                decoderCount == 1 && speed == 1f && bufferMs >= MIN_BUFFER_MS && !lowRam &&
                !recovering && !PickerWarmSelectionPolicy.metadataOnly(bufferMs, programmeReads, lowRam)
    }
}
