package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec

/** Bounded authorised reads only. Does not request keys or interpret licence endpoints. */
internal class CmafHttpReader(private val factory: DataSource.Factory, private val traceArchive: Boolean) {
    internal companion object {
        private const val MAX_EARLY_PROTECTED_UNIT_BYTES = 2 * 1024 * 1024
        private val observedBodies = ObservedMediaBodyHistory()
        internal fun exactProtectedRange(position: Long, length: Long, openedSize: Long,
                                         status: Int?, headers: Map<String, List<String>>): Boolean {
            if (position < 0 || length <= 0 || position > Long.MAX_VALUE - length ||
                openedSize != length || status != 206) return false
            fun header(name: String) = headers.entries.filter { it.key.equals(name, true) }.flatMap { it.value }
            if (header("Content-Encoding").any { !it.equals("identity", true) }) return false
            val range = header("Content-Range").singleOrNull() ?: return false
            val prefix = "bytes $position-${position + length - 1}/"
            return range.startsWith(prefix) && range.removePrefix(prefix).toLongOrNull()
                ?.let { it >= position + length } == true
        }
    }

    constructor(factory: DataSource.Factory) : this(factory, traceArchive = false)

    fun prioritizeProgramme() {
        when (factory) {
            is app.grandvisor.MediaOriginRecovery.Factory -> factory.prioritizeProgramme()
            is PickerArchiveAccess -> factory.prioritizeProgramme()
        }
    }

    internal class ReadCharge {
        private var bytes = 0L
        fun add(count: Int) { bytes = Math.addExact(bytes,count.toLong()); record() }
        fun remove(count: Int) { bytes -= count; check(bytes >= 0); record() }
        private fun record() = app.grandvisor.MediaMemoryAccounting.process.record(this,
            app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,bytes)
        fun transfer(owner: Any) {
            app.grandvisor.MediaMemoryAccounting.process.transfer(this,owner,
                app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,bytes)
            bytes=0
        }
        fun close() { bytes=0; record() }
    }
    class Response internal constructor(val uri: Uri, val bytes: ByteArray, val coalescedCopyBytes: Long,
                   val metadataTtlMs: Long, private val charge: ReadCharge?, internal val metadataExpiresAtMs: Long,
                   val metadataFreshness: ArchiveResponseFreshness.Outcome,
                   val snapshotUntilMs: Long = 0L,
                   // Separate local window for already inspected, unencrypted
                   // end-listed source samples. Never used for a playlist,
                   // authorization, init data, HTTP freshness or picker offer.
                   val clearMediaUntilMs: Long = 0L,
                   val diagnosticReadId: Long? = null,
                   /** A complete first moof/mdat was framed in a read which
                    * preceded more response bytes. No sample or decoder proof. */
                   internal val firstUnitBytesBeforeTail: Int? = null) {
        internal var observedRequest: Long? = null
        internal var observedBodyHistory: ObservedMediaBodyHistory.Result? = null
        internal fun closeCharge() { charge?.close() }
        internal fun transferCharge(owner: Any): Boolean {
            charge ?: return false
            charge.transfer(owner)
            return true
        }
    }

    fun read(uri: Uri, limit: Int, offset: Long = 0, length: Long = C.LENGTH_UNSET.toLong(),
             speculative: Boolean = false, cacheMetadata: Boolean = false,
             validateClearFraming:Boolean=false, progressive:ProgressiveReadObserver?=null,
             validateContainerFraming:Boolean=false,
             protectedPrefix:((ByteArray,Int)->Unit)?=null, trackClearMemory:Boolean=false,
             optionalReceipt: app.grandvisor.OptionalGroupReceipt? = null,
             recoveryPriority: app.grandvisor.OriginRecoveryPriority? = null, programmeSegmentGroup: Boolean = false,
             switchRead: app.grandvisor.A4SwitchTiming.Read? = null,
             clearFlight: ArchiveFragmentFlights.Publisher? = null,
             playbackReadCancelled: (() -> Boolean)? = null): Response {
        require(offset >= 0 && (length == C.LENGTH_UNSET.toLong() || length in 1..limit.toLong())) {
            "CMAF byte range is invalid or exceeds its capture limit"
        }
        return read(DataSpec.Builder().setUri(uri).setPosition(offset).setLength(length).build(), limit,
            speculative = speculative, cacheMetadata = cacheMetadata,
            validateClearFraming=validateClearFraming,progressive=progressive,
            validateContainerFraming=validateContainerFraming,protectedPrefix=protectedPrefix,trackClearMemory=trackClearMemory,
            optionalReceipt=optionalReceipt,recoveryPriority=recoveryPriority,programmeSegmentGroup=programmeSegmentGroup,
            switchRead=switchRead,clearFlight=clearFlight,playbackReadCancelled=playbackReadCancelled)
    }

