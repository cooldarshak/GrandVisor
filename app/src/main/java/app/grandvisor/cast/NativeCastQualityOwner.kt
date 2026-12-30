package app.grandvisor.cast

/** Additional identity checks for an explicit retry after feed order, labels,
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
