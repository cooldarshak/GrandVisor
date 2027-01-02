package app.grandvisor.scene

import app.grandvisor.TimingBuckets

/** An offscreen decoder SurfaceTexture can latch well before the requested
 * display time. An exact release timestamp identifies that buffer directly.
 * Only a media-PTS match needs a lead bound because PTS repeats after seeks. */
internal fun matchesCodecSurfaceTimestamp(timestampNs: Long, ptsNs: Long, releaseNs: Long, latchNs: Long): Boolean =
    timestampNs > 0 && (timestampNs == releaseNs ||
        (timestampNs == ptsNs && (releaseNs <= latchNs || releaseNs - latchNs <= 40_000_000L)))

/**
 * Bounded exact codec PTS or planned release timestamp -> SurfaceTexture -> EGL swap correlation.
 * Never interprets swap submission as physical SurfaceFlinger presentation.
 * Only timestamps are retained, no protected samples or DRM data.
 */
internal class SceneCodecTimestampCorrelation(private val clockNs: () -> Long = System::nanoTime) {
    private companion object {
        const val CAPACITY = 128
    }
    internal val atlasFence = SceneAtlasFrameFence()
    @Volatile internal var pickerPreview: PickerPreviewTarget? = null
    // Installed by the playback owner after a verified splice. A swap can
    // finish scheduling even with diagnostics disabled. This never certifies
    // physical presentation or passes an A12 experiment.
    private class PendingMotion(val request:app.grandvisor.CameraDecision.Request,
                                val atlas:InstalledAtlasDescriptor,val windows:Map<Int,String>) {
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        private var firstNs=0L
        private var generation=-1L
        private var lastPts=-1L
        fun observe(scene:VideoScene,identity:FrameIdentity?,swapNs:Long,attached:Boolean):Boolean {
            if (!request.awaitingMotion()) return true
            if (!attached || identity==null || identity.ptsUs<0 || identity.formatId==null || atlas.codecFormatId!=identity.formatId ||
                identity.latchNs>swapNs || scene.atlasGeneration!=atlas.generation ||
                scene.sourceRevision!=atlas.sourceRevision || scene.codecFormatId!=identity.formatId ||
                scene.windows.size!=windows.size || scene.windows.any { w ->
                    w.id !in windows || windows[w.id]!=atlas.sourceLabels.getOrNull(w.source) ||
                        w.width<=0 || w.height<=0 || scene.windows.count { it.id==w.id }!=1
                }) {
                firstNs=0L
                return false
            }
            if (firstNs==0L || generation!=identity.generation || identity.ptsUs<lastPts) {
                firstNs=swapNs
                generation=identity.generation
                lastPts=identity.ptsUs
                return false
            }
            return identity.ptsUs>lastPts && request.finishSubmission(firstNs,swapNs)
        }

        fun retire() {
            request.retireSubmission()
            finished.complete(Unit)
        }
    }
    private val pendingMotion=java.util.concurrent.atomic.AtomicReference<PendingMotion?>()
    private class DirectorMotion(val atlas: InstalledAtlasDescriptor, val scene: VideoScene, val clock: Long) {
        private var ptsUs = -1L
        private var lastNs = 0L
        private var advancing = false

        fun observe(newPtsUs: Long, swapNs: Long) {
            if (newPtsUs == ptsUs || swapNs <= lastNs) return
            advancing = lastNs > 0L && newPtsUs > ptsUs && swapNs - lastNs <= MAX_GAP_NS
            ptsUs = newPtsUs
            lastNs = swapNs
        }

        fun fresh(nowNs: Long) = advancing && nowNs - lastNs in 0L..MAX_GAP_NS
        fun invalidate() { ptsUs = -1L; lastNs = 0L; advancing = false }

        private companion object { const val MAX_GAP_NS = 250_000_000L }
    }
    @Volatile private var directorMotion: DirectorMotion? = null

