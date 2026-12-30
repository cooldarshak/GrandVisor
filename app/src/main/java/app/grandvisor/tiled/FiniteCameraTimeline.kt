package app.grandvisor.tiled

/** A finite session can inspect the advertised periods before touching the
 * current renderer. Playlist sequence numbers are local to a rendition.
 * Starting after a seek rebases the offsets, never the transitions ahead. */
internal object FiniteCameraTimeline {
    // Media3 may fill 50 s on its own. Leave a further 40 s for a camera
    // retirement, including at the end of the current group. Use media time,
    // not a count of segments (a group can also represent a short HLS part).
    private const val GUARD_US = 90_000_000L

    internal inline fun guardLast(first: Int, count: Int, startUs: (Int) -> Long): Int {
        if (first >= count - 1) return first
        val from = startUs(first + 1)
        val until = from.coerceAtMost(Long.MAX_VALUE - GUARD_US) + GUARD_US
        return ArchiveTimelineSearch.floorIndex(count, until, startUs)
    }

    /** Automatic additions to an adaptive session need the same runway as
     * the session preflight. The owner checks later transitions as it advances.
     * A fixed timeline must stay compatible all the way to the end. */
    internal inline fun periodMismatch(
        count: Int, adaptive: Boolean, startUs: (Int) -> Long,
        clockPeriod: (Int) -> Int, cameraPeriod: (Int) -> Int,
    ): Boolean {
        if (count < 2) return false
        val last = if (adaptive) guardLast(0, count, startUs) else count - 1
        val clock = clockPeriod(0)
        val camera = cameraPeriod(0)
        if (clockPeriod(last) == clock && cameraPeriod(last) == camera) return false
        return (1..last).any { clockPeriod(it).toLong() - clock != cameraPeriod(it).toLong() - camera }
    }

    enum class Conflict { PERIOD, DURATION, GAP, MISSING_INIT }

    fun conflict(
        clockPeriod: Int, clockAnchor: Int, period: Int, anchor: Int,
        expectedUs: Long, durationUs: Long, gap: Boolean, hasInit: Boolean,
    ): Conflict? = when {
        gap -> Conflict.GAP
        !hasInit -> Conflict.MISSING_INIT
        durationUs <= 0 || expectedUs <= 0 ||
            kotlin.math.abs(durationUs - expectedUs) > 1_000L -> Conflict.DURATION
        period.toLong() - anchor != clockPeriod.toLong() - clockAnchor -> Conflict.PERIOD
        else -> null
    }
}
