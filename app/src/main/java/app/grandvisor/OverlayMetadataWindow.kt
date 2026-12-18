package app.grandvisor

/** Half-open exact intersection of floor-index validity intervals. No time
 * quantization, no new copies of timing arrays, and no inference across seeks.
 * Prefix counts exclude unused append-only backing capacity. The caller owns
 * one immutable set of source arrays and its current native floor indices. */
internal class OverlayMetadataWindow(
    private val times: Array<LongArray?>,
    private val counts: IntArray,
) {
    private val supported = times.size == counts.size && times.indices.all { i ->
        val source = times[i]
        source != null && counts[i] in 0..source.size
    }
    private var valid = false
    private var lower = Long.MIN_VALUE
    private var upper = Long.MAX_VALUE
    private var unboundedAbove = true
    fun contains(now: Long): Boolean = valid && now >= lower && (unboundedAbove || now < upper)

    fun record(now: Long, indices: IntArray) {
        valid = false
        if (!supported || indices.size != counts.size) return
        var nextLower = Long.MIN_VALUE
        var nextUpper = Long.MAX_VALUE
        var nextUnbounded = true
        for (i in counts.indices) {
            val values = requireNotNull(times[i])
            val index = indices[i]
            val count = counts[i]
            if (index < -1 || index >= count) return
            if (index >= 0) nextLower = maxOf(nextLower, values[index])
            if (index + 1 < count) {
                nextUpper = minOf(nextUpper, values[index + 1])
                nextUnbounded = false
            }
        }
        lower = nextLower; upper = nextUpper; unboundedAbove = nextUnbounded
        valid = now >= lower && (unboundedAbove || now < upper)
    }
}

/** One owner per immutable timing history. Cache exact floor indices for
 * Kotlin fallback, including compact-history boundary reads only on changes. */
internal class OverlayMetadataCursor(private val times: TimingTimestamps?) {
    private var lower = Long.MIN_VALUE
    private var upper: Long? = null
    private var index = -1
    private var valid = false
    fun sample(now: Long): Int {
        if (times == null) return -1
        if (valid && now >= lower && (upper?.let { now < it } ?: true)) return index
        index = times.floorIndex(now)
        lower = times.getOrNull(index) ?: Long.MIN_VALUE
        upper = times.getOrNull(index + 1)
        valid = true
        return index
    }
}
