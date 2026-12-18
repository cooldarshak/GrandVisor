package app.grandvisor

import android.os.SystemClock
import java.util.IdentityHashMap
import org.json.JSONArray
import org.json.JSONObject

/** An explicitly owned, bounded actual overlay-work observation, not vsync
 * or physical display evidence. No per-frame allocations in normal playback.
 * Different probe instances are never merged into a fictitious driver FPS. */
internal object PlanROverlayEvidence {
    @Volatile private var active: Window? = null

    val isActive get()=active!=null
    val detailedEnabled get()=active?.detailed?:true

    @Synchronized fun begin(detailed:Boolean=true): Window {
        check(active == null) { "Previous overlay observation has not retired" }
        return Window(SystemClock.elapsedRealtime(),System.nanoTime(),detailed).also { active = it }
    }

    @Synchronized fun end(window: Window): JSONObject {
        if (active === window) active = null
        return window.finish(SystemClock.elapsedRealtime())
    }

    /** One binding per existing probe. Register once per window, then lock
     * only that probe's exact entry (no shared monitor on every GL/UI draw).
     * Binding never retains the identity after the window clears its entries. */
    class Recorder {
        private var window:Window?=null
        private var entry:Window.Entry?=null
        fun record(identity:Any,owner:String,durationNs:Long,count:Int,changed:Int,mediaTimeMs:Long?,nowMs:Long){
            val current=active
            if(current!==window){
                window=current
                entry=current?.entry(identity,owner)
            }
            current?.let { w ->
                val bound=entry
                if(bound==null)w.omit() else w.record(bound,durationNs,count,changed,mediaTimeMs,nowMs)
            }
        }
    }
    // Compatibility path for non-bound callers. Hot OverlayPerformanceProbe
    // uses Recorder, not this registration scan.
    fun record(identity: Any, owner: String, durationNs: Long, count: Int,
               changed: Int, mediaTimeMs: Long?, nowMs: Long) {
        val current=active ?: return
        val entry=current.entry(identity,owner)
        if(entry==null)current.omit() else current.record(entry,durationNs,count,changed,mediaTimeMs,nowMs)
    }

    fun recordWindow(identity:Any,role:String,vsyncNs:Long,totalNs:Long,gpuNs:Long,drawNs:Long,
                     deadlineNs:Long,first:Boolean,dropped:Int) {
        active?.recordWindow(identity,role,vsyncNs,totalNs,gpuNs,drawNs,deadlineNs,first,dropped)
    }

