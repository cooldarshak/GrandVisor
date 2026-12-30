package app.grandvisor.tiled

import android.content.Context
import android.util.Log
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock

/**
 * One finite clear archive owns one optional native engine. The existing JVM
 * probe establishes the representation and can supply the first comparison; the first native fragment in
 * each generation must also match the JVM reference byte for byte. Thereafter
 * Rust produces the published bytes, with independent clear metadata checks.
 *
 * No native calls from the UI, no protected input or alternate DRM path.
 * State changes fence in-flight native results before archive publication.
 */
internal class NativeClearArchiveBridge(
    // Production shares only exact byte certificates. Independent correctness
    // fixtures can supply a fresh cache without mutating process-global state.
    private val certificates: ClearCompositionCertificates = ClearCompositionCertificates.process,
    private val requireNativeOutput: Boolean = false,
    private val openEngine: (Context, Int, Int) -> NativeStitchingEngine = { context, input, output ->
      NativeStitchingDeviceBudget.admit {
        val h = NativeStitchingDeviceBudget.sample(context) ?: throw MemoryAdmissionException(input, output)
        val b = if (h.lowMemory) null else
            NativeStitchingEngine.planClearAtlas(h.lowRam, h.available, h.threshold, h.jvmHeadroom, input, output)
        Log.i("GrandVisorSingleDecoder", "GB_CLEAR_MEMORY_ADMISSION input=$input output=$output " +
            "available=${h.available} threshold=${h.threshold} jvmHeadroom=${h.jvmHeadroom} " +
            "lowRam=${h.lowRam} lowMemory=${h.lowMemory} admitted=${b != null} " +
            "inputCapacity=${b?.inputBytes ?: 0} outputCapacity=${b?.outputBytes ?: 0} " +
            "arenaBytes=${b?.reservedBytes ?: 0} workspaceBytes=${b?.let { NativeStitchingEngine.atlasWorkspaceBytes(it.inputBytes, it.outputBytes) } ?: 0} " +
            "ceilingBytes=${b?.ceilingBytes ?: 0} " +
            "osSurplusBytes=${(h.available-h.threshold).coerceAtLeast(0)} " +
            "admissionReason=${if (h.lowMemory) "OS_LOW_MEMORY" else if (b == null) NativeStitchingEngine.clearAtlasRejection(h.lowRam,h.available,h.threshold,h.jvmHeadroom,input,output) else if (b.foregroundRecovery) "BOUNDED_FOREGROUND_RECOVERY" else "NORMAL"}")
        val admitted=b ?: throw MemoryAdmissionException(input, output)
        try {
            NativeStitchingEngine.open(admitted)
        } catch (failure: LinkageError) {
            Log.w("GrandVisorSingleDecoder", "GB_CLEAR_ENGINE_OPEN rejected=LIBRARY_OR_ABI type=${failure.javaClass.simpleName}")
            throw failure
        } catch (failure: NativeStitchingEngine.OpenException) {
            Log.w("GrandVisorSingleDecoder", "GB_CLEAR_ENGINE_OPEN rejected=NATIVE_OPEN code=${failure.code}")
            if (failure.code == NativeStitchingEngine.BACKPRESSURE)
                throw NativeClearArchiveJob.BackpressureException(input, output)
            throw failure
        } catch (failure: RuntimeException) {
            Log.w("GrandVisorSingleDecoder", "GB_CLEAR_ENGINE_OPEN rejected=NATIVE_OPEN type=${failure.javaClass.simpleName}")
            throw failure
        }
      }
    },
) : AutoCloseable {
    private class MemoryAdmissionException(val input: Int, val output: Int) :
        IllegalStateException("Clear atlas memory admission rejected")

    private data class RetryAdmission(val input: Int, val output: Int, val nextCheckMs: Long)

    private data class State(
        val epoch: Long = 0, val requested: Boolean = false, val context: Context? = null,
        val published: Boolean = false, val reason: String? = null, val closed: Boolean = false,
        val retryAdmission: RetryAdmission? = null,
    )
    data class Produced(val output: HevcClearCmafGridComposer.Output, val nativeEpoch: Long? = null,
                        val nativeMedia: NativeFragmentLease? = null,
                        val verifiedInitialization: CmafBoxInspector.Report? = null,
                        val verifiedFragments: List<CmafBoxInspector.FragmentMetadata>? = null,
                        val planRProof:app.grandvisor.PlanRProduction.Trial?=null,
                        val progressiveProof:Boolean=false,
                        val networkPictures:Int=0,
                        val networkOverlapMs:Long=0,
                        val nativeIndependent:Boolean=false, val stagedId:Long=0L)

    private val control = Any()
    @Volatile private var state = State()
    // Serialize one owner's transactions even when an empty owner yields
    // the process arena. Other sessions need not wait for its memory retry.
    private val productionTurn = ReentrantLock(true)
    private val work = ReentrantLock()
    // Accessed only under work, except immutable status in state.
    private var engine: NativeStitchingEngine? = null
    private var engineEpoch = -1L
    private var smallerJobs = 0
    private val rejectedMedia = NativeClearRecoveryPolicy()
    private var verifiedEpoch = -1L
    private var verifiedWindowCount = 0
    private var verifiedInits: List<ByteArray> = emptyList()
    private var verifiedGeometry: NativeClearArchiveJob.Geometry? = null
    private var verifiedRate: Pair<Int, Int>? = null
    private var verifiedTrack: Long = 0L
    private val progressiveReuse = ProgressiveReuseGate()
    private var verifiedInputBytes=0
    private var verifiedOutputBytes=0
    // A single exact initialization certificate avoids reparsing the same
    // output parameter sets for every fragment. Only committed parity and
    // independent validation can publish this entry; the media report is
    // still inspected for every fragment.
    private val outputInspection = ExactInitializationInspection<CmafBoxInspector.Report>()
    private val geometryCache = NativeClearGeometryCache()

    private fun clearProof() {
        progressiveReuse.reset()
        verifiedEpoch = -1
        verifiedWindowCount = 0
        verifiedInits.forEach { it.fill(0) }
        verifiedInits = emptyList()
        verifiedGeometry = null
        verifiedRate = null
        verifiedTrack = 0L
        verifiedInputBytes=0;verifiedOutputBytes=0
    }

    val requested: Boolean get() = state.requested
    val candidate: Boolean get() = state.context != null
    val decision: NativeStitchingSelection.Decision get() = state.let {
        val result = NativeStitchingSelection.resolve(it.requested, NativeStitchingSelection.Path.VERIFIED_CLEAR,
            it.published && it.context != null, it.reason)
        if (requireNativeOutput && result.actual != NativeStitchingSelection.Route.RUST)
            result.copy(requested = true, actual = NativeStitchingSelection.Route.NOT_PUBLISHED)
        else result
    }

    fun enable(context: Context) {
        synchronized(control) {
            val old = state
            if (old.closed || old.context != null) return
            state = State(old.epoch + 1, true, context.applicationContext)
        }
        logDecision()
    }

    fun disable(reason: String, requested: Boolean) {
        synchronized(control) {
            val old = state
            if (old.closed) return
            // Context-backed production is Rust-only. A preference or cast
            // route change cannot silently turn it into a reference session.
            if (requireNativeOutput) return
            state = State(old.epoch + 1, requested, reason = reason)
        }
        NativeStitchingEngine.capacity.recheckOwners()
        retireDisabled()
        logDecision()
    }

    fun invalidateForSeek() {
        synchronized(control) {
            val old = state
            if (old.context != null && !old.closed)
                state = old.copy(epoch = old.epoch + 1, published = false, retryAdmission = null, reason = null)
        }
        NativeStitchingEngine.capacity.recheckOwners()
    }

    /** Caller holds the archive cache lock also used by seek/retirement.
     * Fence the cache mutation itself, not just the preceding JNI read. */
    fun <T> publish(epoch: Long?, action: () -> T): T {
        if (epoch == null) {
            check(!requireNativeOutput) { "Rust-only bridge cannot publish a JVM result" }
            return action()
        }
        return synchronized(control) {
            checkCurrent(epoch)
            val result = action()
            state = state.copy(published = true, reason = null, retryAdmission = null)
            result
        }
    }

    private fun checkCurrent(epoch: Long) {
        val current = state
        if (current.closed || current.context == null || current.epoch != epoch ||
            Thread.currentThread().isInterrupted)
            throw InterruptedIOException("Native clear archive generation cancelled")
    }

    private fun openWithCapacity(context: Context, input: Int, output: Int, epoch: Long,
                                 retry: Boolean, deadlineNs: Long): NativeStitchingEngine {
        val signal = NativeStitchingEngine.capacity
        var retries = 0
        var firstRejection = 0L
        while (true) {
            checkCurrent(epoch)
            val seen = signal.version()
            try {
                return openEngine(context, input, output)
            } catch (failure: RuntimeException) {
                if (!retry || retries >= 3 || (failure !is MemoryAdmissionException &&
                        failure !is NativeClearArchiveJob.BackpressureException)) throw failure
                val remaining = deadlineNs - System.nanoTime()
                if (remaining <= 0) throw failure
                val before = System.nanoTime()
                if (retries == 0) firstRejection = before
                // A burst of small fragment releases must not consume every attempt.
                // Keep the last check at the original outer backoff boundary.
                val finalCheck = retries == 2
                val interval = if (finalCheck) 350_000_000L - (before - firstRejection)
                    else 50_000_000L shl retries
                val cap = minOf(remaining, interval.coerceAtLeast(0))
                check(engine == null && productionTurn.isHeldByCurrentThread && strictOwner?.get() === this)
                strictOwner = null
                val returned = yieldEmptyArena(strictWork, work) {
                    signal.awaitChange(seen, cap, !finalCheck) {
                        val snapshot = state
                        !snapshot.closed && snapshot.epoch == epoch
                    }
                }
                checkCurrent(epoch)
                if (deadlineNs - System.nanoTime() <= 0) throw failure
                claimStrictOwner()
                engine?.let { transferred ->
                    if (transferred.budget.inputBytes >= input && transferred.budget.outputBytes >= output) {
                        check(transferred.seek() > 0)
                        return transferred
                    }
                    closeOwned()
                }
                retries++
                Log.i("GrandVisorSingleDecoder", "S_NATIVE_ADMISSION_RETRY attempt=$retries returned=$returned waitNs=${System.nanoTime()-before}")
            }
        }
    }

    private fun logDecision() {
        Log.i("GrandVisorSingleDecoder", decision.diagnostic(NativeStitchingSelection.Path.VERIFIED_CLEAR))
    }

    /** Reuse only the exact already verified geometry of the current epoch.
     * No guessed first-fragment cadence or protected media enters this path. */
    fun beginNetworkProgressive(priorInitialization:ByteArray,sequence:Long,
                                productionLocal: Boolean = false):ProgressiveNetworkCapture?{
        val selectedProfile = app.grandvisor.PlanRProduction.current
        val trial = selectedProfile?.takeIf { it.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE }
        if (trial == null && (!productionLocal || selectedProfile != null)) return null
        if(!work.tryLock())return null
        try{
            val selected=state
            val context=selected.context?:return null
            val active=engine
            val geometry=verifiedGeometry?:return null
            val rate=verifiedRate?:return null
            if(selected.closed||verifiedEpoch!=selected.epoch||verifiedWindowCount!=1||verifiedInits.size<2||
                verifiedInits.sumOf{it.size.toLong()}+priorInitialization.size>NativeClearArchiveJob.MAX_PACKET)return null
            val inputLimit=active?.budget?.inputBytes?:minOf(NativeClearArchiveJob.MAX_PACKET,verifiedInputBytes+verifiedInputBytes/4)
            val outputLimit=(active?.budget?.outputBytes?:minOf(NativeClearArchiveJob.MAX_PACKET,verifiedOutputBytes+verifiedOutputBytes/4))-priorInitialization.size-8
            if(inputLimit<=0||outputLimit<=0)return null
            return ProgressiveNetworkCapture(context,selected.epoch,sequence,verifiedTrack,rate,geometry,
                verifiedInits.map{it.copyOf()},priorInitialization.copyOf(),inputLimit,outputLimit,trial,
                fullParentPreviouslyQualified = trial != null && progressiveReuse.previouslyQualified(trial, selected.epoch)){
                    state.let{!it.closed&&it.context!=null&&it.epoch==selected.epoch}&&app.grandvisor.PlanRProduction.current===selectedProfile
                }
        } finally {
            work.unlock()
            // A concurrent close can lose its tryLock during the snapshot.
            retireDisabled()
        }
    }

    /** First-group candidate from the offered source geometry and rate. It is
     * never accepted on those hints alone; actual timing and JVM parity decide. */
    fun beginColdNetworkProgressive(inits:List<ByteArray>,sequence:Long,rate:Pair<Int,Int>,
            geometry:NativeClearArchiveJob.Geometry,outputLimit:Int, productionLocal: Boolean = false):ProgressiveNetworkCapture?{
        val selectedProfile = app.grandvisor.PlanRProduction.current
        val trial = selectedProfile?.takeIf { it.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE }
        if (trial == null && (!productionLocal || selectedProfile != null)) return null
        val selected=state
        val context=selected.context?:return null
        if(selected.closed||outputLimit<=0||inits.size<2||inits.sumOf{it.size.toLong()}>NativeClearArchiveJob.MAX_PACKET)return null
        return ProgressiveNetworkCapture(context,selected.epoch,sequence,1L,rate,geometry,
            inits.map{it.copyOf()},ByteArray(0),NativeClearArchiveJob.MAX_PACKET,outputLimit,trial){
                state.let{!it.closed&&it.context!=null&&it.epoch==selected.epoch}&&app.grandvisor.PlanRProduction.current===selectedProfile
            }
    }

    fun compose(request: HevcClearCmafGridComposer.Request, expectedInit: ByteArray,
                foreground: Boolean, timeoutMs: Long, reference: () -> HevcClearCmafGridComposer.Output): Produced =
        compose(request, expectedInit, foreground, timeoutMs, false, reference)

    fun compose(request: HevcClearCmafGridComposer.Request, priorInitialization: ByteArray?,
                foreground: Boolean, timeoutMs: Long, retainNativeArchiveMedia: Boolean,
                reference: () -> HevcClearCmafGridComposer.Output): Produced =
        compose(request,priorInitialization,foreground,timeoutMs,retainNativeArchiveMedia,null,reference)

    fun compose(request: HevcClearCmafGridComposer.Request, priorInitialization: ByteArray?,
                foreground:Boolean,timeoutMs:Long,retainNativeArchiveMedia:Boolean,
                streamed:ProgressiveNetworkCapture.Result?,
                reference:()->HevcClearCmafGridComposer.Output):Produced{
        if (requireNativeOutput) return composeProduction(request, priorInitialization, foreground,
            timeoutMs, retainNativeArchiveMedia, streamed)
        return composeOnWorker(request, priorInitialization, foreground,
            timeoutMs, retainNativeArchiveMedia, streamed, reference)
    }

    /** The only production composition API. No JVM reference callback is
     * accepted or captured, even for cold admission, recovery or seek. */
    fun composeProduction(request: HevcClearCmafGridComposer.Request,
                          priorInitialization: ByteArray?, foreground: Boolean, timeoutMs: Long,
                          retainNativeArchiveMedia: Boolean,
                          streamed: ProgressiveNetworkCapture.Result? = null): Produced {
        check(requireNativeOutput) { "Production composition requires a strict Rust owner" }
        // The JNI registry admits ONE atlas engine process-wide. Transfer idle
        // engine ownership on workers; independent published fragment leases
        // stay valid and can continue feeding the old decoder.
        val queueStart = System.nanoTime()
        val epoch = state.epoch
        productionTurn.lockInterruptibly()
        try {
            strictWork.lockInterruptibly()
            try {
                val queueWaitNs = System.nanoTime() - queueStart
                checkCurrent(epoch)
                claimStrictOwner()
                return composeNativeOnly(request, priorInitialization, foreground, timeoutMs,
                    retainNativeArchiveMedia, streamed, queueWaitNs, queueStart, epoch)
            } finally { strictWork.unlock() }
        } finally { productionTurn.unlock() }
    }

    private fun claimStrictOwner() {
        val previous = strictOwner?.get()
        if (previous !== this) {
            previous?.detachEngineForReplacement()?.let { transferred ->
                // Reuse the already admitted arena across compatible
                // scene owners. JNI seek fences all old jobs/caches.
                // Do not lose an already detached engine if interrupted
                // between ownership transfer and acquisition of this lock.
                work.lock()
                try {
                    if (Thread.currentThread().isInterrupted || state.context == null ||
                        state.closed || engine != null) transferred.close()
                    else {
                        engine = transferred
                        engineEpoch = -1L
                        clearProof()
                        Log.i("GrandVisorSingleDecoder", "S_NATIVE_ENGINE_TRANSFER reused=true")
                    }
                } finally { work.unlock() }
            }
            strictOwner = java.lang.ref.WeakReference(this)
        }
    }

    /** Derive geometry from independently parsed source parameter sets; never
     * compose reference media just to discover a packet size or output grid. */
    private fun nativeGeometry(request: HevcClearCmafGridComposer.Request,
                               prior: ByteArray?): NativeClearArchiveJob.Geometry {
        val configurations = request.feeds.map { feed ->
            val track = requireNotNull(feed.validatedInitialization).tracks.single()
            requireClear(track)
            requireNotNull(track.hevcConfiguration)
        }
        val placements = request.cells.map { selection ->
            val cfg = configurations[selection.feedIndex]
            val sps = cfg.sps.single()
            val pps = cfg.pps.single()
            val cols = requireNotNull(pps.tileColumnWidthsInCtbs)
            val rows = requireNotNull(pps.tileRowHeightsInCtbs)
            require(selection.sourceTileIndex in 0 until cols.size * rows.size)
            val col = selection.sourceTileIndex % cols.size
            val row = selection.sourceTileIndex / cols.size
            val picture = HevcSourcePicture(HevcSourceFeedIdentity("feed-${selection.feedIndex}"),
                HevcSourcePictureGeometry.from(sps),
                HevcSourceParameterSets(cfg.vps.single(), sps, pps))
            HevcOutputCellPlacement(HevcSourceCellSelection(picture,
                cols.take(col).sum(), rows.take(row).sum(), cols[col], rows[row]),
                selection.outputColumn, selection.outputRow)
        }
        val validated = HevcOutputGridValidator.validate(request.outputGrid, placements)
        require(validated.compatible)
        val geometry = requireNotNull(validated.geometry)
        val filter = prior?.let {
            val report = outputInspection.find(it) ?: CmafBoxInspector.inspect(it)
            require(report.errors.isEmpty())
            val track = report.tracks.single()
            requireClear(track)
            requireNotNull(track.hevcConfiguration).pps.single().loopFilterAcrossTiles == true
        } ?: false
        return NativeClearArchiveJob.Geometry(geometry.codedWidth, geometry.codedHeight,
            geometry.tileColumnWidthsInCtbs, geometry.tileRowHeightsInCtbs, request.cells, filter,
            fullCodedCanvas = request.fullCodedCanvas)
    }

    /** Strict production path. The native worker independently validates the
     * HEVC coding tools, picture alignment, slice boundaries and seam policy.
     * Independently inspect every emitted CMAF sample and the exact installed
     * initialization before publication. Differential reference tests remain
     * off the production path. */
    private data class ValidatedNativeOutput(
        val report: CmafBoxInspector.Report,
        val fragments: List<CmafBoxInspector.FragmentMetadata>,
        val sps: HevcParameterSets.SpsMetadata,
        val samples: Int
    )

    private fun composeNativeOnly(request: HevcClearCmafGridComposer.Request, prior: ByteArray?,
                                  foreground: Boolean, timeoutMs: Long, retainMedia: Boolean,
                                  streamed: ProgressiveNetworkCapture.Result?, queueWaitNs: Long, started: Long, requestedEpoch: Long): Produced {
        val ownerQueueStarted = System.nanoTime()
        work.lockInterruptibly()
        val ownerQueueWaitNs = System.nanoTime() - ownerQueueStarted
        val selected = state
        var output: NativeClearArchiveJob.WindowOutput? = null
        var reason = "NATIVE_CLEAR_VALIDATION_REJECTED"
        try {
            checkCurrent(requestedEpoch)
            val context = requireNotNull(selected.context)
            val count = request.feeds.first().mediaFragments.size
            require(count in 1..NativeClearArchiveJob.MAX_WINDOW)
            val sourceValidationStart = System.nanoTime()
            val sourceReports = request.feeds.map { feed ->
                val init = requireNotNull(feed.validatedInitialization)
                require(init.errors.isEmpty())
                requireClear(init.tracks.single())
                val inspected = requireNotNull(feed.inspectedMedia)
                require(inspected.size == count && feed.mediaFragments.size == count)
                inspected.mapIndexed { index, inspection ->
                    val report = inspection.reportFor(feed.mediaFragments[index], init)
                    require(report.errors.isEmpty())
                    report.fragments.single().also { requireClear(it) }
                }
            }
            val sourceValidationNs = System.nanoTime() - sourceValidationStart
            val geometryStart = System.nanoTime()
            val geometryCpuStart = android.os.Debug.threadCpuTimeNanos()
            val previousHits = geometryCache.hits
            var layout = geometryCache.prepare(selected.epoch, request, prior) { nativeGeometry(request, prior) }
            val geometryCacheHit = geometryCache.hits != previousHits
            val geometryNs = System.nanoTime() - geometryStart
            val geometryCpuNs = (android.os.Debug.threadCpuTimeNanos() - geometryCpuStart).coerceAtLeast(0L)
            var geometry = layout.geometry
            val inits = request.feeds.map { it.initializationSegment }
            val media = request.feeds.map { it.mediaFragments }
            val inputSize = NativeClearArchiveJob.windowSize(layout, inits, media)
            val rate = request.frameRateNumerator to request.frameRateDenominator
            val trial = app.grandvisor.PlanRProduction.current
            // Qualify a completed network-prefix result against a separate
            // native worker, never against itself or JVM stitching. Reuse
            // only exact source owners after parity, with periodic rechecks.
            var progressive = streamed == null && inits.size > 1 &&
                trial?.profile == app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE && count == 1
            val cap = NativeClearArchiveJob.MAX_PACKET.toLong()
            // The actual native worker reports capacity exhaustion; growth
            // stays bounded by the original OS/heap/workspace admission gate.
            val learned = if (verifiedInputBytes > 0 && verifiedOutputBytes > 0 &&
                verifiedGeometry == geometry && verifiedRate == rate && verifiedTrack == request.outputTrackId &&
                verifiedInits.size == inits.size && verifiedInits.indices.all { verifiedInits[it].contentEquals(inits[it]) })
                (inputSize.toLong() * verifiedOutputBytes / verifiedInputBytes) + 128L * 1024 else 0L
            var required = minOf(cap, maxOf(256L * 1024, learned,
                inputSize.toLong() + inputSize / 4L + 128L * 1024)).toInt()
            if (engine != null && engineEpoch != selected.epoch) {
                check(requireNotNull(engine).seek() > 0)
                engineEpoch = selected.epoch
                clearProof()
            }
            val hardTimeout = if (retainMedia) maxOf(timeoutMs, MAX_ARCHIVE_WORKER_WAIT_MS) else timeoutMs
            val admissionDeadline = started + hardTimeout * 1_000_000L
            fun ensureEngine(bytes: Int) {
                val existing = engine?.budget
                if (existing != null && existing.inputBytes >= inputSize && existing.outputBytes >= bytes) return
                closeOwned()
                engine = openWithCapacity(context, inputSize, bytes, selected.epoch, true, admissionDeadline)
                engineEpoch = selected.epoch
            }
            var growth = 0
            var workerRetry = false
            var filterRetry = false
            val matchingStream = streamed != null && count == 1 && trial === streamed.trial &&
                streamed.epoch == selected.epoch && streamed.sequence == request.firstOutputSequenceNumber &&
                streamed.track == request.outputTrackId && streamed.rate == rate &&
                streamed.geometry == geometry && streamed.matchesSources(inits,media)
            val exactPrior = prior != null && verifiedEpoch == selected.epoch &&
                verifiedGeometry == geometry && verifiedRate == rate && verifiedTrack == request.outputTrackId &&
                verifiedWindowCount == count && verifiedInits.size == inits.size &&
                verifiedInits.indices.all { verifiedInits[it].contentEquals(inits[it]) }
            var outputValidationNs = 0L
            fun validateOutput(out: NativeClearArchiveJob.WindowOutput): ValidatedNativeOutput {
            val validatingSince = System.nanoTime()
            reason = "NATIVE_CLEAR_OUTPUT_VALIDATION"
            require(prior == null || out.initialization.contentEquals(prior)) {
                "Native composition changed its initialization within one media generation"
            }
            val report = outputInspection.find(out.initialization) ?: CmafBoxInspector.inspect(out.initialization)
            require(report.errors.isEmpty())
            val track = report.tracks.single()
            requireClear(track)
            require(track.trackId == request.outputTrackId)
            val cfg = requireNotNull(track.hevcConfiguration)
            val sps = cfg.sps.single()
            val pps = cfg.pps.single()
            require(sps.width == geometry.width && sps.height == geometry.height &&
                (!geometry.fullCodedCanvas || sps.displayWidth == sps.width && sps.displayHeight == sps.height) &&
                pps.tileColumnWidthsInCtbs == geometry.columns && pps.tileRowHeightsInCtbs == geometry.rows &&
                (pps.loopFilterAcrossTiles == true) == geometry.loopAcrossTiles)
            require(out.sizes.size == count)
            var samples = 0
            val fragments = (0 until count).map { index ->
                val inspected = out.inspect(index, report)
                require(inspected.errors.isEmpty())
                val fragment = inspected.fragments.single()
                requireClear(fragment)
                val source = sourceReports.first()[index]
                require(fragment.trackId == request.outputTrackId && fragment.timescale == source.timescale &&
                    fragment.baseDecodeTimeTicks == source.baseDecodeTimeTicks &&
                    fragment.totalDurationTicks == source.totalDurationTicks &&
                    fragment.sampleCount == source.sampleCount &&
                    fragment.sampleTimings.size == fragment.sampleCount &&
                    source.sampleTimings.size == source.sampleCount &&
                    fragment.sampleTimings.indices.all { timingIndex ->
                        val a = fragment.sampleTimings[timingIndex]
                        val b = source.sampleTimings[timingIndex]
                        a.decodeTimeTicks == b.decodeTimeTicks && a.presentationTimeTicks == b.presentationTimeTicks &&
                            a.durationTicks == b.durationTicks && a.compositionOffsetTicks == b.compositionOffsetTicks &&
                            a.sampleFlags == b.sampleFlags && (a.sampleSizeBytes ?: 0) > 0
                    })
                samples = Math.addExact(samples, fragment.sampleCount)
                fragment
            }
            checkCurrent(selected.epoch)
            outputValidationNs += System.nanoTime() - validatingSince
            return ValidatedNativeOutput(report, fragments, sps, samples)
            }

            // Production indexed edits have no reader for partial output.
            // A completed Rust reconstruction must bind all source owners,
            // geometry and timing. Never relax the diagnostic parity gate.
            val indexed = matchingStream && trial == null && streamed?.indexed == true &&
                foreground && retainMedia && (prior == null || exactPrior)
            val overlap = streamed != null && streamed.earlyPictures > 0 && streamed.overlapMs > 0L
            var reusedParent = indexed || (matchingStream && overlap && trial != null &&
                progressiveReuse.allows(trial,selected.epoch,exactPrior))
            if (reusedParent) {
                checkCurrent(selected.epoch)
                // finish() already reparsed the complete native sources and
                // proved every staged sample extent. The common independent
                // CMAF inspection below still validates all output metadata.
                output = checkNotNull(streamed).takeWindow()
            }
            // On a progressive validation failure, discard the candidate and
            // recover once from the same already-fetched source arrays through
            // the ordinary Rust worker. No network re-fetch or JVM reference.
            var validatedReuse: ValidatedNativeOutput? = null
            var progressiveRejected = false
            if (reusedParent) {
                try {
                    validatedReuse = validateOutput(requireNotNull(output))
                } catch (cancelled: java.io.InterruptedIOException) {
                    throw cancelled
                } catch (cancelled: java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (failure: RuntimeException) {
                    checkCurrent(selected.epoch)
                    try { output?.wipe() } finally { output = null }
                    progressiveReuse.reset()
                    reusedParent = false
                    progressiveRejected = true
                    progressive = false
                    trial?.progressiveDeclined("OWNED_PREFIX_VALIDATION_RETRY_COMPLETE_RUST")
                    Log.w("GrandVisorSingleDecoder",
                        "S_NATIVE_PROGRESSIVE_RECOVERY sameSources=true jvmPublished=false", failure)
                }
            }
            while (output == null) {
                checkCurrent(selected.epoch)
                reason = "NATIVE_CLEAR_MEMORY_OR_ENGINE_ADMISSION"
                ensureEngine(required)
                val active = requireNotNull(engine)
                reason = "NATIVE_CLEAR_WORKER_REJECTED"
                val parts = NativeClearArchiveJob.encodeParts(request.outputTrackId,
                    request.firstOutputSequenceNumber, rate.first, rate.second,
                    geometry, inits, media, progressive, layout)
                try {
                    // Admission, arena transfer and all retries spend the same worker budget.
                    val left = workerRemainingMs(started, System.nanoTime(), hardTimeout)
                    if (left == 0L) throw NativeClearArchiveJob.DeadlineException()
                    output = NativeClearArchiveJob.executeWindow(active, parts, count,
                        foreground, left, context.takeIf { retainMedia }) { checkCurrent(selected.epoch) }
                    break
                } catch (failure: NativeClearArchiveJob.OutputCapacityException) {
                    reason = "NATIVE_CLEAR_OUTPUT_PACKET_LIMIT"
                    val old = active.budget.outputBytes.toLong()
                    if (growth >= 2 || old >= cap) throw failure
                    growth++
                    // A 25% retry twice can still miss a valid <=32 MiB
                    // fragment. The last attempt may reach the packet ceiling,
                    // but always passes the same device/arena admission.
                    required = if (growth == 2) cap.toInt()
                        else minOf(cap, old + maxOf(old / 2, 256L * 1024)).toInt()
                    closeOwned()
                } catch (failure: NativeClearArchiveJob.MediaRejectedException) {
                    if (progressive) {
                        progressive = false
                        trial?.progressiveDeclined("COMPLETE_PREFIX_REJECTED")
                    } else if (prior == null && !filterRetry && !geometry.loopAcrossTiles) {
                        // Native rejects the wrong seam flag; only the native
                        // exact seam/slice validation can admit the alternate.
                        filterRetry = true
                        geometry = geometry.copy(loopAcrossTiles = true)
                        layout = NativeClearArchiveJob.PreparedLayout.create(geometry, inits.size)
                    } else throw failure
                    closeOwned()
                } catch (failure: RuntimeException) {
                    if (workerRetry || workerRemainingMs(started, System.nanoTime(), hardTimeout) == 0L ||
                        (failure !is NativeClearArchiveJob.DeadlineException &&
                            failure !is NativeClearArchiveJob.BackpressureException)) throw failure
                    workerRetry = true
                    closeOwned()
                }
            }
            val out = requireNotNull(output)
            val validated = validatedReuse ?: validateOutput(out)
            val report = validated.report
            val fragments = validated.fragments
            val sps = validated.sps
            val samples = validated.samples
            var parityCompareNs = 0L
            var parityCompareRan = false
            val networkMatch = !reusedParent && matchingStream && streamed != null &&
                streamed.geometry == geometry && streamed.earlyPictures > 0 && streamed.overlapMs > 0L && run {
                    parityCompareRan = true
                    val compareStarted = System.nanoTime()
                    try { streamed.matchesNative(out.initialization, out) }
                    finally { parityCompareNs = (System.nanoTime() - compareStarted).coerceAtLeast(0L) }
                }
            if (streamed != null && !networkMatch && !reusedParent && !progressiveRejected)
                trial?.progressiveDeclined("NATIVE_COMPLETE_REFERENCE_MISMATCH")
            // Both routes require full source and independent output proof.
            // Direct reuse is not an exact comparison for this fragment and
            // neither route proves pre-EOF playback.
            val actual = 8L + out.initialization.size + out.sizes.sumOf { it.toLong() + if (count > 1) 4L else 0L }
            outputInspection.remember(out.initialization, report)
            val sameGeometry = verifiedEpoch == selected.epoch && verifiedGeometry == geometry &&
                verifiedRate == rate && verifiedTrack == request.outputTrackId &&
                verifiedWindowCount == count && verifiedInits.size == inits.size &&
                verifiedInits.indices.all { verifiedInits[it].contentEquals(inits[it]) }
            if (!sameGeometry) {
                clearProof()
                verifiedInits = inits.map { it.copyOf() }
                verifiedGeometry = geometry
                verifiedRate = rate
                verifiedTrack = request.outputTrackId
                verifiedWindowCount = count
                verifiedEpoch = selected.epoch
            }
            verifiedInputBytes = inputSize
            verifiedOutputBytes = actual.toInt()
            if (reusedParent && trial != null) progressiveReuse.direct()
            else if (streamed != null && trial != null) progressiveReuse.compared(trial,selected.epoch,networkMatch)
            else progressiveReuse.reset()
            val reusedProgressive = reusedParent && overlap
            val delivery = indexedDeliveryLabel(indexed && reusedParent, overlap)
            val prefix = networkMatch || reusedProgressive
            val statsEngine = engine.takeUnless { reusedParent }
            val stats = statsEngine?.copyStats()
            Log.i("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_FRAGMENT generation=${selected.epoch} " +
                "nativeInputBytes=${stats?.nativeInputBytes ?: -1} nativeOutputBytes=${stats?.nativeOutputBytes ?: -1} " +
                "javaInputBytes=${stats?.javaInputBytes ?: -1} javaOutputBytes=${stats?.javaOutputBytes ?: -1} " +
                "arenaReservedBytes=${statsEngine?.budget?.reservedBytes ?: -1} arenaPayloadBytes=${statsEngine?.allocatedPayloadBytes() ?: -1} " +
                "inputDelivery=$delivery progressivePacket=$progressive referenceCompared=false exactCertificate=false " +
                "proof=INDEPENDENT_NATIVE_VALIDATION networkPrefixExact=$networkMatch networkPrefixReused=$reusedProgressive " +
                "exactParityCompareUs=${parityCompareNs/1000} exactParityCompareRan=$parityCompareRan " +
                "earlyPictures=${if(prefix) streamed?.earlyPictures else 0} " +
                "overlapMs=${if(prefix) streamed?.overlapMs else 0L} earlyPlayback=false " +
                "sequence=${request.firstOutputSequenceNumber} " +
                "inputBytes=$inputSize outputBytes=${out.sizes.sumOf { it.toLong() }} fragments=$count " +
                "geometryCacheHit=$geometryCacheHit geometryCacheHits=${geometryCache.hits} geometryBuilds=${geometryCache.builds} " +
                "geometryUs=${geometryNs/1000} geometryCpuUs=${geometryCpuNs/1000} queueWaitUs=${queueWaitNs/1000} ownerQueueWaitUs=${ownerQueueWaitNs/1000} foreground=$foreground " +
                "sourceValidationUs=${sourceValidationNs/1000} outputValidationUs=${outputValidationNs/1000} " +
                "submitUs=${out.submitNs/1000} waitUs=${out.waitNs/1000} readUs=${out.readNs/1000} waitCalls=${out.waitCalls} waitTimeouts=${out.waitTimeouts} " +
                "wallMs=${(System.nanoTime()-started)/1_000_000L} capacityRetries=$growth storage=${if (out.nativeMedia != null) "NATIVE_FRAGMENT" else "HEAP"}")
            val result = HevcClearCmafGridComposer.Output(out.initialization, out.media,
                sps.width, sps.height, sps.displayWidth, sps.displayHeight, samples, count, emptyList())
            output = null
            return Produced(result, selected.epoch, out.nativeMedia, report, fragments,
                planRProof=trial, progressiveProof=progressive || networkMatch || reusedProgressive,
                networkPictures=if(prefix) checkNotNull(streamed).earlyPictures else 0,
                networkOverlapMs=if(prefix) checkNotNull(streamed).overlapMs else 0L,
                nativeIndependent=true, stagedId=if (reusedParent) checkNotNull(streamed).stagedId else 0L)
        } catch (cancelled: InterruptedException) {
            closeOwned()
            throw cancelled
        } catch (cancelled: InterruptedIOException) {
            closeOwned()
            throw cancelled
        } catch (failure: RuntimeException) {
            closeOwned()
            synchronized(control) {
                if (state.epoch == selected.epoch && !state.closed)
                    state = state.copy(published = false, reason = reason, retryAdmission = null)
            }
            Log.w("GrandVisorSingleDecoder", "S_NATIVE_OUTPUT_BLOCKED reason=$reason jvmPublished=false", failure)
            throw NativeClearCompositionException(reason, failure)
        } catch (failure: LinkageError) {
            closeOwned()
            synchronized(control) {
                if (state.epoch == selected.epoch && !state.closed)
                    state = state.copy(published = false, reason = "NATIVE_CLEAR_LIBRARY_UNAVAILABLE")
            }
            throw java.io.IOException("Rust library unavailable", failure)
        } finally {
            try { output?.wipe() } finally {
                work.unlock()
                retireDisabled()
            }
        }
    }

    private fun detachEngineForReplacement(): NativeStitchingEngine? {
        work.lockInterruptibly()
        try {
            val transferable = engine
            engine = null
            engineEpoch = -1L
            smallerJobs = 0
            clearProof()
            geometryCache.clear()
            outputInspection.clear()
            return transferable
        } finally { work.unlock() }
    }

    private fun composeOnWorker(request: HevcClearCmafGridComposer.Request, priorInitialization: ByteArray?,
                                foreground: Boolean, timeoutMs: Long, retainNativeArchiveMedia: Boolean,
                                streamed: ProgressiveNetworkCapture.Result?,
                                reference: () -> HevcClearCmafGridComposer.Output): Produced {
        check(!requireNativeOutput) { "Reference worker is fixture-only" }
        work.lockInterruptibly()
        // Re-read after acquiring the producer lock: another request may have
        // deferred admission while this one was waiting on the same archive.
        val selected = state
        val planRTrial=app.grandvisor.PlanRProduction.current
        val strictReference=planRTrial?.profile==app.grandvisor.PlanRProductionProfile.FULL_RUST_PROOF||planRTrial?.profile==app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE
        if (selected.context == null) {
            work.unlock()
            // A concurrent disable may have lost its tryLock while this
            // caller was taking the JVM-only path. Complete retirement
            // before starting unrelated reference work.
            retireDisabled()
            if (requireNativeOutput) throw java.io.IOException("Rust composition unavailable: no admitted native owner")
            return Produced(reference())
        }
        var baseline: HevcClearCmafGridComposer.Output? = null
        var computingReference = false
        var nativeOutput: NativeClearArchiveJob.WindowOutput? = null
        var reason = "NATIVE_CLEAR_VALIDATION_REJECTED"
        fun referenceOutput(): HevcClearCmafGridComposer.Output {
            baseline?.let { return it }
            computingReference = true
            val started = System.nanoTime()
            val out = reference()
            computingReference = false
            baseline = out
            Log.i("GrandVisorSingleDecoder", "GB_CLEAR_REFERENCE generation=${selected.epoch} " +
                "wallMs=${(System.nanoTime() - started) / 1_000_000L} parseMs=${out.parseMs} " +
                "rewriteMs=${out.rewriteMs} packageMs=${out.packageMs} " +
                "parseCpuMs=${out.parseCpuMs} rewriteCpuMs=${out.rewriteCpuMs} packageCpuMs=${out.packageCpuMs}")
            return out
        }
        fun fallback(failureReason: String): Produced {
            checkCurrent(selected.epoch)
            synchronized(control) {
                checkCurrent(selected.epoch)
                state = if (requireNativeOutput)
                    state.copy(published = false, reason = failureReason, retryAdmission = null)
                else state.copy(context = null, published = false, reason = failureReason, retryAdmission = null)
            }
            logDecision()
            // Retire and join the failed native owner before computing JVM
            // fallback. Do not retain its arena or run both stitchers live.
            try { closeOwned() }
            catch (_: RuntimeException) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            catch (_: LinkageError) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            if (requireNativeOutput) {
                Log.w("GrandVisorSingleDecoder", "S_NATIVE_OUTPUT_BLOCKED reason=$failureReason generation=${selected.epoch} jvmPublished=false")
                throw java.io.IOException("Rust composition unavailable: $failureReason")
            }
            // Explicit legacy/test callers retain independent reference delivery.
            val result = referenceOutput()
            baseline = null
            return Produced(result)
        }
        fun deferAdmission(input: Int, output: Int, reason: String = "NATIVE_CLEAR_MEMORY_ADMISSION_DEFERRED") {
            synchronized(control) {
                checkCurrent(selected.epoch)
                state = state.copy(published = false, reason = reason,
                    retryAdmission = RetryAdmission(input, output,
                        android.os.SystemClock.elapsedRealtime() + ADMISSION_RECHECK_MS))
            }
        }
        try {
            checkCurrent(selected.epoch)
            // Do not resubmit the exact failed sequence. A different fragment
            // can independently re-prove native output after a media-only rejection.
            if(retainNativeArchiveMedia && rejectedMedia.skip(selected.epoch,request.firstOutputSequenceNumber)) {
                if (requireNativeOutput) return fallback("NATIVE_CLEAR_PREVIOUS_MEDIA_REJECTED")
                val result=referenceOutput()
                // Revisited rejected fragments obey the original installed-init fence.
                require(priorInitialization==null||result.initializationSegment.contentEquals(priorInitialization)){
                    "Previously rejected native fragment changed installed initialization"
                }
                checkCurrent(selected.epoch)
                baseline=null
                return Produced(result)
            }
            // A denied device budget is not a syntax or byte-parity failure.
            // Poll on the existing producer only, with no extra thread, engine,
            // or reference probe until the same planner admits the rejected size.
            selected.retryAdmission?.takeUnless { requireNativeOutput }?.let { retry ->
                if (android.os.SystemClock.elapsedRealtime() < retry.nextCheckMs) {
                    val result = referenceOutput()
                    checkCurrent(selected.epoch)
                    baseline = null
                    return Produced(result)
                }
                val h = NativeStitchingDeviceBudget.sample(requireNotNull(selected.context))
                val admitted = h != null && !h.lowMemory &&
                    NativeStitchingEngine.planClearAtlas(h.lowRam, h.available, h.threshold,
                        h.jvmHeadroom, retry.input, retry.output) != null
                if (!admitted) {
                    deferAdmission(retry.input, retry.output)
                    val result = referenceOutput()
                    checkCurrent(selected.epoch)
                    baseline = null
                    return Produced(result)
                }
                Log.i("GrandVisorSingleDecoder", "GB_CLEAR_MEMORY_ADMISSION_RECHECK admitted=true input=${retry.input} output=${retry.output}")
            }
            val count = request.feeds.first().mediaFragments.size
            require(count in 1..NativeClearArchiveJob.MAX_WINDOW)
            val sources = request.feeds.map { feed ->
                val initReport = requireNotNull(feed.validatedInitialization)
                require(initReport.errors.isEmpty())
                val track = initReport.tracks.single()
                requireClear(track)
                val media = feed.mediaFragments
                val inspected = requireNotNull(feed.inspectedMedia)
                require(media.size == count && inspected.size == count)
                var end: Long? = null
                val fragments = media.mapIndexed { index, bytes ->
                    val report = inspected[index].reportFor(bytes, initReport)
                    require(report.errors.isEmpty())
                    val fragment = report.fragments.single()
                    requireClear(fragment)
                    require(fragment.trackId == track.trackId && fragment.timescale == track.timescale)
                    val start = requireNotNull(fragment.baseDecodeTimeTicks)
                    require(end == null || end == start)
                    end = Math.addExact(start, requireNotNull(fragment.totalDurationTicks))
                    fragment
                }
                media to fragments
            }
            // Only a previously byte-matched exact request can reuse the
            // initialization/size certificate. New source bytes still require
            // the independent JVM composer, even at identical quality/layout.
            val proofKey by lazy { ClearCompositionCertificates.key(request) }
            val certificate by lazy { if(strictReference)null else certificates.find(proofKey) }
            val expectedInit = priorInitialization ?: certificate?.initialization()
                ?: referenceOutput().initializationSegment
            var usedCertificate = false
            val outputReport = outputInspection.find(expectedInit) ?: CmafBoxInspector.inspect(expectedInit)
            require(outputReport.errors.isEmpty())
            val track = outputReport.tracks.single()
            requireClear(track)
            val cfg = requireNotNull(track.hevcConfiguration)
            require(cfg.nalLengthSize == request.feeds.first().validatedInitialization!!.tracks.single().hevcConfiguration!!.nalLengthSize)
            val sps = cfg.sps.single()
            val pps = cfg.pps.single()
            val geometry = NativeClearArchiveJob.Geometry(sps.width, sps.height,
                requireNotNull(pps.tileColumnWidthsInCtbs), requireNotNull(pps.tileRowHeightsInCtbs), request.cells,
                loopAcrossTiles = pps.loopFilterAcrossTiles == true, fullCodedCanvas = request.fullCodedCanvas)
            require(geometry.columns.size == request.outputGrid.columns && geometry.rows.size == request.outputGrid.rows)
            val inits = request.feeds.map { it.initializationSegment }
            val media = sources.map { it.first }
            val inputSize = try {
                NativeClearArchiveJob.windowSize(geometry, inits, media)
            } catch (failure: IllegalArgumentException) {
                if (failure.message == "Native clear packet exceeds bound") reason = "NATIVE_CLEAR_INPUT_PACKET_LIMIT"
                throw failure
            }
            val generationChanged = engine != null && engineEpoch != selected.epoch
            if (generationChanged) {
                check(requireNotNull(engine).seek() > 0)
                engineEpoch = selected.epoch
                clearProof()
            }
            val rate = request.frameRateNumerator to request.frameRateDenominator
            val proofMatches = verifiedEpoch == selected.epoch && verifiedWindowCount == count &&
                verifiedGeometry == geometry && verifiedRate == rate && verifiedTrack == request.outputTrackId &&
                verifiedInits.size == inits.size &&
                verifiedInits.indices.all { verifiedInits[it].contentEquals(inits[it]) }
            var needReference = strictReference || engine == null || !proofMatches ||
                inputSize > requireNotNull(engine).budget.inputBytes
            fun referenceSize(): Int {
                val cached = certificate?.takeIf { it.matchesInitialization(expectedInit) }
                if (baseline == null && cached != null) {
                    checkCurrent(selected.epoch)
                    usedCertificate = true
                    return cached.requiredBytes
                }
                val ref = referenceOutput()
                checkCurrent(selected.epoch)
                require(ref.initializationSegment.contentEquals(expectedInit))
                require(ref.mediaFragments.size == count)
                val required = 8L + expectedInit.size + ref.mediaFragments.sumOf {
                    it.size.toLong() + if (count > 1) 4L else 0L
                }
                if (required !in 1..NativeClearArchiveJob.MAX_PACKET.toLong()) {
                    reason = "NATIVE_CLEAR_OUTPUT_PACKET_LIMIT"
                    throw IllegalArgumentException("Required native output $required exceeds bounded packet ${NativeClearArchiveJob.MAX_PACKET}")
                }
                return required.toInt()
            }
            val admissionDeadline = System.nanoTime() +
                timeoutMs.coerceIn(0L, MAX_ARCHIVE_WORKER_WAIT_MS) * 1_000_000L
            fun openSized(required: Int) {
                closeOwned()
                checkCurrent(selected.epoch)
                reason = "NATIVE_CLEAR_MEMORY_OR_ENGINE_ADMISSION"
                engine = openWithCapacity(requireNotNull(selected.context), inputSize, required,
                    selected.epoch, requireNativeOutput, admissionDeadline)
                engineEpoch = selected.epoch
                clearProof()
            }
            val progressive=planRTrial?.profile==app.grandvisor.PlanRProductionProfile.PROGRESSIVE_NATIVE&&count==1
            val streamMatches=progressive&&streamed!=null&&streamed.trial===planRTrial&&
                streamed.epoch==selected.epoch&&streamed.sequence==request.firstOutputSequenceNumber&&
                streamed.track==request.outputTrackId&&streamed.geometry==geometry&&streamed.rate==rate&&
                streamed.matches(expectedInit,referenceOutput().mediaFragments.single())
            if(progressive&&streamed!=null&&!streamMatches)planRTrial?.progressiveDeclined("NETWORK_REFERENCE_MISMATCH")
            if (needReference&&!streamMatches) {
                // Retire undersized native storage before asking the reference
                // composer for the exact size or sampling new headroom.
                if (engine != null && inputSize > requireNotNull(engine).budget.inputBytes) closeOwned()
                val required = referenceSize()
                val existing = engine?.budget
                val shrink = generationChanged && smallerJobs >= 8 && existing != null &&
                    inputSize <= existing.inputBytes / 2 && required <= existing.outputBytes / 2
                if (existing == null || required > existing.outputBytes || shrink) openSized(required)
            }
            reason = "NATIVE_CLEAR_WORKER_REJECTED"
            var progressivePacket=progressive
            fun encodeNative()=NativeClearArchiveJob.encodeParts(request.outputTrackId,request.firstOutputSequenceNumber,
                request.frameRateNumerator,request.frameRateDenominator,geometry,inits,media,progressive=progressivePacket)
            var encoded=if(streamMatches)null else encodeNative()
            val started = System.nanoTime()
            var active = engine
            // A media pacing target is not a permanent capability failure.
            // On a typed deadline, retire/join the old engine, establish exact
            // reference sizing and retry once within the existing 5s hard cap.
            // Other native failures and every validation failure remain strict.
            // Preserve the original demand deadline in the measurement. In
            // finite clear archive delivery, a late fragment is still valid:
            // do not discard a correctly composed fragment merely because
            // a loaded 32-bit TV/emulator missed its playback pacing target.
            val hardTimeout = if (retainNativeArchiveMedia) maxOf(timeoutMs, MAX_ARCHIVE_WORKER_WAIT_MS) else timeoutMs
            var effectiveTimeout = hardTimeout
            var deadlineRetried = false
            var capacityRetried = false
            val out = if(streamMatches){
                // The fixture/reference path also adopts the already verified
                // native owner; it must not resurrect the retired heap API.
                checkNotNull(streamed).takeWindow()
            } else run {
                while (true) {
                    checkCurrent(selected.epoch)
                    try {
                        return@run NativeClearArchiveJob.executeWindow(requireNotNull(active), requireNotNull(encoded), count, foreground,
                            effectiveTimeout, selected.context.takeIf { retainNativeArchiveMedia }) { checkCurrent(selected.epoch) }
                    } catch (rejected:NativeClearArchiveJob.MediaRejectedException){
                        // A strict prefix parser can reject an otherwise valid
                        // complete CMAF entity (e.g. trailing clear metadata).
                        // Retry the ordinary Rust compositor once, with a fresh
                        // worker and exact JVM parity, not a relaxed prefix gate.
                        if(!progressivePacket)throw rejected
                        progressivePacket=false
                        planRTrial?.progressiveDeclined("COMPLETE_PREFIX_REJECTED")
                        closeOwned()
                        checkCurrent(selected.epoch)
                        needReference=true
                        openSized(referenceSize())
                        active=requireNotNull(engine)
                        encoded=encodeNative()
                        effectiveTimeout=hardTimeout
                        Log.w("GrandVisorSingleDecoder","GB_CLEAR_PROGRESSIVE_RETRY_COMPLETE generation=${selected.epoch} sequence=${request.firstOutputSequenceNumber}")
                    } catch (deadline: NativeClearArchiveJob.DeadlineException) {
                        Log.w("GrandVisorSingleDecoder", "GB_CLEAR_WORKER_DEADLINE generation=${selected.epoch} " +
                            "timeoutMs=$effectiveTimeout retried=$deadlineRetried foreground=$foreground")
                        if (deadlineRetried || !retainNativeArchiveMedia) {
                            reason = "NATIVE_CLEAR_WORKER_DEADLINE"
                            throw deadline
                        }
                        deadlineRetried = true
                        closeOwned()
                        checkCurrent(selected.epoch)
                        needReference = true
                        openSized(referenceSize())
                        active = requireNotNull(engine)
                        effectiveTimeout = hardTimeout
                        reason = "NATIVE_CLEAR_WORKER_REJECTED"
                    } catch (capacity: NativeClearArchiveJob.OutputCapacityException) {
                        if (capacityRetried) throw capacity
                        capacityRetried = true
                        val priorCapacity = requireNotNull(active).budget.outputBytes
                        closeOwned()
                        checkCurrent(selected.epoch)
                        needReference = true
                        val required = referenceSize()
                        require(required > priorCapacity) { "Native output capacity disagrees with reference" }
                        openSized(required)
                        active = requireNotNull(engine)
                        val remaining = hardTimeout - (System.nanoTime() - started) / 1_000_000L
                        reason = "NATIVE_CLEAR_WORKER_REJECTED"
                        if (remaining <= 0 && !retainNativeArchiveMedia) throw NativeClearArchiveJob.DeadlineException()
                        effectiveTimeout = if (retainNativeArchiveMedia) hardTimeout else remaining
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("Native clear retry loop ended")
            }
            nativeOutput = out
            val validationStarted = System.nanoTime()
            reason = "NATIVE_CLEAR_PARITY_MISMATCH"
            require(out.initialization.contentEquals(expectedInit))
            if (usedCertificate) {
                val cached = requireNotNull(certificate)
                val digests = out.nativeMedia?.let { listOf(it.sha256()) }
                    ?: out.media.map { ClearCompositionCertificates.digest(it) }
                require(cached.matchesInitialization(out.initialization) && digests == cached.mediaDigests)
                Log.i("GrandVisorSingleDecoder", "GB_CLEAR_EXACT_CERTIFICATE_MATCH generation=${selected.epoch} bytes=${out.sizes.sumOf { it.toLong() }}")
            }
            baseline?.let {
                val proofStarted = System.nanoTime()
                require(out.initialization.contentEquals(it.initializationSegment) &&
                    out.matches(it.mediaFragments))
                Log.i("GrandVisorSingleDecoder", "GB_CLEAR_REFERENCE_MATCH generation=${selected.epoch} " +
                    "wallMs=${(System.nanoTime() - proofStarted) / 1_000_000L} bytes=${out.sizes.sumOf { size -> size.toLong() }}")
            }
            // Independently verify every output sample's timing and flags.
            // Sizes change by design when tiles are composed.
            reason = "NATIVE_CLEAR_OUTPUT_VALIDATION"
            require(out.sizes.size == count)
            var sampleCount = 0
            val verifiedFragments = ArrayList<CmafBoxInspector.FragmentMetadata>(count)
            out.sizes.indices.forEach { index ->
                val report = out.inspect(index, outputReport)
                require(report.errors.isEmpty())
                val fragment = report.fragments.single()
                requireClear(fragment)
                val first = sources.first().second[index]
                require(fragment.trackId == request.outputTrackId && fragment.timescale == first.timescale &&
                    fragment.baseDecodeTimeTicks == first.baseDecodeTimeTicks &&
                    fragment.sampleCount == first.sampleCount && fragment.totalDurationTicks == first.totalDurationTicks &&
                    fragment.sampleTimings.zip(first.sampleTimings).all { (a, b) ->
                        a.decodeTimeTicks == b.decodeTimeTicks && a.presentationTimeTicks == b.presentationTimeTicks &&
                            a.durationTicks == b.durationTicks && a.compositionOffsetTicks == b.compositionOffsetTicks &&
                            a.sampleFlags == b.sampleFlags && (a.sampleSizeBytes ?: 0) > 0
                    })
                sampleCount = Math.addExact(sampleCount, fragment.sampleCount)
                verifiedFragments.add(fragment)
            }
            checkCurrent(selected.epoch)
            val actualOutput = 8L + out.initialization.size + out.sizes.sumOf { it.toLong() + if (count > 1) 4L else 0L }
            if(streamMatches){
                Log.i("GrandVisorSingleDecoder","GB_CLEAR_NATIVE_FRAGMENT generation=${selected.epoch} progressivePacket=true inputDelivery=NETWORK_PREFIX referenceCompared=true exactCertificate=false sequence=${request.firstOutputSequenceNumber} inputBytes=$inputSize outputBytes=${out.sizes.sumOf{it.toLong()}} fragments=$count storage=${if(out.nativeMedia!=null) "NATIVE_FRAGMENT" else "HEAP"} earlyPictures=${streamed?.earlyPictures?:0} overlapMs=${streamed?.overlapMs?:0L}")
            }else{
                val statsEngine=requireNotNull(active)
                val statsEncoded=requireNotNull(encoded)
            smallerJobs = if (statsEncoded.size <= statsEngine.budget.inputBytes / 2 && actualOutput <= statsEngine.budget.outputBytes / 2)
                (smallerJobs + 1).coerceAtMost(8) else 0
            val stats = statsEngine.copyStats()
            Log.i("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_FRAGMENT generation=${selected.epoch} " +
                "progressivePacket=$progressivePacket inputDelivery=${if(streamMatches) "NETWORK_PREFIX" else "COMPLETE_DOWNLOAD"} referenceCompared=${baseline != null} exactCertificate=$usedCertificate sequence=${request.firstOutputSequenceNumber} deadlineMs=$timeoutMs hardDeadlineMs=$hardTimeout deadlineRetried=$deadlineRetried wallMs=${(System.nanoTime() - started) / 1_000_000L} " +
                "inputBytes=${statsEncoded.size} outputBytes=${out.sizes.sumOf { it.toLong() }} fragments=$count javaInputBytes=${stats.javaInputBytes} " +
                "nativeInputBytes=${stats.nativeInputBytes} nativeOutputBytes=${stats.nativeOutputBytes} " +
                "storage=${if (out.nativeMedia != null) "NATIVE_FRAGMENT" else "HEAP"} javaOutputBytes=${stats.javaOutputBytes} rejectedSubmits=${stats.rejectedSubmits} compactAtlas=${statsEngine.budget.compactAtlas} " +
                "arenaReservedBytes=${statsEngine.budget.reservedBytes} arenaPayloadBytes=${statsEngine.allocatedPayloadBytes()} " +
                "submitUs=${out.submitNs / 1000L} waitUs=${out.waitNs / 1000L} readUs=${out.readNs / 1000L} " +
                "validateUs=${(System.nanoTime() - validationStarted) / 1000L}")
            }
            // Record only AFTER byte parity and independent clear/timing
            // validation; never certify a rejected or speculative result.
            baseline?.let { certificates.remember(proofKey, it.initializationSegment, it.mediaFragments) }
            outputInspection.remember(expectedInit, outputReport)
            rejectedMedia.accepted(selected.epoch,request.firstOutputSequenceNumber)
            if (needReference) {
                clearProof()
                verifiedInits = inits.map { it.copyOf() }
                verifiedGeometry = geometry
                verifiedRate = rate
                verifiedTrack = request.outputTrackId
                verifiedEpoch = selected.epoch
                verifiedWindowCount = count
                verifiedInputBytes=inputSize
                verifiedOutputBytes=actualOutput.toInt()
            }
            val result = HevcClearCmafGridComposer.Output(out.initialization, out.media,
                sps.width, sps.height, sps.displayWidth, sps.displayHeight, sampleCount, count, emptyList())
            nativeOutput = null // transfer only exact, independently verified clear output
            return Produced(result, selected.epoch, out.nativeMedia, outputReport, verifiedFragments,
                planRTrial?.takeIf{baseline!=null},progressivePacket,
                if(streamMatches)checkNotNull(streamed).earlyPictures else 0,
                if(streamMatches)checkNotNull(streamed).overlapMs else 0L)
        } catch (cancelled: InterruptedException) {
            clearProof()
            throw cancelled
        } catch (cancelled: InterruptedIOException) {
            clearProof()
            throw cancelled
        } catch (error: NativeClearArchiveJob.MediaRejectedException) {
            if (computingReference) throw error
            if (requireNativeOutput) {
                rejectedMedia.reject(selected.epoch, request.firstOutputSequenceNumber)
                return fallback("NATIVE_CLEAR_MEDIA_REJECTED")
            }
            // Only the finite clear path with a proven installed init may
            // recover from a media-local rejection. Retire the failed worker
            // before the independent JVM proof. No unverified native bytes.
            if (!retainNativeArchiveMedia || priorInitialization == null ||
                !rejectedMedia.reject(selected.epoch,request.firstOutputSequenceNumber))
                return fallback("NATIVE_CLEAR_MEDIA_REJECTED")
            closeOwned()
            checkCurrent(selected.epoch)
            val result=referenceOutput()
            require(result.initializationSegment.contentEquals(priorInitialization)) {
                "Rejected native fragment changed the installed initialization"
            }
            checkCurrent(selected.epoch)
            synchronized(control) {
                checkCurrent(selected.epoch)
                state=state.copy(published=false,reason="NATIVE_CLEAR_MEDIA_REJECTED_REPROVE_NEXT",retryAdmission=null)
            }
            Log.w("GrandVisorSingleDecoder","GB_CLEAR_MEDIA_REPROVE generation=${selected.epoch} sequence=${request.firstOutputSequenceNumber} referenceVerified=true")
            baseline=null
            return Produced(result)
        } catch (error: NativeClearArchiveJob.BackpressureException) {
            if (computingReference) throw error
            if (requireNativeOutput) return fallback("NATIVE_CLEAR_WORKER_BACKPRESSURE")
            deferAdmission(error.input, error.output, "NATIVE_CLEAR_WORKER_BACKPRESSURE_DEFERRED")
            try { closeOwned() }
            catch (_: RuntimeException) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            catch (_: LinkageError) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            logDecision()
            val result = referenceOutput()
            checkCurrent(selected.epoch)
            baseline = null
            return Produced(result)
        } catch (error: MemoryAdmissionException) {
            if (computingReference) throw error
            if (requireNativeOutput) return fallback("NATIVE_CLEAR_MEMORY_ADMISSION")
            deferAdmission(error.input, error.output)
            try { closeOwned() }
            catch (_: RuntimeException) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            catch (_: LinkageError) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            logDecision()
            val result = referenceOutput()
            checkCurrent(selected.epoch)
            baseline = null
            return Produced(result)
        } catch (error: RuntimeException) {
            if (computingReference) throw error
            Log.w("GrandVisorSingleDecoder", "GB_CLEAR_FAILURE reason=$reason generation=${selected.epoch} " +
                "type=${error.javaClass.simpleName} detail=${error.message}", error)
            return fallback(reason)
        } catch (error: LinkageError) {
            if (computingReference) throw error
            return fallback("NATIVE_CLEAR_LIBRARY_UNAVAILABLE")
        } finally {
            // Failed native release must not strand the producer lock or
            // prevent retirement of a concurrently disabled engine.
            try {
                try { nativeOutput?.wipe() }
                finally {
                    baseline?.let { it.initializationSegment.fill(0); it.mediaFragments.forEach { bytes -> bytes.fill(0) } }
                }
            } finally {
                work.unlock()
                retireDisabled()
            }
        }
    }

    private fun requireClear(track: CmafBoxInspector.TrackMetadata) {
        require(track.handler == "vide" && track.sampleEntry in setOf("hvc1", "hev1") &&
            !track.encrypted && track.protectionScheme == null && track.trackEncryption == null &&
            !track.sampleEncryptionBoxPresent && !track.sampleAuxiliarySizesPresent &&
            !track.sampleAuxiliaryOffsetsPresent && !track.sampleGroupDescriptionPresent && !track.sampleToGroupPresent &&
            track.sampleDescriptionCount == 1)
        val cfg = requireNotNull(track.hevcConfiguration)
        require(cfg.nalLengthSize in 1..4 && cfg.parameterSetErrors.isEmpty() &&
            cfg.vps.size == 1 && cfg.sps.size == 1 && cfg.pps.size == 1)
    }

    private fun requireClear(fragment: CmafBoxInspector.FragmentMetadata) {
        require(!fragment.sampleEncryptionBoxPresent && !fragment.sampleAuxiliarySizesPresent &&
            !fragment.sampleAuxiliaryOffsetsPresent && !fragment.sampleGroupDescriptionPresent &&
            !fragment.sampleToGroupPresent && !fragment.sampleGroupEncryptionPresent &&
            !fragment.durationIsEmpty && fragment.timingComplete && fragment.sampleCount > 0 &&
            fragment.sampleTimings.size == fragment.sampleCount &&
            fragment.sampleTimings.all { timing ->
                timing.sampleFlags?.let { (it and 0xf0000000L) == 0L } == true
            })
    }

    private fun closeOwned() {
        val old = engine
        engine = null
        engineEpoch = -1
        smallerJobs = 0
        clearProof()
        outputInspection.clear()
        if (old != null) old.close() // worker only; native joins before re-admission
    }

    /** UI retirement never waits for a producer or a native worker join. The
     * existing producer retries retirement after releasing its lock. Only one
     * actual engine can exist process-wide, so detached closes are bounded. */
    private fun retireDisabled() {
        if (state.context != null || !work.tryLock()) return
        var old: NativeStitchingEngine? = null
        try {
            if (state.context == null) {
                old = engine
                engine = null
                engineEpoch = -1
                smallerJobs = 0
                clearProof()
                geometryCache.clear()
                // Process exact-byte certificates have independent ownership.
                outputInspection.clear()
            }
        } finally { work.unlock() }
        old?.let { retiring ->
            retirement.execute {
                try { retiring.close() }
                catch (_: RuntimeException) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
                catch (_: LinkageError) { Log.w("GrandVisorSingleDecoder", "GB_CLEAR_NATIVE_CLOSE_FAILED") }
            }
        }
    }

    override fun close() {
        synchronized(control) {
            val old = state
            state = State(old.epoch + 1, old.requested, reason = "ARCHIVE_CLOSED", closed = true)
        }
        NativeStitchingEngine.capacity.recheckOwners()
        retireDisabled()
    }

    companion object {
        // Always restore both locks in the original order, including on
        // interruption. The caller rechecks epoch before touching any owner.
        internal inline fun <T> yieldEmptyArena(arena: ReentrantLock, owner: ReentrantLock, wait: () -> T): T {
            check(arena.holdCount == 1 && owner.holdCount == 1)
            owner.unlock()
            arena.unlock()
            try { return wait() }
            finally {
                arena.lock()
                owner.lock()
            }
        }

        internal fun workerRemainingMs(startNs: Long, nowNs: Long, totalMs: Long): Long {
            val spentNs = nowNs - startNs
            if (spentNs < 0 || totalMs !in 1..60_000L) return 0
            return (totalMs - spentNs / 1_000_000L).coerceAtLeast(0L)
        }
        private val strictWork = ReentrantLock(true)
        private var strictOwner: java.lang.ref.WeakReference<NativeClearArchiveBridge>? = null
        private const val MAX_ARCHIVE_WORKER_WAIT_MS = 5_000L
        private const val ADMISSION_RECHECK_MS = 10_000L
        private val retirement by lazy {
            Executors.newSingleThreadExecutor { r -> Thread(r, "PitwallRustRetire").apply { isDaemon = true } }
        }
    }
}
