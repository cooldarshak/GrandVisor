package app.grandvisor.scene

/**
 * Production atlas identity is independent of codec dimensions, player identity and
 * EGL output lifetime. A descriptor is admitted only on its own decoder input.
 * The bounded ring contains metadata only; protected samples are never read.
 *
 * Keep wrong-representation callbacks in the ring so a reused PTS cannot be
 * attributed to a new representation when both candidates are outstanding.
 */
internal class SceneAtlasFrameFence {
    private var installed: InstalledAtlasDescriptor? = null
    private var surface: Any? = null
    private var surfaceGeneration = 0L
    private var outputAcknowledged = false
    private var waitingForTimeline = false
    private var wake: (() -> Unit)? = null
    private var next = 0L
    private var eligibleLatch = 0L
    private var eligiblePtsUs = -1L
    private var eligibleCallbackNs = 0L
    private var compatibleFloorPtsNs = 0L
    private var compatibleSubmission: ((Long, Long) -> Boolean)? = null
    private var invalidateSubmission: (() -> Unit)? = null

    // Pair the renderer and loader receipts under the same lock as swaps.
    @Synchronized fun observeSplice(onReset: () -> Unit, submit: (Long, Long) -> Boolean) {
        invalidateSubmission = onReset
        compatibleSubmission = submit
    }

    private class Change(
        val target: InstalledAtlasDescriptor, var scene: VideoScene, var startNs: Long,
        val source: Any?, var hidden: Set<Int>, var submittedUs: Long = -1L,
    )
    private var reducedThroughNs = 0L
    private var staged: Change? = null
    // A continuous verified timeline may have one crop boundary. The
    // player, representation and UI layout owner stay installed across it.
    private class TimedCrop(
        val target: InstalledAtlasDescriptor, var scene: VideoScene, val firstUs: Long,
        val fillsReservedSlot: Boolean,
    ) {
        var suppressed = false
        var suppressedSubmitted = false
        var cancellable = true
        var sampledLatch = 0L
    }
    private var timedCrop: TimedCrop? = null
    private var highestCallbackUs = -1L
    private var publishedScene: VideoScene? = null
    private var sampleScene: VideoScene? = null
    private var candidateFrame = false
    private var submitted = 0L
    private var lastSubmittedLatch = 0L
    private var lastSubmittedPtsUs = -1L
    private var uniqueSubmissions = 0L
    private val pts = LongArray(128) { Long.MIN_VALUE }
    private val codecPts = LongArray(128)
    private val releases = LongArray(128)
    private val callbacks = LongArray(128)
    private val representations = arrayOfNulls<String>(128)
    private val dimensionsMatch = BooleanArray(128)

    @Synchronized fun continuesInput(old: VideoScene?, next: VideoScene): Boolean =
        old != null && old.atlasGeneration != 0L && old.atlasGeneration == next.atlasGeneration &&
            old.codecFormatId != next.codecFormatId && installed?.generation == next.atlasGeneration &&
            installed?.codecFormatId == next.codecFormatId && outputAcknowledged && surface != null

    @Synchronized fun canReinstallInput(descriptor:InstalledAtlasDescriptor):Boolean =
        installed===descriptor && staged==null && timedCrop==null && outputAcknowledged && surface!=null &&
            surfaceGeneration==descriptor.generation

    @Synchronized fun installedDescriptor(): InstalledAtlasDescriptor? = installed

    /** A retained secure surface cannot draw its new representation using an earlier crop map. */
    @Synchronized fun ownsScene(scene: VideoScene): Boolean = installed?.let {
        it.generation == scene.atlasGeneration && it.sourceRevision == scene.sourceRevision &&
            it.codecFormatId == scene.codecFormatId
    } == true
    @Synchronized fun attachedTo(owner:Any, descriptor:InstalledAtlasDescriptor):Boolean =
        installed === descriptor && surface === owner && surfaceGeneration == descriptor.generation

