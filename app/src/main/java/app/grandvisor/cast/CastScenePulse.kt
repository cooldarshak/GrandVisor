package app.grandvisor.cast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** One publisher per receiver. Coalesced layout changes wake the scene sender,
 * but never accelerate the telemetry, refresh or missing-rendering timers. */
internal class CastScenePulse(private val clock: () -> Long) {
    private val started = clock()
    private var warningPending = true
    private var nextTiming = started
    private var nextRefresh = started
    // Only timers consulted on this iteration participate in its wait.
    // Direct routes have no refresh, and a missing scene cannot be refreshed.
    private var otherDeadline = Long.MAX_VALUE
    fun wakeAt(deadlineMs: Long) {
        otherDeadline = minOf(otherDeadline, deadlineMs)
    }
    fun timingDue(period: Long): Boolean {
        val now = clock()
        if (now < nextTiming) return false
        nextTiming = now + period
        return true
    }
    fun refreshDue(periodMs: Long = 5000L): Boolean {
        val now = clock()
        val due = now >= nextRefresh
        if (due) nextRefresh = now + periodMs
        wakeAt(nextRefresh)
        return due
    }
    fun warningDue(): Boolean {
        if (!warningPending) return false
        if (clock() - started < 15000L) {
            wakeAt(started + 15000L)
            return false
        }
        warningPending = false
        return true
    }
    suspend fun await(revisions: MutableStateFlow<Long>, before: Long) {
        // Conflate edits already queued on the main looper and never run the
        // player/receiver loop recursively inside a layout or Compose setter.
        val remaining = (minOf(nextTiming, otherDeadline) - clock()).coerceIn(1L, 500L)
        otherDeadline = Long.MAX_VALUE
        if (withTimeoutOrNull(remaining) { revisions.first { it != before } } != null) yield()
    }
}