    @Synchronized fun directorSceneAdvancing(atlas: InstalledAtlasDescriptor, scene: VideoScene,
                                            clock: Long, nowNs: Long): Boolean {
        if (!active || atlasFence.submittedDescriptor() !== atlas || atlas.codecFormatId == null ||
            scene.atlasGeneration != atlas.generation || scene.sourceRevision != atlas.sourceRevision ||
            scene.codecFormatId != atlas.codecFormatId) {
            directorMotion = null
            return false
        }
        val motion = directorMotion
        if (motion != null && motion.atlas === atlas && motion.scene == scene && motion.clock == clock)
            return motion.fresh(nowNs)
        directorMotion = DirectorMotion(atlas,scene,clock)
        return false
    }

    @Synchronized fun clearDirectorMotion() { directorMotion = null }

    @Synchronized private fun observeDirectorMotion(motion: DirectorMotion, scene: VideoScene, owner: Any?,
                                                    identity: FrameIdentity?, swapNs: Long) {
        if (directorMotion !== motion || owner == null || owner !== surfaceOwner || !active) return
        if (motion.scene != scene || identity == null || identity.generation != presentationGeneration ||
            identity.formatId != motion.atlas.codecFormatId || identity.ptsUs < 0 ||
            identity.latchNs > swapNs || identity.callbackNs > swapNs ||
            atlasFence.installedSubmissionUs(motion.atlas) != identity.ptsUs) {
            motion.invalidate()
            return
        }
        motion.observe(identity.ptsUs,swapNs)
    }
    @Synchronized fun watchCamera(request:app.grandvisor.CameraDecision.Request,atlas:InstalledAtlasDescriptor,
                    windows:Map<Int,String>): kotlinx.coroutines.Deferred<Unit>? {
        if (!active || terminal || !request.awaitingMotion() || windows.size !in 1..10) return null
        pendingMotion.get()?.let { current ->
            if (current.request === request)
                return current.finished.takeIf { current.atlas === atlas && current.windows == windows }
        }
        val motion = PendingMotion(request,atlas,windows.toMap())
        pendingMotion.getAndSet(motion)?.retire()
        return motion.finished
    }

    fun retireCameraWatch(watch: kotlinx.coroutines.Deferred<Unit>) {
        val current = pendingMotion.get() ?: return
        if (current.finished === watch && pendingMotion.compareAndSet(current,null)) current.retire()
    }
    @Volatile internal var selectionTrace: app.grandvisor.SelectionPresentationTrace? = null
    @Volatile internal var exactPresentationObserver: ((FrameIdentity,Long)->Unit)? = null
    internal fun notifyExactPresentation(identity:FrameIdentity,observedElapsedMs:Long) {
        // A seek/reset may have occurred between recordPresentation and this
        // observer. Do not pass a retired identity to the archive session.
        val observer=exactPresentationObserver ?: return
        val current=synchronized(this){presented?.identity==identity&&active}
        if(current && exactPresentationObserver===observer)observer(identity,observedElapsedMs)
    }
    @Volatile var terminal = false
        private set
    @Volatile var active = false
    private var surfaceOwner: Any? = null
    @Synchronized fun activeEpochFor(atlas:InstalledAtlasDescriptor):Long? {
        val owner = surfaceOwner ?: return null
        return presentationGeneration.takeIf { active && atlasFence.attachedTo(owner,atlas) }
    }
    private val pipelineHealth = ScenePipelineHealth()
    @Volatile private var swapNs = 0L
    @Volatile private var gapNs = 0L
    // Monotonic for this owner, independent of five-second metrics resets.
    @Volatile var outputBreaks = 0L
        private set
    private fun advancingSwap(now: Long) {
        if (swapNs > 0 && now-swapNs > 100_000_000L) {
            gapNs = now
            outputBreaks++
        }
        swapNs = now
    }
    fun recentGap(now: Long) = active && swapNs > 0L &&
        (now-swapNs > 100_000_000L || gapNs > 0L && now-gapNs in 0..1_000_000_000L)
    fun recentSwap(now: Long): Boolean {
        // The GL thread can publish between sampling the recovery clock
        // and reading this volatile. Recheck against the same monotonic clock
        // in that case. A future timestamp still cannot qualify.
        val swap = swapNs
        if (!active || swap <= 0L) return false
        val sampled = if (now < swap) clockNs() else now
        return sampled - swap in 0..100_000_000L
    }
    private var pipelineRevision = 0L
    private var epochStartedNs = Long.MIN_VALUE

