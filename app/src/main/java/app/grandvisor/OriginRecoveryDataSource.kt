package app.grandvisor

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal class OriginTruncatedBodyException(val originKey:String) :
    EOFException("F1 media response ended before its declared byte count")

/** Only media GET/HEAD requests use this gate; license/authentication calls
 * continue using their original independent HttpDataSource. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object MediaOriginRecovery {
    // Count only actual upstream ownership. Cache hits and origin waiters
    // consume no transport capacity. The programme never waits on a candidate.
    internal val programmeReads = java.util.concurrent.atomic.AtomicInteger()
    internal val preparationReads = java.util.concurrent.atomic.AtomicInteger()
    private val programmeReleases = MutableStateFlow(0L)
    internal val programmeReleaseEvents = programmeReleases.asStateFlow()

    // StateFlow replays the latest edge on subscription. Checking the live
    // count on every emission also covers a refill that beat the waiting
    // dispatcher back to the looper. first() unregisters on return or cancel.
    // This is a wake-up only. Acquisition must still recheck all admission gates.
    internal suspend fun awaitProgrammeIdle() {
        programmeReleases.first { programmeReads.get() == 0 }
    }

    internal fun releaseRead(counter: java.util.concurrent.atomic.AtomicInteger) {
        if (counter.decrementAndGet() == 0 && counter === programmeReads)
            programmeReleases.update { it + 1L }
    }

    // An admitted preparation socket is already consuming one worker from
    // its own batch. Charge it only to other batches when resizing.
    val batchReads = ThreadLocal<java.util.concurrent.atomic.AtomicInteger?>()
    private val gate = OriginRecoveryGate()
    fun configure(context: Context?) {
        PlanRMediaTransport.configure(context)
        DefaultNetworkEpoch.configure(context)
    }
    fun networkChanged(observed:DefaultNetworkEpochReducer.Observation) {
        gate.networkChanged(OriginRecoveryGate.Observation(observed.sequence,observed.snapshot.generation))
        SharedOriginRetrySlots.process.networkChanged(observed.snapshot.generation,observed.sequence)
    }
    private fun observe(): OriginRecoveryGate.Observation {
        val observed = DefaultNetworkEpoch.observe()
        // Include unknown transitions as a distinct conservative generation.
        return OriginRecoveryGate.Observation(observed.sequence, observed.snapshot.generation)
    }
    internal class Factory(private val upstream: DataSource.Factory,
                           @Volatile private var priority:OriginRecoveryPriority = OriginRecoveryPriority.PROGRAMME) : DataSource.Factory {
        private val inheritedPriority = { priority }

        fun prioritizeProgramme() {
            if (priority != OriginRecoveryPriority.PROGRAMME) priority = OriginRecoveryPriority.PROGRAMME
        }

        override fun createDataSource(): DataSource = create(false)
        fun create(speculative: Boolean, receipt: OptionalGroupReceipt? = null,
                   recoveryPriority: OriginRecoveryPriority? = null, programmeSegmentGroup: Boolean = false,
                   playbackReadCancelled: (() -> Boolean)? = null): DataSource =
            OriginRecoveryDataSource(upstream.createDataSource(), gate, ::observe, speculative, receipt,
                priority = recoveryPriority ?: priority, nativeAdmission = true, programmeSegmentGroup = programmeSegmentGroup,
                priorityOnOpen = inheritedPriority.takeIf { recoveryPriority == null }, playbackReadCancelled = playbackReadCancelled)
    }
}

/** Admit on the actual request path, not on a retry timer. Hold a probe until
 * a body byte proves progress, or until the request closes or fails.
 * Delegate transfer listeners, URIs, headers, byte ranges and all DRM bytes
 * unchanged; no new network request, body buffer or decoder is introduced. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class OriginRecoveryDataSource(
    private val upstream: DataSource,
    private val gate: OriginRecoveryGate,
    private val observation: () -> OriginRecoveryGate.Observation,
    private val speculative: Boolean = false,
    private val optionalReceipt: OptionalGroupReceipt? = null,
    private val optionalSlots:SpeculativeRequestSlots=SpeculativeRequestSlots.process,
    priority:OriginRecoveryPriority=OriginRecoveryPriority.PROGRAMME,
    private val nativeAdmission:Boolean=false,
    private val programmeSegmentGroup: Boolean = false,
    private val priorityOnOpen: (() -> OriginRecoveryPriority)? = null,
    private val playbackReadCancelled: (() -> Boolean)? = null,
) : DataSource by upstream, PlanRHttpStatus, app.grandvisor.tiled.ArchiveRequestVariantEvidence {
    override fun boundArchiveVariants() =
        (upstream as? app.grandvisor.tiled.ArchiveRequestVariantEvidence)?.boundArchiveVariants().orEmpty()

    // Kotlin delegation does not forward the Java DataSource default getter.
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    private val initialPriority = priority
    private var priority = initialPriority
    override fun planRResponseCode():Int=(upstream as? PlanRHttpStatus)?.planRResponseCode()
        ?: (upstream as? HttpDataSource)?.responseCode ?: -1
    private var permit: OriginRecoveryGate.Permit? = null
    private var optionalLease:SpeculativeRequestSlots.Lease?=null
    private var batchRead: java.util.concurrent.atomic.AtomicInteger? = null
    private var activeReads: java.util.concurrent.atomic.AtomicInteger? = null
    private var competingAtOpen = 0
    private var reachable = false
    private var terminal:OriginRecoveryGate.Outcome?=null
    private var upstreamClosed=true
    private var probeStartedMs = 0L
    private var requestId=0L
    private var requestedAt=0L
    private var admittedAt=-1L
    private var upstreamAt=-1L
    private var headersAt=-1L
    private var firstBodyAt=-1L
    private var closeStartedAt=-1L
    private var requestOpenNs=0L
    private var upstreamInvocationNs=0L
    private var firstBodyDeliveredNs=0L
    private var failure:NetworkRetryBudget.Failure?=null
    private var bodyOrigin:String? = null
    private var remainingBodyBytes = C.LENGTH_UNSET.toLong()
    private var trace=false
    private fun now()=android.os.SystemClock.elapsedRealtime()
    private fun elapsed(at:Long)=if(at<0L)-1L else (at-requestedAt).coerceAtLeast(0L)
    // Keep the final attempt's request ID so the opaque A2 provider events
    // and the selection can be matched without storing an endpoint or token.
    internal fun observedMediaRequest(): Long? =
        requestId.takeIf { trace && bodyOrigin != null && firstBodyDeliveredNs > 0L && it > 0L }

    internal fun noteSelectionReadOpened(read: A4SwitchTiming.Read) {
        if (trace && bodyOrigin != null && upstreamInvocationNs > 0L) read.networkOpened(requestId)
    }

    internal fun finishSelectionRead(read: A4SwitchTiming.Read, bytes: Int?) {
        read.finish(bytes, requestId, elapsed(admittedAt), elapsed(upstreamAt),
            elapsed(headersAt), elapsed(firstBodyAt), elapsed(closeStartedAt),
            (upstream as? PlanRMediaTransport.Source)?.headerWaitNs(requestId),
            requestOpenNs, upstreamInvocationNs, firstBodyDeliveredNs)
    }

    private fun emit(event:String){
        if(!trace)return
        android.util.Log.i("PitwallPlayback","A2_MEDIA_REQUEST id=$requestId role=${if(speculative)"SPECULATIVE" else "MANDATORY"} event=$event failure=${failure?.name ?: "NONE"} wire=${if(upstreamAt<0L||failure==NetworkRetryBudget.Failure.NATIVE_ADMISSION)"NOT_OPENED" else "PROVIDER_EVIDENCE_REQUIRED"} startElapsedMs=$requestedAt admissionMs=${elapsed(admittedAt)} upstreamInvokedMs=${elapsed(upstreamAt)} openReturnedMs=${elapsed(headersAt)} firstBodyMs=${elapsed(firstBodyAt)} closeMs=${if(closeStartedAt<0L)-1L else (now()-closeStartedAt).coerceAtLeast(0L)} elapsedMs=${elapsed(now())} priority=$priority programmeAtOpen=$competingAtOpen probe=${permit?.probe}")
    }
    companion object {
        private val requestIds = AtomicLong()
        internal fun nextObservedRequestId(): Long = requestIds.incrementAndGet()
    }

    private fun origin(spec: DataSpec): String? {
        if (spec.httpMethod != DataSpec.HTTP_METHOD_GET && spec.httpMethod != DataSpec.HTTP_METHOD_HEAD) return null
        val uri = spec.uri
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
        return "$scheme://$host:$port"
    }

    private fun finish(outcome: OriginRecoveryGate.Outcome) {
        val owned = permit ?: return
        permit = null
        gate.complete(owned, outcome, observation())
    }

    private fun cancelled() = Thread.currentThread().isInterrupted || playbackReadCancelled?.invoke() == true

    private fun failed(error: Exception): Exception {
        val causes = generateSequence(error as Throwable) { it.cause }.take(16).toList()
        val overload=causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull { it.responseCode == 429 || it.responseCode == 503 }
        val owned=permit
        if(overload!=null&&owned!=null){
            val raw=overload.headerFields.entries.firstOrNull { it.key.equals("Retry-After",ignoreCase=true) }
                ?.value?.firstOrNull()
            val delay=raw?.trim()?.toLongOrNull()?.coerceIn(0L,300L)?.times(1000L)
                ?: raw?.let { runCatching {
                    java.time.ZonedDateTime.parse(it,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli()-System.currentTimeMillis()
                }.getOrNull() } ?: 1000L
            gate.overloaded(owned,delay,observation())
        }
        // An aborted picker body may surface as a socket reset. Do not
        // penalize the playing programme for our own cancelled warmup.
        val wasCancelled = (cancelled() || speculative && PickerReadCancellation.cancelled()) &&
            causes.none { it is HttpDataSource.InvalidResponseCodeException }
        val classified = if (wasCancelled) NetworkRetryBudget.Failure.CANCELLED else NetworkRetryBudget.classify(error)
        failure=classified
        val outcome = when {
            NetworkRetryBudget.isTransportFailure(classified) -> OriginRecoveryGate.Outcome.TRANSIENT_FAILURE
            // An explicit HTTP response proves reachability but retains its
            // original error and existing Media3 auth/fallback semantics.
            causes.any { it is HttpDataSource.InvalidResponseCodeException } -> OriginRecoveryGate.Outcome.REACHABLE
            else -> OriginRecoveryGate.Outcome.CANCELLED
        }
        terminal=outcome
        // A failed read does not prove that its socket has retired. Close
        // before releasing the elected recovery permit. Caller close is idempotent.
        val reported = if (wasCancelled && NetworkRetryBudget.classify(error) != NetworkRetryBudget.Failure.CANCELLED)
            InterruptedIOException("Playback media read cancelled").apply { initCause(error) } else error
        try { close() } catch(closeError:Exception){if(closeError!==reported)reported.addSuppressed(closeError)}
        return reported
    }

    override fun open(dataSpec: DataSpec): Long {
        check(permit == null && optionalLease == null && upstreamClosed) { "Media origin request not closed" }
        // Media3 can reuse a DataSource across chunks. Snapshot the current
        // factory role per open and keep it through retries and close.
        priority = priorityOnOpen?.invoke() ?: initialPriority
        try {
            return openOnce(dataSpec)
        } catch (error: Exception) {
            // The candidate has not exposed bytes and cannot replace the
            // programme yet. Replay only an idempotent authorized read, once,
            // after the failed socket and its admission permit have retired.
            if (priority != OriginRecoveryPriority.PREPARATION || speculative || origin(dataSpec) == null ||
                !upstreamClosed || permit != null || cancelled() ||
                PlanRProduction.current?.comparison != null || !NetworkRetryBudget.isTransient(error)) throw error
            return openOnce(dataSpec,NetworkRetryBudget.isTransportFailure(error))
        }
    }

    private fun openOnce(dataSpec: DataSpec, retryTransport:Boolean=false): Long {
        check(permit == null && optionalLease==null && upstreamClosed) { "Media origin request not closed" }
        reachable = false;terminal=null;upstreamClosed=true
        requestId=0L;trace=false;failure=null;competingAtOpen=0
        admittedAt=-1L;upstreamAt=-1L;headersAt=-1L;firstBodyAt=-1L;closeStartedAt=-1L
        requestOpenNs=0L;upstreamInvocationNs=0L;firstBodyDeliveredNs=0L
        val key=origin(dataSpec)
        bodyOrigin=key?.takeIf { dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET }
        remainingBodyBytes=C.LENGTH_UNSET.toLong()
        if (cancelled()) throw InterruptedIOException("Playback media read cancelled before admission")
        // Only authorized HTTP media GET/HEAD is included. All diagnostics
        // use opaque local IDs, never URLs, headers, or credentials.
        if(key!=null && DiagnosticLogs.recording){
            requestId=nextObservedRequestId()
            requestOpenNs=System.nanoTime()
            requestedAt=now()
            trace=true
        }
        try {
            if(key!=null){
                permit=gate.acquire(key,observation,speculative,nativeAdmission=nativeAdmission,priority=priority,
                    programmeSegmentGroup=programmeSegmentGroup,retryAfterTransportFailure=retryTransport,
                    cancelled=playbackReadCancelled)
                if(speculative)optionalLease=optionalSlots.reserve()?:throw OriginAdmissionException(
                    OriginAdmissionReason.SPECULATIVE_CAPACITY,"Speculative media admission capacity reached",key)
            }
            if(trace)admittedAt=now()
        }catch(error:Exception){
            failure=NetworkRetryBudget.classify(error)
            optionalLease?.let(optionalSlots::release);optionalLease=null
            finish(OriginRecoveryGate.Outcome.CANCELLED)
            emit("ADMISSION_REJECTED")
            trace=false
            throw error
        }
        if (permit?.probe == true) probeStartedMs = android.os.SystemClock.elapsedRealtime()
        try {
            competingAtOpen = MediaOriginRecovery.programmeReads.get()
            if (nativeAdmission && key != null && !speculative) {
                activeReads = if (priority == OriginRecoveryPriority.PROGRAMME)
                    MediaOriginRecovery.programmeReads else MediaOriginRecovery.preparationReads
                activeReads?.incrementAndGet()
                if (activeReads === MediaOriginRecovery.preparationReads) {
                    batchRead = MediaOriginRecovery.batchReads.get()
                    batchRead?.incrementAndGet()
                }
            }
            upstreamClosed=false
            if (trace) upstreamAt=now()
            val length = MediaRequestRole.withRole(if (speculative) PlanVRequestRole.SPECULATIVE else PlanVRequestRole.MANDATORY,
                if (speculative) optionalReceipt else null, requestId.takeIf{trace}) {
                if (trace) upstreamInvocationNs=System.nanoTime()
                upstream.open(dataSpec)
            }
            if(trace)headersAt=now()
            if (bodyOrigin != null) remainingBodyBytes=length
            if (length == 0L) reachable = true
            return length
        } catch (error: Exception) {
            throw failed(error)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        try {
            if (playbackReadCancelled?.invoke() == true) throw InterruptedIOException("Playback media read cancelled")
            val count = upstream.read(buffer, offset, length)
            // A cancelled edit may still receive bytes from an in-flight
            // provider read. Those bytes cannot finish a recovery probe.
            if (playbackReadCancelled?.invoke() == true) throw InterruptedIOException("Playback media read cancelled")
            if (count == C.RESULT_END_OF_INPUT && remainingBodyBytes > 0L)
                throw OriginTruncatedBodyException(checkNotNull(bodyOrigin))
            if (count > 0 && remainingBodyBytes >= 0L)
                remainingBodyBytes = (remainingBodyBytes-count).coerceAtLeast(0L)
            if (trace && count > 0 && firstBodyAt < 0L) {
                firstBodyDeliveredNs=System.nanoTime()
                firstBodyAt=now()
            }
            if (count > 0 || count == C.RESULT_END_OF_INPUT) reachable = true
            if (count > 0 && permit?.probe == true) permit = permit?.let { owned ->
                val next = gate.progressed(owned, observation())
                if (next.recoveryBodyObserved && DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlayback", "ORIGIN_RECOVERY_PROGRESS requestId=$requestId " +
                        "permitId=${owned.id} generation=${owned.generation} firstBodyBytes=$count " +
                        "bodyWaitMs=${(now() - probeStartedMs).coerceAtLeast(0L)}")
                next
            }
            return count
        } catch (error: Exception) {
            val origin = bodyOrigin
            // OkHttp can throw from read() before Media3 can report end of
            // input for a short body with a declared length.
            val failure = if (origin != null && remainingBodyBytes > 0 &&
                NetworkRetryBudget.classify(error) == NetworkRetryBudget.Failure.OTHER &&
                generateSequence(error as Throwable) { it.cause }.take(16).any {
                    it is EOFException || it is ProtocolException && it.message == "unexpected end of stream"
                }) OriginTruncatedBodyException(origin).apply { initCause(error) } else error
            throw failed(failure)
        }
    }

    override fun close() {
        if(upstreamClosed){finish(terminal?:OriginRecoveryGate.Outcome.CANCELLED);return}
        // A failed close leaves socket ownership unverified. Retain the permit
        // until a subsequent successful close or a real network generation
        // change; never let another elected probe overlap this one.
        if(trace)closeStartedAt=now()
        try { upstream.close() } catch(error:Exception){
            emit("CLOSE_UNCONFIRMED")
            throw error
        }
        upstreamClosed=true
        batchRead?.decrementAndGet()
        batchRead=null
        val ownedReads = activeReads
        activeReads=null
        if (ownedReads != null) MediaOriginRecovery.releaseRead(ownedReads)
        optionalLease?.let(optionalSlots::release);optionalLease=null
        // A provider can discover failure while retiring the body and then
        // swallow the exception. Preserve any more specific read/open result.
        if (failure == null) {
            failure = (upstream as? PlanRHttpStatus)?.planRProviderFailure()
            if (failure == NetworkRetryBudget.Failure.CANCELLED)
                terminal = OriginRecoveryGate.Outcome.CANCELLED
            else if (failure?.let(NetworkRetryBudget::isTransportFailure) == true)
                terminal = OriginRecoveryGate.Outcome.TRANSIENT_FAILURE
        }
        emit("CLOSED")
        trace=false
        finish(terminal?:if (reachable) OriginRecoveryGate.Outcome.REACHABLE else OriginRecoveryGate.Outcome.CANCELLED)
    }
}
