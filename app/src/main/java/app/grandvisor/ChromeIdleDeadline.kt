package app.grandvisor

/** Main-thread clock for the currently visible controls. Key repeats only move the deadline. */
internal class ChromeIdleDeadline {
    private var lastInputMs = 0L

    fun onInput(nowMs: Long) { lastInputMs = nowMs }

    fun remainingMs(visibleSinceMs: Long, timeoutMs: Long, nowMs: Long): Long =
        (maxOf(visibleSinceMs, lastInputMs) + timeoutMs - nowMs).coerceAtLeast(0L)
}
