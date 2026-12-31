package app.grandvisor.cast

import java.net.InetAddress
import java.util.Locale

/** Rolling HLS publication for the clear, baked-view encoder. Runs on its producer thread. */
internal class BakedCastHlsSession(address: String, peer: InetAddress?,
    tls: app.grandvisor.cast.local.PitwallTls.Session? = null,
    nativeRequested: () -> Boolean = { false },
    private val nativeContext: android.content.Context? = null,
    private val nowUs: () -> Long = { System.nanoTime() / 1000L },
    private val diskStore: BakedCastDiskStore = BakedCastDiskStore(nativeContext?.cacheDir),
    absoluteTimeline: Boolean = false) : AutoCloseable {
    private data class Segment(val sequence: Long, val startUs: Long, val durationUs: Long,
        val heap: app.grandvisor.tiled.HeapFragmentLease?, val native: app.grandvisor.tiled.NativeFragmentLease?) : AutoCloseable {
        init { check((heap == null) != (native == null)) }
        override fun close() { if (native != null) native.close() else heap?.close() }
        val name get() = "view-$sequence.ts"
        val readLease: app.grandvisor.tiled.FragmentReadLease get() = heap ?: requireNotNull(native)
        var longestPlaylistUs = 0L
    }

    private data class Output(val relay: ComposedCmafRelay, val absoluteTimeline: Boolean = false)
    @Volatile private var output = Output(ComposedCmafRelay(address, peer, liveHls = true, tls = tls, nowUs = nowUs), absoluteTimeline)
    @Volatile private var stagedOutput: Output? = null
    @Volatile private var withdrawnRelay: ComposedCmafRelay? = null
    private val serving = java.util.concurrent.atomic.AtomicBoolean(true)
    private val routeLock = Any()
    val clockId: String = java.util.UUID.randomUUID().toString()
    val absoluteOriginMs: Long = System.currentTimeMillis()
    private val muxer = BakedCastTransportStream(nativeRequested)
    private val window = ArrayDeque<Segment>()
    private var nextSequence = 0L
    private var nextStartUs = 0L
    private var ended = false
    private var publicationFailed = false
    private val targetDuration = BakedCastStartupPolicy.TARGET_DURATION_SECONDS
    private data class Retired(val lease: BakedCastDiskStore.Lease, val sequence: Long, val startUs: Long,
                               val lifetimeUs: Long, var removedAtUs: Long)
    private val retired = linkedMapOf<String, Retired>()
    @Volatile private var activeUs = 0L
    @Volatile private var sequenceStartsMs: Map<Long, Long> = emptyMap()
    val advertisedDurationUs get() = activeUs
    val url get() = output.relay.url
    internal val diagnosticRelayId get() = output.relay.diagnosticRelayId
    fun sequenceStartMs(sequence: Long): Long? = sequenceStartsMs[sequence]

    data class AppendTiming(val muxNs:Long,val publicationNs:Long,val diskWriteNs:Long)
    @Synchronized fun append(samples: List<BakedCastTransportStream.Sample>, durationUs: Long):AppendTiming {
        check(!ended && !publicationFailed)
        require(durationUs in 800_000L..4_000_000L) { "Keep baked Cast segments at or below four seconds" }
        // The queued samples already occupy memory. Forecast only the new
        // exact transport extent, including packet headers and padding.
        val muxStarted=System.nanoTime()
        val forecast = app.grandvisor.tiled.SpeculativeMemoryAdmission.process.beginForeground(
            muxer.encodedSize(samples).toLong())
        val native: app.grandvisor.tiled.NativeFragmentLease?
        val packed: ByteArray?
        try {
            val headroom = nativeContext?.let { app.grandvisor.tiled.NativeStitchingDeviceBudget.sample(it) }
            app.grandvisor.tiled.NativeStitchingDeviceBudget.observePressure(headroom)
            native = muxer.nativeSegment(samples, nativeContext)
            packed = if (native == null) muxer.segment(samples) else null
        } finally { forecast.close() }
        val segment = Segment(nextSequence, nextStartUs, durationUs, packed?.let { app.grandvisor.tiled.HeapFragmentLease.take(it) }, native)
        window.addLast(segment)
        val publicationStarted=System.nanoTime()
        val muxNs=(publicationStarted-muxStarted).coerceAtLeast(0L)
        try {
            val diskNs=publish()
            nextSequence++
            nextStartUs += durationUs
            return AppendTiming(muxNs,(System.nanoTime()-publicationStarted).coerceAtLeast(0L),diskNs)
        }
        catch (failure: Throwable) {
            publicationFailed = true // mux continuity advanced; this load cannot resume after rejection.
            check(window.removeLast() === segment)
            segment.close()
            throw failure
        }
    }

    @Synchronized fun end() {
        if (ended) return
        // The rejected append left the last advertised window authoritative.
        ended = true
        try { if (window.isNotEmpty()) publish() }
        catch (failure: Throwable) { ended = false; throw failure }
    }

    /** Explicit owner stop and authorization loss still close immediately. */
    @Synchronized fun terminalHoldMs(): Long {
        check(ended)
        val now = nowUs()
        val outstanding = retired.values.maxOfOrNull {
            (it.lifetimeUs - (now - it.removedAtUs).coerceAtLeast(0L)).coerceAtLeast(0L)
        } ?: 0L
        return (maxOf(activeUs, outstanding) + 999L) / 1000L
    }

    @Synchronized fun expireRetired() {
        val now = nowUs()
        output.relay.expireDisk()
        stagedOutput?.relay?.expireDisk()
        val expired = retired.filterValues { now - it.removedAtUs >= it.lifetimeUs }
        expired.keys.forEach { name -> retired.remove(name)?.let { runCatching { it.lease.close() } } }
        if (expired.isNotEmpty()) sequenceStartsMs = sequenceStartsMs - expired.values.map { it.sequence }.toSet()
    }

    /** A second paired television receives the already encoded frames through its own TLS connection. */
    @Synchronized fun stageReceiver(address: String, peer: InetAddress,
                                    tls: app.grandvisor.cast.local.PitwallTls.Session?,
                                    absoluteTimeline: Boolean = false): ComposedCmafRelay {
        require(tls != null || absoluteTimeline)
        check(!ended && !publicationFailed && serving.get() && stagedOutput == null &&
            withdrawnRelay?.retirementVerified() != false && window.isNotEmpty())
        val candidate = ComposedCmafRelay(address, peer, liveHls = true, tls = tls, nowUs = nowUs)
        try {
            val active = window.toList()
            publishTo(candidate, playlist(active, absoluteTimeline), active, retired)
            synchronized(routeLock) {
                check(serving.get())
                stagedOutput = Output(candidate, absoluteTimeline)
            }
            return candidate
        } catch (failure: Throwable) {
            candidate.close()
            throw failure
        }
    }

    /** The publisher keeps the same mux clock and segment inventory during adoption. */
    fun adoptReceiver(candidate: ComposedCmafRelay): ComposedCmafRelay? = synchronized(routeLock) {
        val prepared = stagedOutput ?: return@synchronized null
        if (!serving.get() || prepared.relay !== candidate) return@synchronized null
        val previous = output.relay
        output = prepared
        stagedOutput = null
        withdrawnRelay = previous
        previous
    }

    fun abandonReceiver(candidate: ComposedCmafRelay): Boolean = synchronized(routeLock) {
        if (stagedOutput?.relay !== candidate) return@synchronized false
        stagedOutput = null
        withdrawnRelay = candidate
        true
    }

    private fun playlist(active: List<Segment>, absoluteTimeline: Boolean): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$targetDuration\n")
        append("#EXT-X-MEDIA-SEQUENCE:${active.first().sequence}\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        if (absoluteTimeline) {
            val firstTime = java.time.Instant.ofEpochMilli(absoluteOriginMs).plusNanos(active.first().startUs * 1_000L)
            append("#EXT-X-PROGRAM-DATE-TIME:$firstTime\n")
        }
        for (segment in active) {
            val seconds = String.format(Locale.US, "%.6f", segment.durationUs / 1_000_000.0)
            append("#EXTINF:$seconds,\n${segment.name}\n")
        }
        if (ended) append("#EXT-X-ENDLIST\n")
    }

    private fun publishTo(target: ComposedCmafRelay, playlist: String, active: List<Segment>,
                          advertisedRetired: Map<String, Retired>) {
        val manifest = playlist.toByteArray()
        val native = linkedMapOf<String, app.grandvisor.tiled.NativeFragmentLease>()
        val heap = linkedMapOf<String, app.grandvisor.tiled.HeapFragmentLease>()
        val disk = linkedMapOf<String, BakedCastDiskStore.Lease>()
        var committed = false
        try {
            advertisedRetired.forEach { (name, entry) -> disk[name] = entry.lease.retain() }
            for (segment in active) {
                segment.heap?.let { heap[segment.name] = it.retain() }
                segment.native?.let { native[segment.name] = it.retain() }
            }
            target.publishResources(mapOf("live.m3u8" to manifest), native = native, sharedHeap = heap, disk = disk)
            committed = true
        } finally {
            if (!committed) {
                manifest.fill(0)
                native.values.forEach { runCatching { it.close() } }
                heap.values.forEach { runCatching { it.close() } }
                disk.values.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun publishDestinations(active: List<Segment>, advertised: Map<String, Retired>) {
        val (incumbent, candidate) = synchronized(routeLock) { output to stagedOutput }
        val originalPlaylist = playlist(active, incumbent.absoluteTimeline)
        try {
            publishTo(incumbent.relay, originalPlaylist, active, advertised)
        } catch (failure: Exception) {
            // Adoption can revoke the old endpoint while its publisher is
            // running. The same batch still belongs to the adopted endpoint.
            if (candidate == null || output !== candidate) throw failure
        }
        if (candidate == null || (stagedOutput !== candidate && output !== candidate)) return
        try {
            val candidatePlaylist = if (candidate.absoluteTimeline == incumbent.absoluteTimeline) originalPlaylist
                else playlist(active, candidate.absoluteTimeline)
            publishTo(candidate.relay, candidatePlaylist, active, advertised)
        } catch (failure: Exception) {
            if (abandonReceiver(candidate.relay)) {
                candidate.relay.close()
                android.util.Log.w("PitwallCast", "BAKED_CANDIDATE_RELAY_FAILED type=${failure.javaClass.simpleName}")
            } else if (output === candidate) throw failure
        }
    }

    private fun publish():Long {
        var diskWriteNs=0L
        var duration = 0L
        val active = window.asReversed().takeWhile {
            if (duration >= BakedCastStartupPolicy.ADVERTISED_MEDIA_US) false else {
                duration += it.durationUs
                true
            }
        }.asReversed()
        val retiring = window.take(window.size - active.size)
        // Expired URIs have already fulfilled their promise. Reclaim both
        // publication and producer ownership before charging a replacement;
        // pinned range readers still count against the real disk quota.
        expireRetired()
        val liveRetired = retired.toMap()
        // Immutable transport segments can remain owned by the relay while
        // present in the rolling playlist. Avoid copying every retained
        // multi-megabyte segment on each refresh and let the relay zero only
        // retired resources after their final immutable socket read lease closes.
        val newRetired = linkedMapOf<String, Retired>()
        var published = false
        try {
            // Reserve the new disk extent before changing the served playlist.
            // Expired files were withdrawn before this quota admission;
            // any reader that was already admitted may still pin its bytes.
            for (segment in retiring) {
                check(segment.longestPlaylistUs > 0L)
                val diskStarted=System.nanoTime()
                val lease=diskStore.put(segment.readLease)
                diskWriteNs+=(System.nanoTime()-diskStarted).coerceAtLeast(0L)
                newRetired[segment.name] = Retired(lease, segment.sequence, segment.startUs,
                    segment.durationUs + segment.longestPlaylistUs, 0L)
            }
            publishDestinations(active, liveRetired + newRetired)
            published = true
            // Start the promise after successful publication, not before disk I/O.
            val committedAt = nowUs()
            active.forEach { it.longestPlaylistUs = maxOf(it.longestPlaylistUs, duration) }
            newRetired.values.forEach {
                it.removedAtUs = committedAt
                // The new URI promise starts only after successful publication.
                it.lease.expireAt(committedAt + it.lifetimeUs)
            }
            retired.putAll(newRetired)
            repeat(retiring.size) { val old = window.removeFirst(); runCatching { old.close() } }
            activeUs = duration
            sequenceStartsMs = buildMap {
                active.forEach { put(it.sequence, it.startUs / 1_000L) }
                retired.values.forEach { put(it.sequence, it.startUs / 1_000L) }
            }
        } finally {
            if (!published) {
                newRetired.values.forEach { runCatching { it.lease.close() } }
            }
        }
        return diskWriteNs
    }

    // No HLS monitor: explicit stop must withdraw access even if a disk
    // publication currently owns the mux and playlist transaction.
    internal fun revokeServing() {
        serving.set(false)
        synchronized(routeLock) {
            output.relay.revokeServing()
            stagedOutput?.relay?.revokeServing()
            withdrawnRelay?.revokeServing()
        }
    }
    private var closeStarted = false
    @Volatile private var closeVerified = false
    internal fun retirementVerified(): Boolean = closeVerified && output.relay.retirementVerified() &&
        stagedOutput?.relay?.retirementVerified() != false && withdrawnRelay?.retirementVerified() != false
    internal suspend fun awaitRetirement(): Boolean = closeVerified && output.relay.awaitRetirement() &&
        stagedOutput?.relay?.awaitRetirement() != false && withdrawnRelay?.awaitRetirement() != false && retirementVerified()

    @Synchronized override fun close() {
        if (closeStarted) return
        closeStarted = true
        ended = true
        val steps = app.grandvisor.scene.SceneReleaseSteps { step, error ->
            android.util.Log.w("PitwallCast", "BAKED_HLS_RELEASE_FAILED step=$step type=${error.javaClass.simpleName}")
        }
        revokeServing()
        steps.run("relay") { output.relay.close() }
        steps.run("staged-relay") { stagedOutput?.relay?.close() }
        steps.run("withdrawn-relay") { withdrawnRelay?.close() }
        window.forEach { steps.run("active-segment") { it.close() } }
        window.clear()
        activeUs = 0L
        sequenceStartsMs = emptyMap()
        retired.values.forEach { steps.run("retired-segment") { it.lease.close() } }
        retired.clear()
        steps.run("disk-store") { diskStore.close() }
        closeVerified = steps.failedCount == 0
    }
}

/** Match the HLS holdback to the advertised target duration. */
internal object BakedCastStartupPolicy {
    const val TARGET_DURATION_SECONDS = 4L
    const val STARTUP_MEDIA_US = 3 * TARGET_DURATION_SECONDS * 1_000_000L
    // Advertise a 20s media window. Removed URI lifetime is measured on
    // the serving clock, independently of the producer's media speed.
    const val ADVERTISED_MEDIA_US = 20_000_000L
    const val RETAINED_MEDIA_US = 28_000_000L
    fun ready(segments: Long, mediaUs: Long): Boolean = segments >= 3 && mediaUs >= STARTUP_MEDIA_US
}