    @Synchronized fun install(descriptor: InstalledAtlasDescriptor?, scene: VideoScene? = null,
                              awaitTimeline: Boolean = false) {
        if (installed === descriptor) return
        require(descriptor == null || !descriptor.codecFormatId.isNullOrBlank())
        require(scene == null || descriptor != null && scene.atlasGeneration == descriptor.generation &&
            scene.sourceRevision == descriptor.sourceRevision && scene.codecFormatId == descriptor.codecFormatId)
        invalidateSubmission?.invoke()
        installed = descriptor
        timedCrop = null
        highestCallbackUs = -1L
        waitingForTimeline = descriptor != null && awaitTimeline
        staged = null
        sampleScene = null
        publishedScene = scene
        compatibleSubmission = null
        invalidateSubmission = null
        compatibleFloorPtsNs = 0L
        submitted = 0L
        // A rollback may return to the still-attached old Surface. Its actual
        // output acknowledgement remains valid, but none of its old frame metadata does.
        clearFrames()
    }

    /** Load validation and frame arrival can race on an active Media3 player. */
    fun confirmTimeline(descriptor: InstalledAtlasDescriptor): Boolean {
        val notify = synchronized(this) {
            if (installed !== descriptor) return false
            if (!waitingForTimeline) return true
            waitingForTimeline = false
            wake
        }
        notify?.invoke()
        return true
    }

    /** The caller must reserve an unserved boundary
     * in the same media timebase as codecFrame before staging. A seek on
     * that timeline clears callback evidence but keeps both crop maps. */
    @Synchronized fun stageAtPresentationTime(current: InstalledAtlasDescriptor, next: InstalledAtlasDescriptor,
                                              scene: VideoScene, firstUs: Long, currentScene: VideoScene? = null): Boolean {
        val old = publishedScene ?: currentScene ?: return false
        val incumbent = current.scene(old.width, old.height, old.windows.toList())
        val verified = next.scene(scene.width, scene.height, scene.windows.toList())
        val oldWindows = incumbent.windows.associate { it.id to it.source }
        val newWindows = verified.windows.associate { it.id to it.source }
        val fillsReservedSlot = current.encodedSlots == 2 && current.sourceLabels.size == 1 &&
            next.sourceLabels.size == 2 && next.sourceLabels.distinct().size == 2 &&
            current.sourceLabels.first() == next.sourceLabels.first() &&
            incumbent.windows.singleOrNull()?.source == 0 &&
            newWindows.filterValues { it == 0 } == oldWindows &&
            old.sameEncodedAtlasAs(verified)
        val sameMapping = current.sourceLabels == next.sourceLabels &&
            current.sourceLabels.size == current.encodedSlots && oldWindows == newWindows &&
            !old.sameEncodedAtlasAs(scene)
        if (!canReinstallInput(current) || waitingForTimeline || compatibleSubmission != null ||
            compatibleFloorPtsNs != 0L || firstUs !in 1..Long.MAX_VALUE / 1000L || firstUs <= highestCallbackUs ||
            current.owner !== next.owner || current.generation != next.generation ||
            current.codecFormatId != next.codecFormatId || (!sameMapping && !fillsReservedSlot) ||
            current.encodedSlots != next.encodedSlots ||
            current.displayWidth != next.displayWidth || current.displayHeight != next.displayHeight ||
            current.codedWidth != next.codedWidth || current.codedHeight != next.codedHeight ||
            current.frameRate != next.frameRate || current.sourceRevision == next.sourceRevision ||
            old.sourceRevision != current.sourceRevision || old.sources != current.encodedSlots ||
            !old.sameEncodedAtlasAs(incumbent) ||
            scene.sourceRevision != next.sourceRevision || scene.sources != next.encodedSlots ||
            !scene.sameEncodedAtlasAs(verified) ||
            verified.windows.map { it.source }.sorted() != next.sourceLabels.indices.toList()) return false
        try {
            incumbent.quads()
            verified.quads()
        } catch (_: IllegalArgumentException) { return false }
        publishedScene = incumbent
        timedCrop = TimedCrop(next, verified, firstUs, fillsReservedSlot)
        return true
    }

    @Synchronized fun ownsUnservedBoundary(next: InstalledAtlasDescriptor, firstUs: Long): Boolean {
        val crop = timedCrop ?: return false
        return crop.target === next && crop.firstUs == firstUs && crop.cancellable &&
            highestCallbackUs < firstUs && outputAcknowledged && surface != null
    }

    /** Only the owner of an unused reservation may roll it back. */
    @Synchronized fun cancelAtPresentationTime(next: InstalledAtlasDescriptor): Boolean {
        val crop = timedCrop ?: return false
        if (crop.target !== next || !crop.cancellable || highestCallbackUs >= crop.firstUs) return false
        timedCrop = null
        return true
    }

