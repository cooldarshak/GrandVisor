package app.grandvisor.cast

import app.grandvisor.tiled.F1DashFeedCapture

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

    companion object {
        fun upgradeTargets(before: List<F1DashFeedCapture.Feed>, after: List<F1DashFeedCapture.Feed>,
                           programme: String, eligible: Set<String>?,
                           measured: Map<String, Pair<Int, Int>>): Map<String, Int>? {
            if (before.size != after.size || before.indices.any { index ->
                    before[index].label != after[index].label || before[index].manifestUrl != after[index].manifestUrl
                }) return null
            val changed = after.indices.filter { before[it].preferredHeight != after[it].preferredHeight }
                .mapTo(hashSetOf()) { after[it].label }
            val targets = after.mapNotNull { feed ->
                val cap = feed.preferredHeight ?: return@mapNotNull null
                val height = measured[feed.label]?.second ?: return@mapNotNull null
                if (feed.label == programme || eligible != null && feed.label !in eligible || cap <= height ||
                    changed.isNotEmpty() && feed.label !in changed) null else feed.label to cap
            }.toMap()
            return targets.takeIf { it.keys.containsAll(changed) }
        }
    }
}
