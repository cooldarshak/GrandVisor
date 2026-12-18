package app.grandvisor

/** Single playback-looper owner. Bound diagnostic emission to four samples
 * per second while recording, plus a two-second heartbeat on stable state.
 * Intermediate transitions may be coalesced; never treat these as an exact
 * replay of all Media3 scheduler calls. No policy decision depends on it. */
internal class ArchiveLoadEvidenceThrottle {
    private var lastMs = -1L
    private var lastFlags = -1
    private var lastHighUs = -2L
    fun reset() {
        lastMs = -1L
        lastFlags = -1
        lastHighUs = -2L
    }
    fun shouldReport(nowMs: Long, flags: Int, highUs: Long): Boolean {
        if (lastMs >= 0 && nowMs >= lastMs) {
            val elapsed = nowMs - lastMs
            if (elapsed < 250L || (elapsed < 2_000L &&
                    lastFlags == flags && lastHighUs == highUs)) return false
        }
        lastMs = nowMs
        lastFlags = flags
        lastHighUs = highUs
        return true
    }
}
