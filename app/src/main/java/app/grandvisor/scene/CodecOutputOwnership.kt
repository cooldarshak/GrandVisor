package app.grandvisor.scene

import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One MediaCodec instance. Output indices are Media3 leases, not native Surface slots.
 * Only the renderer looper manipulates leases. The late-callback fence is cross-thread.
 */
internal class CodecOutputOwnership {
    private val retired = AtomicBoolean()
    private val indexes = BitSet()
    val acceptsCallbacks get() = !retired.get()
    val outstanding get() = indexes.cardinality()
    var flushes = 0
        private set
    var violations = 0
        private set

    fun acquired(index: Int) {
        if (index < 0) return // INFO_TRY_AGAIN_LATER and format notifications
        if (!acceptsCallbacks || indexes[index]) violations++
        if (acceptsCallbacks) indexes.set(index)
    }

    fun returnOnce(index: Int): Boolean {
        if (!acceptsCallbacks || index < 0 || !indexes[index]) {
            violations++
            return false
        }
        indexes.clear(index)
        return true
    }

    fun flushed() {
        indexes.clear()
        flushes++
    }

    fun beginRelease() = retired.compareAndSet(false, true)
}

/**
 * Playback-thread clock for an offscreen clear atlas. A new Media3 codec or
 * renderer position reset starts a new timestamp domain, a camera edit does not.
 * The metadata preview and the corresponding timed release must agree exactly.
 * Ignore time sentinels. Never turn a stale clock into a long presentation hold.
 */
internal class AtlasReleaseClock {
    private var lastNs = 0L
    var epoch = 0L
        private set
    var corrected = 0L
        private set
    var discontinuities = 0L
        private set

    private var pendingPts = Long.MIN_VALUE
    private var pendingRelease = 0L

    fun previewMetadata(ptsUs: Long, ns: Long, clearAtlas: Boolean): Long {
        pendingPts = if (clearAtlas) ptsUs else Long.MIN_VALUE
        pendingRelease = ns
        return if (clearAtlas) preview(ns) else ns
    }

    fun submitMetadata(ptsUs: Long, ns: Long): Long {
        val belongs = ptsUs == pendingPts && ns == pendingRelease
        pendingPts = Long.MIN_VALUE
        return if (belongs) submit(ns) else ns
    }

    fun reset() {
        pendingPts = Long.MIN_VALUE
        lastNs = 0L
        epoch++
    }

    fun preview(ns: Long): Long {
        if (ns <= 0 || lastNs < ns || lastNs == Long.MAX_VALUE) return ns
        // #27 saw up to 23.8 ms of reversal when the renderer caught up with
        // audio. Preserve the media PTS and use the first distinct ns after
        // the previous release, within Media3's normal early-release horizon.
        return if (lastNs - ns < 50_000_000L) lastNs + 1L else ns
    }

    fun submit(ns: Long): Long {
        val actual = preview(ns)
        if (actual != ns) corrected++
        else if (ns > 0 && ns < lastNs) discontinuities++
        if (ns > 0) lastNs = actual
        return actual
    }
}
