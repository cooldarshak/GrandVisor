package app.grandvisor.cast

import android.net.Uri
import android.util.Log
import app.grandvisor.tiled.CmafHttpReader
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive

/** One continuously captured, baked phone picture + original authorized AAC commentary. */
internal class BakedCastLiveSession(
    address: String, peer: InetAddress?, reader: CmafHttpReader, audioUri: Uri,
    val programmeLabel: String, val feeds: Int, private val scope: CoroutineScope,
    tls: app.grandvisor.cast.local.PitwallTls.Session? = null,
    nativeAudioRequested: Boolean = false,
    nativeContext: android.content.Context? = null,
    absoluteTimeline: Boolean = false,
    attributionRoot: app.grandvisor.tiled.HevcArchiveVodSession? = null,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    @Volatile private var nativeAudioPreference = nativeAudioRequested
    private val hls = BakedCastHlsSession(address, peer, tls, { nativeAudioPreference }, nativeContext,
        absoluteTimeline = absoluteTimeline)
    internal fun nativeProcessingRequested(): Boolean = nativeAudioPreference
    fun setNativePreference(value: Boolean) { nativeAudioPreference = value }
    private val audioReader = reader
    private val audioSource = audioUri
    private var audio: BakedCastArchiveAudio? = null
    private var sourceStartMs = -1L
    private val audioAnchored = CompletableDeferred<Unit>()
    private val firstSegment = CompletableDeferred<Unit>()
    private val audioRetired = CompletableDeferred<Boolean>()
    private val publisherRetired = CompletableDeferred<Boolean>()
    private val attributionGraph = attributionRoot?.let { java.lang.ref.WeakReference(it) }
    @Volatile internal var attributionAtlas: app.grandvisor.scene.InstalledAtlasDescriptor? = null
        private set
    @Volatile private var audioRetirementVerified = false
    @Volatile private var publisherRetirementVerified = false
    internal fun mediaRetirementVerified(): Boolean = audioRetirementVerified && publisherRetirementVerified && hls.retirementVerified()
    private val pending = BakedCastSegmentQueue(nativeRequested = { nativeAudioPreference })
    // A notification is only a wakeup; the bounded queue owns every sample.
    private val publishRequests = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var stopped = false
    @Volatile private var captureRetiring = false
    internal fun acceptingCapture(): Boolean = !stopped && !captureRetiring
    @Synchronized internal fun beginCaptureRetirement() { captureRetiring = true }
    private var published = 0L
    private var publishedDurationUs = 0L
    private var publishedVideoStartUs: Long? = null
    private var presentationHandoff: String? = null
    private var captureGeneration = 0L
    // A relay switch changes the cache owner without restarting the encoder.
    private val a13Generation = java.util.concurrent.atomic.AtomicLong()
    private var lastPublicationNs = 0L
    @Volatile var receiverRendering = false
    @Volatile private var receiverBuffering = false
    internal val graphicsGroup = app.grandvisor.scene.SceneGraphicsOwners.process.newId()
    private val graphicsFailureBaseline = app.grandvisor.scene.SceneGraphicsOwners.process.retirementFailureCount()
    internal fun graphicsRetirementVerified(): Boolean =
        app.grandvisor.scene.SceneGraphicsOwners.process.castGroupRetirementVerified(graphicsGroup, graphicsFailureBaseline)
    private val pressure = BakedProducerPressure()
    /** Main owner polls this before changing its one existing player's clock.
     * Pressure is cleared only by publication drain, not by dropping samples. */
    @Synchronized fun producerPressure(nowMs: Long, userPlaying: Boolean): BakedProducerPressure.State =
        if (stopped) BakedProducerPressure.State.RUN else pressure.update(nowMs, pending.pressureHigh(), pending.pressureLow(), userPlaying)
    fun updateReceiverBuffering(buffering: Boolean) { receiverBuffering = buffering }
    /** Sender-side replay reads only. Publication cannot establish camera motion on the TV. */
    @Synchronized internal fun a13CaptureEpoch(): Long? =
        a13Generation.get().takeIf { acceptingCapture() && presentationHandoff == null && playable && receiverRendering }

    @Synchronized internal fun a13HasReserve(): Boolean =
        a13CaptureEpoch() != null && BakedCaptureDemand.canWarmReplay(
            receiverBuffering, pending.pressureLow(), System.nanoTime() - lastPublicationNs)

    @Synchronized fun receiverNeedsCapture(): Boolean =
        acceptingCapture() && BakedCaptureDemand.urgent(receiverRendering, receiverBuffering, pending.pressureHigh())
    @Synchronized fun health(): String {
        val publicationAgeMs = if (lastPublicationNs == 0L) -1L else
            (System.nanoTime() - lastPublicationNs).coerceAtLeast(0L) / 1_000_000L
        return "publicationAgeMs=$publicationAgeMs segments=$published mediaUs=$publishedDurationUs windowUs=${hls.advertisedDurationUs} videoUs=${pending.latestVideoUs} audioUs=${pending.latestAudioUs} queuedVideo=${pending.videoCount} queuedAudio=${pending.audioCount} queuedBytes=${pending.pendingBytes} publishingBytes=${pending.publishingBytes} bytesInFlight=${pending.bytesInFlight} queuedMediaSpanUs=${pending.mediaSpanUs}"
    }
    var width = 0
        private set
    var height = 0
        private set
    val url get() = hls.url
    val clockId get() = hls.clockId
    val absoluteOriginMs get() = hls.absoluteOriginMs
    internal val diagnosticRelayId get() = hls.diagnosticRelayId
    val playable get() = firstSegment.isCompleted && !firstSegment.isCancelled
    fun sequenceStartMs(sequence: Long): Long? = hls.sequenceStartMs(sequence)

    /** The HLS window begins at the first encoded keyframe. The encoder and
     * copied commentary already use the original Media3 programme clock. */
    @Synchronized fun sourcePositionForHandoff(hlsPositionMs: Long, minimumRunwayMs: Long): Long? {
        if (stopped || captureRetiring || sourceStartMs < 0L) return null
        val startUs = publishedVideoStartUs ?: return null
        return bakedPresentationSourcePositionMs(sourceStartMs, startUs, publishedDurationUs, hlsPositionMs, minimumRunwayMs)
    }

    @Synchronized fun holdCaptureForPresentation(ticket: String): Boolean {
        if (stopped || captureRetiring || presentationHandoff != null) return false
        captureGeneration++
        a13Generation.incrementAndGet()
        presentationHandoff = ticket
        return true
    }

    @Synchronized fun resumeCaptureAfterPresentation(ticket: String) {
        if (presentationHandoff == ticket) presentationHandoff = null
    }

    @Synchronized fun currentPresentationCaptureGeneration(): Long? =
        captureGeneration.takeIf { presentationHandoff == null }

    fun stageReceiver(address: String, peer: InetAddress, tls: app.grandvisor.cast.local.PitwallTls.Session): ComposedCmafRelay {
        check(acceptingCapture())
        return hls.stageReceiver(address, peer, tls)
    }

    fun stageGoogleReceiver(address: String, peer: InetAddress): ComposedCmafRelay {
        check(acceptingCapture())
        return hls.stageReceiver(address, peer, tls = null, absoluteTimeline = true)
    }

    fun adoptReceiver(candidate: ComposedCmafRelay): ComposedCmafRelay? =
        if (acceptingCapture()) hls.adoptReceiver(candidate)?.also { a13Generation.incrementAndGet() } else null

    fun abandonReceiver(candidate: ComposedCmafRelay) {
        if (hls.abandonReceiver(candidate)) candidate.close()
    }

    // Reclaim expired retired URIs independently of encoder progress.
    // Range readers retain their own leases until their socket closes.
    private val expiryJob = scope.launch(Dispatchers.IO) {
        while (true) { delay(1_000); hls.expireRetired() }
    }
    private val publisherJob: Job = scope.launch(Dispatchers.Default) {
        try {
            for (ignored in publishRequests) {
                while (true) {
                    ensureActive()
                    val ready = synchronized(this@BakedCastLiveSession) {
                        if (stopped) null else pending.takeReady()
                    } ?: break
                    val started = System.nanoTime()
                    // Single owner of mux continuity counters and segment ordering.
                    // Never hold the session lock across packing or relay publication.
                    val phaseTiming=try { hls.append(ready.orderedSamples(), ready.durationUs) }
                    finally {
                        // Ready owns the encoder and AAC samples, not the newly
                        // packed immutable TS. No consumer can still read these.
                        ready.video.forEach { it.bytes.fill(0) }
                        ready.audio.forEach { it.bytes.fill(0) }
                        synchronized(this@BakedCastLiveSession) { pending.finish(ready) }
                    }
                    val muxMs = (System.nanoTime() - started) / 1_000_000L
                    val layoutWindow = synchronized(this@BakedCastLiveSession) {
                        if (stopped) return@launch
                        if (published == 0L) publishedVideoStartUs = ready.video.first().ptsUs
                        published++
                        publishedDurationUs += ready.durationUs
                        val now = System.nanoTime()
                        val intervalMs = if (lastPublicationNs == 0L) 0L else (now - lastPublicationNs) / 1_000_000L
                        lastPublicationNs = now
                        if (!firstSegment.isCompleted && BakedCastStartupPolicy.ready(published, publishedDurationUs))
                            firstSegment.complete(Unit)
                        if (published <= 3L || published % 5L == 0L) Log.i("PitwallCast",
                            "BAKED_CAST_SEGMENT count=$published durationUs=${ready.durationUs} intervalMs=$intervalMs muxPublishMs=$muxMs muxNs=${phaseTiming.muxNs} publicationNs=${phaseTiming.publicationNs} diskWriteNs=${phaseTiming.diskWriteNs} ${health()} " +
                            "picture=${width}x$height feeds=$feeds audioFrames=${ready.audio.size} videoFrames=${ready.video.size} transport=HLS_AVC_AAC")
                        // A latched layout is evidence only after its exact
                        // encoded sample is in the advertised receiver stream.
                        val marker = targetUs?.takeIf { it <= ready.video.last().ptsUs }
                        val sourceRevision = attributionAtlas?.sourceRevision
                        val firstAttributedPts = if (marker != null && receiverRendering && sourceRevision != null)
                            ready.video.firstOrNull { it.ptsUs >= marker && it.ptsUs in sourceFrames }?.ptsUs
                        else null
                        val proof = if (receiverRendering && sourceRevision != null && sourceFrames.isNotEmpty()) {
                            val start = requireNotNull(publishedVideoStartUs)
                            val timed = ready.video.map { sample ->
                                val proof = sourceFrames[sample.ptsUs]
                                BakedSourceFrames.Sample(absoluteOriginMs * 1_000L + sample.ptsUs - start,
                                    proof?.ptsUs, proof?.windows.orEmpty())
                            }
                            BakedSourceFrames(sourceRevision,timed).takeIf { timed.count { it.sourcePtsUs != null } >= 2 }
                        } else null
                        if (proof != null) {
                            val start = requireNotNull(publishedVideoStartUs)
                            val first = ready.video.first { it.ptsUs in sourceFrames }.ptsUs
                            val end = ready.video.first().ptsUs + ready.durationUs
                            publishedMotion.record(CastMotionReceipt.BakedWindow(clockId,
                                absoluteOriginMs + (first - start) / 1_000L,
                                absoluteOriginMs + (end - start) / 1_000L, proof,
                                transportZeroUtcUs = absoluteOriginMs * 1_000L - start))
                        }
                        val layoutProof = proof?.takeIf { marker != null &&
                            ready.video.count { sample -> sample.ptsUs >= marker && sample.ptsUs in sourceFrames } >= 2 }
                        sourceFrames.keys.removeAll { it <= ready.video.last().ptsUs }
                        if (marker != null && layoutProof == null && !attributionProbeCarried && receiverRendering &&
                            sourceRevision != null && encodedWindows.isNotEmpty()) {
                            // A camera cut can land on the last encoded frame.
                            // Keep collecting through one more advertised GOP.
                            attributionProbeCarried = true
                            return@synchronized null
                        }
                        if (marker != null) {
                            targetUs = null
                            attributionProbeCarried = false
                        }
                        val target = if (layoutProof != null) firstAttributedPts else marker
                        target?.takeIf { receiverRendering && ready.video.any { sample -> sample.ptsUs == it } }?.let {
                            val startUs = requireNotNull(publishedVideoStartUs)
                            val targetUtc = absoluteOriginMs + (it - startUs + if (layoutProof == null) 999L else 0L) / 1000L
                            val endUtc = absoluteOriginMs + (ready.video.first().ptsUs + ready.durationUs - startUs) / 1000L
                            if (targetUtc < endUtc) CastMotionReceipt.BakedWindow(clockId,targetUtc,endUtc,layoutProof,
                                transportZeroUtcUs = absoluteOriginMs * 1_000L - startUs) else null
                        }
                    }
                    if (layoutWindow != null)
                        scope.launch(Dispatchers.Main.immediate) { onLayoutTarget?.invoke(layoutWindow) }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { fail("Baked Cast publication: ${error.javaClass.simpleName}",
            orderlyQuotaRefusal = error is BakedDiskQuotaException) }
    }

    private val audioJob: Job = scope.launch(Dispatchers.IO) {
        try {
            // The encoder establishes the programme origin exactly once.
            // Cancellation before anchoring retires the worker without a read.
            audioAnchored.await()
            var consecutiveFailures = 0
            while (true) {
                ensureActive()
                val request = synchronized(this@BakedCastLiveSession) {
                    if (stopped) return@launch
                    checkNotNull(audio).let {
                        val origin = Math.multiplyExact(sourceStartMs, 1000L)
                        val horizon = Math.addExact(origin, pending.latestVideoUs.coerceAtLeast(0) + 5_000_000L)
                        val limit = pending.audioEndLimitUs()
                        Triple(it, horizon, if (limit > Long.MAX_VALUE - origin) Long.MAX_VALUE else origin + limit)
                    }
                }
                // Fetch a short distance ahead of the captured picture, not the entire replay.
                val samples = try {
                    request.first.readUntil(request.second, request.third).also { consecutiveFailures = 0 }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    val backoff = BakedAudioRecovery.retryDelayMs(failure, consecutiveFailures)
                        ?: throw failure
                    consecutiveFailures++
                    Log.w("PitwallCast", "BAKED_AUDIO_RETRY attempt=$consecutiveFailures delayMs=$backoff")
                    delay(backoff)
                    continue
                }
                synchronized(this@BakedCastLiveSession) {
                    if (stopped) {
                        samples.forEach { it.bytes.fill(0) }
                        return@launch
                    }
                    try { pending.offerAudio(samples) }
                    catch (failure: Throwable) {
                        samples.forEach { it.bytes.fill(0) }
                        throw failure
                    }
                    if (pending.hasReady()) publishRequests.trySend(Unit)
                }
                delay(800)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { fail("Clear archive commentary: ${app.grandvisor.DiagnosticRedaction.redact(error.message ?: error.javaClass.simpleName)}") }
    }

    init {
        // readUntil is blocking IO. Cancel first; close its state only after that
        // worker really exits, never zero its initialization during a read.
        audioJob.invokeOnCompletion {
            val retired = synchronized(this) { audio.also { audio = null } }
            audioRetirementVerified = runCatching { retired?.close() }.isSuccess
            audioRetired.complete(audioRetirementVerified)
        }
    }

    @Synchronized fun setOutputSize(w: Int, h: Int, playbackPositionMs: Long) {
        require(w > 0 && h > 0 && playbackPositionMs >= 0)
        check(!stopped && audioJob.isActive && publisherJob.isActive && audio == null) { "Clear Cast output already anchored or closed" }
        val sourceStartUs = Math.multiplyExact(playbackPositionMs, 1_000L)
        width = w; height = h
        sourceStartMs = playbackPositionMs
        audio = BakedCastArchiveAudio(audioReader, audioSource, sourceStartUs, { nativeAudioPreference })
        audioAnchored.complete(Unit)
        Log.i("PitwallCast", "BAKED_CAST_SOURCE_CLOCK startMs=$sourceStartMs encoderPicture=${width}x$height")
    }

    // A baked layout cannot be changed inside an already delivered segment.
    // Track the first encoded sample of the new scene in the HLS programme clock.
    private var encodedScene: app.grandvisor.scene.VideoScene? = null
    private var encodedWindows = emptyMap<Int, String>()
    private data class SourceFrame(val ptsUs: Long, val windows: Map<Int, String>)
    private val sourceFrames = linkedMapOf<Long, SourceFrame>()
    private val publishedMotion = BakedPublishedMotion()
    private var targetUs: Long? = null
    private var attributionProbeCarried = false
    @Volatile internal var onLayoutTarget: ((CastMotionReceipt.BakedWindow) -> Unit)? = null

    /** Called by the sender after it publishes its installed clear camera binding. */
    @Synchronized internal fun publishAttributionAtlas(host: app.grandvisor.FeedPlayer) {
        val root = attributionGraph?.get() ?: return
        val archive = host.archiveSceneSession
        val next = host.installedArchiveAtlas?.takeIf {
            host.archiveVideoGraph === root && archive != null &&
                archive.adaptiveVideoEligible && !archive.observesProgressiveEgl &&
                it.ownsReplay(host,archive.sourceLabels) && it.encodedSlots == it.sourceLabels.size &&
                host.sceneCodecCorrelation.atlasFence.installedDescriptor() === it
        }
        if (attributionAtlas === next || stopped) return
        attributionAtlas = next
        // A delayed encoder output can have the old slot map, even when the
        // same codec and playback item carry the new camera.
        sourceFrames.clear()
        publishedMotion.clear()
        encodedScene = null
        encodedWindows = emptyMap()
        targetUs = null
        attributionProbeCarried = false
    }

    @Synchronized internal fun encodingScene(ptsUs: Long, draw: app.grandvisor.scene.BakedCastGpuCapture.DrawnAtlas?) {
        val model = draw?.scene
        if (model != encodedScene) {
            encodedScene = model
            val atlas = attributionAtlas
            encodedWindows = if (atlas != null && model != null && model.sourceRevision == atlas.sourceRevision)
                model.windows.mapNotNull { lane ->
                    val label = atlas.sourceLabels.getOrNull(lane.source) ?: return@mapNotNull null
                    if (lane.x >= 0f && lane.y >= 0f && lane.width > 0f && lane.height > 0f &&
                        lane.x + lane.width <= model.width && lane.y + lane.height <= model.height &&
                        model.windows.none { other -> other !== lane && other.z >= lane.z &&
                            other.x < lane.x + lane.width && lane.x < other.x + other.width &&
                            other.y < lane.y + lane.height && lane.y < other.y + other.height })
                        lane.id to label else null
                }.toMap()
            else emptyMap()
            targetUs = ptsUs.takeIf { model != null && publishedVideoStartUs != null && receiverRendering && !stopped }
            attributionProbeCarried = false
        }
        val sampled = draw?.sourcePtsUs ?: return
        if (!receiverRendering || stopped || encodedWindows.isEmpty()) return
        if (sourceFrames.size >= 384) sourceFrames.remove(sourceFrames.keys.first())
        sourceFrames[ptsUs] = SourceFrame(sampled, encodedWindows)
    }

    @Synchronized internal fun publishedMotionNear(positionMs: Long): CastMotionReceipt.BakedWindow? {
        if (!receiverRendering || stopped || positionMs !in 0L..604_800_000L) return null
        val atlas = attributionAtlas ?: return null
        return publishedMotion.near(absoluteOriginMs + positionMs,atlas.sourceRevision)
    }

    /** GL encoder callback: validate/transfer and signal only, never mux or publish. */
    fun videoSample(sample: BakedCastTransportStream.Sample) {
        try {
            synchronized(this) {
                if (stopped) { sample.bytes.fill(0); return }
                try { pending.offerVideo(sample) }
                catch (failure: Throwable) {
                    sample.bytes.fill(0)
                    throw failure
                }
                if (pending.hasReady()) publishRequests.trySend(Unit)
            }
        } catch (error: Exception) { fail("Scene Cast encoder: ${error.message ?: error.javaClass.simpleName}") }
    }

    suspend fun awaitPlayable() = firstSegment.await()

    /** A replacement must not overlap a blocked mux or commentary reader. */
    suspend fun awaitRetired(): Boolean {
        val audioDone = audioRetired.await()
        return publisherRetired.await() && audioDone
    }

    internal suspend fun awaitMediaRetirement(): Boolean = awaitRetired() && hls.awaitRetirement() && mediaRetirementVerified()

    fun captureFailed(reason: String) = fail("Visible scene capture: $reason", captureFailure = true)

    private var failureRetirement: Job? = null

    private fun fail(reason: String, captureFailure: Boolean = false, orderlyQuotaRefusal: Boolean = false) {
        val drain = synchronized(this) {
            if (stopped || (captureFailure && captureRetiring)) return
            stopped = true
            pending.clear()
            sourceFrames.clear()
            publishedMotion.clear()
            publishRequests.close()
            val canDrain = orderlyQuotaRefusal && playable
            if (!firstSegment.isCompleted) firstSegment.completeExceptionally(IllegalStateException(reason))
            canDrain
        }
        Log.w("PitwallCast", "BAKED_CAST_FAILURE ${reason.take(160)}")
        if (!drain) {
            close()
            onFailure(reason)
            return
        }
        // Only local disk quota refusal drains already authorized clear media.
        // Explicit stop/replacement cancels this grace owner.
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var notify = false
            try {
                publisherJob.join()
                hls.end()
                val hold = hls.terminalHoldMs()
                Log.i("PitwallCast", "BAKED_CAST_TERMINAL_DRAIN holdMs=$hold")
                delay(hold)
                notify = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { notify = true }
            finally {
                val stillOwned = synchronized(this@BakedCastLiveSession) { !closed }
                close()
                if (notify && stillOwned) onFailure(reason)
            }
        }
        val accepted = synchronized(this) {
            if (closed) false else { failureRetirement = task; true }
        }
        if (accepted) {
            audioJob.cancel()
            task.invokeOnCompletion { close() }
            task.start()
        } else task.cancel()
    }

    private var closed = false

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            stopped = true
            if (!firstSegment.isCompleted) firstSegment.cancel()
            pending.clear()
            sourceFrames.clear()
            publishedMotion.clear()
            publishRequests.close()
        }
        hls.revokeServing()
        failureRetirement?.cancel()
        audioJob.cancel()
        expiryJob.cancel()
        // Cancel first, then close after actual publisher retirement. Calling
        // synchronized HLS close on Main could wait for the complete mux.
        publisherJob.invokeOnCompletion {
            // A completion handler may run synchronously on Main when the
            // publisher is already finished. Relay/disk retirement stays on IO,
            // even during cancellation of the enclosing Activity scope.
            scope.launch(Dispatchers.IO + NonCancellable) {
                val retired = runCatching { hls.close() }.isSuccess
                publisherRetirementVerified = retired && synchronized(this@BakedCastLiveSession) { pending.bytesInFlight == 0L }
                publisherRetired.complete(publisherRetirementVerified)
            }
        }
        publisherJob.cancel()
    }
}

internal fun bakedPresentationSourcePositionMs(sourceStartMs: Long, firstKeyframeUs: Long, publishedUs: Long,
                                               hlsPositionMs: Long, minimumRunwayMs: Long): Long? {
    if (hlsPositionMs !in 0L..(publishedUs / 1_000L) || minimumRunwayMs < 0L) return null
    val positionUs = hlsPositionMs * 1_000L
    if (positionUs >= publishedUs || minimumRunwayMs > (publishedUs - positionUs) / 1_000L) return null
    return Math.addExact(sourceStartMs, Math.addExact(firstKeyframeUs, positionUs) / 1_000L)
}
