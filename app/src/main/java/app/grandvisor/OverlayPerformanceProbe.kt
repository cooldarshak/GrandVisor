package app.grandvisor

import android.util.Log
import kotlin.math.max

/** Five-second fixed-bin overlay counters. Never logs positions, IDs or credentials. */
internal class OverlayPerformanceProbe(
    private val owner: String,
    private val report: ((String) -> Unit)? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val evidenceRecorder=PlanROverlayEvidence.Recorder()
    private val buckets = LongArray(9)
    private var startedMs = Long.MIN_VALUE
    private var samples = 0L
    private var entities = 0L
    private var changed = 0L
    private var seeks = 0L
    private var duration = 0L
    private var slowest = 0L
    private var windowId:String?=null
    private var lastMediaTime:Long?=null
    private var lastFreshAt=0L
    private var fresh=0L
    private var maxFreshGap=0L
    private var backwards=0L

    /** Lets hot drawing paths avoid clock reads when there is no observer. */
    fun wantsSample(): Boolean {
        val enabled = PlanIHudTrace.enabled() || report != null || PlanJCaptureScope.id != null ||
            DiagnosticLogs.recording && PlanROverlayEvidence.detailedEnabled || PlanROverlayEvidence.isActive
        if (!enabled && startedMs != Long.MIN_VALUE) { reset(Long.MIN_VALUE); windowId = null }
        return enabled
    }

    // A draw that already timed the operation can reuse that exact end stamp.
    // Keep the original histograms, sample counts and per-owner evidence.
    fun record(durationNs: Long, count: Int, changedCount: Int, seekCount: Long = 0, mediaTimeMs: Long? = null,
        measuredEndNs: Long = Long.MIN_VALUE) {
        PlanIHudTrace.record(owner,durationNs,count,changedCount,mediaTimeMs)
        val capture=PlanJCaptureScope.id
        val logs=report!=null || capture!=null ||
            DiagnosticLogs.recording && PlanROverlayEvidence.detailedEnabled
        if(!logs&&!PlanROverlayEvidence.isActive){
            if(startedMs!=Long.MIN_VALUE){reset(Long.MIN_VALUE);windowId=null}
            return
        }
        val now = if (measuredEndNs == Long.MIN_VALUE) clockMs() else measuredEndNs / 1_000_000L
        evidenceRecorder.record(this,owner,durationNs,count,changedCount,mediaTimeMs,now)
        if(!logs){
            if(startedMs!=Long.MIN_VALUE){reset(Long.MIN_VALUE);windowId=null}
            return
        }
        if(capture!=windowId){reset(now);windowId=capture}
        if (startedMs == Long.MIN_VALUE) startedMs = now
        if(capture!=null&&mediaTimeMs!=null&&mediaTimeMs!=lastMediaTime){
            val previous=lastMediaTime
            if(previous!=null){if(mediaTimeMs<previous)backwards++ else maxFreshGap=maxOf(maxFreshGap,now-lastFreshAt)}
            lastMediaTime=mediaTimeMs;lastFreshAt=now;fresh++
        }
        samples++
        entities += count.coerceAtLeast(0)
        changed += changedCount.coerceAtLeast(0)
        seeks += seekCount.coerceAtLeast(0L)
        val bounded = durationNs.coerceAtLeast(0L)
        duration += bounded
        slowest = max(slowest, bounded)
        val micros = bounded / 1_000L
        val bin = when {
            micros < 250 -> 0
            micros < 500 -> 1
            micros < 1_000 -> 2
            micros < 2_000 -> 3
            micros < 4_000 -> 4
            micros < 8_000 -> 5
            micros < 16_000 -> 6
            micros < 32_000 -> 7
            else -> 8
        }
        buckets[bin]++
        if (now - startedMs >= 5_000L) emit(now)
    }

    private fun emit(now: Long) {
        if (samples == 0L) return
        val target = (samples * 95L + 99L) / 100L
        var through = 0L
        var bin = 0
        for (index in buckets.indices) {
            through += buckets[index]
            if (through >= target) { bin = index; break }
        }
        val upper = longArrayOf(250, 500, 1000, 2000, 4000, 8000, 16000, 32000, -1)[bin]
        val line="OVERLAY_5S owner=$owner samples=$samples meanObjects=" + (entities / samples) +
            " changed=$changed seeks=$seeks meanUs=" + (duration / samples / 1_000L) +
            " p95BucketUpperUs=$upper maxUs=" + (slowest / 1_000L)+
            (windowId?.let{" planJCaptureId=$it uptimeMs=${android.os.SystemClock.elapsedRealtime()} intervalMs=${now-startedMs} freshMediaSamples=$fresh maxFreshGapMs=$maxFreshGap backwardsMedia=$backwards binsUs250_500_1000_2000_4000_8000_16000_32000="+buckets.joinToString(",")}?:"")
        if(report!=null)report.invoke(line) else Log.i("PitwallOverlayPerf",line)
        reset(now)
    }
    private fun reset(now:Long){
        buckets.fill(0)
        samples = 0; entities = 0; changed = 0; seeks = 0
        duration = 0; slowest = 0; startedMs = now
        lastMediaTime=null;lastFreshAt=0L;fresh=0L;maxFreshGap=0L;backwards=0L
    }
}
