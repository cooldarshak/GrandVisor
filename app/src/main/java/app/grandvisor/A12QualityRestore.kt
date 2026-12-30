package app.grandvisor

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** The temporary choice is removed immediately. Only the owner that installed
 * it may reapply the persisted preference when the playback engine settles. */
internal class A12QualityRestore(private val feed: Any, private val receiver: Any?,
                                  private val choiceVersion: Long) {
    fun belongsTo(currentFeed: Any?, currentReceiver: Any?, version: Long) =
        currentFeed === feed && receiver === currentReceiver && version == choiceVersion

    suspend fun ready(seeking: Flow<Boolean>, busy: Flow<Boolean>, current: () -> Boolean,
                      limitMs: Long = 15000L): Boolean {
        if (!current()) return false
        return withTimeoutOrNull(limitMs) {
            combine(seeking, busy) { seek, pending -> seek || pending }
                .first { !it || !current() }
            current()
        } == true
    }
}
