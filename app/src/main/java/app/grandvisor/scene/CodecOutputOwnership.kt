package app.grandvisor.scene

import java.util.BitSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One MediaCodec instance. Output indices are Media3 leases, not native Surface slots.
 * Only the renderer looper manipulates leases. The late-callback fence is cross-thread.
 */
internal class CodecOutputOwnership {
    private val retired = AtomicBoolean()
    private val indexes = BitSet()
    val acceptsCallbacks get() = !retired.get()
    // Media3 can replace its rendered-frame listener without replacing the
    // codec. Already posted messages still hold the old listener. Identity
    // changes on registration only, never on the per-frame path.
    @Volatile private var frameListener: Any? = null
    private val staleFrames = AtomicInteger()
    private val retiredFrames = AtomicInteger()
    private val retiredBuffers = AtomicInteger()
    val rejectedFrameCallbacks get() = staleFrames.get()
    val retiredFrameCallbacks get() = retiredFrames.get()
    val retiredBufferCallbacks get() = retiredBuffers.get()

    fun acceptsBufferCallback(): Boolean {
        if (acceptsCallbacks) return true
        retiredBuffers.incrementAndGet()
        return false
    }

    fun replaceFrameListener(): Any {
        check(acceptsCallbacks)
        return Any().also { frameListener = it }
    }

    fun acceptsFrameListener(token: Any): Boolean {
        val active = acceptsCallbacks
        if (frameListener === token && active) return true
        if (!active) retiredFrames.incrementAndGet()
        staleFrames.incrementAndGet()
        return false
    }

    val outstanding get() = indexes.cardinality()
    var peakOutstanding = 0
        private set
    private var drained = false
    var outputFault = false
        private set
    fun invalidateOutput() { outputFault = true }
    var flushes = 0
        private set
    var violations = 0
        private set

    fun acquired(index: Int) {
        if (index < 0) return // INFO_TRY_AGAIN_LATER and format notifications
        if (!acceptsCallbacks || indexes[index]) violations++
        if (acceptsCallbacks) {
            indexes.set(index)
            if (indexes.cardinality() > peakOutstanding) peakOutstanding = indexes.cardinality()
        }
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

    /**
     * Terminal playback on the renderer thread only. Once callbacks are
     * fenced, discard only outputs actually dequeued from this adapter.
     * Never infer ownership from native slot numbers. A failed or ambiguous
     * return is left to MediaCodec.release(), never retried individually.
     */
    fun discardTerminalOutputs(terminalVideo: Boolean, discard: (Int) -> Unit): Int {
        if (acceptsCallbacks || drained) return 0
        drained = true
        if (!terminalVideo || outputFault || violations != 0) return 0
        var returned = 0
        var index = indexes.nextSetBit(0)
        while (index >= 0) {
            discard(index)
            indexes.clear(index)
            returned++
            index = indexes.nextSetBit(0)
        }
        return returned
    }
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
