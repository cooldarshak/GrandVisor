package app.grandvisor.cast

/** Receiver samples are observations, never a handoff or playback command.
 * Reject obsolete identities, replayed samples, invalid scalars and bursts.
 * Independent clocks are retained separately; no cross-device time subtraction. */
internal class GoogleReceiverStatsGate {
    data class Sample(val sequence: Long, val receiverElapsedMs: Long, val positionMs: Long,
        val bufferedAheadMs: Long, val readyState: Int, val paused: Int, val seeking: Int,
        val totalFrames: Long, val droppedFrames: Long)
    data class Receipt(val sample: Sample, val senderElapsedMs: Long)
    private var owner = ""
    private var last: Receipt? = null

    /** Allow two receiver reporting intervals and normal delivery jitter. */
    fun latest(expected: String, now: Long): Receipt? = last?.takeIf {
        owner == expected && now >= it.senderElapsedMs && now - it.senderElapsedMs <= 12_000L
    }

    fun accept(expected: String, actual: String, now: Long, s: Sample): Boolean {
        if (expected.isBlank() || actual != expected || now < 0 || s.sequence !in 1..1_000_000L ||
            s.receiverElapsedMs < 0 || s.positionMs !in -1..604_800_000L ||
            s.bufferedAheadMs !in -1..604_800_000L || s.readyState !in -1..4 ||
            s.paused !in -1..1 || s.seeking !in -1..1 ||
            s.totalFrames < -1 || s.droppedFrames < -1 ||
            (s.totalFrames >= 0 && s.droppedFrames > s.totalFrames)) return false
        if (owner != expected) {
            owner = expected
            last = null
        }
        val previous = last
        if (previous != null && (s.sequence <= previous.sample.sequence || s.receiverElapsedMs <= previous.sample.receiverElapsedMs ||
            now < previous.senderElapsedMs || now - previous.senderElapsedMs < 1000L)) return false
        last = Receipt(s, now)
        return true
    }
}
