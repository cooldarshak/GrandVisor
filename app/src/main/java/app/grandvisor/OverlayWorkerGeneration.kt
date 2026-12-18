package app.grandvisor

import java.util.concurrent.atomic.AtomicLong

/** Acknowledgement is made only by the serialized EGL owner after prior work. */
internal class OverlayWorkerGeneration {
    private val requested = AtomicLong()
    private val acknowledged = AtomicLong(-1L)
    fun request(): Long = requested.incrementAndGet()
    fun current(): Long = requested.get()
    fun isCurrent(value: Long): Boolean = value == requested.get()
    fun acknowledge(value: Long): Boolean {
        if (!isCurrent(value)) return false
        acknowledged.set(value)
        return true
    }
    fun acknowledged(): Long = acknowledged.get()
}
