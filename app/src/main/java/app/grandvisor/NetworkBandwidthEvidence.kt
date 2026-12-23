package app.grandvisor

/** Use the process default-network epoch without a synchronous connectivity
 * query. The first callback in an epoch establishes a conservative boundary. */
internal class NetworkBandwidthEvidence {
    data class Sample(val estimate: Long, val atMs: Long)
    private var network: DefaultNetworkEpochReducer.Snapshot? = null
    private var changedAtMs = -1L
    private var latest: Sample? = null

    @Synchronized fun sample(active: DefaultNetworkEpochReducer.Snapshot, elapsedMs: Long,
                            bytes: Long, estimate: Long, nowMs: Long) {
        if (active != network) {
            network = active
            changedAtMs = nowMs
            latest = null
        }
        if (!active.known || elapsedMs <= 0 || bytes < 64L * 1024 ||
            estimate <= 0 || changedAtMs < 0 || nowMs < changedAtMs || elapsedMs > nowMs - changedAtMs) return
        latest = Sample(estimate, nowMs)
    }

    @Synchronized fun current(active: DefaultNetworkEpochReducer.Snapshot): Sample? =
        latest.takeIf { active.known && active == network }

    @Synchronized fun clear() {
        network = null
        changedAtMs = -1L
        latest = null
    }
}
