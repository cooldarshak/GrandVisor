package app.grandvisor.cast

/** One finite HLS relay owns one monotonic history. Times are exclusive
 * media ends, never wall time or confirmation that the receiver played.
 * Seeks and retries cannot retract an exposed URI. Gaps are possible.
 *
 * Future splice publication must recheck admittedGroup under this same
 * admission lock and atomically choose the immutable owner for each group.
 * A snapshot alone cannot exclude a concurrent request. Never hold the
 * lock across segment acquisition, network writes or decoder work. */
internal class RelayVideoFence {
    data class Snapshot(
        val admittedGroup: Int = -1, val admittedEndUs: Long = -1,
        val servedGroup: Int = -1, val servedEndUs: Long = -1,
        val verifiedEndUs: Long = -1,
    )

    private var high = Snapshot()

    @Synchronized fun snapshot(): Snapshot = high

    /** Even HEAD, invalid ranges and failed writes may expose old metadata
     * or bytes. Reserve before acquiring a lease, never roll back on failure. */
    @Synchronized fun admit(group: Int, endUs: Long) {
        if (group > high.admittedGroup)
            high = high.copy(admittedGroup = group, admittedEndUs = endUs)
    }

    /** Only a flushed complete GET counts. A tagged, lease-matched GOP
     * end may lag a fully served parent whose index is unavailable. */
    @Synchronized fun served(group: Int, endUs: Long, verifiedEndUs: Long?) {
        if (group !in 0..high.admittedGroup) return
        val verified = if (verifiedEndUs == endUs) maxOf(endUs, high.verifiedEndUs) else high.verifiedEndUs
        if (group > high.servedGroup)
            high = high.copy(servedGroup = group, servedEndUs = endUs, verifiedEndUs = verified)
        else if (verified > high.verifiedEndUs)
            high = high.copy(verifiedEndUs = verified)
    }
}
