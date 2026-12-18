package app.grandvisor.scene

import org.json.JSONArray
import org.json.JSONObject

/** Scoped to one command on one codec correlation owner. Counts only actual
 * successful video submissions with advancing matched timestamps. Does not
 * infer pixel motion, scanout, or audibility from a moving programme clock. */
internal class SelectionSwapEvidence private constructor(
    private var startNs: Long, private val trackCodecRecovery: Boolean,
) {
    constructor(startNs: Long) : this(startNs, true)

    data class Target(val revision:Long, val slots:Map<Int,Int>)
    private data class Track(val source:Int, val first:Long, var last:Long, var pts:Long,
                        val firstFrame:SceneCodecTimestampCorrelation.FrameIdentity,
                        var secondPts:Long=-1,
                        var second:Long=0, var maxGap:Long=0, var samples:Int=1)
    private val tracks = mutableMapOf<Int,Track>()
    private var visible:List<VideoWindow>? = null
    private var previous = emptyMap<Int,Track>()
    private var atLayoutChange = emptyMap<Int,Track>()
    private var initial: Target? = null
    private var beforeCommand = emptyMap<Int,Long>()
    private var revision = -1L
    private var epoch = -1L
    private var generation = -1L
    private var codecGeneration = -1L
    private var recoveryGeneration = -1L
    private var recovery: SelectionSwapEvidence? = null
    private var discontinuity = false
    private var uncorrelated = 0

    @Synchronized fun hasBaseline(target:Target):Boolean = !discontinuity &&
        revision == target.revision && target.slots.isNotEmpty() &&
        target.slots.all { (id,source) -> tracks[id]?.source == source }

    /** Freeze the last real submission before dispatch. A fast change can
     * otherwise arrive before even one old frame has been observed. */
    @Synchronized fun beginCommand(now:Long, target:Target?) {
        startNs = now
        initial = target
        if (target != null && hasBaseline(target)) {
            previous = tracks.toMap()
            beforeCommand = previous.mapValues { it.value.last }
            // Exclude gaps wholly before the command.
            for (track in previous.values) track.maxGap = 0
        }
        tracks.clear()
        visible = null
    }

    @Synchronized fun observe(scene:VideoScene, surface:Long, now:Long,
                              identity:SceneCodecTimestampCorrelation.FrameIdentity?) {
        if (now < startNs || scene.atlasGeneration <= 0) return
        if (identity == null || identity.latchNs < startNs || identity.latchNs > now ||
            identity.callbackNs > now || identity.ptsUs < 0) {
            uncorrelated++
            return
        }
        if (epoch != -1L && (epoch != surface || scene.sourceRevision < revision ||
                (revision == scene.sourceRevision && generation != scene.atlasGeneration))) {
            discontinuity = true
            return
        }
        if (codecGeneration != -1L && codecGeneration != identity.generation) {
            discontinuity = true
            // A newer correlation generation can show exact recovery within
            // the incumbent surface. Leave cross-generation continuity failed.
            if (trackCodecRecovery && identity.generation > codecGeneration &&
                identity.generation >= recoveryGeneration && generation == scene.atlasGeneration) {
                if (identity.generation > recoveryGeneration) {
                    recoveryGeneration = identity.generation
                    recovery = SelectionSwapEvidence(startNs, false)
                }
                recovery?.observe(scene, surface, now, identity)
            }
            return
        }
        val lastWindows = visible
        val sameSlots = lastWindows != null && lastWindows.size == scene.windows.size &&
            scene.windows.all { current -> lastWindows.any { it.id == current.id && it.source == current.source } }
        if (revision != scene.sourceRevision || !sameSlots) {
            visible = scene.windows
            // Never satisfy a new camera with the previous descriptor's two swaps,
            // even when tile ID, slot, decoder and input generation all match.
            if (initial == null) previous = tracks.toMap()
            // Removal by projection may reuse the old coded picture.
            atLayoutChange = if (initial?.revision == scene.sourceRevision)
                previous.mapValues { it.value.copy() } else previous
            tracks.clear()
            revision = scene.sourceRevision
        }
        epoch = surface
        generation = scene.atlasGeneration
        codecGeneration = identity.generation
        for (window in scene.windows) {
            if (window.width <= 0 || window.height <= 0 || window.source !in 0 until scene.sources) continue
            // Track the old camera by its original binding through intermediate
            // layouts. A recycled tile or slot from a new revision cannot replace it.
            val old = previous[window.id]
            if (initial?.revision == revision && old != null && old.source == window.source &&
                now > old.last && identity.ptsUs > old.pts) {
                old.maxGap = maxOf(old.maxGap,now-old.last)
                old.last = now
                old.pts = identity.ptsUs
            }
            val track = tracks[window.id]
            if (track == null || track.source != window.source) {
                if (tracks.size < 32 || track != null)
                    tracks[window.id] = Track(window.source,now,now,identity.ptsUs,identity)
            } else if (now > track.last && identity.ptsUs > track.pts) {
                if (track.second == 0L) {
                    track.second = now
                    track.secondPts = identity.ptsUs
                }
                track.maxGap = maxOf(track.maxGap,now-track.last)
                track.last = now
                track.pts = identity.ptsUs
                track.samples++
            }
        }
    }

    @Synchronized fun advanced(target:Target?):Boolean = !discontinuity && target != null &&
        revision == target.revision && target.slots.isNotEmpty() && visible?.size == target.slots.size &&
        target.slots.values.toSet().size == target.slots.size &&
        target.slots.all { (id,source) -> tracks[id]?.let { it.source == source && it.samples >= 2 } == true }

    @Synchronized fun postCodecEpochAdvanced(target: Target?): Boolean = recovery?.advanced(target) == true

    @Synchronized fun postCodecEpochReport(target: Target?): JSONObject? = recovery?.report(target, emptyMap())

    @Synchronized fun report(target:Target?, retained:Map<Int,Int?>):JSONObject {
        val rows = JSONArray()
        for ((id,source) in target?.slots.orEmpty()) {
            val track = tracks[id]?.takeIf { it.source == source && revision == target?.revision }
            val prior = retained[id]
            val row = JSONObject().put("tile",id).put("retained", prior != null)
                .put("expectedSource",source)
                .put("submittedFrames",track?.samples ?: 0)
            if (track != null) {
                row.put("source",track.source).put("firstSwapUs",(track.first-startNs)/1000)
                row.put("firstPtsUs",track.firstFrame.ptsUs)
                    .put("firstLatchUs",(track.firstFrame.latchNs-startNs)/1000)
                    .put("firstCodecCallbackUs",(track.firstFrame.callbackNs-startNs)/1000)
                val priorFrame = prior?.let { atLayoutChange[it] }
                val across = if (priorFrame != null) track.first-priorFrame.last else 0L
                if (priorFrame != null) {
                    row.put("previousTile",prior).put("previousSource",priorFrame.source)
                        .put("previousPtsUs",priorFrame.pts)
                        .put("previousSwapUs",(priorFrame.last-startNs)/1000)
                    beforeCommand[prior]?.let { row.put("preCommandSwapUs",(it-startNs)/1000) }
                }
                if (priorFrame != null) row.put("retainedSwitchGapUs",across/1000)
                    .put("retainedPtsAdvanced",track.firstFrame.ptsUs > priorFrame.pts)
                if (track.second > 0) row.put("secondSwapUs",(track.second-startNs)/1000)
                    .put("secondPtsUs",track.secondPts)
                    .put("maxAdvancingGapUs",maxOf(across,track.maxGap,priorFrame?.maxGap ?: 0L)/1000)
            }
            rows.put(row)
        }
        return JSONObject().put("scope","MATCHED_ATLAS_PTS_AT_EGL_SWAP_ONLY")
            .put("sourceRevision",revision).put("expectedRevision",target?.revision ?: JSONObject.NULL)
            .put("surfaceEpoch",epoch).put("atlasGeneration",generation)
            .put("codecGeneration",codecGeneration).put("windows",rows)
            .put("unmatchedSwaps",uncorrelated).put("result",when {
                discontinuity -> "OWNER_OR_SURFACE_CHANGED"
                advanced(target) -> "ADVANCING_SUBMISSIONS"
                else -> "UNVERIFIED"
            })
    }
}
