package app.grandvisor.cast

/** Additional identity checks for a quality retry after feed order, labels,
 * programme and receiver load have been checked by the sender. */
internal class NativeCastQualityOwner(
    private val language: String,
    private val audioInit: String?,
    private val protectedOutput: Boolean,
    private val networkGeneration: Long?,
) {
    fun matches(next: NativeCastQualityOwner, installed: List<Any>, requested: List<Any>): Boolean =
        networkGeneration != null && networkGeneration == next.networkGeneration &&
            language == next.language && !audioInit.isNullOrBlank() && audioInit == next.audioInit &&
            protectedOutput == next.protectedOutput && installed.isNotEmpty() &&
            installed.size == requested.size && installed.indices.all { installed[it] === requested[it] }
}

internal object NativeCastQualityRecovery {
    fun hasAdvertisedUpgrade(current: Pair<Int, Int>, targetHeight: Int, offers: List<Pair<Int, Int>>): Boolean =
        offers.any { higher(current,it,targetHeight) }

    private fun higher(current: Pair<Int, Int>, candidate: Pair<Int, Int>, targetHeight: Int): Boolean =
        candidate.first >= current.first && candidate.second > current.second && candidate.second <= targetHeight

    /** Every installed lane must still be measured. Only selected onboards
     * can improve in a passive cut. Preserve the other sources exactly. */
    fun improvesOnly(before: Map<String, Pair<Int, Int>>, after: Map<String, Pair<Int, Int>>,
                     targets: Map<String, Int>): Boolean {
        if (before.isEmpty() || before.keys != after.keys) return false
        var improved = false
        for ((label, old) in before) {
            val next = after.getValue(label)
            if (next == old) continue
            val target = targets[label] ?: return false
            if (!higher(old,next,target)) return false
            improved = true
        }
        return improved
    }
}