    fun underPressure(nowNs: Long) = active && pipelineHealth.underPressure(nowNs)
    fun underCameraEditPressure(nowNs: Long): Boolean =
        active && pipelineHealth.underCameraEditPressure(nowNs,
            advancingOutput = recentSwap(nowNs) && !recentGap(nowNs))

    fun sustained(nowNs: Long, visible: Int) = active && pipelineHealth.sustained(nowNs, visible)

    fun allowsAcceleratedOutput(nowNs: Long): Boolean = active && pipelineHealth.allows(nowNs)

    @Synchronized fun resetPipelineHealth(owner: Any?) {
        if (owner != null && surfaceOwner === owner) {
            pipelineRevision++
            pipelineHealth.reset()
        }
    }

    @Synchronized fun pipelineWindowRevision(owner: Any?): Long =
        if (owner != null && surfaceOwner === owner && active) pipelineRevision else -1L

    @Synchronized fun recordPipelineWindow(owner: Any?, nowNs: Long, durationNs: Long,
                                            expectedFps: Float, metrics: SceneFramePacing.Snapshot,
                                            revision: Long, visible: Int = 1, latchContentionDraws: Long = 0L) {
        if (owner == null || surfaceOwner !== owner || !active || revision != pipelineRevision) return
        val correlatedLatches = latchContentionDraws == 2L && metrics.latched > 0 &&
            matched == metrics.latched && codecCount - matched in 0L..1L &&
            unmatched == 0L && ambiguous == 0L && duplicate == 0L &&
            backwardsPts == 0L && reorderedMatches == 0L &&
            metrics.surfaceTimestampRegressions == 0L && metrics.crossEpochBacksteps == 0L
        val completeCodecWindow = correlatedLatches && codecCount == matched
        pipelineHealth.observe(nowNs, durationNs, expectedFps, metrics.latched,
            metrics.presented, metrics.callbackGaps, metrics.displayGaps, metrics.slowSwaps,
            metrics.slowDraws, metrics.slowLatches, metrics.unavailableDraws, visible, latchContentionDraws,
            completeCodecWindow, correlatedLatches)
    }

    // The Media3 application looper installs the actual decoder output surface.
    // A retired renderer's GL callbacks must not reset or consume a newer surface's data.
    @Synchronized fun attach(owner: Any) {
        if (terminal || surfaceOwner === owner && active) return
        reset()
        surfaceOwner = owner
        active = true
    }
    @Synchronized fun detach(owner: Any) {
        if (surfaceOwner !== owner) return
        shutdown()
    }
    /** Take only the currently attached consumer. A late detach from a prior
     * view cannot clear a replacement player surface. */
    @Synchronized fun takeTerminalOutput(): Any? {
        terminal = true
        val current = surfaceOwner
        shutdown()
        return current
    }

    @Synchronized fun shutdown() {
        active = false
        surfaceOwner = null
        reset()
    }
    @Synchronized fun reset(owner: Any?) {
        if (owner != null && surfaceOwner === owner) reset()
    }
    @Synchronized fun onTextureLatched(owner: Any?, timestampNs: Long, nowNs: Long) {
        if (owner != null && surfaceOwner === owner) onTextureLatched(timestampNs, nowNs)
    }
    @Synchronized fun onSwapSubmitted(owner: Any?, nowNs: Long) {
        if (owner != null && surfaceOwner === owner) onSwapSubmitted(nowNs)
    }

    // One signal shared by concurrent observers, allocated only during a handoff.
    // Check and subscribe under the same monitor to avoid a lost swap.
    private var pendingSubmission: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private fun signalSubmission() {
        val signal = pendingSubmission ?: return
        pendingSubmission = null
        signal.complete(Unit)
    }
    suspend fun awaitSubmissionAfter(latchNs:Long, generation:Long):FrameIdentity? =
        awaitTimedSubmissionAfter(latchNs,generation)?.identity