    internal class Window(private val started: Long,private val startedNs:Long, val detailed:Boolean=true) {
        private data class FrameOwner(val role:String,val index:Int,val frames:PlanRWindowFrameAccumulator)
        private val frameOwners=IdentityHashMap<Any,FrameOwner>()
        private var omittedFrameReports=0L
        @Synchronized fun recordWindow(identity:Any,role:String,vsyncNs:Long,totalNs:Long,gpuNs:Long,drawNs:Long,
                                      deadlineNs:Long,first:Boolean,dropped:Int) {
            if(closed)return
            val owner=frameOwners[identity]?:run {
                if(frameOwners.size>=8){omittedFrameReports++;return}
                FrameOwner(role,frameOwners.size,PlanRWindowFrameAccumulator(startedNs)).also{frameOwners[identity]=it}
            }
            owner.frames.record(vsyncNs,totalNs,gpuNs,drawNs,deadlineNs,first,dropped)
        }
        internal class Entry(val owner: String, val index: Int) {
            var samples = 0L
            var totalNs = 0L
            var maxNs = 0L
            var entities = 0L
            var changes = 0L
            var fresh = 0L
            var backwards = 0L
            var maxGapMs = 0L
            var lastMedia: Long? = null
            var lastFreshMs = 0L
            val bins = LongArray(9)
        }
        private val entries = IdentityHashMap<Any, Entry>()
        private val omittedSamples = java.util.concurrent.atomic.AtomicLong()
        @Volatile private var closed = false
        @Synchronized internal fun entry(identity:Any,owner:String):Entry?{
            if(closed)return null
            return entries[identity]?:run {
                if(entries.size>=128)return null
                Entry(owner.take(100),entries.size).also{entries[identity]=it}
            }
        }
        internal fun omit(){if(!closed)omittedSamples.incrementAndGet()}
        internal fun record(entry:Entry,durationNs:Long,count:Int,changed:Int,mediaTimeMs:Long?,nowMs:Long)=synchronized(entry) {
            if(closed)return@synchronized
            val ns = durationNs.coerceAtLeast(0L)
            entry.samples++
            entry.totalNs += ns
            entry.maxNs = maxOf(entry.maxNs, ns)
            entry.entities += count.coerceAtLeast(0)
            entry.changes += changed.coerceAtLeast(0)
            if(detailed){
            val us = ns / 1_000L
            val bin = when {
                us < 250 -> 0
                us < 500 -> 1
                us < 1_000 -> 2
                us < 2_000 -> 3
                us < 4_000 -> 4
                us < 8_000 -> 5
                us < 16_000 -> 6
                us < 32_000 -> 7
                else -> 8
            }
            entry.bins[bin]++
            }
            if (mediaTimeMs != null && mediaTimeMs != entry.lastMedia) {
                val previous = entry.lastMedia
                if (previous != null) {
                    if (mediaTimeMs < previous) entry.backwards++
                    else entry.maxGapMs = maxOf(entry.maxGapMs, nowMs - entry.lastFreshMs)
                }
                entry.lastMedia = mediaTimeMs
                entry.lastFreshMs = nowMs
                entry.fresh++
            }
        }
        @Synchronized fun finish(now: Long): JSONObject {
            closed = true
            val elapsed = (now - started).coerceAtLeast(1L)
            val rows = JSONArray()
            entries.values.sortedBy { it.index }.forEach { e ->
                synchronized(e) {
                var sum = 0L
                val target = (e.samples * 95L + 99L) / 100L
                val upper = longArrayOf(250, 500, 1_000, 2_000, 4_000, 8_000, 16_000, 32_000, -1)
                var p95 = -1L
                for (i in e.bins.indices) {
                    sum += e.bins[i]
                    if (sum >= target) { p95 = upper[i]; break }
                }
                rows.put(JSONObject().put("owner", e.owner).put("instance", e.index)
                    .put("samples", e.samples).put("workHz", e.samples * 1000.0 / elapsed)
                    .put("meanWorkUs", if (e.samples > 0) e.totalNs / e.samples / 1_000L else -1L)
                    .put("p95BucketUpperUs", if(detailed)p95 else JSONObject.NULL).put("maxWorkUs", e.maxNs / 1_000L)
                    .put("entities", e.entities).put("changedEntities", e.changes)
                    .put("freshMediaSamples", e.fresh).put("freshMediaHz", e.fresh * 1000.0 / elapsed)
                    .put("maxFreshGapMs", e.maxGapMs).put("backwardsMedia", e.backwards)
                    .put("bins", if(detailed)JSONArray(e.bins.toList()) else JSONObject.NULL))
                }
            }
            entries.clear()
            fun distribution(s:TimingBuckets.Snapshot):JSONObject=JSONObject()
                .put("samples",s.count).put("totalMs",s.totalMs)
                .put("meanMs",if(s.count>0)s.meanMs else JSONObject.NULL)
                .put("p95UpperMs",if(s.count>0)s.percentileUpperMs(95) else JSONObject.NULL)
                .put("maxMs",if(s.count>0)s.maxMs else JSONObject.NULL)
                .put("bins",JSONArray(s.bins.toList()))
            val windows=JSONArray()
            frameOwners.values.sortedBy{it.index}.forEach { owner ->
                val f=owner.frames.finish()
                windows.put(JSONObject().put("role",owner.role).put("instance",owner.index)
                    .put("frameDuration",distribution(f.total)).put("gpuDuration",distribution(f.gpu))
                    .put("drawDuration",distribution(f.draw))
                    .put("nonFirstFrameDuration",distribution(f.nonFirstTotal))
                    .put("deadlineEligibleFrameDuration",distribution(f.deadlineEligible))
                    .put("unknownDeadlineFrames",f.unknownDeadline).put("invalidGpu",f.invalidGpu)
                    .put("rejectedReports",f.rejected).put("missedReports",f.missed)
                    .put("slowFrames",f.slow).put("firstDraws",f.firstDraws).put("frozen700ms",f.frozen))
            }
            frameOwners.clear()
            return JSONObject().put("scope", "ACTUAL_OVERLAY_WORK_NOT_PHYSICAL_FPS")
                .put("observerDetail",if(detailed)"FULL_HISTOGRAM" else "LITE_EXACT_COUNTS")
                .put("durationMs", elapsed).put("omittedSamples", omittedSamples.get()).put("owners", rows)
                .put("windowMetricsScope","ANDROID_APP_WINDOW_NOT_VIDEO_LAYER_OR_PHYSICAL_SCANOUT")
                .put("windowFrameDistributionScope","ALL_ACCEPTED_REPORTS; NON_FIRST_EXCLUDES_FIRST_DRAW; DEADLINE_ELIGIBLE_REQUIRES_POSITIVE_DEADLINE")
                .put("windowFrameBinsMs","<13,13-19,19-23,23-30,30-45,45-100,>=100")
                .put("surfaceFlingerTiming","UNKNOWN").put("physicalPresentation","UNKNOWN")
                .put("windowFrameMetrics",windows).put("omittedFrameReports",omittedFrameReports)
        }
    }
}
