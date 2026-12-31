package app.grandvisor.cast.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** Matches a successful video surface submission to its original baked transport sample. */
internal class BakedSurfaceProbe {
    data class Result(val firstPtsUs: Long, val nextPtsUs: Long, val firstNs: Long, val motionNs: Long)
    private data class Pending(val startUs: Long, val endUs: Long, val acceptedNs: Long,
                               val result: CompletableDeferred<Result>, var firstUs: Long = -1L,
                               var firstNs: Long = 0L)
    private val samples = linkedMapOf<Long, Long>()
    @Volatile private var pending: Pending? = null

    @Synchronized fun parsed(adjustedUs: Long, transportUs: Long) {
        if (adjustedUs < 0L || transportUs < 0L) return
        val previous = samples[adjustedUs]
        if (previous == null && samples.size >= 1_024) samples.remove(samples.keys.first())
        samples[adjustedUs] = if (previous == null || previous == transportUs) transportUs else -1L
    }

    @Synchronized fun arm(startUs: Long, endUs: Long, acceptedNs: Long): Deferred<Result> {
        cancel()
        return CompletableDeferred<Result>().also { pending = Pending(startUs,endUs,acceptedNs,it) }
    }

    @Synchronized fun cancel() {
        val old = pending
        pending = null
        old?.result?.cancel()
    }

    @Synchronized fun cancel(receipt: Deferred<Result>) {
        if (pending?.result === receipt) cancel()
    }

    fun submitted(adjustedUs: Long, releaseNs: Long, atNs: Long) {
        if (pending == null) return
        synchronized(this) {
            val request = pending ?: return
            if (atNs < request.acceptedNs || releaseNs < request.acceptedNs) return
            if (atNs - request.acceptedNs > 15_000_000_000L) { cancel(); return }
            val pts = samples[adjustedUs] ?: return
            if (pts >= request.endUs) { cancel(); return }
            if (pts < request.startUs) return
            if (request.firstUs < 0L || pts < request.firstUs || pts - request.firstUs > 1_000_000L) {
                request.firstUs = pts
                request.firstNs = atNs
            } else if (pts > request.firstUs) {
                pending = null
                request.result.complete(Result(request.firstUs,pts,request.firstNs-request.acceptedNs,atNs-request.acceptedNs))
            }
        }
    }
}
