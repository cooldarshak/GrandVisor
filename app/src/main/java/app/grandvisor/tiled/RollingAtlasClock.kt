package app.grandvisor.tiled

import java.math.BigDecimal
import java.math.RoundingMode

/** Stable DASH period clock shared by compatible and replacement rolling sources. */
internal data class RollingAtlasClock(
    val presentationOffsetTicks: Long,
    val availabilityStartMs: Long,
    val timescale: Long,
) {
    init { require(presentationOffsetTicks >= 0L && availabilityStartMs > 0L && timescale > 0L) }

    fun periodMs(ticks: Long): Long {
        val relative = Math.subtractExact(ticks, presentationOffsetTicks)
        require(relative >= 0L) { "Rolling atlas begins before its validated clock origin" }
        return BigDecimal.valueOf(relative).multiply(BigDecimal.valueOf(1000L))
            .divide(BigDecimal.valueOf(timescale), 0, RoundingMode.DOWN).longValueExact()
    }

    companion object {
        /** Advance the video period by the movement of an independently anchored programme clock. */
        fun advanceFromProgramme(videoPositionMs: Long, initialProgrammeMs: Long, programmeMs: Long): Long? {
            if (videoPositionMs < 0L || initialProgrammeMs < 0L || programmeMs < initialProgrammeMs) return null
            return try { Math.addExact(videoPositionMs, programmeMs - initialProgrammeMs) }
            catch (_: ArithmeticException) { null }
        }

        /** Do not silently clamp a lost replay position to another frame or live edge. */
        fun windowPosition(periodPositionMs: Long, windowOffsetMs: Long, windowDurationMs: Long): Long? {
            if (periodPositionMs < 0L || windowOffsetMs < 0L || windowDurationMs <= 0L) return null
            val position = try { Math.subtractExact(periodPositionMs, windowOffsetMs) }
                catch (_: ArithmeticException) { return null }
            return position.takeIf { it in 0 until windowDurationMs }
        }
    }
}
