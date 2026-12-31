package app.grandvisor.tiled

import android.os.SystemClock

/** Limits expensive retries for one representation. A queued request can
 * be replaced by the shared worker, so only actual work consumes the retry window. */
internal class RollingLayoutRetry(private val nowMs: () -> Long = SystemClock::elapsedRealtime) {
    private data class Attempt(val generation: Long, val startedAtMs: Long)
    @Volatile private var last: Attempt? = null

    fun canStart(generation: Long = 0L): Boolean = available(generation, nowMs())

    @Synchronized fun start(generation: Long = 0L): Boolean {
        val now = nowMs()
        if (!available(generation, now)) return false
        last = Attempt(generation, now)
        return true
    }

    private fun available(generation: Long, now: Long): Boolean {
        val previous = last ?: return true
        return previous.generation != generation || now - previous.startedAtMs !in 0L until RETRY_MS
    }

    private companion object { const val RETRY_MS = 3_200L }
}