    data class SubmittedFrame(val identity:FrameIdentity,val swapNs:Long)
    suspend fun awaitTimedSubmissionAfter(latchNs:Long, generation:Long):SubmittedFrame? {
        while (true) {
            val signal = synchronized(this) {
                if (!active || presentationGeneration != generation) return null
                latestSubmittedFrame()?.takeIf { it.latchNs > latchNs }?.let { return SubmittedFrame(it,swapNs) }
                pendingSubmission ?: kotlinx.coroutines.CompletableDeferred<Unit>().also { pendingSubmission = it }
            }
            signal.await()
        }
    }

    /** This identity has passed through the current codec and a successful EGL swap. */
    @Synchronized fun latestSubmittedFrame(): FrameIdentity? =
        if (active && lastSubmittedLatchNs > 0L) frameIdentity(surfaceOwner, lastSubmittedLatchNs) else null
    /** The independent input may latch a newer image while the sampled image is swapping. */
    @Synchronized fun onSampledSwapSubmitted(owner: Any?, nowNs: Long, sampledLatchNs: Long) {
        if (owner == null || surfaceOwner !== owner || !active || sampledLatchNs <= 0L ||
            sampledLatchNs < epochStartedNs || sampledLatchNs <= lastSubmittedLatchNs || nowNs < sampledLatchNs) return
        latchToSwap.record(nowNs - sampledLatchNs)
        submitted++
        advancingSwap(nowNs)
        lastSubmittedLatchNs = sampledLatchNs
        if (pendingLatch == sampledLatchNs) pendingLatch = 0L
        signalSubmission()
    }
    @Synchronized fun snapshotAndReset(owner: Any?): Snapshot? =
        if (owner != null && surfaceOwner === owner && active) snapshotAndReset() else null
    private val pts = LongArray(CAPACITY) { Long.MIN_VALUE }
    private val codecSlots = LongArray(CAPACITY / 64)
    private val earlySlots = LongArray(CAPACITY / 64)
    private fun setLive(mask: LongArray, slot: Int, live: Boolean) {
        val bit = 1L shl (slot and 63)
        val word = slot ushr 6
        mask[word] = if (live) mask[word] or bit else mask[word] and bit.inv()
    }
    private val codecPts = LongArray(CAPACITY)
    private val releases = LongArray(CAPACITY)
    private val callbacks = LongArray(CAPACITY)
    private val formatIds = arrayOfNulls<String>(CAPACITY)
    private var next = 0L
    private var pendingLatch = 0L
    private var lastSubmittedLatchNs = 0L
    // Media3 frame metadata and the SurfaceTexture listener run on different
    // loopers. An OEM may deliver the texture before its matching metadata.
    // Retain bounded unmatched PTS and reconcile the later callback exactly.
    private val earlyLatchPts = LongArray(CAPACITY) { Long.MIN_VALUE }
    private val earlyLatchTimes = LongArray(CAPACITY)
    private var nextEarlyLatch = 0L
    private var codecCount = 0L
    private var matched = 0L
    private var unmatched = 0L
    private var lateMatched = 0L
    private var submitted = 0L
    private var ptsOnly = 0L
    private var releaseOnly = 0L
    private var bothDomains = 0L
    private var ambiguous = 0L
    private var duplicate = 0L
    private var lastMatchedTimestamp = Long.MIN_VALUE
    private var lastObservedLatchNs = Long.MIN_VALUE
    @Volatile internal var presentationGeneration = 0L
        private set
    private val matchedLatchNs = LongArray(CAPACITY)
    private val matchedPtsUs = LongArray(CAPACITY)
    private val matchedCallbacksNs = LongArray(CAPACITY)
    private val matchedFormatIds = arrayOfNulls<String>(CAPACITY)
    private var matchSequence = 0L
    @Volatile internal var selectionEvidence: SelectionSwapEvidence? = null
    data class FrameIdentity(val generation:Long,val latchNs:Long,val ptsUs:Long,val callbackNs:Long,val formatId:String? = null)
    data class Presented(val identity:FrameIdentity,val surfaceRevision:Long,val sequence:Long,val presentNs:Long)
    private var presented:Presented?=null
    private var presentationSequence=0L
    // TextureView has swap submissions only. Keep this edge out of the
    // physical presentation history and invalidate it with its exact atlas.
    private var lastTextureSwapNs=0L
    private var lastTextureRevision=-1L

