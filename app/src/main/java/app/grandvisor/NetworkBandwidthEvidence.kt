package app.grandvisor

/** Main-handler-owned observations. A rate reported after a network switch
 * is not evidence for the new network if the transfer interval spans it. */
internal class NetworkBandwidthEvidence<N : Any> {
    data class Sample(val estimate: Long, val atMs: Long)
    private var network: N? = null
    private var changedAtMs = -1L
    private var latest: Sample? = null

    fun observe(value: N, nowMs: Long) {
        if (network == value) return
        network = value
        changedAtMs = nowMs
        latest = null
    }

    fun lost(value: N, nowMs: Long) {
        if (network != value) return
        network = null
        changedAtMs = nowMs
        latest = null
    }

    fun sample(active: N?, elapsedMs: Long, bytes: Long, estimate: Long, nowMs: Long) {
        if (active == null || active != network || elapsedMs <= 0 || bytes < 64L * 1024 ||
            estimate <= 0 || changedAtMs < 0 || nowMs < changedAtMs || elapsedMs > nowMs - changedAtMs) return
        latest = Sample(estimate, nowMs)
    }

    fun current(active: N?): Sample? = latest.takeIf { active != null && active == network }
    fun clear() {
        network = null
        changedAtMs = -1L
        latest = null
    }
}
