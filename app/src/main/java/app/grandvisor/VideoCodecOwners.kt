package app.grandvisor

/**
 * Media3 reports decoder names rather than instance IDs. Keep overlapping
 * generations separate and retire the oldest matching name. Report ambiguity
 * explicitly. Never retain an Android Surface or infer platform ownership.
 * Access is confined to the analytics listener's application looper.
 */
internal class VideoCodecOwners {
    class Owner(val generation: Long, val name: String, val startedMs: Long) {
        var surfaceId: Int? = null
        var outputRevision = 0L
        var lastOutputMs = -1L
            private set
        fun rendered(id: Int, timeMs: Long) {
            lastOutputMs = timeMs
            if (surfaceId != id) {
                surfaceId = id
                outputRevision++
            }
        }
    }
    private val active = ArrayDeque<Owner>()
    private var serial = 0L
    val size get() = active.size
    // Keep older owners until their release callback, but never re-elect
    // one of them when a newer decoder releases first.
    val latest get() = active.lastOrNull()?.takeIf { it.generation == serial }
    // Only a callback that subsequently passes period and surface checks
    // can advance the watermark. Render times are elapsed time, not media PTS.
    fun outputCandidate(timeMs: Long): Owner? =
        latest?.takeIf { timeMs >= it.startedMs && timeMs >= it.lastOutputMs }
    fun overlapping(name: String) = active.count { it.name == name } > 1
    fun start(name: String, startedMs: Long) =
        Owner(++serial, name, startedMs).also { active.addLast(it) }

    fun retire(name: String, eventMs: Long = Long.MAX_VALUE): Owner? {
        // A notification created before this decoder was initialized cannot
        // retire it, even if Media3 reused the same decoder name.
        val index = active.indexOfFirst { it.name == name && eventMs >= it.startedMs }
        return if (index < 0) null else active.removeAt(index)
    }
}