    @Synchronized fun latestTextureSubmission():Long? {
        val atlas=atlasFence.installedDescriptor() ?: return null
        val owner=surfaceOwner ?: return null
        return lastTextureSwapNs.takeIf { active && it>0 && atlas.sourceRevision==lastTextureRevision &&
            atlasFence.attachedTo(owner,atlas) }
    }

    @Synchronized private fun rememberTextureSubmission(scene:VideoScene, owner:Any?, latchNs:Long, swapNs:Long) {
        val format=scene.codecFormatId ?: return
        if (owner==null || swapNs<latchNs || swapNs<=lastTextureSwapNs ||
            !matchesFrameFormat(owner,latchNs,format)) return
        val atlas=atlasFence.installedDescriptor() ?: return
        if (atlas.generation!=scene.atlasGeneration || atlas.sourceRevision!=scene.sourceRevision ||
            atlas.codecFormatId!=format ||
            !atlasFence.attachedTo(owner,atlas)) return
        lastTextureSwapNs=swapNs
        lastTextureRevision=atlas.sourceRevision
    }
    @Synchronized fun matchesFrameFormat(owner: Any?, latchNs: Long, expectedFormatId: String): Boolean {
        if (owner == null || owner !== surfaceOwner || !active || latchNs <= 0L || latchNs < epochStartedNs) return false
        for (offset in 0 until minOf(matchSequence, CAPACITY.toLong()).toInt()) {
            val slot = ((matchSequence - 1 - offset) % CAPACITY).toInt()
            if (matchedLatchNs[slot] == latchNs) return matchedFormatIds[slot] == expectedFormatId
        }
        return false
    }
    // Clear and secure renderers already correlate codec timestamps and
    // latched frames. Pass only the model and timing to the selection observer.
    // No image access, presentation queries or clear-only test callbacks.
    fun observeSelectionSubmission(scene:VideoScene, surfaceEpoch:Long, swapNs:Long, owner:Any?, latchNs:Long,
                                   textureSwap:Boolean=false, trackSwap:Boolean=false) {
        if (textureSwap && trackSwap) rememberTextureSubmission(scene,owner,latchNs,swapNs)
        val probe = selectionEvidence
        val trace = if (textureSwap) selectionTrace else null
        val motion=pendingMotion.get()
        val director = directorMotion
        if (probe == null && trace == null && motion==null && director == null) return
        val identity = frameIdentity(owner,latchNs)
        if (director != null) observeDirectorMotion(director,scene,owner,identity,swapNs)
        if (motion!=null && motion.observe(scene,identity,swapNs,owner!=null &&
                atlasFence.attachedTo(owner,motion.atlas)) && pendingMotion.compareAndSet(motion,null)) {
            motion.finished.complete(Unit)
        }
        if (identity != null && scene.codecFormatId != null && identity.formatId != scene.codecFormatId) return
        probe?.observe(scene,surfaceEpoch,swapNs,identity)
        // TextureView has no compositor presentation receipt. Only a successful,
        // owner-bound swap with an exact latched codec frame qualifies here.
        if (trace != null && identity != null && owner != null && identity.latchNs <= swapNs) {
            val atlas = atlasFence.installedDescriptor() ?: return
            if (atlas.codecFormatId != identity.formatId) {
                val stage = atlasFence.submittedStage(owner,scene,latchNs,identity.ptsUs) ?: return
                if (selectionTrace === trace)
                    trace.stagedSwap(scene.sourceRevision,identity,swapNs,stage,scene)
                return
            }
            if (atlasFence.attachedTo(owner,atlas) && selectionTrace === trace)
                trace.presented(atlas,scene,identity,swapNs,textureSwap=true)
        }
    }

