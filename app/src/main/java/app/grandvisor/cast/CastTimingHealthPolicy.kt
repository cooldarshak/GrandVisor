package app.grandvisor.cast

/**
 * Interprets receiver telemetry freshness without confusing a paused/buffering video
 * with transport failure. Map packets arrive every 200ms; complete tower snapshots
 * are sent on change and forced again every five seconds.
 */
internal object CastTimingHealthPolicy {
    fun healthy(
        frameAgeMs: Long,
        tableAgeMs: Long,
        mapEnabled: Boolean,
        towerEnabled: Boolean,
        videoAdvancing: Boolean,
        predictionSaturated: Boolean = false,
    ): Boolean {
        if (!videoAdvancing) return true
        // A fresh packet may hold only expired car-position samples.
        if (mapEnabled && predictionSaturated) return false
        // Even a tower-only display needs an accepted frame for validated panel
        // geometry, scene clock and session header.
        if ((mapEnabled || towerEnabled) && frameAgeMs !in 0..1_500L) return false
        if (towerEnabled && tableAgeMs !in 0..10_000L) return false
        return true
    }
}

/** Once-per-second receiver clock coverage evidence. A missing observation is
 * never counted as healthy; a long scheduler gap is not invented coverage.
 * Epoch/load/seek or pause resets settling; no allocation proportional to time. */
internal class CastTimingSaturationTracker {
    data class Snapshot(val measured: Long, val missing: Long, val saturated: Long,
        val longestMs: Long, val sustainedEpisodes: Long)
    private var owner = ""
    private var requestedMap = false
    private var epoch = Long.MIN_VALUE
    private var last = Long.MIN_VALUE
    private var badSince = Long.MIN_VALUE
    private var settleUntil = Long.MIN_VALUE
    private var measured = 0L
    private var missing = 0L
    private var saturated = 0L
    private var longest = 0L
    private var episodes = 0L
    private var reported = false

    fun observe(load: String, revision: Long, now: Long, advancing: Boolean,
                mapEnabled: Boolean?, invalidCoverage: Boolean?) {
        if (load != owner) requestedMap = false
        if (mapEnabled != null) requestedMap = mapEnabled
        if (load != owner || revision != epoch || now < last) {
            owner = load; epoch = revision; last = Long.MIN_VALUE
            measured = 0; missing = 0; saturated = 0; longest = 0; episodes = 0
            reset(now)
        }
        if (!advancing || !requestedMap) { reset(now); last = now; return }
        // A repeated observation in the same scheduler tick cannot add coverage.
        if (now == last) return
        if (last != Long.MIN_VALUE && now - last > 1_500L) {
            missing++
            badSince = Long.MIN_VALUE; reported = false
        }
        last = now
        if (now < settleUntil) return
        if (invalidCoverage == null) {
            missing++
            // Unknown coverage breaks the run of measured saturation.
            badSince = Long.MIN_VALUE; reported = false
            return
        }
        measured++
        if (invalidCoverage) saturated++
        else { badSince = Long.MIN_VALUE; reported = false; return }
        if (badSince == Long.MIN_VALUE) badSince = now
        val age = now - badSince
        longest = maxOf(longest, age)
        if (age > 2_000L && !reported) { episodes++; reported = true }
    }
    private fun reset(now: Long) {
        settleUntil = now + 2_000L; badSince = Long.MIN_VALUE; reported = false
    }
    fun snapshot() = Snapshot(measured, missing, saturated, longest, episodes)
}
