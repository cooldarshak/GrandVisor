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
        fun rendered(id: Int) {
            if (surfaceId != id) {
                surfaceId = id
                outputRevision++
            }
        }
    }
    private val active = ArrayDeque<Owner>()
    private var serial = 0L
    val size get() = active.size
    val latest get() = active.lastOrNull()
    fun start(name: String, startedMs: Long) =
        Owner(++serial, name, startedMs).also { active.addLast(it) }

    fun retire(name: String): Owner? {
        val index = active.indexOfFirst { it.name == name }
        return if (index < 0) null else active.removeAt(index)
    }
}
