package app.grandvisor

/** Back off a failed parent without abandoning the camera for the whole replay. */
internal class A13WarmPolicy {
    private data class Attempt(val count: Int, val retryMs: Long)
    private val recent = mutableMapOf<Pair<String, Long>, Attempt>()

    fun eligible(label: String, parent: Long, now: Long) =
        now >= (recent[label to parent]?.retryMs ?: Long.MIN_VALUE)

    fun attempted(label: String, parent: Long, now: Long) {
        val key = label to parent
        val count = ((recent[key]?.count ?: 0) + 1).coerceAtMost(4)
        recent[key] = Attempt(count, now + (250L shl (count - 1)))
    }

    fun succeeded(label: String, parent: Long) { recent.remove(label to parent) }

    fun retain(starts: Set<Long>) { recent.keys.removeAll { it.second !in starts } }

    companion object {
        fun workers(bufferMs: Long, minimumMs: Long, preparing: Int, tv: Boolean, pressure: Boolean): Int {
            if (pressure || bufferMs < minimumMs || minimumMs <= 0) return 0
            val lanes = when {
                bufferMs < 2 * minimumMs -> 1
                bufferMs < 3 * minimumMs || tv -> 2
                else -> 4
            }
            return (lanes - preparing.coerceAtLeast(0)).coerceAtLeast(0)
        }

        fun coverage(positionMs: Long, starts: Map<Long, Long>): Pair<Boolean, Boolean> {
            val us = positionMs * 1000L
            val here = starts.entries.firstOrNull { (start, duration) ->
                duration > 0 && us >= start && us - start < duration
            } ?: return false to false
            val next = here.key + here.value
            return true to ((starts[next] ?: 0L) > 0L)
        }
    }
}
