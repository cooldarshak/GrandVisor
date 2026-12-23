package app.grandvisor.tiled

import kotlin.math.abs
import kotlin.math.roundToLong

/** Nominal periods size queues. A frame's presentation time always comes
 * from the source clock, never from accumulating rounded periods. */
internal object AvcCadence {
    const val MAX_GROUP = 240
    const val MAX_PHASE_PICTURES = 100 + 2 * MAX_GROUP
    const val MIN_US = 8_333L
    const val MAX_US = 1_000_000L
    // Two 90 kHz timestamps converted to microseconds can straddle one tick.
    const val CLOCK_TOLERANCE_US = 13L

    fun valid(us: Long) = us in MIN_US..MAX_US
    fun advertised(rate: Float?) = if (rate != null && rate in 1f..120f)
        (1_000_000.0 / rate).roundToLong() else 0L

    fun matches(rate: Long, measured: Long) =
        valid(rate) && valid(measured) && abs(rate - measured) <= 1L

    fun nominal(duration: Long, frames: Int): Long {
        require(frames > 0 && duration in MIN_US * frames..MAX_US * frames)
        return (duration + frames / 2) / frames
    }

    fun boundary(duration: Long, frames: Int, index: Int): Long =
        (Math.multiplyExact(duration, index.toLong()) + frames / 2) / frames

    fun onGrid(delta: Long, duration: Long, count: Int, index: Int): Boolean {
        if (delta !in 0 until duration || index !in 0 until count) return false
        if (index == 0) return delta == 0L
        val tolerance = if (duration == count * 20_000L || duration == count * 40_000L) 0L else CLOCK_TOLERANCE_US
        return abs(delta - boundary(duration, count, index)) <= tolerance
    }
}
