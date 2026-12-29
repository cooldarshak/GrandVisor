package app.grandvisor

/** A failed handoff belongs to one incoming offer on one programme. A seek,
 * session change or programme change must never inherit the negative result. */
internal class CameraTimelineRetry {
    data class Scope(val content: Long, val clockEpoch: Long, val network: Long,
                     val programme: String, val quality: Int, val programmeQuality: Int)
    private class Failure(val scope: Scope, val session: Any, val untilPosition: Long, val expires: Long)
    private val failures = linkedMapOf<String,Failure>()

    fun reject(label: String, scope: Scope, session: Any, position: Long, barrier: Long, now: Long) {
        if (label == scope.programme || position < 0L) return
        if (failures.size >= 32) failures.remove(failures.keys.first())
        // An immediate conflict expires after the group. Future discontinuities
        // can be re-evaluated with a new period anchor once the clock passes it.
        failures[label] = Failure(scope, session, maxOf(position+1_000, barrier), now+120_000)
    }

    fun blocked(label: String, scope: Scope, session: Any, position: Long, now: Long): Boolean {
        val failure = failures[label] ?: return false
        if (failure.session === session && failure.scope == scope && position < failure.untilPosition &&
            now < failure.expires) return true
        failures.remove(label)
        return false
    }
    val active get() = failures.isNotEmpty()
}