    @Synchronized fun frameIdentity(owner:Any?,latchNs:Long):FrameIdentity? {
        if(owner==null||owner!==surfaceOwner||!active||latchNs<=0L||latchNs<epochStartedNs)return null
        for(i in 0 until minOf(matchSequence,CAPACITY.toLong()).toInt()){
            val slot=((matchSequence-1-i)%CAPACITY).toInt()
            if(matchedLatchNs[slot]==latchNs)return FrameIdentity(presentationGeneration,latchNs,matchedPtsUs[slot],matchedCallbacksNs[slot],matchedFormatIds[slot])
        }
        return null
    }
    @Synchronized fun recordPresentation(owner:Any?,identity:FrameIdentity,surfaceRevision:Long,presentNs:Long):Boolean{
        if(owner==null||owner!==surfaceOwner||!active||identity.generation!=presentationGeneration||
            identity.latchNs<epochStartedNs||presentNs<identity.latchNs||presentNs<identity.callbackNs||
            presented?.let{presentNs<=it.presentNs||identity.latchNs<=it.identity.latchNs||
                identity.ptsUs<it.identity.ptsUs}==true)return false
        if(frameIdentity(owner,identity.latchNs)!=identity)return false
        presented=Presented(identity,surfaceRevision,++presentationSequence,presentNs)
        return true
    }
    @Synchronized fun latestPresentation():Presented?=presented

    // Compare display-order latches only. A delayed codec callback may match
    // an earlier latch, and a seek may legitimately restart at a lower PTS.
    private var newestMatchedLatch=Long.MIN_VALUE
    private var newestMatchedPts=Long.MIN_VALUE
    private var backwardsPts=0L
    private var reorderedMatches=0L

    private fun recordMatch(timestamp: Long, ptsNs: Long, plannedNs: Long, callbackNs: Long, latchNs: Long, formatId: String?) {
        if (timestamp == ptsNs && timestamp == plannedNs) bothDomains++
        else if (timestamp == ptsNs) ptsOnly++
        else releaseOnly++
        if (plannedNs in 1L..latchNs) plannedToLatch.record(latchNs - plannedNs)
        if (callbackNs in 1L..latchNs) callbackToLatch.record(latchNs - callbackNs)
        if (latchNs > newestMatchedLatch) {
            if (ptsNs < newestMatchedPts) backwardsPts++
            newestMatchedLatch=latchNs
            newestMatchedPts=ptsNs
        } else {
            reorderedMatches++
            // Arrival order can hide a reversal when the earlier latch is
            // matched late. Compare its immediate successor in latch order.
            // This only scans the ring for a reordered metadata callback.
            var successorLatch = Long.MAX_VALUE
            var successorPtsUs = 0L
            for (slot in matchedLatchNs.indices) {
                val observedLatch = matchedLatchNs[slot]
                if (observedLatch > latchNs && observedLatch < successorLatch) {
                    successorLatch = observedLatch
                    successorPtsUs = matchedPtsUs[slot]
                }
            }
            if (successorLatch != Long.MAX_VALUE && ptsNs / 1000L > successorPtsUs) backwardsPts++
        }
        matched++
        val slot=(matchSequence%CAPACITY).toInt()
        matchedLatchNs[slot]=latchNs
        matchedPtsUs[slot]=ptsNs/1000L
        matchedCallbacksNs[slot]=callbackNs
        matchedFormatIds[slot]=formatId
        matchSequence++
        if (pendingSubmission != null && lastSubmittedLatchNs == latchNs) signalSubmission()
    }
    private val plannedToLatch = TimingBuckets()
    private val callbackToLatch = TimingBuckets()
    private val latchToSwap = TimingBuckets()