    /** The DASH publisher has confirmed that this suffix never became readable. */
    @Synchronized fun discardUnpublishedBoundary(next: InstalledAtlasDescriptor): Boolean {
        val crop = timedCrop ?: return false
        if (crop.target !== next) return false
        timedCrop = null
        sampleScene = publishedScene
        return true
    }

    /** Adopt the exact submitted revision without detaching its codec surface. */
    @Synchronized fun promoteReservedCamera(target: InstalledAtlasDescriptor): Boolean {
        val crop = timedCrop ?: return false
        if (!crop.fillsReservedSlot || crop.suppressed || crop.target !== target || submittedDescriptor() !== target) return false
        installed = target
        publishedScene = crop.scene
        timedCrop = null
        return true
    }

    /** Keep a published candidate's producer and decoder, but sample only
     * the incumbent programme while the rejected camera is still encoded.
     * This cannot undo a frame which already reached the display. */
    fun suppressPublishedReservedCamera(target: InstalledAtlasDescriptor): Boolean {
        val notify = synchronized(this) {
            val crop = timedCrop ?: return false
            val old = publishedScene ?: return false
            if (!crop.fillsReservedSlot || crop.target !== target || installed?.owner !== target.owner ||
                surface == null || !outputAcknowledged || old.windows.size != 1 ||
                old.windows.single().source != 0) return false
            if (crop.suppressed) return true
            val replacement = crop.scene.copy(width = old.width, height = old.height, windows = old.windows)
            try { replacement.quads() } catch (_: IllegalArgumentException) { return false }
            if (sampleScene === crop.scene) sampleScene = replacement
            crop.scene = replacement
            crop.suppressed = true
            crop.sampledLatch = 0L
            eligibleLatch = 0L
            wake
        }
        notify?.invoke()
        return true
    }

    /** Keep the actual two-source ownership after a suppressed frame is drawn.
     * Callers must adopt the same descriptor and keep its producer alive. */
    @Synchronized fun promoteSuppressedReservedCamera(target: InstalledAtlasDescriptor): Boolean {
        val crop = timedCrop ?: return false
        if (!crop.fillsReservedSlot || !crop.suppressed || !crop.suppressedSubmitted ||
            crop.target !== target || submittedDescriptor() !== target) return false
        installed = target
        publishedScene = crop.scene
        timedCrop = null
        return true
    }

    @Synchronized fun stageAdaptive(previous: InstalledAtlasDescriptor, target: InstalledAtlasDescriptor,
                                    scene: VideoScene, startUs: Long, hiddenTileIds: Set<Int> = emptySet(),
                                    source: Any? = null): Boolean {
        if (installed !== previous || previous.owner !== target.owner || staged != null || timedCrop != null ||
            !outputAcknowledged || surface == null || target.generation != previous.generation ||
            target.codecFormatId == previous.codecFormatId || target.codecFormatId == null ||
            startUs !in 0..Long.MAX_VALUE / 1000 || scene.codecFormatId != target.codecFormatId ||
            scene.atlasGeneration != target.generation || scene.sourceRevision != target.sourceRevision ||
            scene.windows.map { it.source }.sorted() != target.sourceLabels.indices.toList()) return false
        // Validate the entire source mapping before applying the visibility
        // mask. The GL thread can sample the target before Compose updates.
        val submitted = if (hiddenTileIds.isEmpty()) scene else {
            val ids = scene.windows.map { it.id }.toSet()
            if (ids.size != scene.windows.size || !ids.containsAll(hiddenTileIds) ||
                ids.size == hiddenTileIds.size) return false
            scene.copy(windows = scene.windows.filterNot { it.id in hiddenTileIds })
        }
        staged = Change(target, submitted, startUs * 1000, source, hiddenTileIds.toSet())
        return true
    }

    /** Called on the codec thread immediately before submitting a verified
     * replacement IDR. Keep the same lock order as submittedStage and swaps. */
    @Synchronized fun authorizeCatchUp(source:Any,cutUs:Long,revealUs:Long,claim:()->Boolean):Boolean {
        val change = staged ?: return false
        if (change.source !== source || !outputAcknowledged || surface == null ||
            change.startNs / 1000 != cutUs || change.submittedUs >= 0 ||
            revealUs <= lastSubmittedPtsUs || revealUs !in 0 until cutUs || !claim()) return false
        change.startNs = revealUs * 1000L
        return true
    }

