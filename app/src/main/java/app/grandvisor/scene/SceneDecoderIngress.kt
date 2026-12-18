package app.grandvisor.scene

import android.os.Handler
import android.os.HandlerThread
import android.os.Process

/**
 * Bounds pending SurfaceTexture notifications even while EGL swap blocks.
 * Only the existing GL owner may latch or sample the texture. Notifications
 * are not decoded frames and coalescence is not a physical-drop measurement.
 */
internal class SceneDecoderIngress(
    private val gl: Handler,
    private val consume: (Long, Long, Long) -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("PitwallDecoderIngress", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    val handler = Handler(thread.looper)
    private val lock = Any()
    private var closed = false
    private var count = 0L
    private var dispatching = false
    private var first = 0L
    private var last = 0L
    private val drain = Runnable {
        var batchCount = 0L
        var batchFirst = 0L
        var batchLast = 0L
        synchronized(lock) {
            if (!closed && count != 0L) {
                batchCount = count
                batchFirst = first
                batchLast = last
                count = 0L
                dispatching = true
            }
        }
        if (batchCount != 0L) try {
            consume(batchCount, batchFirst, batchLast)
        } finally {
            synchronized(lock) { dispatching = false }
        }
    }
    // A renderer must yield before the worker can observe the queued frame.
    // No GL call is made while this notification lock is held.
    fun hasQueuedFrame():Boolean=synchronized(lock){!closed&&(count>0L||dispatching)}
    fun offer() {
        synchronized(lock) {
            if (closed) return
            val now = System.nanoTime()
            if (count == 0L) first = now
            last = now
            count++
            if (count == 1L && !gl.post(drain)) count = 0L
        }
    }
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            count = 0L
            gl.removeCallbacks(drain)
        }
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }
}