    @Synchronized fun onCodecFrame(ptsUs: Long, plannedNs: Long, callbackNs: Long, formatId: String? = null,
                                   codecTimeUs: Long = ptsUs) {
        if (!active || callbackNs < epochStartedNs || ptsUs < 0 || ptsUs > Long.MAX_VALUE / 1000L) return
        val ptsNs = ptsUs * 1000L
        val codecNs = codecTimeUs * 1000L
        codecCount++
        // Accept only an exact, unique candidate across both timestamp domains.
        // Never infer an offset or pair by callback arrival order.
        var candidateIndex = -1
        var candidateCount = 0
        for (word in earlySlots.indices) {
            var bits = earlySlots[word]
            while (bits != 0L) {
                val index = word * 64 + java.lang.Long.numberOfTrailingZeros(bits)
                bits = bits and (bits - 1)
                if (!matchesCodecSurfaceTimestamp(earlyLatchPts[index], codecNs, plannedNs, earlyLatchTimes[index])) continue
                candidateIndex = index
                candidateCount++
            }
        }
        if (candidateCount == 1) {
            val timestamp = earlyLatchPts[candidateIndex]
            val latchedAtNs = earlyLatchTimes[candidateIndex]
            earlyLatchPts[candidateIndex] = Long.MIN_VALUE
            setLive(earlySlots,candidateIndex,false)
            recordMatch(timestamp, ptsNs, plannedNs, callbackNs, latchedAtNs, formatId)
            if (lastObservedLatchNs == latchedAtNs) lastMatchedTimestamp = timestamp
            lateMatched++
            return
        }
        if (candidateCount > 1) {
            // Neither the callback nor either timestamp is eligible for a
            // later match. Otherwise a repeated latch can manufacture a
            // unique presentation after an ambiguous callback.
            ambiguous++
            for (slot in earlyLatchPts.indices) {
                if (matchesCodecSurfaceTimestamp(earlyLatchPts[slot], codecNs, plannedNs, earlyLatchTimes[slot])) {
                    earlyLatchPts[slot] = Long.MIN_VALUE
                    setLive(earlySlots, slot, false)
                }
            }
            return
        }
        val slot = (next % CAPACITY).toInt()
        pts[slot] = ptsNs
        codecPts[slot] = codecNs
        setLive(codecSlots,slot,true)
        releases[slot] = plannedNs
        callbacks[slot] = callbackNs
        formatIds[slot] = formatId
        next++
    }

    @Synchronized fun onTextureLatched(timestampNs: Long, nowNs: Long) {
        if (!active || nowNs < epochStartedNs) return
        // SurfaceTexture may deliver the same image more than once. A repeat
        // of an already matched timestamp cannot claim another queued frame.
        if (timestampNs > 0 && timestampNs == lastMatchedTimestamp) {
            duplicate++
            unmatched++
            return
        }
        lastObservedLatchNs = nowNs
        pendingLatch = nowNs
        var candidateSlot = -1
        var candidateCount = 0
        if (timestampNs > 0) for (word in codecSlots.indices) {
            var bits = codecSlots[word]
            while (bits != 0L) {
                val slot = word * 64 + java.lang.Long.numberOfTrailingZeros(bits)
                bits = bits and (bits - 1)
                if (!matchesCodecSurfaceTimestamp(timestampNs,codecPts[slot],releases[slot],nowNs)) continue
                candidateSlot = slot
                candidateCount++
            }
        }
        if (candidateCount == 1) {
            recordMatch(timestampNs, pts[candidateSlot], releases[candidateSlot], callbacks[candidateSlot], nowNs, formatIds[candidateSlot])
            pts[candidateSlot] = Long.MIN_VALUE
            setLive(codecSlots,candidateSlot,false)
            lastMatchedTimestamp = timestampNs
            return
        }
        if (candidateCount > 1) {
            // A repeated planned release alone can still be resolved by
            // distinct media timestamps. Quarantine only a cross-domain
            // collision, where either interpretation could claim the image.
            val crossDomain = pts.indices.any { pts[it] != Long.MIN_VALUE && releases[it] == timestampNs } &&
                pts.indices.any { pts[it] != Long.MIN_VALUE && codecPts[it] == timestampNs &&
                    matchesCodecSurfaceTimestamp(timestampNs, codecPts[it], releases[it], nowNs) }
            if (crossDomain) for (slot in pts.indices) {
                if (pts[slot] != Long.MIN_VALUE &&
                    matchesCodecSurfaceTimestamp(timestampNs, codecPts[slot], releases[slot], nowNs)) {
                    pts[slot] = Long.MIN_VALUE
                    formatIds[slot] = null
                    setLive(codecSlots, slot, false)
                }
            }
            ambiguous++
            unmatched++
            return
        }
        // Missing *at latch time* is not necessarily a permanent mismatch:
        // Media3's callback can arrive later on another looper. Keep this
        // separate from successful late matches and outstanding PTS.
        unmatched++
        if (timestampNs > 0) {
            val slot = (nextEarlyLatch % CAPACITY).toInt()
            earlyLatchPts[slot] = timestampNs
            setLive(earlySlots,slot,true)
            earlyLatchTimes[slot] = nowNs
            nextEarlyLatch++
        }
    }

