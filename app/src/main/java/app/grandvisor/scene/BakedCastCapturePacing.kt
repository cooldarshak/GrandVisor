package app.grandvisor.scene

/** 25 fps Cast encoder pacing, independent of the 50 fps HEVC video layer. */
internal object BakedCastCapturePacing {
    private const val FRAME_NS = 40_000_000L
    /** Back off on sustained capture cost; no overlapping requests. */
    class Controller {
        private var averageMs: Double? = null
        fun nextDelayMs(requestedAtNs: Long, completedAtNs: Long, receiverNeedsCapture: Boolean = false): Long {
            val elapsed = ((completedAtNs - requestedAtNs).coerceAtLeast(0L) / 1_000_000.0).coerceAtMost(250.0)
            val average = averageMs?.let { it * 0.85 + elapsed * 0.15 } ?: elapsed
            averageMs = average
            // No artificial 44ms initial interval on a fast encoder. Never
            // exceed 25 fps; sustained overload retains the existing backoff.
            if (receiverNeedsCapture) return kotlin.math.ceil(40.0 - elapsed).toLong().coerceAtLeast(0L)
            val interval = if (average <= 40.0) 40.0 else (average * 1.1).coerceAtMost(67.0)
            return kotlin.math.ceil(interval - elapsed).toLong().coerceAtLeast(if (average > 40.0) 4L else 0L)
        }
    }
    fun delayMs(requestedAtNs: Long, completedAtNs: Long): Long {
        if (completedAtNs <= requestedAtNs) return 40L
        val remaining = (FRAME_NS - (completedAtNs - requestedAtNs)).coerceAtLeast(0L)
        return (remaining + 999_999L) / 1_000_000L
    }
}

/** Baked video and the unmodified AAC both use source media time at every playback speed. */
internal class BakedCastMediaClock {
    var originMs: Long? = null
        private set
    private var lastPositionMs = -1L

    fun canCapture(positionMs: Long) = positionMs > lastPositionMs

    fun timestampNs(positionMs: Long): Long {
        require(canCapture(positionMs))
        val origin = originMs ?: positionMs
        val timestamp = Math.multiplyExact(positionMs - origin, 1_000_000L)
        originMs = origin
        lastPositionMs = positionMs
        return timestamp
    }
}
