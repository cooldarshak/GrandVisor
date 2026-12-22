package app.grandvisor.tiled

import app.grandvisor.AppState.Companion.MAX_AVC_FEEDS

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import app.grandvisor.A4SwitchTiming
import app.grandvisor.A4SwitchTiming.AvcReject
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.OriginRecoveryPriority
import app.grandvisor.PlanA31OwnerTrace
import app.grandvisor.cast.readJoinedAudio
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Worker-owned clear AVC inputs. The owner supplies the current
 * authorized reader, playlist snapshots and epoch predicate. No disk staging.
 * Release the worker in a finally block even when the sequence is abandoned. */
internal class AvcHlsSegments(
    private val reader: CmafHttpReader,
    byteBudget: Long,
    private val ahead: Boolean = false,
    private val timing: ((Int, Long, Int) -> Unit)? = null,
    private val switchTiming: A4SwitchTiming? = null,
    private val finiteReuse: FiniteArchiveMetadataReuse.Scope? = null,
    private val networkScope: () -> Any? = { null },
    private val fragmentBudget: () -> Long = { 0L },
    private val optionalRead: Boolean = false,
    private val ownsProgrammeVideo: () -> Boolean = { false },
    private val pickerFence: PickerFence? = null,
    private val expansionOwner: AvcHlsSegments? = null,
    private val allowTransportStream: Boolean = false,
    private val active: () -> Boolean
) : AutoCloseable {
    private var byteBudget = byteBudget
    // Set on the media worker before the first lookahead. Only an admitted
    // rendition envelope can raise the original transfer allowance.
    private var qualityOverlap = false
    fun boundReads(bytes: Long, allowQualityOverlap: Boolean = false) {
        require(bytes >= held)
        byteBudget = bytes
        qualityOverlap = allowQualityOverlap
    }

    class Choice(val camera: Int, val playlist: HlsMediaPlaylist, val size: Pair<Int, Int>? = null,
                 val change: AvcRenditions.Change? = null, val switchTrace: A4SwitchTiming? = null)
    class Transition(val choices: List<Choice>, val parent: A4SwitchTiming.AvcParent?)

    /** Sole parent for which the producer has not sampled a camera edit yet.
     * This says nothing about cached bytes, admission or decoder readiness. */
    class Unread internal constructor(val startUs: Long, val programmeStartUs: Long,
                                      val durationUs: Long, cameras: List<Int>) {
        val cameras: List<Int> = java.util.Collections.unmodifiableList(cameras.toList())
        @Volatile var publishedNs: Long = Long.MAX_VALUE
            private set

        internal fun markPublished() { publishedNs = System.nanoTime() }
    }

    /** Private incumbent HTTP bodies awaiting the one adoption-time resample.
     * No sample inspection, decoder submission or presentation is implied. */
    class Fetched internal constructor(parent: Unread, sizes: List<Int>, variants: List<String>,
                                       private val epoch: FiniteArchiveMetadataReuse.AvcBodyEpoch) {
        val startUs = parent.startUs
        val programmeStartUs = parent.programmeStartUs
        val durationUs = parent.durationUs
        val cameras = parent.cameras
        val bodyBytes: List<Int> = java.util.Collections.unmodifiableList(sizes.toList())
        private val identities = variants.map { java.lang.ref.WeakReference(it) }
        @Volatile var publishedNs = Long.MAX_VALUE
            private set

        internal fun markPublished() { publishedNs = System.nanoTime() }
        internal fun current(network: Any) = epoch.current(network)
        internal fun publishable() = cameras.size in 2..MAX_AVC_FEEDS && bodyBytes.size == cameras.size &&
            identities.size == cameras.size && bodyBytes.all { it > 0 } && epoch.current()

        // Use alongside attestPickerGroup, which independently checks the
        // incoming requests, authorization, residency and compressed costs.
        fun matches(proofs: List<PickerProof>): Boolean =
            proofs.size in 1..MAX_AVC_FEEDS && proofs.all {
                it.camera !in cameras && it.programmeStartUs == programmeStartUs &&
                    it.durationUs == durationUs && it.resident.independentOf(epoch, identities)
            } && epoch.current()
    }

    /** One fence per playback attempt. The consumer reads only a volatile
     * snapshot. A late worker cannot republish a sampled or retired parent. */
    class PickerFence {
        internal class Turn(val startUs: Long)
        @Volatile private var window: Unread? = null
        @Volatile private var awaiting: Fetched? = null
        private var retired = false
        private var pending: Turn? = null
        private var sampled = false
        private var expected: Long? = null

        fun snapshot(): Unread? = window?.takeIf { it.publishedNs != Long.MAX_VALUE }

        fun fetched(network: Any, handlerNs: Long): Fetched? = awaiting?.takeIf {
            val published = it.publishedNs
            published != Long.MAX_VALUE && published <= handlerNs && it.current(network) && awaiting === it
        }

        @Synchronized internal fun release(value: Fetched) {
            if (awaiting === value) awaiting = null
        }

        @Synchronized internal fun begin(startUs: Long): Turn? {
            if (retired || pending != null || expected?.let { it != startUs } == true) {
                retire()
                return null
            }
            window = null
            awaiting = null
            sampled = false
            return Turn(startUs).also { pending = it }
        }

        private fun publish(value: Unread?) {
            window = value
            // Set the timestamp after volatile publication so an observation
            // completed during Apply cannot count as pre-handler evidence.
            value?.markPublished()
        }

        @Synchronized internal fun fetching(turn: Turn, value: Unread) {
            if (pending === turn && !sampled && value.startUs == turn.startUs && window == null)
                publish(value)
        }

        @Synchronized internal fun sampled(turn: Turn) {
            if (pending !== turn) return
            window = null
            sampled = true
        }

        @Synchronized internal fun advance(turn: Turn, endUs: Long, next: Unread?, fetched: Fetched? = null) {
            if (pending !== turn || !sampled) return
            if (endUs <= turn.startUs || next != null && next.startUs != endUs) {
                retire()
                return
            }
            pending = null
            expected = endUs
            publish(next)
            if (fetched != null && fetched.startUs == turn.startUs && fetched.durationUs == endUs - turn.startUs &&
                fetched.publishable()) {
                awaiting = fetched
                fetched.markPublished()
            }
        }

        // A new adoption proposal can change the lanes of the advertised
        // successor. No worker may revise it until the next ordered begin.
        @Synchronized internal fun withdrawSuccessor(startUs: Long) {
            if (pending == null && expected == startUs) window = null
        }

        @Synchronized internal fun retire() {
            retired = true
            pending = null
            window = null
            awaiting = null
        }
    }

    private class MapKey(val owner: HlsMediaPlaylist, val camera: Int, val uri: Uri, val offset: Long, val length: Long, val network: Any?) {
        fun matches(other: MapKey) = owner === other.owner && camera == other.camera && uri == other.uri &&
            offset == other.offset && length == other.length && network == other.network
    }
    private class Init(val key: MapKey, val bytes: CmafHttpReader.Response, val report: CmafBoxInspector.Report,
                       val identity: String?, var validated: (() -> Unit)?)
    private class Request(val key: FiniteArchiveMetadataReuse.FragmentKey?, val network: Any, val ticket: Long)
    private class Video(var body: CmafHttpReader.Response, var request: Request?,
                        var usage: FiniteArchiveMetadataReuse.FragmentUsage? = null) {
        val bytes get() = body.bytes
        var trace: A4SwitchTiming? = null
        var expansionRead = false
        var queueMs = 0L
        var waitMs = 0L
    }
    private val maps = mutableMapOf<Int, Init>()
    private val media = mutableListOf<Video>()
    private val sources = mutableListOf<AvcArchiveSamples.SampleSource>()
    private data class TransportAnchor(val startUs: Long, val ptsUs: Long)
    private val transportAnchors = mutableMapOf<Int, TransportAnchor>()
    private class Prepared(val choices: List<Choice>, val bodies: List<Video>,
                           val expansion: Expansion?, val canResample: Boolean, val fetched: Fetched?)
    private val executor = if (ahead) Executors.newSingleThreadExecutor() else null
    // A provider can outlive its cancelled Future. Keep those readers on
    // one bounded lane across all children, separate from the incumbent.
    private fun downloadPool() = ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2))
    private val optionalDownloads: ThreadPoolExecutor? = if (ahead) downloadPool() else null
    private val downloads = if (expansionOwner == null) downloadPool()
        else requireNotNull(expansionOwner.optionalDownloads)
    @Volatile private var retiringReads: RetiringReads? = null

    internal class RetiringReads(val batch: ArchiveFetchBatch<Unit>, private val reserved: Long) {
        fun available(allowance: Long, cacheOnly: Boolean): Long = when {
            batch.outstandingWorkers() == 0L -> allowance
            cacheOnly -> (allowance - reserved).coerceAtLeast(0L)
            else -> 0L
        }
    }

    /** A Future can be cancelled after its body becomes available but
     * before done(). Only this handoff determines who wipes the bytes. */
    internal class Publications<T : Any>(count: Int, private val dispose: (T) -> Unit) {
        private val slots = MutableList<T?>(count) { null }
        private var sealed = false

        fun publish(index: Int, value: T) {
            synchronized(this) {
                if (!sealed && slots[index] == null) {
                    slots[index] = value
                    return
                }
            }
            // The abandoned worker still owns its body and read charge.
            dispose(value)
        }

        @Synchronized fun accepting() = !sealed
        @Synchronized fun value(index: Int): T = checkNotNull(slots[index])

        @Synchronized fun claim(): List<T> {
            check(!sealed)
            val result = slots.requireNoNulls()
            sealed = true
            return result
        }

        @Synchronized fun abandon(): List<T> {
            if (sealed) return emptyList()
            sealed = true
            return slots.filterNotNull().also { slots.fill(null) }
        }
    }

    private val next = executor?.let { pool ->
        AvcNextSegment<Long, Prepared>(pool) {
            it.fetched?.let { receipt -> pickerFence?.release(receipt) }
            it.bodies.forEach(::wipe)
            it.expansion?.discard()
        }
    }
    private val optional = if (ahead) Executors.newSingleThreadExecutor() else null
    private val preparing = AtomicBoolean()
    // A sequence can be abandoned at yield without running its finally.
    // close() must also own any proposal retained for the final GOP.
    private var carried: Expansion? = null
    @Volatile private var programmeRead: ProgrammeRead? = null
    internal class ProgrammeRead(val elapsedNs: Long, private val completedNs: Long, durationUs: Long) {
        private val lifetimeNs = TimeUnit.MICROSECONDS.toNanos(durationUs)
        fun recent(nowNs: Long): Long? =
            elapsedNs.takeIf { it > 0 && nowNs - completedNs in 0L until lifetimeNs }
    }

    fun recentProgrammeReadNs(): Long? =
        if (closed || !active()) null else programmeRead?.recent(System.nanoTime())

    private class Timing(val id: Int, val cadence: Long, val count: Int)
    private class Target(val choices: List<Choice>, val inputs: List<AvcArchiveSamples.Lane>)
    private class Incoming(val owner: AvcHlsSegments, val choices: List<Choice>,
                           val inputs: List<AvcArchiveSamples.Lane>, val measurements: List<Timing>)
    private class Expansion(val choices: List<Choice>, val changes: List<AvcRenditions.Change>,
                            val parent: A4SwitchTiming.AvcParent?) {
        // The boundary either takes a complete result or closes the slot.
        // A worker finishing late then retains cleanup responsibility.
        @Volatile var expired = false
            private set
        private var ready: Incoming? = null
        private var failure: Exception? = null
        private var worker: Thread? = null
        @Synchronized fun begin(): Boolean {
            if (expired) return false
            worker = Thread.currentThread()
            return true
        }
        @Synchronized fun finish() {
            if (expired) Thread.interrupted()
            worker = null
        }
        @Synchronized fun offer(value: Incoming): Boolean {
            if (expired) return false
            ready = value
            return true
        }
        @Synchronized fun fail(error: Exception) { failure = error }
        @Synchronized fun pending() = !expired && ready == null && failure == null
        @Synchronized fun failed() = expired || failure != null
        @Synchronized fun takeReady(): Incoming? {
            if (ready == null) expire()
            failure?.let { throw it }
            return ready.also { ready = null }
        }
        private fun expire() {
            expired = true
            worker?.interrupt()
        }
        fun discard(reason: AvcReject = AvcReject.ABANDONED) {
            parent?.reject(reason)
            val unused = synchronized(this) {
                expire()
                ready.also { ready = null }
            }
            unused?.owner?.close()
        }
    }
    private class PlannedFragment(val firstSampleSize: Long?, val timing: AvcFragmentTiming.Plan)
    private val fragments = mutableListOf<PlannedFragment>()
    // One receipt per successfully consumed native timing table. A fork
    // reuses its parent's plan and must not claim another JNI operation.
    internal class TimingReceipts {
        private val owner = PlanA31OwnerTrace.Owner()
        private val serial = java.util.concurrent.atomic.AtomicLong()
        fun consumed(network: Any?) {
            if (!PlanA31OwnerTrace.observingOperations) return
            val generation = (network as? DefaultNetworkEpochReducer.Snapshot)?.generation ?: 0L
            owner.decision("archive.avc.timing", generation, serial.incrementAndGet(), invoked = true,
                accepted = true, consumed = true, reference = false, route = "AVC_GOP_PLAN")
        }
    }
    private val timingReceipts = TimingReceipts()
    // Omitted maps still back extractors until releaseSegment finishes.
    private val retiring = mutableListOf<Init>()
    private var compareGroups = false
    private var verifyPickerSamples = false
    // Only the isolated second-chance owner uses resident data exclusively.
    // Never start an origin request while the decoder opens its incumbent.
    private var residentOnly = false
    private var postponed: (() -> Unit)? = null
    fun enableLookahead() {
        postponed?.invoke()
        postponed = null
    }

    // Only the local fixture holds the consumer at a boundary. In playback,
    // acceptExpansion must always take a ready offer or continue immediately.
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    internal fun awaitOptionalReadsForTest() {
        requireNotNull(optional).submit(Runnable {}).get(5, TimeUnit.SECONDS)
    }

    private var held = 0L
    private var used = false
    private var initialWindowOpened = false
    @Volatile private var closed = false

    private fun readPriority() = if (!optionalRead && ownsProgrammeVideo())
        OriginRecoveryPriority.PROGRAMME else OriginRecoveryPriority.PREPARATION

    private fun loadInit(key: MapKey): Init {
        check(!closed && active())
        val uri = key.uri
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
        val limit = minOf(byteBudget - held, F1HlsFeedCapture.MAX_INIT_BYTES.toLong())
        val whole = key.length == androidx.media3.common.C.LENGTH_UNSET.toLong()
        require(limit > 0 && key.offset >= 0 && (whole || key.length in 1..limit))
        val trace = switchTiming?.takeUnless { initialWindowOpened }
        val cache = finiteReuse?.takeIf { key.owner.hasEndTag && key.network != null }
        val request = FiniteArchiveMetadataReuse.InitKey(uri.toString(), key.offset, key.length)
        val hit = cache?.initializationHit(request, networkScope = key.network, requireNetworkScope = true,
            maxCopyBytes = limit.toInt())
        val body = if (hit == null) {
            check(!residentOnly)
            val priority = readPriority()
            fun open() = reader.read(uri, limit.toInt(), key.offset, key.length, trackClearMemory = true,
                cacheMetadata = cache != null, speculative = optionalRead, recoveryPriority = priority,
                switchRead = trace?.Read(A4SwitchTiming.Role.INIT, lane = key.camera))
            if (!optionalRead && priority == OriginRecoveryPriority.PREPARATION && cache != null && key.network != null) {
                val flights = cache.metadataFlights() ?: throw java.io.IOException("Archive authorization ended")
                flights.read(uri, key.network, A4SwitchTiming.Role.INIT, key.offset to key.length,
                    { networkScope().takeIf { active() && !closed } }, trace, limit.toInt(), trackJoinedCopies = true, load = ::open)
            } else open()
        } else {
            // A cache hit owns a private copy with the same charge and wipe
            // lifetime as a download. It cannot originate another deadline.
            val charge = CmafHttpReader.ReadCharge()
            try {
                charge.add(hit.bytes.size)
                check(hit.bytes.size.toLong() in 1..limit && (whole || hit.bytes.size.toLong() == key.length))
                check(networkScope() == key.network)
                CmafHttpReader.Response(uri, hit.bytes, 0L, 0L, charge, 0L, ArchiveResponseFreshness.Outcome.NOT_REQUESTED)
            } catch (failure: Throwable) {
                hit.bytes.fill(0)
                charge.close()
                throw failure
            }
        }
        held += body.bytes.size
        try {
            check(active() && !closed)
            val report = CmafBoxInspector.inspect(body.bytes)
            check(report.errors.isEmpty() && report.initializationSegmentPresent && report.fragmented && report.fragments.isEmpty())
            val track = report.tracks.single()
            check(track.handler == "vide" && track.sampleEntry in setOf("avc1", "avc3") &&
                track.sampleDescriptionCount == 1 && !track.encrypted && track.trackEncryption == null &&
                track.protectionScheme == null && track.seigSampleGroupDescription == null)
            val identity = if (cache?.snapshotsEnabled() == true && body.uri == uri)
                ClearMediaDigest.digest(body.bytes) else null
            return Init(key, body, report, identity) {
                if (cache != null && body.uri == uri && key.network == networkScope() && !closed && active()) {
                    if (hit != null) {
                        hit.confirmValidated(key.network)
                        trace?.metadataHit(A4SwitchTiming.Role.INIT)
                    } else {
                        val deadline = body.metadataExpiresAtMs
                        if (deadline > 0L) cache.rememberInitUntil(request, body.bytes, deadline, networkScope = key.network)
                    }
                }
            }
        } catch (failure: Throwable) {
            retire(body)
            throw failure
        }
    }

    private fun wipe(video: Video) = wipe(video.body)

    private fun wipe(body: CmafHttpReader.Response) {
        body.bytes.fill(0)
        body.closeCharge()
    }

    private fun retire(body: CmafHttpReader.Response) {
        held -= body.bytes.size
        wipe(body)
    }

    private fun mapKey(camera: Int, lane: AvcArchiveWindow.Lane): MapKey {
        val map = requireNotNull(lane.segment.initializationSegment)
        return MapKey(lane.playlist, camera, UriUtil.resolveToUri(lane.playlist.baseUri, map.url),
            map.byteRangeOffset, map.byteRangeLength, if (finiteReuse != null) networkScope() else null)
    }

    private fun ensureInit(key: MapKey): Init {
        val camera = key.camera
        return maps[camera]?.takeIf { it.key.matches(key) } ?: run {
            maps.remove(camera)?.let { retire(it.bytes) }
            loadInit(key).also { maps[camera] = it }
        }
    }

    private fun fragmentKey(choice: Choice, lane: AvcArchiveWindow.Lane, map: MapKey,
                            digest: String?): FiniteArchiveMetadataReuse.FragmentKey? {
        val size = choice.size ?: return null
        if (digest == null) return null
        val base = map.owner.baseUri
        val source = "${base.length}:$base${map.uri.toString().length}:${map.uri}"
        val identity = "avc1:${map.camera}:${map.owner.startTimeUs}:${map.offset}:${map.length}:" +
            "${ClearMediaDigest.digest(source.toByteArray())}:$digest"
        val segment = lane.segment
        val uri = UriUtil.resolveToUri(lane.playlist.baseUri, segment.url)
        return FiniteArchiveMetadataReuse.FragmentKey(uri.toString(), segment.byteRangeOffset, segment.byteRangeLength,
            "$identity:${size.first}x${size.second}", segment.relativeStartTimeUs, segment.durationUs,
            lane.playlist.discontinuitySequence)
    }

    private fun joined(init: Init, body: CmafHttpReader.Response) = object : MediaDataSource() {
            override fun getSize() = init.bytes.bytes.size.toLong() + body.bytes.size
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                readJoinedAudio(init.bytes.bytes, body.bytes, position, buffer, offset, size)
            override fun close() = Unit
        }

    private fun open(choice: Choice, lane: AvcArchiveWindow.Lane, startUs: Long, durationUs: Long, prepared: Video): AvcArchiveSamples.Lane {
        val camera = choice.camera
        if (lane.segment.initializationSegment == null) {
            check(allowTransportStream && prepared.request == null && active())
            require(prepared.body.uri == UriUtil.resolveToUri(lane.playlist.baseUri, lane.segment.url))
            val trace = if (app.grandvisor.DiagnosticLogs.recording)
                AvcTransportTrace.begin(camera, lane.playlist.segments.indexOf(lane.segment), lane.playlist, startUs, false)
            else null
            val opened = AvcTransportInput.open(prepared.bytes, durationUs, trace, active)
            val samples = opened.source
            sources.add(samples)
            val anchor = TransportAnchor(startUs, opened.firstPtsUs)
            transportAnchors[camera]?.let {
                if (!AvcArchiveWindow.continuesTransportClock(it.startUs, it.ptsUs, anchor.startUs, anchor.ptsUs))
                    throw AvcTransportInput.Unsupported(AvcTransportInput.Proof.CLOCK_CONTINUITY)
            }
            transportAnchors[camera] = anchor
            timing?.invoke(camera, opened.plan.cadenceUs, opened.plan.largestGroup)
            fragments += PlannedFragment(opened.source.sampleSize, opened.plan)
            timingReceipts.consumed(networkScope())
            return AvcArchiveSamples.Lane(camera, samples, 0, startUs)
        }
        val init = ensureInit(mapKey(camera, lane))
        val request = prepared.request
        val bound = request?.takeIf { it.network == init.key.network && it.ticket == finiteReuse?.fragmentTicket() }
            ?.let { fragmentKey(choice, lane, init.key, init.identity) }
        if (prepared.usage != null && (bound == null || request?.key != bound)) {
            check(!residentOnly)
            // The network or init can change between lookahead and adoption.
            // Drop stale private copies before reserving a fresh demand read.
            prepared.request = null
            prepared.usage = null
            val cap = minOf(F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong(), byteBudget - held + prepared.bytes.size)
            check(cap > 0 && active() && !closed)
            val uri = prepared.body.uri
            retire(prepared.body)
            // Release the stale array before allocating a potentially larger
            // replacement. On failure the ordinary finally owns an empty slot.
            prepared.body = CmafHttpReader.Response(uri, ByteArray(0), 0L, 0L, null, 0L,
                ArchiveResponseFreshness.Outcome.NOT_REQUESTED)
            val priority = readPriority()
            val replacement = reader.read(uri, cap.toInt(), lane.segment.byteRangeOffset,
                lane.segment.byteRangeLength, trackClearMemory = true, speculative = optionalRead,
                recoveryPriority = priority, programmeSegmentGroup = priority == OriginRecoveryPriority.PROGRAMME,
                switchRead = prepared.trace?.Read(A4SwitchTiming.Role.VIDEO, lane = camera,
                    avcParentStartUs = startUs, avcExpansion = prepared.expansionRead))
            held += replacement.bytes.size
            prepared.body = replacement
        } else if (request != null) {
            prepared.request = bound?.let { Request(it, request.network, request.ticket) }
        }
        val body = prepared.body
        check(active())
        val report = CmafBoxInspector.inspect(body.bytes, init.report)
        val pts = firstPtsUs(report, init.report.tracks.single(), durationUs)
        val source = MediaExtractor()
        val samples = AvcArchiveSamples.ExtractorSamples(source)
        sources.add(samples)
        source.setDataSource(joined(init, body))
        check(source.trackCount == 1 && source.drmInitData == null &&
            source.getTrackFormat(0).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC)
        source.selectTrack(0)
        // Some Android extractors apply an edit list. A non-standard
        // origin needs independent proof of the entire translated track
        // before the first sample can be placed on the manifest clock.
        val origin = source.sampleTime
        val parsed = report.fragments.single()
        val shifted = origin != pts && origin != 0L
        val fragment = if (shifted || timing != null && (verifyPickerSamples ||
                parsed.sampleTimings.any { it.sampleFlags == null || it.sampleSizeBytes == null })) {
            var verified = false
            try {
                require(origin >= 0L)
                if (shifted) require(source.sampleTrackIndex == 0 &&
                    source.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC &&
                    source.sampleSize == parsed.sampleTimings.first().sampleSizeBytes)
                completeSamples(parsed, joined(init, body), origin, shifted).also { verified = true }
            } finally {
                if (shifted && (app.grandvisor.BuildConfig.DEBUG || app.grandvisor.DiagnosticLogs.recording))
                    android.util.Log.i("GrandVisorSingleDecoder", "AVC_ORIGIN camera=$camera startUs=$startUs " +
                        "codedUs=$pts extractorUs=$origin samples=${parsed.sampleCount} verified=$verified")
            }
        } else parsed
        timing?.let { observe ->
            val plan = AvcFragmentTiming.plan(fragment)
            observe(camera, plan.cadenceUs, plan.largestGroup)
            timingReceipts.consumed(networkScope())
            if (compareGroups) fragments += PlannedFragment(fragment.sampleTimings.first().sampleSizeBytes, plan)
        }
        return AvcArchiveSamples.Lane(camera, samples, 0, Math.subtractExact(startUs, origin))
    }

    // A trun can omit sample flags. Walk a separate extractor over the
    // same charged bytes, leaving the playback extractor at its first sample.
    // Require every known timestamp, size and sync bit to agree.
    private fun completeSamples(fragment: CmafBoxInspector.FragmentMetadata, data: MediaDataSource,
                                origin: Long, shifted: Boolean): CmafBoxInspector.FragmentMetadata {
        val probe = MediaExtractor()
        try {
            probe.setDataSource(data)
            require(probe.trackCount == 1 && probe.drmInitData == null)
            probe.selectTrack(0)
            return verifyExtractorSamples(fragment, origin, shifted, time = {
                check(active() && !closed)
                require(probe.sampleTrackIndex == 0)
                probe.sampleTime
            }, size = { probe.sampleSize }, flags = { probe.sampleFlags }, advance = { probe.advance() })
        } finally { probe.release() }
    }

    private fun openBatch(selected: List<Choice>, lanes: List<AvcArchiveWindow.Lane>, start: Long,
                          end: Long, bodies: List<Video>) =
        lanes.mapIndexed { i, lane ->
            val choice = selected[i]
            open(choice, lane, start, end - start, bodies[i]).also { input ->
                choice.size?.let { (w, h) ->
                    val format = input.source.getTrackFormat(input.track)
                    require(format.getInteger(MediaFormat.KEY_WIDTH) == w && format.getInteger(MediaFormat.KEY_HEIGHT) == h)
                }
            }
        }

    private fun adopt(bodies: List<Video>) {
        media.addAll(bodies)
        held += bodies.sumOf { it.bytes.size.toLong() }
        check(held <= byteBudget)
    }

    private fun unread(selected: List<Choice>, window: AvcArchiveWindow.Result, start: Long, stop: Long): Unread? {
        if (window.status != AvcArchiveWindow.Status.ALIGNED || window.startUs != start ||
            window.endUs > stop || closed || !active()) return null
        val origin = selected.first().playlist.startTimeUs
        if (origin <= 0 || selected.any { it.playlist.startTimeUs != origin }) return null
        val cameras = selected.map { it.camera }
        if (cameras.distinct().size != cameras.size) return null
        return Unread(start, origin + start, window.endUs - start, cameras)
    }

    private fun fetchedParent(parent: Unread, selected: List<Choice>, lanes: List<AvcArchiveWindow.Lane>,
                              known: Map<Int, Init>, bodies: List<Video>): Fetched? {
        val cache = finiteReuse ?: return null
        val network = networkScope() ?: return null
        val ticket = bodies.firstOrNull()?.request?.ticket ?: return null
        var expiry = Long.MAX_VALUE
        for ((index, choice) in selected.withIndex()) {
            val video = bodies[index]
            val request = video.request ?: return null
            val key = request.key ?: return null
            val init = known[choice.camera] ?: return null
            // A copied cache hit has no original HTTP deadline here. Do not
            // infer freshness, extend a deadline or request any missing data.
            if (video.usage != null || request.network != network || request.ticket != ticket ||
                video.body.metadataFreshness != ArchiveResponseFreshness.Outcome.FRESH ||
                video.body.uri.toString() != key.uri || video.bytes.isEmpty() ||
                key.length > 0 && key.length != video.bytes.size.toLong() ||
                key.startUs != parent.startUs || key.durationUs != parent.durationUs ||
                init.identity == null || init.key.network != network ||
                !init.key.matches(mapKey(choice.camera, lanes[index]))) return null
            expiry = minOf(expiry, video.body.metadataExpiresAtMs)
        }
        val variants = selected.map { it.playlist.baseUri }
        if (variants.distinct().size != selected.size || closed || !active() || networkScope() != network) return null
        val epoch = cache.avcBodyEpoch(network, ticket, expiry) ?: return null
        return Fetched(parent, bodies.map { it.bytes.size }, variants, epoch)
    }

    private fun prepareNext(start: Long, stopUs: Long, incumbent: List<Int>, select: (Long) -> List<Choice>,
                            transition: ((Long, Long, List<Choice>, AvcReject?, Boolean) -> Transition?)?) {
        val pending = next ?: return
        val firstCamera = incumbent.first()
        val windowBudget = byteBudget
        val allowance = windowBudget - maps.values.sumOf { it.bytes.bytes.size.toLong() }
        // A replacement can occupy the third admitted transfer window
        // until the old sources are released. Never schedule a fourth.
        val allowOptional = held <= windowBudget
        val known = maps.toMap()
        val fence = pickerFence?.takeIf { transition != null }
        val turn = fence?.begin(start)
        pending.schedule(start) {
            check(active() && !closed)
            val selected = select(start).toList()
            val forecast = AvcArchiveWindow.locate(selected.map { it.playlist }, start, allowTransportStream)
            require(forecast.status == AvcArchiveWindow.Status.ALIGNED && forecast.startUs == start)
            val observable = !forecast.transportStream && turn != null && allowOptional &&
                !preparing.get() && selected.first().camera == firstCamera
            val parent = if (observable && fence != null && turn != null)
                unread(selected, forecast, start, stopUs)?.also { fence.fetching(turn, it) } else null
            val bodies = try {
                fetch(selected, forecast.lanes, allowance, start, known = known)
            } finally {
                // An edit may still reach this parent while the incumbent
                // reads. Withdraw it before invoking the actual transition.
                if (fence != null && turn != null) fence.sampled(turn)
            }
            try {
                // Keep a first-lane removal separate from an optional
                // replacement or quality edit at the same boundary.
                val blocked = when {
                    !allowOptional -> AvcReject.NO_OVERLAP_BUDGET
                    preparing.get() -> AvcReject.WORKER_BUSY
                    selected.first().camera != firstCamera -> AvcReject.PROGRAMME_CHANGED
                    else -> null
                }
                val sampled = transition?.invoke(start, forecast.endUs, selected, blocked, false)
                val expansion = if (blocked != null) null else {
                    // Camera edits own this boundary first. Never borrow their
                    // overlap allowance for a simultaneous quality transition.
                    val proposal = sampled?.choices?.toList()
                    val changes = if (proposal == null && qualityOverlap)
                        selected.mapNotNull { it.change } else emptyList()
                    if (proposal == null && !qualityOverlap && selected.any { it.change != null })
                        qualityOutcome(start, "NO_OVERLAP_BUDGET", selected)
                    if (proposal == null && changes.isEmpty()) null else {
                        val retainedBytes = selected.indices.sumOf { i ->
                            val retained = if (proposal != null) selected[i] in proposal else selected[i].change == null
                            if (retained) bodies[i].bytes.size.toLong() else 0L
                        }
                        prepareExpansion(selected, proposal ?: selected, start, forecast.endUs,
                            windowBudget - retainedBytes, changes, sampled?.parent)
                    }
                }
                val canResample = blocked == null && sampled == null && expansion == null &&
                    selected.none { it.change != null }
                val fetched = if (canResample && qualityOverlap && timing != null && parent != null &&
                    parent.cameras == incumbent && !preparing.get())
                    fetchedParent(parent, selected, forecast.lanes, known, bodies) else null
                val prepared = Prepared(selected, bodies, expansion, canResample, fetched)
                if (fence != null && turn != null) {
                    // A pending optional swap has no committed next lane set.
                    // Resume observation when the consumer schedules it.
                    val end = forecast.endUs
                    val successor = if (observable && expansion == null && end < stopUs && !preparing.get())
                        unread(selected, AvcArchiveWindow.locate(selected.map { it.playlist }, end), end, stopUs)
                    else null
                    fence.advance(turn, end, successor, fetched)
                }
                prepared
            } catch (failure: Throwable) {
                bodies.forEach(::wipe)
                throw failure
            }
        }
    }

    // The incumbent never joins optional HTTP reads. A single isolated owner
    // can finish late, but cannot block the next regular lookahead or publish
    // into a later interval. Only incoming lanes use the optional window.
    private fun prepareExpansion(base: List<Choice>, requested: List<Choice>, start: Long,
                                 end: Long, allowance: Long, changes: List<AvcRenditions.Change>,
                                 parent: A4SwitchTiming.AvcParent?, cacheOnly: Boolean = false): Expansion? {
        val pool = optional
        if (pool == null || allowance <= 0L || !preparing.compareAndSet(false, true)) {
            parent?.reject(if (allowance <= 0L) AvcReject.NO_OVERLAP_BUDGET else AvcReject.NOT_SCHEDULED)
            return null
        }
        // Sample only after acquiring the optional slot. Its previous owner
        // publishes any outstanding reservation before returning the slot.
        val retiring = retiringReads
        val available = retiring?.available(allowance, cacheOnly) ?: allowance
        if (retiring?.batch?.outstandingWorkers() == 0L) retiringReads = null
        if (available <= 0L) {
            preparing.set(false)
            parent?.reject(if (allowance > 0L && !cacheOnly) AvcReject.WORKER_BUSY else AvcReject.NO_OVERLAP_BUDGET)
            return null
        }
        val attempt = Expansion(requested, changes, parent)
        val work = Runnable {
            if (!attempt.begin()) {
                preparing.set(false)
                return@Runnable
            }
            val measurements = mutableListOf<Timing>()
            val extra = AvcHlsSegments(reader, available, expansionOwner = this,
                timing = { id, period, count -> measurements += Timing(id, period, count) },
                finiteReuse = finiteReuse, networkScope = networkScope, fragmentBudget = fragmentBudget, optionalRead = true,
                active = { active() && !closed && !attempt.expired && changes.all { it.current() } })
            extra.residentOnly = cacheOnly
            var transferred = false
            try {
                val incumbent = base.associateBy { it.camera }
                val choices = if (changes.isEmpty()) {
                    require(requested.size in 2..MAX_AVC_FEEDS && requested.first() === base.first() && requested != base &&
                        requested.all { it.camera !in incumbent || incumbent[it.camera] === it })
                    requested
                } else {
                    // Only a lane's own rendition planner can supply a
                    // different playlist for an existing camera.
                    base.map { original ->
                        val choice = original.change?.let { it.prepare(extra.active) } ?: original
                        require(choice.camera == original.camera)
                        choice
                    }
                }
                require(choices.distinctBy { it.camera }.size == choices.size &&
                    choices.distinctBy { it.playlist.baseUri }.size == choices.size)
                val window = AvcArchiveWindow.locate(choices.map { it.playlist }, start)
                require(window.status == AvcArchiveWindow.Status.ALIGNED && window.startUs == start && window.endUs == end)
                val indices = choices.indices.filter { incumbent[choices[it].camera] !== choices[it] }
                val added = indices.map { choices[it] }
                require(choices.all { it.playlist.startTimeUs == base.first().playlist.startTimeUs } &&
                    added.all { it.size != null })
                val lanes = indices.map { window.lanes[it] }
                val bodies = extra.fetch(added, lanes, available, start)
                extra.adopt(bodies)
                extra.compareGroups = true
                val inputs = extra.openBatch(added, lanes, start, end, bodies)
                validateColor(inputs)
                transferred = attempt.offer(Incoming(extra, choices, inputs, measurements))
            } catch (failure: Exception) {
                attempt.fail(failure)
            } finally {
                try { if (!transferred) extra.close() } finally {
                    attempt.finish()
                    preparing.set(false)
                }
            }
        }
        try {
            pool.execute(work)
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            preparing.set(false)
            parent?.reject(AvcReject.NOT_SCHEDULED)
            if (!closed) throw rejected
            return null
        }
        return attempt
    }

    private fun validateColor(inputs: List<AvcArchiveSamples.Lane>) {
        for (input in inputs) {
            val format = input.source.getTrackFormat(input.track)
            require(input.hasLimitedBt709(format))
        }
    }

    internal data class Group(val startUs: Long, val frames: Int, val wireBytes: Long)

    // The same GVAS layout and exact relative sync schedule are used for
    // both the picker observation and decoder-time admission.
    private fun visitGroups(input: AvcArchiveSamples.Lane, fragment: PlannedFragment,
                            limit: Long, visit: (Group) -> Unit) {
        val source = input.source
        require(source.sampleTrackIndex == input.track && source.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
        val format = source.getTrackFormat(input.track)
        fun field(name: String): Int {
            val size = requireNotNull(format.getByteBuffer(name)).remaining()
            require(size in 5..4100)
            return 4 + size
        }
        val header = 16L + field("csd-0") + field("csd-1")
        require(source.sampleSize == fragment.firstSampleSize)
        for (group in fragment.timing.groups) {
            require(group.sampleWireBytes in 1L..(limit - header))
            visit(Group(group.startUs, group.frames, header + group.sampleWireBytes))
        }
    }

    private fun validateGroups(inputs: List<AvcArchiveSamples.Lane>, reports: List<PlannedFragment>) {
        require(inputs.size == reports.size)
        val limit = AvcArchiveSamples.inputBytes(inputs.size).toLong()
        val totals = mutableListOf<Long>()
        val reference = mutableListOf<Group>()
        for ((index, input) in inputs.withIndex()) {
            var group = 0
            visitGroups(input, reports[index], limit) { current ->
                if (index == 0) {
                    reference += current
                    totals += 8L // magic and lane count
                } else {
                    val expected = requireNotNull(reference.getOrNull(group))
                    require(current.startUs == expected.startUs && current.frames == expected.frames)
                }
                totals[group] = totals[group] + current.wireBytes
                require(totals[group] <= limit)
                group++
            }
            require(group == reference.size)
        }
    }

    private fun qualityOutcome(start: Long, result: String, choices: List<Choice>) {
        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
            "AVC_QUALITY positionUs=$start result=$result heights=${choices.joinToString(",") { it.size?.second.toString() }}")
    }

    // endUs remains the parent fence for successor download runway. The
    // disposable decoder probe consumes only the first group after the cut.
    internal data class LaterCut(val startUs: Long, val endUs: Long, val cadenceUs: Long,
                                 val groupFrames: List<Int>, val prefixGroups: Int = 1) {
        val prefixFrames = (0 until prefixGroups).sumOf { groupFrames[it] }
        fun boundary(groups: Int): Long = startUs + AvcCadence.boundary(endUs - startUs,
            groupFrames.sum(), groupFrames.take(groups).sum())
        val cutUs = boundary(prefixGroups)
        val groupEndUs = boundary(prefixGroups + 1)

        // Forecast only. Recheck the live clock after each ordinary GOP.
        // Even if several are too close, never skip a producer observation.
        fun firstSafeUs(includeCurrent: Boolean, runway: (Long, Long) -> Boolean): Long? {
            var sync = cutUs
            for (index in prefixGroups until groupFrames.size) {
                if ((includeCurrent || index != prefixGroups) && runway(sync, endUs)) return sync
                sync = boundary(index + 1)
            }
            return null
        }

        fun next(): LaterCut? = if (prefixGroups + 1 < groupFrames.size)
            copy(prefixGroups = prefixGroups + 1) else null

        // A null observation is actual extractor EOS, never a missing flag.
        fun matchesExit(nextSyncUs: Long?): Boolean =
            if (groupEndUs == endUs) nextSyncUs == null else nextSyncUs == groupEndUs
    }

    private class Later(var cut: LaterCut, val runway: (Long, Long) -> Boolean,
                        val proof: (List<AvcArchiveSamples.Lane>, Long, Long, Long) -> Boolean,
                        val scopeCurrent: () -> Boolean) {
        fun permitted() = scopeCurrent() && runway(cut.cutUs, cut.endUs)
    }

    private fun atCut(lane: AvcArchiveSamples.Lane, cut: LaterCut): Boolean {
        val source = lane.source
        return source.sampleTrackIndex == lane.track && source.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC &&
            Math.addExact(source.sampleTime, lane.offsetUs) == cut.cutUs
    }

    // Walk only clones and isolated incoming cursors. Fragmented MP4
    // seekTo may land on the parent start. Verify every intervening IDR
    // on the original clock within the validated short-parent frame cap.
    private fun skipPrefix(lane: AvcArchiveSamples.Lane, cut: LaterCut) {
        val source = lane.source
        var expectedUs = cut.startUs
        for (group in 0 until cut.prefixGroups) {
            require(Math.addExact(source.sampleTime, lane.offsetUs) == expectedUs)
            repeat(cut.groupFrames[group]) { index ->
                check(active() && !closed)
                require(source.sampleTrackIndex == lane.track &&
                    source.sampleFlags == (if (index == 0) MediaExtractor.SAMPLE_FLAG_SYNC else 0))
                require(source.advance())
            }
            expectedUs = cut.boundary(group + 1)
        }
        require(atCut(lane, cut))
    }

    // Clones borrow the existing clear bytes. Only isolated incoming cursors
    // and these probes advance here. An unclaimed miss leaves every retained
    // extractor positioned exactly where the preceding GOP read stopped.
    private fun proveLater(later: Later, target: List<AvcArchiveSamples.Lane>, plans: List<PlannedFragment>,
                           extra: AvcHlsSegments) {
        val cut = later.cut
        require(extra.residentOnly && later.permitted() &&
            laterCut(cut.startUs, cut.endUs, plans.map { it.timing }) == cut.copy(prefixGroups = 1))
        val probes = ArrayList<MediaExtractor>(target.size)
        try {
            val clones = target.map { lane ->
                check(active() && !closed)
                val owner = if (lane.camera in extra.maps) extra else this
                val init = owner.maps.getValue(lane.camera)
                val body = owner.videoFor(lane).body
                val probe = MediaExtractor()
                probes.add(probe)
                probe.setDataSource(joined(init, body))
                require(probe.trackCount == 1 && probe.drmInitData == null)
                probe.selectTrack(lane.track)
                val format = probe.getTrackFormat(lane.track)
                val actual = lane.source.getTrackFormat(lane.track)
                require(format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC &&
                    format.getInteger(MediaFormat.KEY_WIDTH) == actual.getInteger(MediaFormat.KEY_WIDTH) &&
                    format.getInteger(MediaFormat.KEY_HEIGHT) == actual.getInteger(MediaFormat.KEY_HEIGHT) &&
                    format.getByteBuffer("csd-0") == actual.getByteBuffer("csd-0") &&
                    format.getByteBuffer("csd-1") == actual.getByteBuffer("csd-1"))
                lane.copy(source = AvcArchiveSamples.ExtractorSamples(probe))
            }
            validateColor(clones)
            validateGroups(clones, plans)
            for ((index, lane) in target.withIndex()) {
                val probe = clones[index]
                skipPrefix(probe, cut)
                if (lane.camera in extra.maps) skipPrefix(lane, cut)
                require(atCut(lane, cut) && probe.source.sampleSize == lane.source.sampleSize)
            }
            require(later.permitted() && later.proof(clones, cut.cutUs, cut.groupEndUs, cut.cadenceUs))
            for (probe in clones) {
                val source = probe.source
                val track = source.sampleTrackIndex
                val nextSyncUs = if (track == -1) null else {
                    require(track == probe.track && source.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
                    Math.addExact(source.sampleTime, probe.offsetUs)
                }
                require(cut.matchesExit(nextSyncUs))
            }
        } finally {
            val cleanup = ArchiveRetirementSteps()
            for (probe in probes) cleanup.run { probe.release() }
            cleanup.finish()
        }
        val ticket = requireNotNull(finiteReuse?.fragmentTicket())
        val network = requireNotNull(networkScope())
        for (body in extra.media) {
            val request = requireNotNull(body.request)
            require(body.usage != null && request.ticket == ticket && request.network == network)
            // A suffix cannot earn a full fragment receipt or replay store.
            body.request = null
            body.usage = null
        }
    }

    private fun acceptExpansion(attempt: Expansion, start: Long, inputs: List<AvcArchiveSamples.Lane>,
                                accepted: ((Long, List<Choice>) -> Boolean)?,
                                rejected: ((Long, List<Choice>) -> Unit)?, later: Later? = null): Target? {
        var incoming: Incoming? = null
        var transferred = false
        try {
            val ready = attempt.takeReady() ?: run {
                attempt.parent?.reject(AvcReject.LATE)
                if (attempt.changes.isNotEmpty()) qualityOutcome(start, "LATE", attempt.choices)
                return null
            }
            incoming = ready
            val extra = ready.owner
            if (attempt.changes.isEmpty()) check(extra.maps.keys.none { it in maps })
            // The union is for source ownership only. Project both inputs
            // and inspection results into target order before validation.
            val available = inputs + ready.inputs
            val reports = fragments + extra.fragments
            val bodies = media + extra.media
            val indices = ready.choices.map { choice -> available.indexOfLast { it.camera == choice.camera } }
            val target = indices.map { available[it] }
            val targetBytes = indices.sumOf { i ->
                val id = available[i].camera
                val init = extra.maps[id] ?: maps.getValue(id)
                bodies[i].bytes.size.toLong() + init.bytes.bytes.size
            }
            check(targetBytes <= byteBudget)
            val plans = indices.map { reports[it] }
            if (later == null) validateGroups(target, plans)
            else {
                require(inputs.all { atCut(it, later.cut) })
                proveLater(later, target, plans, extra)
            }
            val observe = requireNotNull(timing)
            ready.measurements.forEach { observe(it.id, it.cadence, it.count) }
            check(active() && !closed)
            if (attempt.changes.isEmpty()) {
                if (later != null) {
                    if (!later.permitted()) {
                        attempt.parent?.reject(AvcReject.LATE)
                        return null
                    }
                    attempt.parent?.moveCut(later.cut.cutUs)
                }
                attempt.parent?.arm()
                if (accepted?.invoke(start, ready.choices) != true) {
                    attempt.parent?.reject(AvcReject.CLAIM_REFUSED)
                    return null
                }
                attempt.parent?.claim()
            } else {
                if (!attempt.changes.all { it.current() }) {
                    qualityOutcome(start, "STALE", attempt.choices)
                    return null
                }
                attempt.changes.forEach { it.commit() }
                qualityOutcome(start, "ACCEPTED", ready.choices)
            }
            transferred = true
            // Validate while the isolated read owner is still live. Its
            // deferred metadata receipts must not outlive that owner.
            for (init in extra.maps.values) {
                init.validated?.invoke()
                init.validated = null
            }
            for (input in inputs) {
                if (target.none { it === input }) retiring += maps.remove(input.camera)!!
            }
            maps.putAll(extra.maps)
            media.addAll(extra.media)
            sources.addAll(extra.sources)
            held += extra.held
            extra.maps.clear()
            extra.media.clear()
            extra.sources.clear()
            extra.held = 0
            return Target(ready.choices, target)
        } catch (failure: Exception) {
            if (!transferred) attempt.parent?.reject(
                if (incoming == null) AvcReject.PREPARATION_FAILED else AvcReject.VALIDATION_FAILED)
            if (!active() || closed || transferred) throw failure
            if (attempt.changes.isEmpty()) rejected?.invoke(start, attempt.choices)
            else if (attempt.changes.all { it.current() }) {
                attempt.changes.forEach { it.reject(failure) }
                qualityOutcome(start, "REJECTED", attempt.choices)
            } else qualityOutcome(start, "STALE", attempt.choices)
            return null
        } finally {
            incoming?.owner?.close()
        }
    }

    private fun cacheBudget(): Long {
        if (timing == null || finiteReuse?.snapshotsEnabled() != true) return 0L
        return fragmentBudget().coerceIn(0L, FiniteArchiveMetadataReuse.MAX_FRAGMENT_BYTES)
    }

    /** Optional preparation of a single authorized camera before Apply.
     * This stores compressed bytes only. The decoder worker still verifies
     * the exact initialization, common GOP schedule and admission. */
    data class PickerFragment(val bytes: Int?, val previouslyResident: Boolean, val proof: PickerProof? = null)

    class PickerProof internal constructor(
        internal val camera: Int, internal val programmeStartUs: Long, internal val durationUs: Long,
        internal val cadenceUs: Long, groups: List<Group>, internal val resident: FiniteArchiveMetadataReuse.AvcResidency,
        internal val completedNs: Long
    ) {
        private val schedule = groups.toList()
        internal val groupCount get() = schedule.size
        internal fun group(index: Int) = schedule[index]
    }

    data class PickerGroup(val cadenceUs: Long, val groupCount: Int, val maxFrames: Int, val peakBytes: Long)

    fun warmPickerFragment(choice: Choice, programme: HlsMediaPlaylist, startUs: Long,
                           durationUs: Long, master: HlsMultivariantPlaylist? = null): PickerFragment? {
        require(optionalRead && !ahead && !used && !closed)
        used = true
        val cache = finiteReuse ?: return null
        val budget = cacheBudget()
        if (!active() || budget <= 0 || choice.size == null) return null
        val network = networkScope() ?: return null
        val ticket = cache.fragmentTicket() ?: return null
        val window = AvcArchiveWindow.locate(listOf(programme, choice.playlist), startUs)
        if (window.status != AvcArchiveWindow.Status.ALIGNED || window.startUs != startUs ||
            window.endUs - window.startUs != durationUs) return null
        val lane = window.lanes[1]
        val init = ensureInit(mapKey(choice.camera, lane))
        val key = fragmentKey(choice, lane, init.key, init.identity) ?: return null
        if (!active() || network != networkScope() || ticket != cache.fragmentTicket()) return null
        if (cache.hasFragments(listOf(key), budget, network)) return PickerFragment(null, true)
        val cap = minOf(byteBudget - held, app.grandvisor.PickerWarmSelectionPolicy.videoLimit(choice.size.second).toLong())
        val segment = lane.segment
        val length = segment.byteRangeLength
        if (cap <= 0 || (length > 0 && length > cap) || !cache.canWarmDistant(if (length > 0) length else cap))
            return null
        val uri = UriUtil.resolveToUri(lane.playlist.baseUri, segment.url)
        require(AvcManifestBootstrap.secure(uri))
        val response = reader.read(uri, cap.toInt(), segment.byteRangeOffset, length, trackClearMemory = true,
            speculative = true, cacheMetadata = true)
        val body = Video(response, Request(key, network, ticket))
        adopt(listOf(body))
        val deadline = response.metadataExpiresAtMs
        if (response.uri != uri || deadline <= android.os.SystemClock.elapsedRealtime()) return null
        // Verify every extractor sample on the optional worker. An existing
        // resident hint above remains historical and never earns this proof.
        val offer = master?.variants?.singleOrNull { it.url.toString() == choice.playlist.baseUri }
        verifyPickerSamples = offer != null && offer.format.width == choice.size.first &&
            offer.format.height == choice.size.second && AvcManifestBootstrap.secure(offer.url) &&
            AvcManifestBootstrap.eligible(offer.format, app.grandvisor.VideoQuality.AUTO)
        compareGroups = verifyPickerSamples
        val inputs = openBatch(listOf(choice), listOf(lane), startUs, window.endUs, listOf(body))
        validateColor(inputs)
        val extractor = inputs.single().source
        require(extractor.sampleFlags == MediaExtractor.SAMPLE_FLAG_SYNC)
        if (!active() || network != networkScope() || ticket != cache.fragmentTicket() ||
            maps[choice.camera] !== init || init.key.network != network || body.request?.key != key) return null
        val groups = mutableListOf<Group>()
        val fragment = fragments.singleOrNull()
        if (fragment != null) {
            visitGroups(inputs.single(), fragment, AvcArchiveSamples.inputBytes(MAX_AVC_FEEDS).toLong()) {
                if (groups.size <= MAX_PICKER_GROUPS) groups += it
            }
        }
        init.validated?.invoke()
        init.validated = null
        val initKey = FiniteArchiveMetadataReuse.InitKey(init.key.uri.toString(), init.key.offset, init.key.length)
        val stored = cache.rememberAvcPicker(key, response.bytes, deadline, budget, ticket, network,
            master, choice.playlist, initKey, requireNotNull(init.identity)) ?: return null
        val proof = if (stored.residency != null && fragment != null && groups.size in 1..MAX_PICKER_GROUPS &&
            programme.startTimeUs == choice.playlist.startTimeUs && active() && network == networkScope() &&
            ticket == cache.fragmentTicket()) {
            PickerProof(choice.camera, Math.addExact(programme.startTimeUs, startUs), durationUs,
                fragment.timing.cadenceUs, groups, stored.residency, System.nanoTime())
        } else null
        return PickerFragment(response.bytes.size, false, proof)
    }

    private fun cached(request: Request, budget: Long, cap: Int, uri: Uri): Video? {
        val cache = finiteReuse ?: return null
        if (request.network != networkScope() || request.ticket != cache.fragmentTicket()) return null
        val key = request.key ?: return null
        val hit = cache.fragmentHit(key, budget, request.network, optional = optionalRead,
            requireNetworkScope = true, maxCopyBytes = cap) ?: return null
        val charge = CmafHttpReader.ReadCharge()
        var retained = false
        try {
            charge.add(hit.bytes.size)
            if (hit.bytes.size !in 1..cap ||
                (key.length > 0 && hit.bytes.size.toLong() != key.length) ||
                request.network != networkScope() || request.ticket != cache.fragmentTicket()) return null
            val response = CmafHttpReader.Response(uri, hit.bytes, 0L, 0L, charge, 0L,
                ArchiveResponseFreshness.Outcome.NOT_REQUESTED)
            return Video(response, request, hit.usage).also { retained = true }
        } finally {
            if (!retained) {
                hit.bytes.fill(0)
                charge.close()
            }
        }
    }

    private fun videoFor(input: AvcArchiveSamples.Lane) = media[sources.indexOfFirst { it === input.source }]

    // Reaching the end of all selected extractors is stronger evidence than
    // parsing a response. A rejected swap or abandoned lookahead earns no
    // useful-byte credit and can never populate the replay cache.
    private fun consumed(inputs: List<AvcArchiveSamples.Lane>) {
        val cache = finiteReuse ?: return
        if (closed || !active()) return
        val selected = inputs.map(::videoFor)
        if (selected.none { it.request != null }) return
        val budget = cacheBudget()
        val receipts = arrayOfNulls<FiniteArchiveMetadataReuse.FragmentUsage>(selected.size)
        for ((index, video) in selected.withIndex()) {
            val request = video.request ?: continue
            if (request.network != networkScope() || request.ticket != cache.fragmentTicket()) continue
            if (video.usage != null) {
                receipts[index] = video.usage
                continue
            }
            val key = request.key ?: continue
            val deadline = video.body.metadataExpiresAtMs
            if (budget <= 0L || deadline <= 0L || video.body.uri.toString() != key.uri) continue
            cache.rememberReplayFragment(key, video.bytes, deadline - android.os.SystemClock.elapsedRealtime(),
                budget, request.ticket, request.network, optional = false,
                positionUs = cache.previousPlaybackPositionUs(), programme = index == 0, expiresAtMs = deadline)
        }
        cache.consumedSources(receipts)
    }

    // Reserve the maximum possible response for each concurrent lane. A narrow
    // budget falls back to serial reads and recovers unused space after each wave.
    private fun fetch(choices: List<Choice>, lanes: List<AvcArchiveWindow.Lane>, allowance: Long, parentStartUs: Long,
                      tracedCameras: List<Int>? = null, known: Map<Int, Init>? = null): List<Video> {
        val completed = Publications<Video>(lanes.size, ::wipe)
        val began = System.nanoTime()
        fun timeLeft() = ArchiveFetchDeadline.remainingNs(began, System.nanoTime())
        fun checkTime() {
            if (timeLeft() == 0L) throw java.util.concurrent.TimeoutException("AVC group deadline expired")
        }
        val programmeOrigin = AtomicBoolean()
        val budget = cacheBudget()
        val ticket = if (budget > 0) finiteReuse?.fragmentTicket() else null
        // Never serialize a cold init download before video. Lookahead uses
        // captured immutable digests only. A fresh resident hint can nominate
        // bytes, but open() must rebind the key against the actual init.
        val requests = if (ticket == null) null else lanes.mapIndexed { i, lane ->
            if (lane.segment.initializationSegment == null) return@mapIndexed null
            val choice = choices[i]
            val map = mapKey(choice.camera, lane)
            val network = map.network ?: return@mapIndexed null
            val init = (known ?: maps)[choice.camera]?.takeIf { it.key.matches(map) }
            val digest = init?.identity ?: finiteReuse?.scopedInitDigest(
                FiniteArchiveMetadataReuse.InitKey(map.uri.toString(), map.offset, map.length), network)
            Request(fragmentKey(choice, lane, map, digest), network, ticket)
        }
        var remaining = allowance
        var index = 0
        try {
            while (index < lanes.size) {
                checkTime()
                check(active() && !closed && remaining > 0)
                val plans = ArrayList<Pair<Int, Int>>()
                var free = remaining
                while (index < lanes.size && plans.size < 2 && free > 0) {
                    val length = lanes[index].segment.byteRangeLength
                    val maximum = F1HlsFeedCapture.MAX_MEDIA_BYTES.toLong()
                    val cap = if (length > 0L) minOf(maximum, length) else maximum
                    if (cap > free && plans.isNotEmpty()) break
                    val reserved = minOf(cap, free)
                    plans.add(index++ to reserved.toInt())
                    free -= reserved
                }
                // The cache-only owner already runs on the optional worker.
                // Avoid creating download threads to copy local bytes.
                val batch = if (residentOnly) null else ArchiveFetchBatch<Unit>(downloads, plans.size)
                try {
                    for ((slot, plan) in plans.withIndex()) {
                        val (i, cap) = plan
                        val trace = if (optionalRead) choices[i].switchTrace else switchTiming?.takeIf { tracedCameras != null }
                        val queued = if (trace != null) System.nanoTime() else 0L
                        val read: () -> Unit = {
                            checkTime()
                            check(active() && !closed)
                            val started = if (trace != null) System.nanoTime() else 0L
                            val lane = lanes[i]
                            val segment = lane.segment
                            val uri = UriUtil.resolveToUri(lane.playlist.baseUri, segment.url)
                            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                            require(segment.byteRangeOffset >= 0 &&
                                (segment.byteRangeLength == androidx.media3.common.C.LENGTH_UNSET.toLong() ||
                                    segment.byteRangeLength in 1..cap.toLong()))
                            val request = requests?.get(i)?.takeIf { it.network == networkScope() }
                            val hit = request?.let { cached(it, budget, cap, uri) }
                            if (hit != null && trace != null) {
                                hit.trace = trace
                                hit.expansionRead = optionalRead
                                hit.queueMs = (started - queued) / 1_000_000L
                                hit.waitMs = (System.nanoTime() - started) / 1_000_000L
                            }
                            val video = hit ?: run {
                                checkTime()
                                check(!residentOnly && completed.accepting() && active() && !closed)
                                val priority = readPriority()
                                if (priority == OriginRecoveryPriority.PROGRAMME) programmeOrigin.set(true)
                                Video(reader.read(uri, cap, segment.byteRangeOffset, segment.byteRangeLength,
                                    trackClearMemory = true, speculative = optionalRead, cacheMetadata = request != null,
                                    recoveryPriority = priority, programmeSegmentGroup = priority == OriginRecoveryPriority.PROGRAMME,
                                    switchRead = trace?.Read(A4SwitchTiming.Role.VIDEO, lane = choices[i].camera,
                                        queueMs = (started - queued) / 1_000_000L, avcParentStartUs = parentStartUs,
                                        avcExpansion = optionalRead)), request)
                            }
                            completed.publish(i, video)
                        }
                        if (batch == null) read() else batch.submit(slot, read)
                    }
                    batch?.awaitAll { timeLeft() }
                    checkTime()
                } catch (error: Throwable) {
                    if (batch == null) throw error
                    val cause = if (error is ExecutionException) error.cause ?: error else error
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    val retirement = ArchiveRetirementSteps(cause)
                    val owned = completed.abandon()
                    retirement.run { batch.cancel() }
                    for (video in owned) retirement.run { wipe(video) }
                    // Nothing still producing can publish into this owner.
                    // Interrupted callers skip even this short exit observation.
                    val drained = batch.awaitWorkerExit(minOf(TimeUnit.MILLISECONDS.toNanos(250), timeLeft()))
                    if (!drained && expansionOwner != null)
                        expansionOwner.retiringReads = RetiringReads(batch, plans.sumOf { it.second.toLong() })
                    if (app.grandvisor.DiagnosticLogs.recording) retirement.run {
                        android.util.Log.i("GrandVisorSingleDecoder", "AVC_FETCH_DRAIN parentStartUs=$parentStartUs " +
                            "optional=$optionalRead timeout=${cause is java.util.concurrent.TimeoutException} " +
                            "workerExit=$drained outstanding=${batch.outstandingWorkers()} providerClose=SEPARATE_EVIDENCE")
                    }
                    throw cause
                }
                for ((i, _) in plans) remaining -= completed.value(i).bytes.size
            }
            check(active() && !closed)
            checkTime()
            if (programmeOrigin.get()) {
                val now = System.nanoTime()
                programmeRead = ProgrammeRead(now - began, now, lanes.first().segment.durationUs)
            }
            return completed.claim()
        } catch (failure: Throwable) {
            val retirement = ArchiveRetirementSteps(failure)
            for (video in completed.abandon()) retirement.run { wipe(video) }
            throw failure
        }
    }

    /** A new rendition may be selected at each shared segment boundary.
     * Never continue a previously opened decoder across a changed timebase.
     * With lookahead, transition can reorder retained Choice instances,
     * remove secondaries and insert new camera IDs. Removing the first
     * video lane requires a separately authorized ordered shrink, without
     * changing the programme clock or its origin. The decoder worker must
     * confirm the proposal is still current in onTransitionAccepted.
     * The last transition argument indicates a single cache-only resample
     * at adoption. A missed deadline keeps the incumbent. */
    fun groups(positionUs: Long, stopUs: Long,
               transition: ((Long, Long, List<Choice>, AvcReject?, Boolean) -> Transition?)? = null,
               onTransitionRejected: ((Long, List<Choice>) -> Unit)? = null,
               onTransitionAccepted: ((Long, List<Choice>) -> Boolean)? = null,
               allowProgrammeDrop: ((List<Int>, List<Int>) -> Boolean)? = null,
               laterRunway: ((cutUs: Long, parentEndUs: Long) -> Boolean)? = null,
               laterProof: ((clones: List<AvcArchiveSamples.Lane>, cutUs: Long, endUs: Long, cadenceUs: Long) -> Boolean)? = null,
               select: (Long) -> List<Choice>) = sequence {
        require(positionUs in 0 until stopUs)
        check(!used && !closed)
        used = true
        var cursor = positionUs
        var ids: List<Int>? = null
        var originUs: Long? = null
        var durationUs: Long? = null
        while (cursor < stopUs) {
            check(active() && !closed)
            var expansion: Expansion? = null
            try {
                val prepared = next?.take(cursor, active)
                expansion = prepared?.expansion
                if (prepared != null) {
                    prepared.fetched?.let { pickerFence?.release(it) }
                    adopt(prepared.bodies)
                }
                var selected = prepared?.choices ?: select(cursor)
                val cameras = selected.map { it.camera }
                require(cameras.size in 2..MAX_AVC_FEEDS && cameras.distinct().size == cameras.size)
                val previous = ids
                val first = selected.first().playlist
                if (previous == null) {
                    originUs = first.startTimeUs
                    durationUs = first.durationUs
                }
                require(first.startTimeUs == originUs)
                val window = AvcArchiveWindow.locate(selected.map { it.playlist }, cursor, allowTransportStream)
                require(window.status == AvcArchiveWindow.Status.ALIGNED &&
                    (previous == null || cursor == window.startUs))
                val droppingFirst = previous != null && cameras.first() != previous.first()
                if (previous != null && cameras != previous) {
                    require(cameras.size < previous.size && previous.filter { it in cameras } == cameras)
                    if (droppingFirst) {
                        require(selected.all { it.playlist.startTimeUs == originUs &&
                            it.playlist.durationUs == durationUs })
                        require(allowProgrammeDrop?.invoke(previous, cameras) == true)
                    }
                    for (id in previous) if (id !in cameras) maps.remove(id)?.let { retire(it.bytes) }
                }
                ids = cameras
                val bodies = prepared?.bodies ?: fetch(selected, window.lanes, byteBudget - held, window.startUs,
                    cameras.takeUnless { initialWindowOpened }).also(::adopt)
                // A camera request can become ready after lookahead sampled
                // this parent. Allow one cache-only attempt before opening
                // the incumbent, with exactly the same no-wait deadline.
                val resample = if (!window.transportStream && prepared?.canResample == true && previous == cameras &&
                    timing != null && finiteReuse != null && qualityOverlap && !preparing.get())
                    transition?.invoke(window.startUs, window.endUs, selected, null, true)
                else null
                val ticket = if (resample != null) finiteReuse?.fragmentTicket() else null
                val network = if (ticket != null) networkScope() else null
                val scopeCurrent = if (ticket != null && network != null) {
                    { networkScope() == network && finiteReuse?.fragmentTicket() == ticket }
                } else null
                if (resample != null) {
                    pickerFence?.withdrawSuccessor(window.endUs)
                    val proposal = resample.choices.toList()
                    val retained = selected.indices.sumOf { i ->
                        if (selected[i] in proposal) bodies[i].bytes.size.toLong() else 0L
                    }
                    expansion = prepareExpansion(selected, proposal, window.startUs, window.endUs,
                        byteBudget - retained, emptyList(), resample.parent, cacheOnly = true)
                }
                val preflight = (!initialWindowOpened || droppingFirst) && timing != null
                compareGroups = expansion != null || preflight
                var inputs = openBatch(selected, window.lanes, window.startUs, window.endUs, bodies)
                if (preflight || window.transportStream) {
                    try {
                        validateColor(inputs)
                        validateGroups(inputs, fragments)
                    } catch (failure: IllegalArgumentException) {
                        if (!window.transportStream) throw failure
                        throw AvcTransportInput.Unsupported(AvcTransportInput.Proof.CAMERA_GROUPS, failure)
                    }
                }
                val attempt = expansion
                // Do not expire a still-running adoption copy if one entire
                // closed GOP remains after the prefix. No ordinary download,
                // quality change or startup parent can hold this slot.
                val later = if (attempt != null && resample != null && laterRunway != null &&
                    laterProof != null && window.endUs <= stopUs && attempt.pending() &&
                    scopeCurrent != null) {
                    laterCut(window.startUs, window.endUs, fragments.map { it.timing })?.let {
                        Later(it, laterRunway, laterProof, scopeCurrent)
                    }?.takeIf { it.scopeCurrent() && it.cut.firstSafeUs(true, it.runway) != null && attempt.pending() }
                } else null
                if (later != null) {
                    carried = requireNotNull(attempt)
                    expansion = null
                } else if (attempt != null) {
                    expansion = null
                    // A local miss must leave the request eligible for the
                    // next ordinary parent, including its normal demand read.
                    val target = if (scopeCurrent?.invoke() == false) {
                        attempt.discard(AvcReject.VALIDATION_FAILED)
                        null
                    } else acceptExpansion(attempt, cursor, inputs, onTransitionAccepted,
                        if (resample == null) onTransitionRejected else null)
                    if (target != null) {
                        selected = target.choices
                        ids = selected.map { it.camera }
                        inputs = target.inputs
                    }
                }
                // Publish only after every lane passed fragment, extractor
                // and selected dimension checks for this exact playlist owner.
                if (!window.transportStream) {
                    for (choice in selected) {
                        val init = maps.getValue(choice.camera)
                        check(init.key.owner === choice.playlist)
                        init.validated?.invoke()
                        init.validated = null
                    }
                }
                // Only switch reads have a trace. Lookahead, abandoned
                // proposals and replaced lanes cannot witness a warm handoff.
                for (input in inputs) {
                    val video = videoFor(input)
                    val trace = video.trace ?: continue
                    val request = video.request ?: continue
                    if (video.usage != null && request.network == networkScope() &&
                        request.ticket == finiteReuse?.fragmentTicket() && active() && !closed)
                        trace.reused(null, input.camera, video.queueMs, video.waitMs, video.bytes.size,
                            joined = false, avcParentStartUs = window.startUs, avcExpansion = video.expansionRead)
                }
                initialWindowOpened = true
                if (later == null && window.endUs < stopUs) {
                    val incumbent = requireNotNull(ids)
                    if (timing != null && cursor == positionUs)
                        postponed = { prepareNext(window.endUs, stopUs, incumbent, select, transition) }
                    else prepareNext(window.endUs, stopUs, incumbent, select, transition)
                }
                do {
                    check(active() && !closed)
                    val before = inputs.first().source.sampleTime
                    yield(inputs)
                    check(inputs.first().source.sampleTime != before)
                    // Re-entry is on the producer after every packet in the
                    // prefix entered the codec. Already registered rows keep
                    // their original camera stamps and playback deadlines.
                    val candidate = carried
                    if (candidate != null && later != null) {
                        val cut = later.cut
                        val mismatch = try {
                            !later.scopeCurrent() || inputs.any { !atCut(it, cut) }
                        } catch (_: Exception) {
                            true
                        }
                        val safe = if (mismatch || candidate.failed()) null
                            else cut.firstSafeUs(!candidate.pending(), later.runway)
                        if (safe != null && safe != cut.cutUs && !candidate.failed()) {
                            // Keep exactly the original optional slot. Decode
                            // one ordinary GOP, even when the first viable
                            // cut is farther away. No proof has run yet.
                            later.cut = requireNotNull(cut.next())
                            continue
                        }
                        carried = null
                        val reason = when {
                            mismatch -> AvcReject.VALIDATION_FAILED
                            candidate.failed() -> AvcReject.PREPARATION_FAILED
                            safe == null -> AvcReject.LATE
                            else -> null
                        }
                        val target = if (reason != null) {
                            candidate.discard(reason)
                            null
                        } else acceptExpansion(candidate, cut.cutUs, inputs, onTransitionAccepted, null, later)
                        if (target != null) {
                            selected = target.choices
                            ids = selected.map { it.camera }
                            inputs = target.inputs
                        }
                        // On every unclaimed miss, schedule the unchanged
                        // incumbent. Never prepare a stale successor union.
                        if (window.endUs < stopUs)
                            prepareNext(window.endUs, stopUs, requireNotNull(ids), select, transition)
                    }
                } while (inputs.all { it.source.sampleTrackIndex >= 0 })
                check(inputs.all { it.source.sampleTrackIndex == -1 })
                consumed(inputs)
                cursor = window.endUs
            } finally {
                try { expansion?.discard() } finally { releaseSegment() }
            }
        }
    }.constrainOnce()

    private fun releaseSegment() {
        val retirement = ArchiveRetirementSteps()
        val pending = carried
        carried = null
        retirement.run { pending?.discard() }
        while (sources.isNotEmpty()) {
            val source = sources.removeAt(sources.lastIndex)
            retirement.run { source.close() }
        }
        fragments.clear()
        media.forEach { video -> retirement.run { retire(video.body) } }
        media.clear()
        retiring.forEach { init -> retirement.run { retire(init.bytes) } }
        retiring.clear()
        retirement.finish()
    }

    override fun close() {
        if (closed) return
        closed = true
        val retirement = ArchiveRetirementSteps()
        retirement.run { pickerFence?.retire() }
        retirement.run { next?.close() }
        retirement.run { executor?.shutdownNow() }
        retirement.run { optional?.shutdown() }
        retirement.run { optionalDownloads?.shutdown() }
        if (expansionOwner == null) retirement.run { downloads.shutdown() }
        retirement.run(::releaseSegment)
        maps.values.forEach { init -> retirement.run { retire(init.bytes) } }
        maps.clear()
        transportAnchors.clear()
        retirement.finish()
    }

    companion object {
        // Keep the previous longest parent (two 100-frame groups at
        // 25 fps). Extra sync points share one read and one proof attempt.
        private const val MAX_LATER_PARENT_US = 2L * 100 * 40_000L

        internal fun laterCut(startUs: Long, endUs: Long, plans: List<AvcFragmentTiming.Plan>): LaterCut? {
            if (startUs < 0 || endUs <= startUs || endUs - startUs > MAX_LATER_PARENT_US ||
                plans.size !in 2..MAX_AVC_FEEDS) return null
            val reference = plans.first()
            val period = reference.cadenceUs
            if (!AvcCadence.valid(period) || reference.groups.size !in 2..MAX_PICKER_GROUPS)
                return null
            val frames = reference.groups.map { it.frames }
            val largest = frames.max()
            if (frames.any { it !in 2..AvcCadence.MAX_GROUP }) return null
            val count = frames.sum()
            val duration = endUs - startUs
            if (kotlin.math.abs(duration - count * period) > count / 2 ||
                ((period == 20_000L || period == 40_000L) && duration != count * period)) return null
            for (plan in plans) {
                if (plan.cadenceUs != period || plan.groups.size != frames.size || plan.largestGroup != largest)
                    return null
                var offset = 0L
                for ((index, group) in plan.groups.withIndex()) {
                    if (group.startUs != offset || group.frames !in 2..AvcCadence.MAX_GROUP ||
                        group.frames != frames[index] || group.sampleWireBytes <= 0) return null
                    offset = AvcCadence.boundary(duration, count, frames.take(index + 1).sum())
                }
                if (offset != endUs - startUs) return null
            }
            return LaterCut(startUs, endUs, period, frames)
        }

        // Bound the amount of scalar-only work on the Apply thread.
        private const val MAX_PICKER_GROUPS = 256

        /** Only the incoming compressed lanes. Retained lanes, decoder
         * capacity, actual splice selection and presentation remain unproved. */
        fun attestPickerGroup(proofs: List<PickerProof>, requests: Map<Int, String>, network: Any,
                              handlerNs: Long, programmeStartUs: Long, durationUs: Long, targetCount: Int,
                              cadenceUs: Long): PickerGroup? {
            if (targetCount !in 2..MAX_AVC_FEEDS || proofs.size !in 1..targetCount || requests.size != proofs.size ||
                programmeStartUs <= 0L || durationUs <= 0L || !AvcCadence.valid(cadenceUs) ||
                requests.values.toSet().size != requests.size || proofs.map { it.camera }.toSet() != requests.keys)
                return null
            val first = proofs.first()
            if (first.groupCount !in 1..MAX_PICKER_GROUPS) return null
            val budget = proofs.minOf { it.resident.budget }
            if (proofs.sumOf { it.resident.bytes.toLong() } > budget) return null
            for ((index, proof) in proofs.withIndex()) {
                if ((0 until index).any { proof.resident.sameVariant(proofs[it].resident) }) return null
                if (proof.completedNs > handlerNs || proof.programmeStartUs != programmeStartUs ||
                    proof.durationUs != durationUs || proof.cadenceUs != cadenceUs ||
                    proof.groupCount != first.groupCount || !first.resident.sameSnapshot(proof.resident)) return null
            }
            val limit = AvcArchiveSamples.inputBytes(targetCount).toLong()
            var cursor = 0L
            val frameCounts = List(first.groupCount) { first.group(it).frames }
            if (frameCounts.any { it !in 2..AvcCadence.MAX_GROUP }) return null
            val count = frameCounts.sum()
            if (kotlin.math.abs(durationUs - count * cadenceUs) > count / 2 ||
                ((cadenceUs == 20_000L || cadenceUs == 40_000L) && durationUs != count * cadenceUs)) return null
            var largest = 0
            var peak = 0L
            for (i in 0 until first.groupCount) {
                val expected = first.group(i)
                if (expected.startUs != cursor || expected.frames !in 2..AvcCadence.MAX_GROUP) return null
                var bytes = 8L
                for (proof in proofs) {
                    val group = proof.group(i)
                    if (group.startUs != cursor || group.frames != expected.frames ||
                        group.wireBytes !in 1L..(limit - bytes)) return null
                    bytes += group.wireBytes
                }
                largest = maxOf(largest, expected.frames)
                peak = maxOf(peak, bytes)
                cursor = AvcCadence.boundary(durationUs, count, frameCounts.take(i + 1).sum())
            }
            if (cursor != durationUs || proofs.any { !it.resident.current(requests.getValue(it.camera), network) })
                return null
            return PickerGroup(cadenceUs, first.groupCount, largest, peak)
        }

        // Verify in decode order, including reordered PTS. A shifted
        // origin must be proved from the box table, never filled in from
        // the very extractor whose timestamps are being checked.
        internal inline fun verifyExtractorSamples(
            fragment: CmafBoxInspector.FragmentMetadata, origin: Long, shifted: Boolean,
            time: () -> Long, size: () -> Long, flags: () -> Int, advance: () -> Boolean
        ): CmafBoxInspector.FragmentMetadata {
            val scale = requireNotNull(fragment.timescale)
            require(origin >= 0L && scale > 0 && fragment.sampleCount > 0 &&
                fragment.sampleTimings.size == fragment.sampleCount)
            val first = requireNotNull(fragment.sampleTimings.first().presentationTimeTicks)
            val samples = if (shifted) null else ArrayList<CmafBoxInspector.SampleTiming>(fragment.sampleCount)
            fragment.sampleTimings.forEachIndexed { index, sample ->
                val ticks = Math.subtractExact(requireNotNull(sample.presentationTimeTicks), first)
                val micros = Math.multiplyExact(ticks, 1_000_000L)
                val relative = Math.subtractExact(time(), origin)
                require(relative >= 0 && relative - micros / scale in 0L..(if (micros % scale == 0L) 0L else 1L))
                val bytes = size()
                val observed = flags()
                val sync = observed == MediaExtractor.SAMPLE_FLAG_SYNC
                require(sync || observed == 0)
                if (shifted) require(sample.sampleFlags != null && sample.sampleSizeBytes != null &&
                    (index != 0 || sync))
                require(bytes > 0 && (sample.sampleSizeBytes == null || sample.sampleSizeBytes == bytes))
                sample.sampleFlags?.let { require((it and 0x10000L == 0L) == sync) }
                require(advance() == (index < fragment.sampleTimings.lastIndex))
                samples?.add(sample.copy(
                    sampleFlags = sample.sampleFlags ?: if (sync) 0L else 0x10000L, sampleSizeBytes = bytes))
            }
            return if (samples == null) fragment else fragment.copy(sampleTimings = samples)
        }

        internal fun firstPtsUs(report: CmafBoxInspector.Report, track: CmafBoxInspector.TrackMetadata,
                                durationUs: Long): Long {
            require(!report.initializationSegmentPresent && report.errors.isEmpty())
            val fragment = report.fragments.single()
            require(fragment.trackId == track.trackId && fragment.timingComplete &&
                !fragment.sampleEncryptionBoxPresent && !fragment.sampleAuxiliarySizesPresent &&
                !fragment.sampleAuxiliaryOffsetsPresent && !fragment.sampleGroupEncryptionPresent &&
                fragment.sampleDescriptionIndex == 1L && fragment.sampleCount == fragment.sampleTimings.size)
            val scale = requireNotNull(fragment.timescale)
            require(scale > 0 && scale == track.timescale)
            val first = requireNotNull(fragment.sampleTimings.first().presentationTimeTicks)
            val span = requireNotNull(fragment.totalDurationTicks)
            require(first >= 0 && span > 0 && durationUs > 0 &&
                kotlin.math.abs(Math.subtractExact(Math.multiplyExact(span, 1_000_000L),
                    Math.multiplyExact(durationUs, scale))) < scale)
            val end = Math.addExact(first, span)
            for (sample in fragment.sampleTimings) {
                val at = requireNotNull(sample.presentationTimeTicks)
                require(at in first until end && requireNotNull(sample.durationTicks) in 1..(end - at))
            }
            return Math.addExact(Math.multiplyExact(first / scale, 1_000_000L),
                Math.multiplyExact(first % scale, 1_000_000L) / scale)
        }
    }
}
