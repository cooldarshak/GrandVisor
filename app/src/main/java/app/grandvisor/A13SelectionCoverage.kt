package app.grandvisor

/** Bits use incoming camera order. No URLs or credentials enter diagnostics. */
internal data class A13SelectionCoverage(
    val resolved: Boolean, val known: Boolean, val currentMask: Int, val nextMask: Int, val count: Int
) {
    val allCurrent get() = known && currentMask == (1 shl count) - 1
    val allUpcoming get() = known && nextMask == (1 shl count) - 1

    companion object {
        fun capture(labels: List<String?>, sample: Pair<Set<String>, Set<String>>?): A13SelectionCoverage {
            val resolved = labels.size in 1..10 && labels.none { it.isNullOrBlank() } &&
                labels.toSet().size == labels.size
            fun mask(held: Set<String>?) = labels.take(10).foldIndexed(0) { i, bits, label ->
                if (label != null && held?.contains(label) == true) bits or (1 shl i) else bits
            }
            return A13SelectionCoverage(resolved, resolved && sample != null,
                mask(sample?.first), mask(sample?.second), labels.size)
        }
    }
}

/** Selection can wake an idle worker. It never increases its admission budget,
 * retries a failed parent early or cancels a programme transfer. */
internal class A13Demand {
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var pending = emptySet<String>()
    private var since = 0L

    fun request(labels: Set<String>, now: Long) {
        pending = labels.toSet()
        since = now
        if (pending.isNotEmpty()) wake.trySend(Unit)
    }

    fun <T> order(feeds: List<T>, now: Long, label: (T) -> String): List<T> {
        if (pending.isEmpty() || now - since !in 0L until 700L) return feeds
        val (selected, rest) = feeds.partition { label(it) in pending }
        return selected + rest
    }

    suspend fun idle(ms: Long) {
        kotlinx.coroutines.withTimeoutOrNull(ms) { wake.receive() }
    }
}
