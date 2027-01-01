package app.grandvisor.cast.local

import app.grandvisor.cast.NativeCastFeedLimit

/** Only a receiver-owned multiPlay response can expand the current grant.
 * Do not log the input because licence URLs may contain credentials. */
internal object ReceiverSharedGrant {
    fun channels(programme: Int, requested: List<Int>, licenses: Map<Int, String?>): Set<Int>? {
        if (programme <= 0 || requested.isEmpty() || requested.size > NativeCastFeedLimit.CURRENT ||
            requested.distinct().size != requested.size || programme !in requested ||
            requested.any { it <= 0 }) return null
        val licence = licenses[programme]?.takeIf { it.isNotBlank() } ?: return null
        if (requested.any { licenses[it] != licence }) return null
        return licenses.filter { (channel, value) -> channel > 0 && value == licence }.keys.toSet()
    }
}