    enum class Reduction { REDUCED, UNCHANGED, NO_STAGE, WRONG_OWNER, OUTPUT_CHANGED, STALE_SOURCE, INVALID_MASK }

    // Apply a cumulative visibility mask to the *same* armed source. This
    // may race the first decoder latch or even the first successful swap.
    // That swap proves the queue mapping only. A subsequent visibility
    // change always needs its own fresh latch for scene/motion evidence.
    @Synchronized fun reduceAdaptive(
        previous: InstalledAtlasDescriptor, source: Any, formatId: String,
        hiddenTileIds: Set<Int>, nowNs: () -> Long = System::nanoTime,
        pending: () -> Boolean,
    ): Reduction {
        val change = staged ?: return Reduction.NO_STAGE
        if (installed !== previous || change.target.owner !== previous.owner ||
            change.target.generation != previous.generation) return Reduction.WRONG_OWNER
        if (!outputAcknowledged || surface == null || surfaceGeneration != previous.generation)
            return Reduction.OUTPUT_CHANGED
        if (change.source !== source || change.target.codecFormatId != formatId || !pending())
            return Reduction.STALE_SOURCE
        val hidden = hiddenTileIds.toSet()
        if (hidden.isEmpty() || !hidden.containsAll(change.hidden)) return Reduction.INVALID_MASK
        if (hidden == change.hidden) return Reduction.UNCHANGED
        val windows = change.scene.windows
        val kept = windows.filterNot { it.id in hidden }
        if (kept.isEmpty() || windows.map { it.id }.toSet().size != windows.size ||
            windows.size - kept.size != hidden.size - change.hidden.size) return Reduction.INVALID_MASK
        val before = change.scene
        change.scene = before.copy(windows = kept)
        change.hidden = hidden
        if (sampleScene === before) sampleScene = change.scene
        // Covers a delayed swap, a redraw of an already sampled texture,
        // and a worker latch that has yet to reach allows(). Do not reset
        // the loader's accepted boundary or discard any queued media.
        reducedThroughNs = maxOf(reducedThroughNs,nowNs(),eligibleLatch,lastSubmittedLatch)
        eligibleLatch = 0L
        submitted = 0L
        return Reduction.REDUCED
    }

    @Synchronized fun cancelAdaptive() {
        // A render thread can already have latched the abandoned image. A
        // delayed swap must never complete a later request on this surface.
        staged?.let { change ->
            // Both representations share a generation. A cancelled swap must
            // not become evidence for the incumbent's PTS after the stage drops.
            submitted = 0L
            invalidateSubmission?.invoke()
            for (slot in representations.indices) {
                if (representations[slot] == change.target.codecFormatId) dimensionsMatch[slot] = false
            }
            if (candidateFrame || sampleScene === change.scene) {
                eligibleLatch = 0L
                candidateFrame = false
                sampleScene = publishedScene
            }
        }
        staged = null
        compatibleSubmission = null
        invalidateSubmission = null
    }

    @Synchronized fun submittedAdaptiveFrame(id: String, firstUs: Long): Boolean {
        val change = staged ?: return false
        return change.target.codecFormatId == id && firstUs >= change.startNs / 1000 &&
            firstUs == change.submittedUs && outputAcknowledged && installed?.generation == change.target.generation
    }

    @Synchronized fun expectedOutputFormat(current: String?): String? =
        staged?.target?.codecFormatId?.takeIf { it == current } ?: installed?.codecFormatId

    @Synchronized fun publishAdaptive(id: String, firstUs: Long): InstalledAtlasDescriptor? {
        val change = staged ?: return null
        if (!submittedAdaptiveFrame(id, firstUs)) return null
        installed = change.target
        compatibleFloorPtsNs = change.startNs
        publishedScene = change.scene
        staged = null
        compatibleSubmission = null
        invalidateSubmission = null
        return change.target
    }

