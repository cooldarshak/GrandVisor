package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import org.json.JSONArray
import org.json.JSONObject

/** Receipts are evidence only. No incoming packet can authorize playback.
 * Compare media timestamps on one receiver and elapsed time only on the sender. */
internal class CastMotionReceipt {
    data class BakedWindow(val clockId: String, val targetUtcMs: Long, val endUtcMs: Long,
                           val frames: BakedSourceFrames? = null, val transportZeroUtcUs: Long? = null)

    private data class Request(val owner: Any, val load: String, val revision: Long, val windows: Int, val sentMs: Long,
                               val lanes:String?, val atlas: MotionAtlas?, val coverage: Coverage?,
                               val baked: BakedWindow?, val bakedEpoch: Long?, val surfaceSubmission: Boolean)
    private class Coverage(owner: Any, val load: String, val epoch: Long, val sentMs: Long, private val scene: VideoScene) {
        val session = java.lang.ref.WeakReference(owner)
        val sources = scene.windows.associate { it.id to it.source }

        fun matches(owner: Any, other: Coverage): Boolean =
            session.get() === owner && load == other.load && epoch == other.epoch && scene == other.scene
    }
    private var observed: Coverage? = null
    private data class BakedCoverage(val owner: java.lang.ref.WeakReference<Any>, val load: String,
                                     val epoch: Long, val clockId: String, val sourceRevision: Long, val atMs: Long,
                                     val windows: Map<Int, String>)
    private var observedBaked: BakedCoverage? = null
    private data class BakedRefresh(val owner: java.lang.ref.WeakReference<Any>, val load: String,
                                    val epoch: Long, val revision: Long, val atMs: Long)
    private var bakedRefresh: BakedRefresh? = null
    // Anchor expiry to dispatch, not packet arrival. A delayed report may
    // complete a diagnostic trace without proving current Director coverage.
    @Synchronized fun recentSources(owner: Any?, load: String, epoch: Long, now: Long): Map<Int, Int>? =
        observed?.takeIf { owner != null && it.session.get() === owner && load == it.load &&
            it.epoch == epoch && now-it.sentMs in 0L..1_500L }?.sources
    @Synchronized fun recentBakedSources(owner: Any?, load: String, epoch: Long,
                                        sourceRevision: Long, now: Long): Map<Int, String>? =
        observedBaked?.takeIf { owner != null && it.owner.get() === owner && load == it.load &&
            it.epoch == epoch && it.sourceRevision == sourceRevision && now-it.atMs in 0L..1_500L }?.windows
    private var current: Request? = null
    private data class Proof(val revision:Long, val atlas:MotionAtlas, val lanes:String?)
    private var matched: Proof? = null

    // Export only sender-generated numeric geometry after receiver validation.
    // A composite-only probe has no lane attribution, even if its packet claims one.
    @Synchronized fun consumeEvidence(revision: Long): JSONObject? {
        val receipt = matched?.takeIf { it.revision == revision } ?: return null
        matched = null
        return receipt.atlas.addTo(JSONObject().put("lanes",receipt.lanes))
    }
    // AppState allocates one monotonically increasing retainedLayoutSerial
    // for the lifetime of both gates, even across load and owner changes.
    // A replay must never re-arm a consumed receipt or reset its start.
    private var highWater=0L
    @Synchronized fun request(owner: Any, load: String, revision: Long, windows: Int, nowMs: Long, lanes:String?=null,
                              sourceScene: VideoScene? = null, coverageEpoch: Long? = null, baked: BakedWindow? = null,
                              surfaceSubmission: Boolean = false) {
        if (revision<=highWater || load.isBlank() || load.length>80 || windows !in 1..24 || nowMs<0) return
        highWater=revision
        matched = null
        current = null
        observedBaked = null
        if (sourceScene != null && (sourceScene.windows.size != windows || sourceScene.sources !in 1..24 ||
                sourceScene.atlasColumns !in 1..sourceScene.sources || motionLanes(sourceScene) != lanes)) {
            observed = null
            return
        }
        if (surfaceSubmission && baked?.transportZeroUtcUs == null ||
            baked != null && (windows != 1 || sourceScene != null || lanes != null ||
                baked.clockId.isBlank() || baked.clockId.length > 80 ||
                baked.targetUtcMs !in 946684800000L..4102444800000L ||
                baked.endUtcMs !in (baked.targetUtcMs + 1L)..(baked.targetUtcMs + 4_000L))) {
            observed = null
            return
        }
        val coverage = if (sourceScene != null && coverageEpoch != null)
            Coverage(owner,load,coverageEpoch,nowMs,sourceScene) else null
        // A refresh of the same scene leaves its previously verified draw
        // usable until the original expiry. Dispatch alone adds no evidence.
        observed = observed?.takeIf { coverage != null && it.matches(owner, coverage) }
        current=Request(owner,load,revision,windows,nowMs,lanes,sourceScene?.let(::MotionAtlas),coverage,baked,
            coverageEpoch?.takeIf { baked?.frames != null },surfaceSubmission)
    }

