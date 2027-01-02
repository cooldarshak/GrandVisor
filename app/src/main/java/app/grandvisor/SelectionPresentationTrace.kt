package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.SceneCodecTimestampCorrelation
import app.grandvisor.scene.VideoScene
import org.json.JSONObject

/** One diagnostic interaction. EGL timestamps are observations of the clear local window.
 * A gap in observations may also include missing driver timestamps. */
internal class SelectionPresentationTrace(
    val id: Long,
    val contentId: Long,
    val startNs: Long,
    private val requested: Set<String>,
    outgoing: SceneCodecTimestampCorrelation.Presented?,
    val tapElapsedMs:Long?=null,
    private val outputCallbacksBefore:JSONObject?=null,
    retainedAtTap:Map<Int,String> = emptyMap(),
    private val inputReceipt:PlanA31InputReceipt? = null,
    private val selectionPositionMs:Long? = null,
    outgoingTextureSwapNs:Long? = null,
    private val windowsBefore: Map<Int,String> = emptyMap(),
) {
    var cameraFailure: String? = null
    var submittedStageId:Long? = null
    var submittedCutUs: Long? = null
    var submittedProgressiveEpoch: Long? = null
    var submittedProgressiveReader: String? = null
    val switchTiming = A4SwitchTiming(startNs, intent = id)
    var directorWaitMs: Double? = null
    var naturalDirectorSignal: JSONObject? = null
    var controller: String = "OTHER"
    var route: String = "UNKNOWN"
    var preparation: String = "UNKNOWN"
    var speedAtIntent: Float? = null
    private val actionStages=PlanAActionTrace(id,-1,-1,-1,startNs)
    // Keep pending metadata on the short-lived action. A retired player must
    // never retain a session through an unanswered codec callback.
    private class PendingCodec(val atlas:InstalledAtlasDescriptor,val current:()->Boolean)
    @Volatile private var pendingCodec:PendingCodec?=null
    @Synchronized fun expectCodec(atlas:InstalledAtlasDescriptor,current:()->Boolean) {
        if (boundOwner != null || atlas.codecFormatId.isNullOrBlank() || pendingCodec?.atlas === atlas) return
        if (pendingCodec != null) actionStages.end(PlanAActionTrace.Stage.CODEC,PlanAActionTrace.End.MISSED)
        pendingCodec = PendingCodec(atlas,current).takeIf { actionStages.begin(PlanAActionTrace.Stage.CODEC) }
    }
    fun codecFrame(owner:Any, correlation:SceneCodecTimestampCorrelation, formatId:String?,
                   width:Int, height:Int, ptsUs:Long) {
        val pending = pendingCodec ?: return
        val atlas = pending.atlas
        if (owner !== atlas.owner || formatId != atlas.codecFormatId || ptsUs < 0L ||
            !((width == atlas.displayWidth && height == atlas.displayHeight) ||
              (width == atlas.codedWidth && height == atlas.codedHeight))) return
        if (!pending.current()) return
        val epoch = correlation.activeEpochFor(atlas) ?: return
        synchronized(this) {
            if (pendingCodec === pending && bindInstalledOwner(owner,atlas.generation,epoch)) {
                pendingCodec = null
                actionStages.end(PlanAActionTrace.Stage.CODEC,PlanAActionTrace.End.COMPLETE)
            }
        }
    }
    private var boundOwner:Any?=null
    private var boundOwnerId=-1L
    @Synchronized fun bindInstalledOwner(owner:Any,atlasGeneration:Long,codecEpoch:Long):Boolean {
        if(boundOwner!=null && boundOwner !== owner)return false
        val ownerId=if(boundOwner===owner)boundOwnerId else nextOwnerId.incrementAndGet()
        if(!actionStages.bind(ownerId,atlasGeneration,codecEpoch))return false
        boundOwner=owner;boundOwnerId=ownerId;return true
    }
    fun beginStage(stage:PlanAActionTrace.Stage,lane:Int=0)=actionStages.begin(stage,lane)
    fun endStage(stage:PlanAActionTrace.Stage,result:PlanAActionTrace.End,lane:Int=0)=actionStages.end(stage,result,lane)
    private var rollingPauseCause: String? = null
    private var rollingPauseNs: Long? = null
    // A pause command is distinct from a confirmed gap at the audio sink.
    @Synchronized fun rollingPause(reason: String, nowNs: Long = System.nanoTime()) {
        if (nowNs < startNs || rollingPauseNs != null) return
        rollingPauseCause = reason
        rollingPauseNs = nowNs
    }
    private val textureEdge = outgoingTextureSwapNs?.takeIf { it in 1..startNs && outgoing == null }
    private var lastNs = outgoing?.presentNs?.takeIf { it in 1..startNs } ?: textureEdge
    private val hasTapEdge = lastNs != null
    private var longestGapNs: Long? = null
    private var clippedGapNs: Long? = null
    private var candidateGapNs: Long? = null
    private var checkedAtlas: InstalledAtlasDescriptor? = null
    private var candidateAtlas: InstalledAtlasDescriptor? = null
    private var candidateEpoch = -1L
    private var candidatePtsUs = -1L
    private var candidateNs = -1L
    private var candidateFrame: SceneCodecTimestampCorrelation.FrameIdentity? = null
    private var firstMovingFrame: SceneCodecTimestampCorrelation.FrameIdentity? = null
    // A local texture can present the staged scene while the host is still
    // committing it. Track this time separately. It never satisfies motion,
    // continuity or publication gates, even when the operation succeeds.
    private class Staged(val revision: Long, val epoch: Long, val first: Long) {
        var last = 0L
        var ptsUs = -1L
        var frames = 0
        var largestGap = 0L
        var published: Long? = null
        var retainedVerified = true
        var firstPtsUs = -1L
        var precedingNs: Long? = null
    }
    private var staged: Staged? = null

    @Synchronized fun stagedSwap(revision: Long, frame: SceneCodecTimestampCorrelation.FrameIdentity, ns: Long,
                                 target: InstalledAtlasDescriptor? = null, scene: VideoScene? = null) {
        if (revision <= 0L || frame.latchNs !in startNs..ns || frame.callbackNs > ns || frame.ptsUs < 0) return
        val entry = staged?.takeIf { it.revision == revision && it.epoch == frame.generation }
            ?: Staged(revision,frame.generation,ns).also { staged = it }
        if (ns <= entry.last || frame.ptsUs <= entry.ptsUs || entry.published != null) return
        if (entry.frames > 0) entry.largestGap = maxOf(entry.largestGap,ns-entry.last)
        if (entry.frames == 0) {
            entry.firstPtsUs = frame.ptsUs
            entry.precedingNs = lastNs
        }
        entry.retainedVerified = entry.retainedVerified && retained.isNotEmpty() && target != null &&
            scene != null && target.generation == scene.atlasGeneration && target.sourceRevision == revision &&
            scene.sourceRevision == revision && target.codecFormatId == frame.formatId &&
            retained.all { old -> scene.windows.any { window ->
                window.id == old.id && target.sourceLabels.getOrNull(window.source) == old.label
            } }
        entry.last = ns
        entry.ptsUs = frame.ptsUs
        entry.frames++
    }

    private var firstMovingNs: Long? = null
    private var confirmedMovingNs: Long? = null
    private var firstMovingEpoch: Long? = null
    private var confirmedMovingPtsUs: Long? = null
    private var firstMovingPtsUs: Long? = null
    private var firstMovingAtlasGeneration: Long? = null
    private var directFrame:DirectSelectionFrameReceipt?=null
    private var directSourcePreparedAtApply: Boolean? = null
    private var directSourceConsumed = false
    @Synchronized fun directPreloadAtApply(prepared: Boolean) { directSourcePreparedAtApply = prepared }
    @Synchronized fun directPreloadConsumed() { directSourceConsumed = true }
    val windowTiming = CameraWindowTiming(startNs)
    private val cameraGroups = org.json.JSONArray()
    private val startupCameraGroups = org.json.JSONArray()
    @Synchronized fun recordStartupCameraGroup(group:Int,beginNs:Long,endNs:Long,budgetMs:Long,outcome:String) {
        if (group < 0 || beginNs < startNs || endNs < beginNs || budgetMs <= 0 || startupCameraGroups.length() >= 2) return
        startupCameraGroups.put(JSONObject().put("group",group).put("beginFromIntentUs",(beginNs-startNs)/1000)
            .put("elapsedUs",(endNs-beginNs)/1000).put("budgetMs",budgetMs).put("outcome",outcome))
    }
    @Synchronized fun recordCameraGroup(group:Int,cached:Boolean,rearm:Boolean,beginNs:Long,endNs:Long,
                                         budgetMs:Long,outcome:String) {
        if (group < 0 || beginNs < startNs || endNs < beginNs || budgetMs <= 0 || cameraGroups.length() >= 3) return
        cameraGroups.put(JSONObject().put("group",group).put("retainedCacheHit",cached)
            .put("unclaimedRearm",rearm).put("beginFromIntentUs",(beginNs-startNs)/1000)
            .put("elapsedUs",(endNs-beginNs)/1000).put("budgetMs",budgetMs).put("outcome",outcome))
    }
    var coordinatorIntent: Long? = null
    private var protectedRollingSubmission: JSONObject? = null
    private var pairedReplacement: JSONObject? = null

    @Synchronized fun recordPairedReplacement(request: Long, receipt: PairedCameraReplacement.Evidence, receivedNs: Long) {
        if (coordinatorIntent != request || route != "SENDER_ONLY" || receivedNs < startNs ||
            receipt.revision <= 0L || pairedReplacement != null) return
        pairedReplacement = JSONObject().put("intent",id).put("revision",receipt.revision)
            .put("senderReceiptNs",receivedNs).put("audioHealthy",receipt.audioHealthy)
            .put("videoRead",receipt.videoRead?.json()).put("originRead",receipt.originRead?.json())
    }

    @Synchronized fun recordProtectedRolling(request: Long, revision: Long, epoch: Long,
                                             firstNs: Long, secondNs: Long, firstPtsUs: Long, secondPtsUs: Long,
                                             audio: String, sourceRead: JSONObject?) {
        if (coordinatorIntent != request || route != "SECURE" || firstNs < startNs ||
            secondNs <= firstNs || secondPtsUs <= firstPtsUs || protectedRollingSubmission != null) return
        protectedRollingSubmission = JSONObject().put("intent",id).put("revision",revision).put("epoch",epoch)
            .put("firstNs",firstNs).put("secondNs",secondNs).put("firstPtsUs",firstPtsUs)
            .put("secondPtsUs",secondPtsUs).put("decoderCount",1).put("audio",audio)
            .put("scope","PROTECTED_ROLLING_SUBMISSION")
            .put("outputVersion",sourceRead?.optLong("outputVersion"))
            .put("sourceRead",sourceRead?.takeIf { it.optLong("endNs",Long.MAX_VALUE) <= firstNs })
    }

    private var cameraQueue: JSONObject? = null
    @Synchronized fun recordCameraQueue(timing: app.grandvisor.tiled.ArchiveVideoSplice.Timing?,
                                        resumedNs: Long, networkRead: CameraDecision.NetworkRead?) {
        if (timing == null || timing.armed < startNs || cameraQueue != null) return
        cameraQueue = JSONObject().put("group",timing.group).put("submittedPtsUs",timing.ptsUs)
            .put("armedFromTapNs",timing.armed-startNs).put("claimFromTapNs",timing.claimed-startNs)
            .put("openedFromTapNs",timing.opened-startNs).put("submittedFromTapNs",timing.submitted-startNs)
            .put("swapToResumeNs", if (timing.swapNs > 0 && resumedNs >= timing.swapNs)
                resumedNs - timing.swapNs else JSONObject.NULL)
            .put("verifiedFromTapNs", System.nanoTime() - startNs)
            .put("scope","MEDIA3_QUEUE_TO_CODEC_CALLBACK_NOT_DISPLAY")
            .put("submittedRead", networkRead?.takeIf { it.traceIntent == id && it.group == timing.group }?.let {
                JSONObject().put("intent",it.traceIntent).put("group",it.group).put("lane",it.lane)
                    .put("requestId",it.requestId).put("bytes",it.bytes).put("prefix",it.prefix)
            })
    }
    @Synchronized fun publishedCameraQueue() {
        cameraQueue?.put("publishedFromTapNs", System.nanoTime() - startNs)
    }
    private var warmedMetadataConsumption:JSONObject?=null
    private var pickerOutput:JSONObject?=null
    private var pickerDelivery:JSONObject?=null

    fun requests(label:String) = label in requested
    fun requestedLane(label:String) = requested.indexOf(label)

    @Synchronized fun recordPickerPublication(proof:app.grandvisor.tiled.PickerReadProof, label:String) {
        if (label in requested && proof.action == id && proof.tapNs == startNs && pickerOutput == null)
            pickerOutput = proof.output()
    }

    @Synchronized fun recordPickerDelivery(read:JSONObject) {
        if (read.optLong("action") != id || read.optLong("tapMonotonicNs") != startNs ||
            read.optString("scope") != "COMPLETE_LOCAL_MEDIA3_READ" || pickerDelivery != null) return
        // A foreground reader can finish before the producer leaves its logging path.
        pickerDelivery = read
    }
    @Synchronized fun recordWarmedMetadataConsumption(epoch:Long,playlists:Int,initializations:Int,fragments:Int,
                                                     receipt:Long=0L,prepared:Boolean=false,joined:Int=0){
        if(epoch<=0||playlists<0||initializations<0||fragments<0)return
        warmedMetadataConsumption=JSONObject().put("scope","EXACT_PROMOTED_PICKER_RECEIPT")
            .put("receipt",receipt).put("preparedFragment",prepared).put("joinedReads",joined)
            .put("cacheEpoch",epoch).put("playlists",playlists).put("initializations",initializations).put("fragments",fragments)
    }
    @Synchronized fun directRendered(receipt:DirectSelectionFrameReceipt):Boolean {
        val tap=tapElapsedMs?:return false
        if(requested.size!=1 || receipt.sourceLabel !in requested || receipt.renderedElapsedMs<tap ||
            receipt.callbackNs<startNs)return false
        if(directFrame==null)directFrame=receipt
        return true
    }
    private var lastOutgoingNs = lastNs
    private var viewCallbackNs: Long? = null
    private var observed = 0L
    private var expectedWindows: Map<Int, String>? = null
    private var removedWindowIds: Set<Int>? = null
    @Volatile var needsWindowIdentities = true
        private set

    @Synchronized fun bindWindowIdentities(windows: Map<Int, String>) {
        if (windows.size == requested.size && windows.values.toSet() == requested && needsWindowIdentities) {
            expectedWindows = windows
            needsWindowIdentities = false
            checkedScene = null
        }
    }

    // A retained camera can still be moving before the final mapping
    // exists. Track its real tile and source independently of the arrival
    // receipt. Cross an epoch only after another advancing pair.
    private class Retained(val id:Int,val label:String) {
        var atlas:InstalledAtlasDescriptor?=null
        var epoch=-1L
        var pts=-1L
        var firstNs=0L
        var lastNs=0L
        var advances=0L
        var longestNs=0L
        var segments=0
        var confirmed=false
        fun observe(current:InstalledAtlasDescriptor, scene:VideoScene,
                    frame:SceneCodecTimestampCorrelation.FrameIdentity, now:Long) {
            if (frame.ptsUs < 0L || scene.windows.none {
                    it.id==id && current.sourceLabels.getOrNull(it.source)==label
                }) {
                atlas=null
                return
            }
            if (atlas !== current || epoch != frame.generation || frame.ptsUs < pts) {
                atlas=current
                epoch=frame.generation
                pts=frame.ptsUs
                firstNs=now
                confirmed=false
                return
            }
            if (frame.ptsUs==pts) return
            if (!confirmed) {
                if (lastNs>0L) longestNs=maxOf(longestNs,firstNs-lastNs)
                lastNs=firstNs
                segments++
                confirmed=true
            }
            longestNs=maxOf(longestNs,now-lastNs)
            lastNs=now
            pts=frame.ptsUs
            advances++
        }
    }
    private val retained=retainedAtTap.mapNotNull { (id,label) ->
        if(label in requested) Retained(id,label) else null
    }

    private var checkedScene: VideoScene? = null
    private var requestedVisible = false
    private data class WindowFrame(val atlas: InstalledAtlasDescriptor, val epoch: Long, val ptsUs: Long,
                                   val elapsedNs: Long, val confirmedNs: Long? = null, var latestPtsUs: Long = ptsUs)
    private var matchedWindows: Set<String> = emptySet()
    private val windowCandidates = mutableMapOf<String, WindowFrame>()
    private val firstAdvancingWindows = mutableMapOf<String, WindowFrame>()

    @Synchronized fun uiFrame(nowNs: Long) { viewCallbackNs = nowNs }
    fun inputFrameCommitted(nowNs:Long) { inputReceipt?.frameCommitted(nowNs) }
    // An already-drawn frame can commit after a subsequent Apply closes
    // this trace. Expose only its own input snapshot, never the next trace.
    fun inputSnapshot():JSONObject? = inputReceipt?.json("ACCEPTED")

    private var textureEvidence: Boolean? = if (hasTapEdge) textureEdge != null else null
    private var firstLayoutNs: Long? = null
    @Synchronized fun presented(
        atlas: InstalledAtlasDescriptor?, scene: VideoScene?,
        identity: SceneCodecTimestampCorrelation.FrameIdentity, nowNs: Long, textureSwap:Boolean = false,
    ) {
        if (nowNs < startNs || nowNs <= (lastNs ?: 0L) || atlas == null || scene == null ||
            atlas.codecFormatId == null || atlas.codecFormatId != identity.formatId ||
            atlas.generation != scene.atlasGeneration || atlas.sourceRevision != scene.sourceRevision) return
        if (textureEvidence != null && textureEvidence != textureSwap) return
        textureEvidence = textureSwap
        if (textureSwap) staged?.let { pending ->
            if (pending.published == null && pending.revision == atlas.sourceRevision &&
                pending.revision == scene.sourceRevision && pending.epoch == identity.generation &&
                nowNs >= pending.last && identity.ptsUs >= pending.ptsUs) pending.published = nowNs
        }
        val previous = lastNs
        if (previous != null) {
            longestGapNs = maxOf(longestGapNs ?: 0L, nowNs - previous)
            if (firstMovingNs == null)
                clippedGapNs = maxOf(clippedGapNs ?: 0L, nowNs - maxOf(previous, startNs))
        }
        lastNs = nowNs
        observed++
        retained.forEach { it.observe(atlas,scene,identity,nowNs) }
        // Qualify the sources actually included in this swap. A replacement may
        // reuse a tile ID while its previous atlas is still moving.
        val expected = expectedWindows
        if (checkedAtlas !== atlas) {
            checkedAtlas = atlas
            checkedScene = null
        }
        if (checkedScene !== scene) {
            // Removing cameras can immediately enlarge the surviving windows while the old
            // atlas still carries now-hidden sources. Only pixels in this swap count.
            requestedVisible = scene.windows.size == requested.size &&
                expected != null && scene.windows.all { window ->
                    expected[window.id]?.let { it == atlas.sourceLabels.getOrNull(window.source) } == true
                } && scene.windows.map { it.id }.toSet().size == requested.size
            matchedWindows = if (expected == null) emptySet() else scene.windows.mapNotNull { window ->
                expected[window.id]?.takeIf { it == atlas.sourceLabels.getOrNull(window.source) }
            }.toSet()
            windowCandidates.keys.retainAll(matchedWindows)
            if (firstMovingNs==null) firstAdvancingWindows.keys.retainAll(matchedWindows)
            checkedScene = scene
        }
        if (requestedVisible && firstLayoutNs == null) firstLayoutNs = nowNs
        for (label in matchedWindows) {
            // An earlier partial scene can contain surviving cameras.
            // Do not let its timestamps stand in for the final atlas.
            if (firstMovingNs != null) break
            val confirmed=firstAdvancingWindows[label]
            if (confirmed != null) {
                if (confirmed.atlas === atlas && confirmed.epoch == identity.generation &&
                    confirmed.latestPtsUs <= identity.ptsUs) {
                    confirmed.latestPtsUs=identity.ptsUs
                    continue
                }
                firstAdvancingWindows.remove(label)
                windowCandidates.remove(label)
            }
            val prior = windowCandidates[label]
            if (prior == null || prior.atlas !== atlas || prior.epoch != identity.generation || identity.ptsUs < prior.ptsUs)
                windowCandidates[label] = WindowFrame(atlas, identity.generation, identity.ptsUs, nowNs)
            else if (identity.ptsUs > prior.ptsUs && nowNs >= prior.elapsedNs)
                firstAdvancingWindows[label] = prior.copy(confirmedNs = nowNs, latestPtsUs=identity.ptsUs)
        }
        if (!requestedVisible) {
            candidateAtlas = null
            if (firstMovingNs == null) lastOutgoingNs = nowNs
            return
        }
        if (candidateAtlas !== atlas || candidateEpoch != identity.generation || identity.ptsUs < candidatePtsUs) {
            actionStages.end(PlanAActionTrace.Stage.EGL_MOTION_CONFIRMATION,PlanAActionTrace.End.MISSED)
            actionStages.begin(PlanAActionTrace.Stage.EGL_MOTION_CONFIRMATION)
            candidateAtlas = atlas
            candidateEpoch = identity.generation
            candidateNs = nowNs
            candidateFrame = identity
            candidateGapNs = clippedGapNs
        } else if (identity.ptsUs > candidatePtsUs && firstMovingNs == null) {
            actionStages.end(PlanAActionTrace.Stage.EGL_MOTION_CONFIRMATION,PlanAActionTrace.End.COMPLETE)
            firstMovingNs = candidateNs
            firstMovingFrame = candidateFrame
            confirmedMovingNs = nowNs
            confirmedMovingPtsUs = identity.ptsUs
            firstMovingEpoch = candidateEpoch
            firstMovingPtsUs = candidatePtsUs
            firstMovingAtlasGeneration = atlas.generation
            // Both increasing PTS were observed with the exact requested
            // mapping. Hidden crops may still exist in the coded atlas.
            if (expected != null && windowsBefore.size > expected.size &&
                windowsBefore.values.toSet().size == windowsBefore.size &&
                expected.all { (id, label) -> windowsBefore[id] == label }) {
                removedWindowIds = windowsBefore.keys - expected.keys
            }
            clippedGapNs = candidateGapNs
        }
        candidatePtsUs = identity.ptsUs
    }

    // AVC draws one complete, ordered camera row per swap. It owns no HEVC
    // atlas. Never manufacture an atlas generation or per-source codec PTS.
    private var avcAtMotion: JSONObject? = null
    @Synchronized fun captureAvcOwners(generation: Long, snapshot: JSONObject) {
        if (avcMotionNs != null && generation == avcGeneration && avcAtMotion == null) avcAtMotion = snapshot
    }
    private var retainedAvc = false
    private var avcMotionNs: Long? = null
    private var avcTextureNs: Long? = null
    private var avcConfirmedNs: Long? = null
    private var avcGeneration: Long? = null
    private var avcMediaUs: Long? = null
    @Synchronized fun avcMotion(labels: Set<String>, generation: Long, proof: AvcSwapPair.PairProof, textureNs: Long, projected: Boolean = false) {
        val (firstNs, confirmedNs, firstUs, mediaUs) = proof
        if (observedMovement() || labels != requested || labels.isEmpty() || (labels.size == 1 && !projected) || generation <= 0 ||
            firstNs < startNs || confirmedNs <= firstNs || firstUs < 0 || mediaUs <= firstUs ||
            textureNs < confirmedNs) return
        firstLayoutNs = firstNs
        if (projected && proof.previousNs in 1 until firstNs) {
            // Upper bound includes any old-scene swaps during the UI change.
            clippedGapNs = maxOf(firstNs - maxOf(startNs, proof.previousNs), confirmedNs - firstNs)
            longestGapNs = maxOf(firstNs - proof.previousNs, confirmedNs - firstNs)
        }
        retainedAvc = projected
        avcTextureNs = textureNs
        avcMotionNs = firstNs
        avcConfirmedNs = confirmedNs
        avcGeneration = generation
        avcMediaUs = mediaUs
    }

    @Synchronized fun motionOutcome() = when {
        avcMotionNs != null -> "MOVING_REQUESTED_AVC"
        firstMovingNs != null -> "MOVING_REQUESTED_ATLAS"
        else -> null
    }

    @Synchronized fun observedMovement() = firstMovingNs != null || avcMotionNs != null

    private companion object { val nextOwnerId=java.util.concurrent.atomic.AtomicLong() }

    @Synchronized fun report(outcome: String): JSONObject {
        if(outcome!="IN_PROGRESS") pendingCodec=null
        if(outcome!="IN_PROGRESS")actionStages.finish(when(outcome) {
            "MOVING_REQUESTED_AVC", "MOVING_REQUESTED_ATLAS" -> PlanAActionTrace.End.COMPLETE
            "SUPERSEDED", "LOGGING_STOPPED", "OUTPUT_CHANGED" -> PlanAActionTrace.End.CANCELLED
            else -> PlanAActionTrace.End.MISSED
        })
        fun fromTap(ns: Long?): Any = ns?.let { (it - startNs) / 1_000_000.0 } ?: JSONObject.NULL
        val direct=directFrame
        val prepareStart=direct?.let{frame->frame.prepareDispatchNs?.takeIf{it<=frame.callbackNs}}
        val prepareEnd=direct?.let{frame->frame.prepareReturnNs?.takeIf{
            it<=frame.callbackNs&&prepareStart!=null&&it>=prepareStart}}
        return JSONObject().put("id", id).put("contentId", contentId).put("tapMonotonicNs", startNs)
            .put("intent",id).put("clock","MONOTONIC").put("trace",A12Trace.snapshot(id))
            .put("firstMovingNs",firstMovingNs).put("confirmedMovingNs",confirmedMovingNs)
            .put("confirmedMovingCodecPtsUs",confirmedMovingPtsUs)
            .apply {
                removedWindowIds?.let { removed ->
                    put("removal",JSONObject().put("intent",id)
                        .put("before",org.json.JSONArray(windowsBefore.keys.sorted()))
                        .put("removed",org.json.JSONArray(removed.sorted()))
                        .put("visible",org.json.JSONArray(requireNotNull(expectedWindows).keys.sorted()))
                        .put("firstNs",firstMovingNs).put("secondNs",confirmedMovingNs)
                        .put("atlasGeneration",firstMovingAtlasGeneration))
                }
            }
            .put("requestedSources", org.json.JSONArray(requested.toList())).put("outcome", outcome)
            .put("selectionPositionMs",selectionPositionMs ?: JSONObject.NULL)
            .put("input",inputReceipt?.json("ACCEPTED") ?: JSONObject.NULL)
            .put("addedSources",org.json.JSONArray(requested - retained.map { it.label }.toSet()))
            .put("firstRollingPauseCommand", rollingPauseCause ?: JSONObject.NULL)
            .put("firstRollingPauseCommandMs", fromTap(rollingPauseNs))
            .put("outputCallbacksBefore",outputCallbacksBefore ?: JSONObject.NULL)
            .put("nextUiFrameCallbackMs", fromTap(viewCallbackNs))
            .put("lastOutgoingEglRelativeToTapMs", fromTap(lastOutgoingNs))
            .put("stagedEgl", staged?.let { pending ->
                JSONObject().put("scope","STAGED_TEXTURE_SWAPS_NOT_QUALIFICATION")
                    .put("sourceRevision",pending.revision).put("codecEpoch",pending.epoch)
                    .put("retainedMoving",pending.retainedVerified && pending.frames >= 2)
                    .put("ptsAdvanceUs",pending.ptsUs-pending.firstPtsUs)
                    .put("maxBridgedSwapGapMs",pending.precedingNs?.let { prior ->
                        pending.published?.takeIf { pending.retainedVerified && pending.frames >= 2 &&
                            prior <= pending.first }?.let { published -> maxOf(pending.first - prior,
                                pending.largestGap, published - pending.last) / 1e6 }
                    } ?: JSONObject.NULL)
                    .put("uniqueFrames",pending.frames).put("firstMs",fromTap(pending.first))
                    .put("lastMs",fromTap(pending.last)).put("maxGapMs",
                        if (pending.frames > 1) pending.largestGap / 1e6 else JSONObject.NULL)
                    .put("firstToPublishedSwapMs",pending.published?.let { (it-pending.first)/1e6 } ?: JSONObject.NULL)
            } ?: JSONObject.NULL)
            .apply { if (retainedAvc && requested.size == 1) put("operation","REMOVE") }
            .put("avcAtMotion", avcAtMotion ?: JSONObject.NULL)
            .put("avcMotion", avcMotionNs?.let {
                JSONObject().put("scope","AVC_MATCHED_EGL_SWAPS").put("retainedProjection",retainedAvc)
                    .put("firstMs",fromTap(it)).put("confirmedMs",fromTap(avcConfirmedNs))
                    .put("textureMs",fromTap(avcTextureNs)).put("generation",avcGeneration).put("latestProgrammeUs",avcMediaUs)
                    .put("sources",org.json.JSONArray(requested.toList()))
            } ?: JSONObject.NULL)
            // Use the identity that actually advanced in this requested
            // layout. A promoted frame may already have been decoded at tap.
            .put("firstMovingFrameTiming",firstMovingFrame?.let { frame ->
                val armed = cameraQueue?.optLong("armedFromTapNs",-1L)?.takeIf { it >= 0L }?.plus(startNs)
                val callback = frame.callbackNs.takeIf { it > 0 && it <= frame.latchNs }
                val latch = frame.latchNs.takeIf { it > 0 && it <= (firstMovingNs ?: 0L) }
                fun elapsed(a: Long?, b: Long?): Any =
                    if (a == null || b == null || b < a) JSONObject.NULL else (b-a)/1e6
                JSONObject().put("tapToArmMs",elapsed(startNs,armed))
                    .put("armToCodecCallbackMs",elapsed(armed,callback))
                    .put("callbackToLatchMs",elapsed(callback,latch))
                    .put("latchToPresentationMs",elapsed(latch,firstMovingNs))
                    .put("presentationToConfirmationMs",elapsed(firstMovingNs,confirmedMovingNs))
                    .put("codecBeforeInput",callback?.let { it < startNs } ?: JSONObject.NULL)
                    .put("scope",if (textureEvidence == true) "MEDIA3_METADATA_TO_SWAP" else "MEDIA3_METADATA_TO_EGL")
            } ?: JSONObject.NULL)
            .put("firstMovingRequestedAtlasEglMs", fromTap(firstMovingNs))
            .put("confirmedMovingRequestedAtlasEglMs", fromTap(confirmedMovingNs))
            .put("firstMatchingLayoutMs", fromTap(firstLayoutNs))
            .put("frameEvidenceScope",when(textureEvidence) {
                true -> "TEXTURE_VIEW_SWAP_SUBMISSION"
                false -> "EGL_COMPOSITOR_TIMESTAMP"
                null -> "UNVERIFIED"
            })
            .put("firstMovingCodecEpoch",firstMovingEpoch ?: JSONObject.NULL)
            .put("firstMovingCodecPtsUs",firstMovingPtsUs ?: JSONObject.NULL)
            .put("firstMovingAtlasGeneration",firstMovingAtlasGeneration ?: JSONObject.NULL)
            .put("retainedEglByFeed",JSONObject().also { rows ->
                retained.forEach { feed ->
                    rows.put(feed.label,JSONObject().put("tileId",feed.id)
                        .put("advancingPairs",feed.advances).put("confirmedSegments",feed.segments)
                        .put("lastAdvancingMs",fromTap(feed.lastNs.takeIf { it>0L }))
                        .put("longestObservedGapMs",if(feed.advances>0)feed.longestNs/1_000_000.0 else JSONObject.NULL))
                }
            })
            .put("firstMovingFrameByFeed", JSONObject().also { receipt ->
                firstAdvancingWindows.forEach { (label, frame) ->
                    receipt.put(label, JSONObject().put("tapToEglMs", fromTap(frame.elapsedNs))
                        .put("confirmationMs",fromTap(frame.confirmedNs))
                        .put("firstNs",frame.elapsedNs).put("secondNs",frame.confirmedNs)
                        .put("handlerToAdvancingSubmissionMs",
                            inputReceipt?.handlerToFrameMs(frame.elapsedNs) ?: JSONObject.NULL)
                        .put("programmePtsUs", frame.ptsUs).put("atlasGeneration", frame.atlas.generation)
                        .put("codecEpoch",frame.epoch))
                }
            })
            .put("firstRequestedDirectCodecCallbackMs",fromTap(directFrame?.callbackNs))
            .put("firstRequestedDirectCodecRenderElapsedMs",directFrame?.renderedElapsedMs?.let{it-(tapElapsedMs?:it)}?:JSONObject.NULL)
            .put("directOutputSurfaceGeneration",directFrame?.surfaceGeneration?:JSONObject.NULL)
            .put("directOutputSeekSerial",directFrame?.seekSerial?:JSONObject.NULL)
            .put("directOutputFrameSerial",directFrame?.frameSerial?:JSONObject.NULL)
            .put("directOutputOwner",directFrame?.ownerId?:JSONObject.NULL)
            .put("directPrepareDispatchRelativeToTapMs",fromTap(prepareStart))
            .put("directPrepareReturnRelativeToTapMs",fromTap(prepareEnd))
            .put("directPrepareToCodecCallbackMs",if(direct!=null&&prepareStart!=null)(direct.callbackNs-prepareStart)/1_000_000.0 else JSONObject.NULL)
            .put("directPrepareBeforeTap",prepareStart?.let{it<startNs}?:JSONObject.NULL)
            .put("directSourcePreload", directSourcePreparedAtApply?.let {
                JSONObject().put("preparedAtApply", it).put("consumed", directSourceConsumed)
            } ?: JSONObject.NULL)
            .put("physicalPictureVerdict","UNKNOWN")
            .put("longestObservedEglGapMs", longestGapNs?.let { it / 1_000_000.0 } ?: JSONObject.NULL)
            .put("longestObservedEglGapWithinInteractionMs", clippedGapNs?.let { it / 1_000_000.0 } ?: JSONObject.NULL)
            .put("hasTapEglEdge", hasTapEdge)
            .put("tapTextureSwapAgeMs",textureEdge?.let { (startNs-it)/1e6 } ?: JSONObject.NULL)
            .put("hasMovingRequestedEglEdge", firstMovingNs != null)
            .put("qualifiedEglFrames", observed)
            .put("eglMotionEvidence", when {
                firstMovingNs != null -> "MATCHED_ATLAS_MOTION"
                observed == 0L -> "NO_CORRELATED_EGL_TIMESTAMPS"
                !requestedVisible -> "REQUESTED_ATLAS_NOT_MATCHED"
                else -> "SECOND_ADVANCING_FRAME_MISSING"
            })
            .put("cameraStartupPreparation",org.json.JSONArray((0 until startupCameraGroups.length()).map { startupCameraGroups.getJSONObject(it) }))
            .put("switchTiming",switchTiming.snapshot())
            .put("uiWindow",windowTiming.snapshot())
            .put("cameraQueue",cameraQueue ?: JSONObject.NULL)
            .put("protectedRolling",protectedRollingSubmission)
            .put("pairedReplacement",pairedReplacement)
            .put("cameraPreparation",org.json.JSONArray((0 until cameraGroups.length()).map { cameraGroups.getJSONObject(it) }))
            .put("warmedMetadataConsumption",warmedMetadataConsumption?:JSONObject.NULL)
            .put("verifiedPickerOutput",pickerOutput?:JSONObject.NULL)
            .put("pickerDelivery",pickerDelivery?:JSONObject.NULL)
            .put("actionStages",actionStages.receipt())
            .put("scope",when {
                directFrame!=null -> "DIRECT_CODEC_CALLBACK_NOT_PHYSICAL"
                textureEvidence==true -> "TEXTURE_VIEW_SWAP_SUBMISSION_NOT_PHYSICAL"
                else -> "CLEAR_LOCAL_EGL_TIMESTAMPS_CAMERAS_BY_ATLAS_METADATA"
            })
    }
}