    // The texture can change format one display frame before Compose sees
    // the new selection. Sample that image with its own immutable coordinates.
    @Synchronized fun sceneForSample(model: VideoScene): VideoScene {
        val next = sampleScene ?: return model
        timedCrop?.let { crop ->
            if (model.atlasGeneration != next.atlasGeneration || model.codecFormatId != next.codecFormatId) return model
            crop.sampledLatch = eligibleLatch
            if (crop.fillsReservedSlot) {
                // The UI may describe either revision while this picture is
                // latching. Slot visibility comes from the sampled revision.
                return next.copy(submissionRevision = model.submissionRevision)
            }
            if (model.sourceRevision == next.sourceRevision && model.sameEncodedAtlasAs(next)) return model
            if (model.width == next.width && model.height == next.height && model.windows == next.windows &&
                model.submissionRevision == next.submissionRevision) return next
            return next.copy(width = model.width, height = model.height, windows = model.windows,
                submissionRevision = model.submissionRevision)
        }
        return if (model.atlasGeneration == next.atlasGeneration && model.codecFormatId != next.codecFormatId)
            next else model
    }

    /** Keep the authorized UI revision bound throughout the latch check.
     * Only a verified timed crop may override its sampling coordinates. */
    @Synchronized fun boundSceneForSample(owner: Any?, model: VideoScene, timestampNs: Long, latchNs: Long,
                                          retainAuthorizedInput: Boolean): VideoScene? {
        val bound = retainAuthorizedInput || timedCrop != null
        if (bound && !ownsScene(model)) return null
        if (!allows(owner, model.atlasGeneration, timestampNs, latchNs, model.sourceRevision.takeIf { bound })) return null
        return if (timedCrop == null) model else sceneForSample(model)
    }

    /** The encoded image, Media3 format ID and attached Surface stay the same.
     * The caller may publish new labels only after observing the new media. */
    @Synchronized fun relabelCompatible(
        previous: InstalledAtlasDescriptor, next: InstalledAtlasDescriptor, firstCandidatePtsUs: Long,
    ): Boolean {
        if (timedCrop != null || firstCandidatePtsUs !in 0..(Long.MAX_VALUE / 1000L) ||
            firstCandidatePtsUs * 1000L < compatibleFloorPtsNs ||
            installed !== previous || next.owner !== previous.owner ||
            next.generation != previous.generation || !outputAcknowledged ||
            next.codedWidth != previous.codedWidth || next.codedHeight != previous.codedHeight ||
            !previous.scene(1f, 1f, emptyList()).sameEncodedAtlasAs(next.scene(1f, 1f, emptyList())) ||
            previous.codecFormatId != next.codecFormatId) return false
        installed = next
        compatibleFloorPtsNs = firstCandidatePtsUs * 1000L
        compatibleSubmission = null
        invalidateSubmission = null
        return true
    }

    @Synchronized fun current(generation: Long): Boolean =
        if (generation == 0L) installed == null else installed?.generation == generation

    @Synchronized fun attach(owner: Any, generation: Long, onOutput: () -> Unit = {}): Boolean {
        if (!current(generation)) return false
        if (surface === owner) return surfaceGeneration == generation
        surface = owner
        surfaceGeneration = generation
        outputAcknowledged = false
        submitted = 0L
        wake = onOutput
        clearFrames()
        return true
    }

    @Synchronized fun detach(owner: Any) {
        if (surface !== owner) return
        surface = null
        surfaceGeneration = 0L
        outputAcknowledged = false
        submitted = 0L
        wake = null
        clearFrames()
    }

    /** Media3 reports the actual Surface, not the player or the declared size.
     * Wake a paused renderer even when its first picture was latched before this event. */
    fun acknowledgeOutput(owner: Any): Boolean {
        val notify = synchronized(this) {
            if (surface !== owner || installed?.generation != surfaceGeneration) return false
            if (outputAcknowledged) return true
            outputAcknowledged = true
            wake
        }
        notify?.invoke()
        return true
    }

    // clearFrames alone deliberately retains the splice floor across a
    // surface reset. A proven whole-timeline reader is the only exception.
    // Fence the graph change and floor change together against codec callbacks.
    @Synchronized fun rebasePublished(id:String, rebase:()->Boolean):Boolean {
        if (staged!=null || timedCrop!=null || installed?.codecFormatId!=id || !outputAcknowledged ||
            compatibleSubmission!=null || !rebase()) return false
        compatibleFloorPtsNs=0L
        clearFrames()
        return true
    }

