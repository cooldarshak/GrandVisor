package app.grandvisor

/** Independent of random picks and predictions. One bounded pass per
 * replay metadata lifetime. A TV advances to a new group on each pass. */
internal class CameraHeaderSweep {
    private var content = Long.MIN_VALUE
    private var network = Long.MIN_VALUE
    private var next = 0L
    private var cursor = 0
    private var left = 0
    fun due(now: Long) = now >= next
    fun defer(now: Long, duration: Long) { next = maxOf(next,now+duration) }
    fun <T> next(now:Long, id:Long, generation:Long, roster:List<T>, tv:Boolean, limit:Int): List<T> {
        if (!due(now) || limit <= 0) return emptyList()
        if (content != id || network != generation) {
            content = id
            network = generation
            cursor = 0
            left = 0
        }
        if (roster.isEmpty()) { defer(now,1_000L); return emptyList() }
        if (left == 0) left = minOf(roster.size,if (tv) 5 else 22)
        val n = minOf(left,roster.size,limit,if (tv) 1 else 2)
        val result = List(n) { roster[(cursor+it)%roster.size] }
        cursor = (cursor+n)%roster.size
        left -= n
        defer(now,if (left == 0) 45_000L else 400L)
        return result
    }
}
