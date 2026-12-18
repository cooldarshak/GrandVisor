package app.grandvisor.scene

/**
 * Tracks only Android output Surface/SurfaceTexture lifetimes, independently
 * of a new encoded atlas. A surface may be destroyed while GL initialization
 * or ExoPlayer.setVideoSurface is queued to another thread.
 */
internal class SceneSurfaceLifetime {
    private var epoch = 0L
    // SurfaceHolder (unlike a retained TextureView texture) is invalidated
    // by Android as soon as surfaceDestroyed returns. Stop new calls first,
    // then drain any native EGL operation that already entered.
    private val outputAccess = java.util.concurrent.locks.ReentrantLock(true)

    fun <T> withOutput(candidate: Long, action: () -> T): T? {
        outputAccess.lock()
        try {
            if (!matches(candidate)) return null
            return action()
        } finally { outputAccess.unlock() }
    }

    fun drainOutputAccess() {
        outputAccess.lock()
        try { /* no EGL access can remain in flight */ }
        finally { outputAccess.unlock() }
    }

    @Synchronized fun advance(): Long = ++epoch
    @Synchronized fun generation(): Long = epoch
    @Synchronized fun matches(candidate: Long): Boolean = candidate == epoch
}
