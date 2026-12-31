package app.grandvisor.cast

/** One finite HLS relay owns one monotonic history. Times are exclusive
 * media ends, never wall time or confirmation that the receiver played.
 * Seeks and retries cannot retract an exposed URI. Gaps are possible.
 * Never hold the lock across acquisition, network writes or decoder work. */
internal class RelayVideoFence {
    data class Snapshot(
        val admittedGroup: Int = -1, val admittedEndUs: Long = -1,
        val servedGroup: Int = -1, val servedEndUs: Long = -1,
        val verifiedEndUs: Long = -1,
        val generation: Long = 0L,
    )

    private var high = Snapshot()
    private var verifiedGroup = -1
    private var firstSuccessorGroup = -1

    @Synchronized fun snapshot(): Snapshot = high

    @Synchronized fun nextVerifiedCut(segmentCount: Int): Snapshot? =
        high.takeIf { verifiedFrontier() && it.admittedGroup + 1 in 1 until segmentCount }

    private fun verifiedFrontier() = firstSuccessorGroup < 0 && high.verifiedEndUs > 0 &&
        high.servedGroup == high.admittedGroup && verifiedGroup == high.admittedGroup &&
        high.verifiedEndUs == high.admittedEndUs && high.verifiedEndUs == high.servedEndUs

    /** Even HEAD, invalid ranges and failed writes may expose old metadata
     * or bytes. Select the owner before acquiring a lease. A retry or seek
     * must resolve to the same owner for the entire lifetime of this URL. */
    @Synchronized fun admit(group: Int, endUs: Long): Long {
        if (group > high.admittedGroup)
            high = high.copy(admittedGroup = group, admittedEndUs = endUs)
        return if (firstSuccessorGroup >= 0 && group >= firstSuccessorGroup) high.generation else 0L
    }

    /** Publish at most one cut per load. Preparation must already have
     * proved the successor starts at this exact parent boundary. The same
     * snapshot instance binds the proof to this relay and high-water mark.
     * install is solely a non-blocking reference assignment. It must never
     * reenter this fence, acquire another lock or perform preparation. */
    @Synchronized fun reserve(expected: Snapshot, verifiedBoundaryUs: Long, targetGroup: Int,
                              generation: Long, install: () -> Unit = {}): Boolean {
        if (expected !== high || !verifiedFrontier() || generation <= 0L ||
            targetGroup <= 0 || targetGroup - 1 != high.admittedGroup ||
            verifiedBoundaryUs != high.verifiedEndUs) return false
        val published = high.copy(generation = generation)
        install()
        firstSuccessorGroup = targetGroup
        high = published
        return true
    }

    /** Only a flushed complete GET counts. A tagged, lease-matched GOP
     * end may lag a fully served parent whose index is unavailable. */
    @Synchronized fun served(group: Int, endUs: Long, verifiedEndUs: Long?) {
        if (group !in 0..high.admittedGroup) return
        if (group == high.admittedGroup && endUs != high.admittedEndUs) return
        val verified = if (verifiedEndUs == endUs) maxOf(endUs, high.verifiedEndUs) else high.verifiedEndUs
        val advancesProof = verifiedEndUs == endUs && group > verifiedGroup
        if (advancesProof) verifiedGroup = group
        if (group > high.servedGroup)
            high = high.copy(servedGroup = group, servedEndUs = endUs, verifiedEndUs = verified)
        else if (advancesProof || verified > high.verifiedEndUs)
            high = high.copy(verifiedEndUs = verified)
    }
}