    /** Independently owned transport bytes, before sample or decoder validation.
     * A consumer takes ownership once or closes the copy without exposing it. */
    internal class FramedProtectedCandidate internal constructor(
        private var bytes: ByteArray?, val exactBoundedRange: Boolean,
    ) : AutoCloseable {
        fun takeBytes(): ByteArray = checkNotNull(bytes).also { bytes = null }
        override fun close() {
            bytes?.fill(0)
            bytes = null
        }
    }

    /** Shared DASH/HLS path; don't reconstruct a DASH DataSpec and lose request flags. */
    fun read(spec: DataSpec, limit: Int, verifyEnd: Boolean = false, speculative: Boolean = false,
             cacheMetadata: Boolean = false,validateClearFraming:Boolean=false,
             progressive:ProgressiveReadObserver?=null,
             validateContainerFraming:Boolean=false,
             protectedPrefix:((ByteArray,Int)->Unit)?=null, trackClearMemory:Boolean=false,
             optionalReceipt: app.grandvisor.OptionalGroupReceipt? = null,
             recoveryPriority: app.grandvisor.OriginRecoveryPriority? = null, programmeSegmentGroup: Boolean = false,
             switchRead: app.grandvisor.A4SwitchTiming.Read? = null,
             clearFlight: ArchiveFragmentFlights.Publisher? = null,
             playbackReadCancelled: (() -> Boolean)? = null,
             onFramedProtectedUnit: ((FramedProtectedCandidate) -> Unit)? = null): Response {
        val uri = spec.uri
        val length = spec.length
        require(spec.position >= 0 && (length == C.LENGTH_UNSET.toLong() || length in 1..limit.toLong())) {
            "CMAF byte range is invalid or exceeds its capture limit"
        }
        require(limit > 0) { "CMAF capture budget must be positive" }
        require(onFramedProtectedUnit == null || validateContainerFraming && !validateClearFraming && verifyEnd) {
            "Early protected framing requires full-response verification"
        }
        val traceEpoch = if (traceArchive) HevcArchiveTrace.captureEpoch() else null
        val traceId = traceEpoch?.let { HevcArchiveTrace.nextId() }
        val startNs = if (traceId != null) System.nanoTime() else 0L
        var openedNs = 0L
        var firstBodyNs = 0L
        var lastBodyNs = 0L
        var copiedBytes = 0L
        var transferredBytes = 0L
        var prefixDrainUs = 0L
        var prefixInlineDrain = false
        var declaredBytes = -1L
        var exactUri: Boolean? = null
        var traceHeaders = ""
        var traceFreshness: ArchiveResponseFreshness.Outcome? = null
        val planRTrial=app.grandvisor.PlanRProduction.current
        if(validateClearFraming&&!speculative&&planRTrial!=null && !trackClearMemory)
            PlanRRangeReader.tryRead(factory,spec,limit,cacheMetadata,planRTrial)?.let{
                try{progressive?.decline()}catch(failure:Throwable){
                    it.bytes.fill(0);it.closeCharge();throw failure
                }
                HevcArchiveTrace.emit("READ_RANGE_AGGREGATE", traceEpoch) {
                    "id=$traceId position=${spec.position} requestedBytes=$length bytes=${it.bytes.size} " +
                        "copies=${it.coalescedCopyBytes} totalUs=${(System.nanoTime() - startNs) / 1000} " +
                        "freshness=${it.metadataFreshness}"
                }
                return it
            }
        val charge = if(trackClearMemory) ReadCharge() else null
        // Enroll every allocation before any callback, copy or parser can
        // throw. The final result is transferred only after other owners retire.
        val owned=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray,Boolean>())
        val asyncPrefix = if (progressive is AsyncClearPrefix && validateClearFraming &&
            !validateContainerFraming && protectedPrefix == null && planRTrial == null) ProgressiveHttpInput(progressive) else null
        var returned:ByteArray?=null
        var progressiveBorrow:ByteArray?=null
        var protectedBorrow:ByteArray?=null
        var declineAttempted=false
        fun allocate(size:Int):ByteArray {
            charge?.add(size)
            try { return ByteArray(size).also { check(owned.add(it)) } }
            catch (failure:Throwable) { charge?.remove(size); throw failure }
        }
        fun declare(bytes:ByteArray,exact:Boolean){
            if(progressive!=null){
                progressiveBorrow=bytes // Even a throwing callback may have retained it.
                if (asyncPrefix == null) progressive.declaredBuffer(bytes,exact) else asyncPrefix.declare(bytes,exact)
            }
        }
        fun offerProgressive(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
            if (asyncPrefix == null) progressive?.read(bytes, offset, count, arrivedAt)
            else asyncPrefix.read(bytes, offset, count, arrivedAt)
        }
        fun offerProtected(bytes:ByteArray,committed:Int){
            if(protectedPrefix!=null){
                protectedBorrow=bytes
                protectedPrefix.invoke(bytes,committed)
            }
        }
        fun declineProgressive(){
            if(progressive==null||declineAttempted)return
            declineAttempted=true
            if (asyncPrefix == null) progressive.decline() else asyncPrefix.decline()
            progressiveBorrow=null // Never clear on uncertain retirement.
        }
        fun free(bytes:ByteArray){
            if(bytes===progressiveBorrow||bytes===protectedBorrow){
                // The backing array itself is a weak accounting owner: its
                // charge follows the actual borrower's lifetime, without
                // prolonging it. No protected prefix retirement protocol
                // exists here; do not wipe potentially borrowed ciphertext.
                val kind=if(charge!=null||bytes===progressiveBorrow)
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
                    else app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE
                app.grandvisor.MediaMemoryAccounting.process.record(bytes,kind,bytes.size.toLong())
                charge?.remove(bytes.size)
            }else{
                bytes.fill(0)
                charge?.remove(bytes.size)
            }
        }
        fun release(bytes:ByteArray){ check(owned.remove(bytes));free(bytes) }
        val source = when (factory) {
            is app.grandvisor.MediaOriginRecovery.Factory ->
                factory.create(speculative, optionalReceipt, recoveryPriority, programmeSegmentGroup, playbackReadCancelled)
            is PickerArchiveAccess ->
                factory.create(speculative, optionalReceipt, recoveryPriority, programmeSegmentGroup, playbackReadCancelled)
            else -> factory.createDataSource()
        }
        var suffix:java.util.concurrent.Future<*>?=null
        val earlyIndex=validateClearFraming && (!speculative || progressive is CameraPrefixObserver) &&
            protectedPrefix==null &&
            !validateContainerFraming && progressive!=null && planRTrial==null
        var indexStarted=false
        var primary:Throwable?=null
        try {
            // Protected CMAF may use the same top-level extent validator.
            // Range experiments and progressive native clear rewriting stay
            // restricted to the explicitly clear, verified source path above.
            val validateFraming=validateClearFraming||validateContainerFraming
            val framing = if (validateFraming &&
                (earlyIndex || app.grandvisor.PlanRProduction.earlyInspection || onFramedProtectedUnit != null))
                CmafStreamingFraming(limit) else null
            var framedUnitOffered = false
            var verifiedBoundedRange = false
            fun eligibleFramedExtent(committed: Int): Int? =
                framing?.firstFramedMediaEnd?.takeIf {
                    onFramedProtectedUnit != null && !framedUnitOffered && it <= committed &&
                        it <= MAX_EARLY_PROTECTED_UNIT_BYTES && source.uri == uri
                }
            fun offerOwnedFramedUnit(bytes: ByteArray) {
                framedUnitOffered = true
                FramedProtectedCandidate(bytes, verifiedBoundedRange && source.uri == uri &&
                    bytes.size.toLong() == length).use(requireNotNull(onFramedProtectedUnit))
            }
            fun offerFramedProtectedUnit(bytes: ByteArray, committed: Int) {
                val extent = eligibleFramedExtent(committed) ?: return
                offerOwnedFramedUnit(bytes.copyOf(extent))
            }
            fun verifyDeferred(bytes:ByteArray,count:Int){
                if(!validateFraming||framing!=null)return
                try{
                    CmafStreamingFraming(limit).also{it.accept(bytes,0,count);it.finish()}
                }catch(error:IllegalArgumentException){throw PermanentCaptureException("Invalid complete clear CMAF framing")}
            }
            var framedBodyBytes = 0
            var firstUnitObservedAtBodyBytes: Int? = null
            fun observe(buffer:ByteArray,offset:Int,count:Int){
                switchRead?.received(count)
                if (traceId != null) {
                    lastBodyNs = System.nanoTime()
                    if (firstBodyNs == 0L) firstBodyNs = lastBodyNs
                    transferredBytes += count.toLong()
                }
                try {
                    framing?.let { parser ->
                        parser.accept(buffer, offset, count)
                        framedBodyBytes += count
                        if (firstUnitObservedAtBodyBytes == null && parser.firstFramedMediaEnd != null)
                            firstUnitObservedAtBodyBytes = framedBodyBytes
                    }
                } catch (_: IllegalArgumentException) {
                    throw PermanentCaptureException("Invalid CMAF framing")
                }
            }
            fun finishFraming(){
                try{framing?.finish()}
                catch(error:IllegalArgumentException){throw PermanentCaptureException("Truncated clear CMAF framing")}
            }
            val requestStart = if (cacheMetadata) android.os.SystemClock.elapsedRealtime() else 0L
            val historyNetwork = if (validateContainerFraming && traceEpoch != null)
                app.grandvisor.DefaultNetworkEpoch.snapshot().takeIf { it.known } else null
            val bodyHistory = if (historyNetwork != null && traceEpoch != null &&
                source is app.grandvisor.OriginRecoveryDataSource)
                observedBodies.opened(traceEpoch, historyNetwork.generation, uri.hashCode(), spec.position, length)
            else null
            val size = source.open(spec)
            if (asyncPrefix != null && switchRead != null && source is app.grandvisor.OriginRecoveryDataSource)
                source.noteSelectionReadOpened(switchRead)
            val responseHeaders = if (traceId != null || cacheMetadata || onFramedProtectedUnit != null)
                source.responseHeaders else emptyMap()
            if (onFramedProtectedUnit != null) {
                val status = (source as? app.grandvisor.PlanRHttpStatus)?.planRResponseCode()
                    ?: (source as? androidx.media3.datasource.HttpDataSource)?.responseCode
                verifiedBoundedRange = source.uri == uri && exactProtectedRange(spec.position, length, size, status, responseHeaders)
            }
            if (traceId != null) {
                openedNs = System.nanoTime()
                declaredBytes = size
                runCatching {
                    val status = (source as? app.grandvisor.PlanRHttpStatus)?.planRResponseCode()
                        ?: (source as? androidx.media3.datasource.HttpDataSource)?.responseCode
                    traceHeaders = HevcArchiveTrace.headers(responseHeaders, status?.takeIf { it > 0 })
                }
            }
            val freshnessStart = if (cacheMetadata) android.os.SystemClock.elapsedRealtime() else 0L
            val freshness = if (cacheMetadata) ArchiveResponseFreshness.evaluate(responseHeaders,
                responseDelayMs = freshnessStart - requestStart,
                boundRequestVariants = (source as? ArchiveRequestVariantEvidence)?.boundArchiveVariants().orEmpty())
            else null
            fun response(bytes: ByteArray, copied: Long = 0): Response {
                check(owned.contains(bytes))
                if (asyncPrefix != null) {
                    val waitStart = if (traceId != null) System.nanoTime() else 0L
                    prefixInlineDrain = asyncPrefix.finish()
                    if (traceId != null) prefixDrainUs = (System.nanoTime() - waitStart) / 1_000L
                }
                val finalUri = source.uri
                // A missing or redirected final URI is usable for this read only.
                val exact = finalUri == uri
                val lifetime = freshness?.ttlMs ?: 0L
                val expiry = if (exact && lifetime > 0) freshnessStart + lifetime else 0L
                val remaining = if (expiry > 0) (expiry - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0) else 0L
                val outcome = when {
                    cacheMetadata && !exact -> ArchiveResponseFreshness.Outcome.URI_MISMATCH
                    expiry > 0 && remaining == 0L -> ArchiveResponseFreshness.Outcome.EXPIRED
                    else -> freshness?.outcome ?: ArchiveResponseFreshness.Outcome.NOT_REQUESTED
                }
                // Separate from HTTP freshness. Only validated finite clear playback
                // may consume this local deadline. Never extend it on a cache hit.
                // A camera may be reused over 38 seconds after its first read.
                // Keep media and explicit HTTP lifetimes on their own limits.
                val snapshot = if (outcome == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)
                    freshnessStart + (if (validateClearFraming) 20_000L else FiniteArchiveMetadataReuse.REPLAY_METADATA_MS) else 0L
                if (traceId != null) {
                    copiedBytes = copied
                    exactUri = exact
                    traceFreshness = outcome
                }
                return Response(finalUri ?: uri, bytes, copied, remaining, charge, expiry, outcome, snapshot,
                    if (snapshot > 0L) freshnessStart + FiniteArchiveMetadataReuse.PLAYBACK_WINDOW_MS else 0L,
                    traceId, framing?.firstFramedMediaEnd?.takeIf {
                        firstUnitObservedAtBodyBytes?.let { observed -> observed < bytes.size } == true
                    })
                    .also {
                        if (traceArchive && copied == 0L && exact) {
                            it.observedRequest = when (source) {
                                is app.grandvisor.OriginRecoveryDataSource -> source.observedMediaRequest()
                                is app.grandvisor.PlanRMediaTransport.Source -> if ((verifyEnd || validateClearFraming) && traceEpoch != null &&
                                    traceEpoch == HevcArchiveTrace.captureEpoch() && source.completedDirectMediaRead())
                                    app.grandvisor.OriginRecoveryDataSource.nextObservedRequestId() else null
                                else -> null
                            }
                            if (it.observedRequest != null && historyNetwork == app.grandvisor.DefaultNetworkEpoch.snapshot() &&
                                traceEpoch == HevcArchiveTrace.captureEpoch()) it.observedBodyHistory = bodyHistory
                        }
                        returned = bytes
                    }
            }
            if (size > limit) throw PermanentCaptureException("CMAF response exceeds its capture limit")
            if(length!=C.LENGTH_UNSET.toLong()&&size>=0L&&size!=length)
                throw PermanentCaptureException("CMAF response does not match the requested byte range")
            // Media3 DataSource.open() reports the exact transfer length when
            // Content-Length or DataSpec range bounds are known. Avoid the
            // ByteArrayOutputStream growth + toByteArray full copy for every
            // large clear or CBCS CMAF segment. This buffer owns the response
            // until it passes to the authorized composition/cast consumer.
            // A bounded DataSpec range remains exact even if open reports
            // unknown size. Verify EOF as before, without coalescing chunks.
            val expectedSize = if (size >= 0L) size else length
            if (expectedSize >= 0L) {
                val exact = allocate(expectedSize.toInt())
                run {
                    // Only an exact, potentially shareable clear response
                    // may extend an existing join. No provisional mdat hints.
                    val flight = clearFlight?.takeIf {
                        validateClearFraming && !validateContainerFraming && protectedPrefix == null && source.uri == uri &&
                            (freshness?.outcome == ArchiveResponseFreshness.Outcome.FRESH ||
                                freshness?.outcome == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME)
                    }
                    flight?.declared(exact.size, System.nanoTime())
                    declare(exact, size >= 0L || length != C.LENGTH_UNSET.toLong())
                    var readAt = 0
                    while (readAt < exact.size) {
                        if (Thread.currentThread().isInterrupted) {
                            throw java.io.InterruptedIOException("CMAF read cancelled")
                        }
                        progressive?.beforeRead()
                        val count = source.read(exact, readAt, exact.size - readAt)
                        if (count <= 0) {
                            throw PermanentCaptureException(
                                "Known-length CMAF response was truncated or made no progress"
                            )
                        }
                        val arrivedAt=System.nanoTime()
                        observe(exact,readAt,count)
                        flight?.progress(readAt + count, arrivedAt)
                        offerProgressive(exact,readAt,count,arrivedAt)
                        readAt += count
                        if (earlyIndex && !indexStarted && progressive!=null) {
                            val end=framing?.declaredTerminalMdatExtent
                            if (end!=null && end>readAt) {
                                indexStarted=true
                                val evidence = PlanRRangeReader.suffixEvidence(spec, source, exact.size)
                                if (evidence != null) {
                                    val probe = { PlanRRangeReader.requestSuffix(factory, spec, evidence, exact.size, end, progressive) }
                                    if (asyncPrefix == null) suffix = probe() else asyncPrefix.afterPrefix(probe)
                                }
                            }
                        }
                        offerFramedProtectedUnit(exact, readAt)
                        offerProtected(exact,readAt)
                    }
                    finishFraming()
                    verifyDeferred(exact,exact.size)
                    if (length != C.LENGTH_UNSET.toLong() && exact.size.toLong() != length) {
                        throw PermanentCaptureException("HLS byte-range response was truncated")
                    }
                    if (verifyEnd || size < 0L) {
                        val probe = allocate(1)
                        try {
                            if (Thread.currentThread().isInterrupted)
                                throw java.io.InterruptedIOException("CMAF read cancelled")
                            if (source.read(probe, 0, 1) != C.RESULT_END_OF_INPUT)
                                throw PermanentCaptureException("Known-length CMAF response did not end at its declared size")
                        } finally { release(probe) }
                    }
                    return response(exact)
                }
            }
            // Unknown-length source: collect bounded chunks, then copy each
            // byte once into the final response. No repeated full-buffer growth
            // or duplicate ByteArrayOutputStream.toByteArray clone.
            // Do not decline a clear prefix merely because the transport is
            // chunked. The bounded top-level extent may identify its owner.
            val chunks = ArrayDeque<ByteArray>()
            var total = 0
            var eof = false
            var provisionalCopyBytes = 0L
            var attemptedDeclaredExtent = false
            run {
                while (!eof) {
                    // One-byte overflow probe even at an exact chunk/budget boundary.
                    val capacity = minOf(32 * 1024L, limit.toLong() - total + 1L).toInt()
                    val block = allocate(capacity)
                    var used = 0
                    while (used < block.size) {
                        if (Thread.currentThread().isInterrupted) {
                            throw java.io.InterruptedIOException("CMAF read cancelled")
                        }
                        val count = source.read(block, used, block.size - used)
                        if (count == C.RESULT_END_OF_INPUT) {
                            eof = true
                            break
                        }
                        if (count <= 0) {
                            throw PermanentCaptureException("CMAF data source made no progress")
                        }
                        if (count > limit - total) {
                            throw PermanentCaptureException("CMAF response exceeds its capture limit")
                        }
                        observe(block,used,count)
                        used += count
                        total += count
                        // The protected planner can work while the next read is
                        // blocked. Once framing identifies a bounded candidate,
                        // transfer this partial block instead of filling 32 KiB.
                        val extent = framing?.declaredTerminalMdatExtent
                        if (eligibleFramedExtent(total) != null) break
                        if (!attemptedDeclaredExtent && extent != null && extent <= limit &&
                            (protectedPrefix != null && extent > total ||
                                onFramedProtectedUnit != null && extent >= total && extent <= MAX_EARLY_PROTECTED_UNIT_BYTES)) break
                    }
                    val readyExtent = eligibleFramedExtent(total)
                    val hasFollowingBytes = readyExtent != null && framing?.declaredTerminalMdatExtent == null
                    if (used == 0) {
                        release(block)
                    } else if (!eof && hasFollowingBytes && used < block.size) {
                        val compact = allocate(used)
                        block.copyInto(compact, endIndex = used)
                        release(block)
                        chunks.add(compact)
                        provisionalCopyBytes += used.toLong()
                    } else {
                        chunks.add(block)
                    }
                    if (hasFollowingBytes && readyExtent != null) {
                        // The read also contained some following bytes. Copy
                        // only the first unit, then continue the original read.
                        val first = allocate(readyExtent)
                        var copied = 0
                        for (chunk in chunks) {
                            val count = minOf(chunk.size, readyExtent - copied)
                            chunk.copyInto(first, copied, 0, count)
                            copied += count
                            if (copied == readyExtent) break
                        }
                        check(copied == readyExtent)
                        check(owned.remove(first))
                        charge?.remove(first.size)
                        offerOwnedFramedUnit(first)
                    }
                    // Chunked HTTP can still carry a fully declared terminal
                    // CMAF mdat. Its bounded extent is sufficient to allocate
                    // a provisional exact owner, not to accept the response.
                    // Both clear and protected candidates need actual EOF
                    // plus their ordinary complete-fragment proof.
                    val extent=framing?.declaredTerminalMdatExtent
                    val borrowExtent = extent != null && extent > total && extent <= limit &&
                        (protectedPrefix != null || progressive != null && validateClearFraming)
                    val copyExtent = extent != null && extent in total..minOf(limit, MAX_EARLY_PROTECTED_UNIT_BYTES) &&
                        onFramedProtectedUnit != null
                    if (!eof && !attemptedDeclaredExtent && (borrowExtent || copyExtent)) {
                        checkNotNull(extent)
                        attemptedDeclaredExtent=true
                        val candidate=allocate(extent)
                        var copied=0
                        while(chunks.isNotEmpty()){
                            val chunk=chunks.removeFirst()
                            val amount=minOf(chunk.size,total-copied)
                            chunk.copyInto(candidate,copied,0,amount)
                            copied+=amount
                            release(chunk)
                        }
                        check(copied==total)
                        provisionalCopyBytes+=copied.toLong()
                        val arrivedAt=System.nanoTime()
                        declare(candidate,false)
                        offerProgressive(candidate,0,total,arrivedAt)
                        offerFramedProtectedUnit(candidate, total)
                        offerProtected(candidate,total)
                        while(total<candidate.size){
                            if(Thread.currentThread().isInterrupted)
                                throw java.io.InterruptedIOException("CMAF read cancelled")
                            progressive?.beforeRead()
                            val count=source.read(candidate,total,candidate.size-total)
                            if(count<=0||count>candidate.size-total)
                                throw PermanentCaptureException("Declared CMAF mdat was truncated or made no progress")
                            val readAt=System.nanoTime()
                            observe(candidate,total,count)
                            offerProgressive(candidate,total,count,readAt)
                            total+=count
                            offerFramedProtectedUnit(candidate, total)
                            offerProtected(candidate,total)
                        }
                        val probe=allocate(1)
                        var transferredProbe=false
                        try{
                            if(Thread.currentThread().isInterrupted)
                                throw java.io.InterruptedIOException("CMAF read cancelled")
                            val extra=source.read(probe,0,1)
                            if(extra==C.RESULT_END_OF_INPUT){
                                finishFraming()
                                verifyDeferred(candidate,candidate.size)
                                return response(candidate, provisionalCopyBytes)
                            }
                            if(extra!=1||total==limit)
                                throw PermanentCaptureException("CMAF response exceeds its capture limit or made no progress")
                            // Revoke the clear reader before the old owner can
                            // be wiped. No speculative result from a shorter
                            // candidate can reach the complete-input path.
                            declineProgressive()
                            // A trailing box is legal for the complete path.
                            // Keep every received byte. The later independent
                            // proof sees a different array identity, discards
                            // prefix candidates, and uses complete validation.
                            observe(probe,0,1)
                            chunks.add(candidate)
                            chunks.add(probe)
                            transferredProbe=true
                            total++
                        }finally{if(!transferredProbe)release(probe)}
                    }
                }
                finishFraming()
                if (length != C.LENGTH_UNSET.toLong() && total.toLong() != length) {
                    throw PermanentCaptureException("HLS byte-range response was truncated")
                }
                // Transfer ownership directly if the only chunk is already exact.
                // The final retirement step excludes the exact returned owner.
                if (chunks.size == 1 && chunks[0].size == total) {
                    verifyDeferred(chunks.single(),total)
                    return response(chunks.removeFirst(), provisionalCopyBytes)
                }
                val complete = allocate(total)
                var copied = 0
                for (chunk in chunks) {
                    val amount = minOf(chunk.size, total - copied)
                    chunk.copyInto(complete, destinationOffset = copied, endIndex = amount)
                    copied += amount
                }
                verifyDeferred(complete,total)
                return response(complete, provisionalCopyBytes + copied)
            }
        }catch(failure:Throwable){
            primary=failure
            throw failure
        }finally {
            suffix?.cancel(true)
            var cleanupFailure:Throwable?=null
            fun cleanup(step:()->Unit){
                try{step()}catch(failure:Throwable){
                    val first=primary?:cleanupFailure
                    if(first==null)cleanupFailure=failure else if(first!==failure)first.addSuppressed(failure)
                }
            }
            // A response may continue to be borrowed by the successful
            // progressive/protected consumer. Any failed/provisional clear
            // borrow must be declined before wiping or replacing it.
            val result=returned.takeIf{primary==null}
            if(result==null||progressiveBorrow!==result)cleanup(::declineProgressive)
            else asyncPrefix?.cancelSuffix()
            val iterator=owned.iterator()
            while(iterator.hasNext()){
                val bytes=iterator.next()
                if(bytes===result)continue
                iterator.remove()
                cleanup{free(bytes)}
            }
            if(result!=null&&cleanupFailure!=null){
                // A cleanup failure prevents the return; its response has
                // not transferred either. Attempt its retirement independently.
                cleanup(::declineProgressive)
                cleanup{release(result)}
            }
            if(result==null||cleanupFailure!=null)cleanup{charge?.close()}
            // The original DataSource close policy is best effort and must
            // never prevent any media owner from being retired.
            runCatching { source.close() }
            HevcArchiveTrace.emit("READ", traceEpoch) {
                val failure = primary ?: cleanupFailure
                val openUs = if (openedNs != 0L) (openedNs - startNs) / 1000 else -1
                val bodyUs = if (firstBodyNs != 0L) (firstBodyNs - startNs) / 1000 else -1
                val lastBodyUs = if (lastBodyNs != 0L) (lastBodyNs - startNs) / 1000 else -1
                "id=$traceId result=${failure?.javaClass?.simpleName ?: "OK"} position=${spec.position} " +
                    "requestedBytes=$length limit=$limit declaredBytes=$declaredBytes bytes=$transferredBytes " +
                    "copiedBytes=$copiedBytes openUs=$openUs firstBodyUs=$bodyUs lastBodyUs=$lastBodyUs totalUs=${(System.nanoTime() - startNs) / 1000} " +
                    "speculative=$speculative priority=$recoveryPriority programme=$programmeSegmentGroup " +
                    "progressive=${progressive != null} asyncPrefix=${asyncPrefix != null} prefixDrainUs=$prefixDrainUs " +
                    "prefixInlineDrain=$prefixInlineDrain exactUri=$exactUri freshness=$traceFreshness " +
                    "request{${HevcArchiveTrace.headers(spec.httpRequestHeaders.mapValues { listOf(it.value) })}} response{$traceHeaders}"
            }
            if (switchRead != null) {
                val bytes = result?.size?.takeIf { cleanupFailure == null }
                if (source is app.grandvisor.OriginRecoveryDataSource) source.finishSelectionRead(switchRead,bytes)
                else switchRead.finish(bytes)
            }
            if(primary==null)cleanupFailure?.let{throw it}
        }
    }
}
