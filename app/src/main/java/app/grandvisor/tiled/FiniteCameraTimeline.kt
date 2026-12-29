package app.grandvisor.tiled

/** A finite session can inspect the advertised periods before touching the
 * current renderer. Playlist sequence numbers are local to a rendition.
 * Starting after a seek rebases the offsets, never the transitions ahead. */
internal object FiniteCameraTimeline {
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