    @Synchronized fun clearFrames() {
        timedCrop?.let { it.cancellable = false; it.sampledLatch = 0L }
        reducedThroughNs = 0L
        lastSubmittedLatch = 0L
        lastSubmittedPtsUs = -1L
        next = 0L
        eligibleLatch = 0L
        candidateFrame = false
        // A clear renderer may already own the previous texture between
        // allows() and sceneForSample(). Invalidate its receipt, not its UVs.
        if (timedCrop == null) sampleScene = publishedScene
        invalidateSubmission?.invoke()
        staged?.submittedUs = -1L
        submitted = 0L
        pts.fill(Long.MIN_VALUE)
        representations.fill(null)
    }

    @Synchronized fun codecFrame(id: String?, width: Int, height: Int,
                                 ptsUs: Long, releaseNs: Long, callbackNs: Long, codecTimeUs: Long = ptsUs) {
        val atlas = staged?.target?.takeIf { it.codecFormatId == id } ?: installed ?: return
        if (surface == null || surfaceGeneration != atlas.generation ||
            ptsUs < 0L || ptsUs > Long.MAX_VALUE / 1000L || callbackNs <= 0L) return
        if (id == atlas.codecFormatId) highestCallbackUs = maxOf(highestCallbackUs, ptsUs)
        val slot = (next++ % pts.size).toInt()
        pts[slot] = ptsUs * 1000L
        codecPts[slot] = codecTimeUs * 1000L
        releases[slot] = releaseNs
        callbacks[slot] = callbackNs
        representations[slot] = id
        dimensionsMatch[slot] = id == atlas.codecFormatId &&
            ((width == atlas.displayWidth && height == atlas.displayHeight) ||
                (width == atlas.codedWidth && height == atlas.codedHeight))
    }

    /** Called while the sampled OES image is owned by the render context.
     * Require an exact, unique release/PTS match, not notification order.
     * An unmatched image may be drained but must never be sampled. */
    @Synchronized fun allows(owner: Any?, generation: Long, timestampNs: Long, latchNs: Long,
                             boundRevision: Long? = null): Boolean {
        if (generation == 0L) return installed == null // fixtures only, never an installed atlas
        val atlas = installed ?: return false
        if (waitingForTimeline || owner == null || surface !== owner || surfaceGeneration != generation ||
            atlas.generation != generation || !outputAcknowledged || timestampNs <= 0L || latchNs <= 0L) return false
        if (boundRevision != null && (boundRevision != atlas.sourceRevision || staged != null)) return false
        // Latch time is monotonic within the current surface epoch. PTS
        // and release times are not interchangeable and may reset on seek.
        if (latchNs < lastSubmittedLatch || latchNs <= reducedThroughNs) return false
        // The texture has changed on this output. A rejected newer latch
        // cannot leave the previous image eligible for a delayed swap.
        eligibleLatch = 0L
        var match = -1
        for (offset in 0 until minOf(next, pts.size.toLong()).toInt()) {
            val slot = ((next - 1 - offset) % pts.size).toInt()
            if (callbacks[slot] > latchNs ||
                !matchesCodecSurfaceTimestamp(timestampNs, codecPts[slot], releases[slot], latchNs)) continue
            if (match >= 0) return false
            match = slot
        }
        if (match < 0 || !dimensionsMatch[match]) return false
        // SurfaceTexture can use planned release time. A small backstep
        // in that clock alone does not imply that the picture went back.
        // Only reject an older, uniquely matched media PTS within one epoch.
        if (pts[match]/1000L < lastSubmittedPtsUs) return false
        val change = staged
        candidateFrame = change != null && representations[match] == change.target.codecFormatId &&
            pts[match] >= change.startNs
        val allowed = candidateFrame || (representations[match] == atlas.codecFormatId &&
            pts[match] >= compatibleFloorPtsNs && (change == null || change.submittedUs < 0L))
        if (allowed) {
            eligibleLatch = latchNs
            eligiblePtsUs = pts[match] / 1000L
            eligibleCallbackNs = callbacks[match]
            val crop = timedCrop
            crop?.sampledLatch = 0L
            sampleScene = when {
                candidateFrame -> change?.scene
                crop != null && eligiblePtsUs >= crop.firstUs -> crop.scene
                else -> publishedScene
            }
        }
        return allowed
    }