    @Synchronized fun onSwapSubmitted(nowNs: Long) {
        if (!active || pendingLatch <= 0) return
        if (nowNs >= pendingLatch) {
            latchToSwap.record(nowNs - pendingLatch)
            submitted++
            advancingSwap(nowNs)
            lastSubmittedLatchNs = pendingLatch
            signalSubmission()
        }
        pendingLatch = 0
    }

    data class Snapshot(
        val codecFrames: Long, val matchedLatches: Long, val unmatchedLatches: Long,
        val swapsAfterLatch: Long, val releaseToLatch: TimingBuckets.Snapshot,
        val callbackToLatch: TimingBuckets.Snapshot, val latchToSwap: TimingBuckets.Snapshot,
        val lateMatchedLatches: Long, val outstandingLatches: Int,
        val ptsOnlyMatches: Long, val releaseOnlyMatches: Long, val bothDomainMatches: Long,
        val ambiguousMatches: Long, val duplicateLatches: Long,
        val backwardsPts:Long, val reorderedMatches:Long, val generation:Long,
    )

    @Synchronized fun snapshotAndReset(): Snapshot {
        val outstanding = earlySlots.sumOf { java.lang.Long.bitCount(it) }
        val snapshot = Snapshot(codecCount, matched, unmatched, submitted,
            plannedToLatch.snapshotAndReset(), callbackToLatch.snapshotAndReset(),
            latchToSwap.snapshotAndReset(), lateMatched, outstanding,
            ptsOnly, releaseOnly, bothDomains, ambiguous, duplicate, backwardsPts, reorderedMatches, presentationGeneration)
        backwardsPts=0L
        reorderedMatches=0L
        codecCount = 0
        matched = 0
        unmatched = 0
        lateMatched = 0
        submitted = 0
        ptsOnly = 0; releaseOnly = 0; bothDomains = 0; ambiguous = 0; duplicate = 0
        return snapshot
    }

    // Preserve unsampled anomalies on the old epoch. Never carry a
    // backwards PTS across a legitimate seek into a fresh media clock.
    internal var lastRetiredAnomaly: Snapshot? = null
        private set

    /** A seek, rendition change or EGL epoch must never reuse old PTS mappings. */
    @Synchronized fun reset() {
        pendingMotion.getAndSet(null)?.retire()
        directorMotion = null
        if (swapNs > 0L) outputBreaks++
        swapNs = 0L
        gapNs = 0L
        val prior=snapshotAndReset()
        if (prior.backwardsPts>0 || prior.reorderedMatches>0) {
            lastRetiredAnomaly=prior
            if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlayback",
                "CODEC_WINDOW_END codecEpoch=${prior.generation} codecBackwardPts=${prior.backwardsPts} " +
                    "codecReorderedMatches=${prior.reorderedMatches} codecOwner=${System.identityHashCode(this)}")
        }
        atlasFence.clearFrames()
        epochStartedNs = clockNs()
        presentationGeneration++
        newestMatchedLatch=Long.MIN_VALUE
        newestMatchedPts=Long.MIN_VALUE
        matchedLatchNs.fill(0);matchedPtsUs.fill(0);matchedCallbacksNs.fill(0);matchSequence=0L
        presented=null
        lastTextureSwapNs=0L
        lastTextureRevision=-1L
        pipelineRevision++
        pipelineHealth.reset()
        pts.fill(Long.MIN_VALUE)
        codecSlots.fill(0L); earlySlots.fill(0L)
        releases.fill(0)
        callbacks.fill(0)
        formatIds.fill(null)
        matchedFormatIds.fill(null)
        next = 0
        pendingLatch = 0
        lastSubmittedLatchNs = 0L
        signalSubmission()
        lastMatchedTimestamp = Long.MIN_VALUE
        lastObservedLatchNs = Long.MIN_VALUE
        earlyLatchPts.fill(Long.MIN_VALUE)
        earlyLatchTimes.fill(0)
        nextEarlyLatch = 0
    }
}
