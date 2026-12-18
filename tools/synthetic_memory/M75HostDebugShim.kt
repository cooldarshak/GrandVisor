package android.os

/** Host-only timing shim, never used for content, timing validation or Android builds. */
object Debug {
    fun threadCpuTimeNanos(): Long =
        java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime.coerceAtLeast(0L)
}
