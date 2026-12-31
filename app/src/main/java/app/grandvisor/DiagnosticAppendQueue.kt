package app.grandvisor

/** Bounded direct-producer mailbox; disk I/O happens only in the capture/flush owner. */
internal class DiagnosticAppendQueue(
    private val maxEntries: Int = 128,
    private val maxChars: Int = 256 * 1024,
) {
    init { require(maxEntries > 0 && maxChars > 0) }
    data class Drain(val lines: List<String>, val rejected: Long)
    private class Pending(val text: String? = null, val encode: (() -> String)? = null)
    private val lines = java.util.ArrayDeque<Pending>()
    private var chars = 0
    private var rejected = 0L
    private var generation: Int? = null

    @Synchronized fun start(token: Int) {
        lines.clear(); chars = 0; rejected = 0; generation = token
    }
    @Synchronized fun offerCurrent(epoch: Int, text: String): Boolean =
        epoch == generation && offer(text)

    @Synchronized fun offer(text: String): Boolean {
        if (generation == null) return false
        val bounded = text.take(64 * 1024)
        if (lines.size >= maxEntries || bounded.length > maxChars - chars) {
            rejected++
            return false
        }
        lines.addLast(Pending(text=bounded)); chars += bounded.length
        return true
    }

    /** Only finished, read-only selection snapshots. Reserve a full line
     * before taking ownership so deferred records cannot bypass the cap. */
    @Synchronized fun offerFinished(encode: () -> String): Boolean {
        if (generation == null) return false
        if (lines.size >= maxEntries || 64 * 1024 > maxChars - chars) {
            rejected++
            return false
        }
        lines.addLast(Pending(encode=encode))
        chars += 64 * 1024
        return true
    }

    fun drain(token: Int, close: Boolean = false): Drain {
        val pending: List<Pending>
        val refused: Long
        synchronized(this) {
            if (generation != token) return Drain(emptyList(), 0)
            pending = lines.toList()
            refused = rejected
            lines.clear(); chars = 0; rejected = 0
            if (close) generation = null
        }
        // Serialize on the existing writer, outside the producer lock.
        // Keep FIFO order even when shutdown drains a burst of edits.
        val result = Drain(pending.map { item ->
            item.text ?: try {
                checkNotNull(item.encode).invoke().take(64 * 1024)
            } catch (failure: Exception) {
                "SELECTION_ENCODE_FAILED type=${failure.javaClass.simpleName}"
            }
        }, refused)
        return result
    }
}
