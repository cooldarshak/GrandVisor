package app.grandvisor

/** Permits independent diagnostics after a failed hold. Never scores that hold. */
internal class A401RecoveryWindow {
    private var since = -1L
    private var position = -1L
    private var frames = -1L

    fun advancing(elapsedMs: Long, ready: Boolean, positionMs: Long, frameCount: Long): Boolean {
        if (!ready || positionMs < 0 || frameCount < 0 || elapsedMs !in 0..8000L) {
            since = -1L
            return false
        }
        if (since < 0 || elapsedMs < since || positionMs <= position || frameCount <= frames)
            since = elapsedMs
        position = positionMs
        frames = frameCount
        return elapsedMs - since >= 500L
    }
}