    @Synchronized fun requestBakedRefresh(owner: Any, load: String, revision: Long, epoch: Long, nowMs: Long,
                                           playheadUtcMs: Long, window: BakedWindow, surfaceSubmission: Boolean): Boolean {
        val frames = window.frames ?: return false
        if (revision <= highWater) return false
        val last = bakedRefresh
        if (last?.owner?.get() === owner && last.load == load && last.epoch == epoch && nowMs-last.atMs in 0L until 750L)
            return false
        val inFlight = current
        if (inFlight?.owner === owner && inFlight.load == load && inFlight.bakedEpoch == epoch &&
            inFlight.baked?.let { it.clockId == window.clockId && playheadUtcMs < it.endUtcMs + 200L } == true &&
            acceptsTime(inFlight, nowMs)) return false
        val previous = observedBaked
        request(owner,load,revision,1,nowMs,coverageEpoch = epoch,baked = window,surfaceSubmission = surfaceSubmission)
        if (current?.revision != revision) return false
        observedBaked = previous?.takeIf { it.owner.get() === owner && it.load == load && it.epoch == epoch &&
            it.clockId == window.clockId && it.sourceRevision == frames.sourceRevision && nowMs-it.atMs in 0L..1_500L }
        bakedRefresh = BakedRefresh(java.lang.ref.WeakReference(owner),load,epoch,revision,nowMs)
        return true
    }

    @Synchronized fun isBakedRefresh(revision: Long): Boolean = bakedRefresh?.revision == revision

    private fun acceptsTime(request: Request, nowMs: Long): Boolean {
        val limitMs = if (request.revision == bakedRefresh?.revision) 1_250L else 15_000L
        return nowMs >= request.sentMs && nowMs - request.sentMs <= limitMs
    }

    // An unchanged retransmission must not restart the sender stopwatch or
    // bind a late sample to a newer trial. The original load owns the retry.
    @Synchronized fun retryRevision(owner: Any, load: String, nowMs: Long): Long? =
        current?.takeIf { it.owner === owner && it.load == load && acceptsTime(it, nowMs) }?.revision

    @Synchronized fun cancelPending(revision: Long): Boolean {
        if (current?.revision != revision) return false
        current = null
        return true
    }

