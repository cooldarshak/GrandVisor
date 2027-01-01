package app.grandvisor

/** Estimate decoder drops per second across at least one second of the same
 * counter owner. Frequent listener refreshes do not consume the interval. */
internal class VideoDropRate {
    private var owner: Any? = null
    private var startedMs = 0L
    private var initialDrops = 0
    private var rate: Double? = null

    fun sample(counters: Any?, dropped: Int, nowMs: Long): Double? {
        if (counters == null || counters !== owner || dropped < initialDrops || nowMs < startedMs) {
            owner = counters
            startedMs = nowMs
            initialDrops = dropped
            rate = null
            return null
        }
        val elapsedMs = nowMs - startedMs
        if (elapsedMs >= 1_000L) {
            rate = (dropped - initialDrops) * 1_000.0 / elapsedMs
            startedMs = nowMs
            initialDrops = dropped
        }
        return rate
    }
}