    /** Evidence only after successful EGL swap; not a physical scanout claim. */
    @Synchronized fun recordSubmission(owner: Any?, generation: Long, latchNs: Long,
                                       boundRevision: Long? = null): Boolean {
        if (generation == 0L) return installed == null
        if (owner == null || surface !== owner || surfaceGeneration != generation ||
            installed?.generation != generation || !outputAcknowledged || latchNs <= 0L ||
            latchNs <= reducedThroughNs || latchNs != eligibleLatch) return false
        if (boundRevision != null && (boundRevision != installed?.sourceRevision || staged != null)) return false
        timedCrop?.let { if (eligiblePtsUs >= it.firstUs && it.sampledLatch != latchNs) return false }
        if (latchNs > lastSubmittedLatch) {
            lastSubmittedLatch = latchNs
            lastSubmittedPtsUs = eligiblePtsUs
            uniqueSubmissions++
            if (staged == null || candidateFrame) {
                val accepted = compatibleSubmission?.invoke(eligiblePtsUs, eligibleCallbackNs) ?: true
                if (accepted && candidateFrame)
                    staged?.let { if (it.submittedUs < 0L) it.submittedUs = eligiblePtsUs }
            }
        }
        timedCrop?.let { crop ->
            if (crop.suppressed && eligiblePtsUs >= crop.firstUs && sampleScene === crop.scene)
                crop.suppressedSubmitted = true
        }
        submitted = generation
        return true
    }

    // Diagnostic only. During adaptive changes the local EGL swap can
    // precede publication of the corresponding descriptor on the host.
    fun stagedSubmission(owner: Any, scene: VideoScene, latchNs: Long, ptsUs: Long): Boolean =
        submittedStage(owner, scene, latchNs, ptsUs) != null

    @Synchronized fun submittedStage(owner: Any, scene: VideoScene, latchNs: Long, ptsUs: Long): InstalledAtlasDescriptor? {
        val change = staged ?: return null
        return change.target.takeIf { surface === owner && outputAcknowledged && candidateFrame &&
            change.scene === scene && scene.sourceRevision == change.target.sourceRevision &&
            surfaceGeneration == change.target.generation && change.submittedUs >= 0 &&
            ptsUs >= change.submittedUs && ptsUs == lastSubmittedPtsUs &&
            latchNs > 0 && lastSubmittedLatch == latchNs && eligibleLatch == latchNs }
    }

    // Only the same published representation and surface can corroborate
    // motion. Redrawing the last texture never advances its media time.
    /** A timed crop may change sampling without changing UI coordinates.
     * Ordinary staged layouts must still wait for their exact UI model. */
    @Synchronized fun drewTimedCrop(model: VideoScene, drawn: VideoScene): Boolean {
        val crop = timedCrop ?: return false
        val displayed = if (crop.fillsReservedSlot) crop.scene else model
        return ownsScene(model) && submittedDescriptor() === crop.target &&
            drawn.sourceRevision == crop.target.sourceRevision &&
            drawn.atlasGeneration == model.atlasGeneration && drawn.codecFormatId == model.codecFormatId &&
            drawn.width == displayed.width && drawn.height == displayed.height && drawn.windows == displayed.windows &&
            drawn.submissionRevision == model.submissionRevision && drawn.sameEncodedAtlasAs(crop.scene)
    }

    @Synchronized fun submittedDescriptor(): InstalledAtlasDescriptor? {
        if (lastSubmittedPtsUs < 0 || staged != null || submitted != installed?.generation ||
            !outputAcknowledged || surface == null) return null
        return timedCrop?.takeIf { lastSubmittedPtsUs >= it.firstUs }?.target ?: installed
    }

    @Synchronized fun installedSubmissionUs(atlas: InstalledAtlasDescriptor): Long? =
        lastSubmittedPtsUs.takeIf { submittedDescriptor() === atlas }

    @Synchronized fun bakedSourcePtsUs(owner: Any?, atlas: InstalledAtlasDescriptor, scene: VideoScene,
                                       latchNs: Long): Long? =
        eligiblePtsUs.takeIf { it >= 0L && owner != null && surface === owner && installed === atlas &&
            outputAcknowledged && surfaceGeneration == atlas.generation && ownsScene(scene) &&
            staged == null && timedCrop == null && latchNs > reducedThroughNs && latchNs == eligibleLatch }

    @Synchronized fun submittedFrameCount(): Long = uniqueSubmissions

    @Synchronized fun submittedGeneration(): Long? = submitted.takeIf { it > 0L && installed?.generation == it }
}