    @Synchronized fun cancel() { current = null; matched = null; observed = null; observedBaked = null; bakedRefresh = null }
    @Synchronized fun receive(owner: Any, load: String, packet: JSONObject, nowMs: Long): Long? {
        val wanted = current ?: return null
        fun number(key: String) = when (val value = packet.opt(key)) {
            is Long -> value
            is Int -> value.toLong()
            else -> -1L
        }
        val first = number("firstPtsUs")
        val last = number("nextPtsUs")
        if (owner !== wanted.owner || wanted.load != load || packet.opt("playbackId") != load ||
            number("layoutRevision") != wanted.revision || nowMs < wanted.sentMs) return null
        if (!acceptsTime(wanted, nowMs)) {
            current = null
            return null
        }
        if (wanted.lanes!=null && packet.opt("lanes")!=wanted.lanes) return null
        if (number("visibleWindows") != wanted.windows.toLong() ||
            first < 0 || last <= first || last-first > 1_000_000L || wanted.atlas?.matches(packet) == false)
            return null
        wanted.baked?.let { window ->
            val start = window.targetUtcMs * 1_000L
            val end = window.endUtcMs * 1_000L
            val firstUtc: Long
            val nextUtc: Long
            if (wanted.surfaceSubmission) {
                if (packet.opt("action") != "bakedSurfaceMoving" || number("videoDecoders") != 1L ||
                    last > 604_800_000_000L) return null
                val zero = window.transportZeroUtcUs ?: return null
                firstUtc = zero + first
                nextUtc = zero + last
            } else {
                firstUtc = number("firstUtcUs")
                nextUtc = number("nextUtcUs")
            }
            if (packet.opt("bakedClockId") != window.clockId || firstUtc !in start until end ||
                nextUtc !in (firstUtc + 1L) until end) return null
            val epoch = wanted.bakedEpoch
            val frames = window.frames
            if (epoch != null && frames != null) frames.provenWindows(firstUtc,nextUtc)?.let { lanes ->
                // A baked fragment can wait in the receiver buffer for
                // seconds. Discount only the measured receiver interval.
                val earliestDraw = ReceiverSpan.parse(packet, nowMs-wanted.sentMs)?.let {
                    nowMs - (it.residualNs + 999_999L) / 1_000_000L
                } ?: wanted.sentMs
                observedBaked = BakedCoverage(java.lang.ref.WeakReference(owner),load,epoch,window.clockId,frames.sourceRevision,
                    earliestDraw,lanes)
            }
        }
        current = null
        observed = wanted.coverage
        matched = wanted.atlas?.let { Proof(wanted.revision,it,wanted.lanes) }
        return nowMs-wanted.sentMs
    }
}


/** Snapshot the exact atlas sampled by retained edits. Two sources can
 * share width and height but occupy opposite positions. These are crop
 * coordinates, never evidence of the encoder's source resolution. */
internal class MotionAtlas(scene: VideoScene) {
    private val width = scene.atlasWidth
    private val height = scene.atlasHeight
    private val rects = List(scene.sources) { index ->
        val crop = scene.sourceRects.getOrNull(index)
        intArrayOf(crop?.x ?: (index % scene.atlasColumns) * scene.sourceCodedWidth,
            crop?.y ?: (index / scene.atlasColumns) * scene.sourceCodedHeight,
            crop?.width ?: scene.sourceDisplayWidth, crop?.height ?: scene.sourceDisplayHeight)
    }

    fun addTo(packet: JSONObject): JSONObject = packet.put("atlasWidth", width).put("atlasHeight", height)
        .put("sampledRects", JSONArray().apply {
            for (rect in rects) put(JSONArray().apply { for (value in rect) put(value) })
        })

    fun matches(packet: JSONObject): Boolean {
        if (packet.opt("atlasWidth") != width || packet.opt("atlasHeight") != height) return false
        val actual = packet.optJSONArray("sampledRects") ?: return false
        if (actual.length() != rects.size) return false
        for (index in rects.indices) {
            val row = actual.optJSONArray(index) ?: return false
            if (row.length() != 4 || rects[index].indices.any { row.opt(it) != rects[index][it] }) return false
        }
        return true
    }
}

// Sender and receiver derive this independently from the accepted scene.
// These are local numeric window/source IDs, never media or account tokens.
internal fun motionLanes(scene: app.grandvisor.scene.VideoScene):String =
    scene.windows.sortedBy { it.id }.joinToString(",") { "${it.id}:${it.source}" }

/** Receiver durations are measured locally. The sender uses a millisecond
 * clock, so allow one tick of quantisation, never a negative transit time. */
internal data class ReceiverSpan(val firstNs:Long,val motionNs:Long,val residualNs:Long) {
    companion object {
        fun parse(packet:JSONObject,elapsedMs:Long):ReceiverSpan? {
            if (elapsedMs !in 0..15_000L) return null
            fun duration(key:String) = when(val value=packet.opt(key)) {
                is Long -> value
                is Int -> value.toLong()
                else -> -1L
            }
            val first=duration("receiverFirstNs")
            val motion=duration("receiverMotionNs")
            val total=elapsedMs*1_000_000L
            if (first !in 0..motion || motion>=total+1_000_000L) return null
            return ReceiverSpan(first,motion,(total-motion).coerceAtLeast(0L))
        }
    }
}
