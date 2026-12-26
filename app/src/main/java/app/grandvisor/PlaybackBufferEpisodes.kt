package app.grandvisor

/** Media3 state episodes, deliberately not a network-starvation classifier. */
internal class PlaybackBufferEpisodes {
    enum class Phase { STARTUP, SEEK, REBUFFER, PAUSED_BUFFERING }
    data class Episode(val phase: Phase, val durationMs: Long)
    private var readyOnce = false
    private var seekAtMs: Long? = null
    private var qualityIntent: QualityIntent? = null
    private var qualityAssociated = false
    private data class QualityIntent(val atMs: Long, val fromHeight: Int, val targetHeight: Int)
    /** A quality-associated buffering episode is still counted as buffering.
     * Require a changed actual rendition on the current media period. */
    data class QualityFrame(val elapsedMs: Long, val inputHeight: Int)
    fun onQualityIntent(nowMs: Long, fromHeight: Int?, targetHeight: Int) {
        qualityIntent = if (fromHeight != null && fromHeight > 0 && targetHeight != fromHeight)
            QualityIntent(nowMs, fromHeight, targetHeight) else null
        qualityAssociated = false
    }
    fun onQualityInput(nowMs: Long, height: Int, currentPeriod: Boolean) {
        val intent = qualityIntent ?: return
        if (nowMs - intent.atMs !in 0..QUALITY_OBSERVATION_MS) {
            qualityIntent = null
            qualityAssociated = false
            return
        }
        if (currentPeriod && height > 0 && height != intent.fromHeight &&
            (intent.targetHeight == 0 || height <= intent.targetHeight)) qualityAssociated = true
    }
    fun onQualityFrame(nowMs: Long, height: Int?): QualityFrame? {
        val intent = qualityIntent ?: return null
        if (nowMs - intent.atMs !in 0..QUALITY_OBSERVATION_MS) {
            qualityIntent = null
            qualityAssociated = false
            return null
        }
        if (!qualityAssociated || height == null || height == intent.fromHeight ||
            intent.targetHeight > 0 && height > intent.targetHeight) return null
        qualityIntent = null
        return QualityFrame(nowMs - intent.atMs, height)
    }
    fun qualityAssociated() = qualityAssociated
    fun onSeekSettled() { seekAtMs = null }
    fun clearPendingOperations() {
        seekAtMs = null
        qualityIntent = null
        qualityAssociated = false
    }
    private companion object { const val QUALITY_OBSERVATION_MS = 60_000L }
    private var startedAt: Long? = null
    private var phase: Phase = Phase.STARTUP
    fun onSeek(nowMs: Long) {
        seekAtMs = nowMs
        qualityIntent = null
        qualityAssociated = false
        if (startedAt != null && readyOnce) phase = Phase.SEEK
    }
    fun onState(nowMs: Long, buffering: Boolean, ready: Boolean, playRequested: Boolean,
                startingArchive: Boolean = false): Episode? {
        if (buffering) {
            if (startedAt == null) {
                // A completed quality frame can never reclassify a later buffer episode.
                if (qualityIntent == null) qualityAssociated = false
                startedAt = nowMs
                phase = when {
                    seekAtMs?.let { nowMs >= it } == true -> Phase.SEEK
                    !readyOnce || startingArchive -> Phase.STARTUP
                    playRequested -> Phase.REBUFFER
                    else -> Phase.PAUSED_BUFFERING
                }
            }
            return null
        }
        val start = startedAt
        startedAt = null
        if (ready) readyOnce = true
        seekAtMs = null
        return start?.let { Episode(phase, (nowMs - it).coerceAtLeast(0L)) }
    }
}

/** Terminal resource release; never suppresses the first actual failure. */
internal class PlaybackReleaseGate {
    private val released = java.util.concurrent.atomic.AtomicBoolean(false)
    fun beginRelease(): Boolean = released.compareAndSet(false, true)
}
