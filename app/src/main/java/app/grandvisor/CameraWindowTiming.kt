package app.grandvisor

import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Only app-window frames with a vsync inside this edit. Android may deliver
 * FrameMetrics late. Never infer a video drop from a missed UI deadline. */
internal class CameraWindowTiming(private val startedNs: Long) {
    private var lastNs = 0L
    private var frames = 0
    private var missed = 0
    // Fixed allocation, no sorting or allocation on the FrameMetrics callback.
    // Buckets are millisecond upper bounds. 501 represents overflow.
    private val durations = IntArray(502)
    private var stalls = 0
    private fun percentile(p:Int):Int {
        var remaining = (frames.toLong()*p + 99)/100
        for (i in durations.indices) {
            remaining -= durations[i]
            if (remaining <= 0) return i
        }
        return 501
    }
    private var lost = 0
    private var worst = 0L
    private var layout = 0L
    private var draw = 0L
    private var sync = 0L
    private var command = 0L
    private var swap = 0L
    private var closed = false

    private var textureOwner=-1L
    private var lifetime=-1L
    private var updates=0
    private var firstUpdate=0L
    private var lastUpdate=0L
    private var longestGap=0L
    private var commit=0L

    // HWUI consuming a TextureView is downstream of EGL submission. These
    // callbacks identify neither the incoming atlas nor physical scanout.
    // Request one ordinary window commit callback per edit at most.
    @Synchronized fun textureUpdated(owner:Long,epoch:Long,now:Long):Boolean {
        if (closed || current.get()!==this || now<startedNs || now<=lastUpdate) return false
        if (updates==0) {
            textureOwner=owner
            lifetime=epoch
            firstUpdate=now
        } else {
            if (owner!=textureOwner || epoch!=lifetime) return false
            longestGap=maxOf(longestGap,now-lastUpdate)
        }
        lastUpdate=now
        return ++updates==1
    }

    @Synchronized fun windowCommitted(owner:Long,epoch:Long,now:Long) {
        if (!closed && current.get()===this && owner==textureOwner && epoch==lifetime &&
            updates>0 && now>=firstUpdate && commit==0L) commit=now
    }

    fun start() { current.set(this) }
    fun startControl() = current.compareAndSet(null,this)
    @Synchronized fun stop() {
        closed = true
        current.compareAndSet(this, null)
    }

    @Synchronized fun record(vsyncNs: Long, totalNs: Long, budget: Long, dropped: Int,
                             layoutNs: Long, drawNs: Long, syncNs: Long, commandNs: Long, swapNs: Long) {
        if (closed || vsyncNs < startedNs || vsyncNs <= lastNs || totalNs < 0 || budget <= 0) return
        lastNs = vsyncNs
        frames++
        durations[((totalNs.coerceAtMost(501_000_000L)+999_999)/1_000_000).toInt()]++
        if (totalNs >= 100_000_000L) stalls++
        lost += dropped.coerceAtLeast(0)
        if (totalNs > budget) missed++
        if (totalNs <= worst) return
        worst = totalNs
        layout = layoutNs
        draw = drawNs
        sync = syncNs
        command = commandNs
        swap = swapNs
    }

    @Synchronized fun snapshot(): JSONObject {
        val result = JSONObject().put("frames",frames).put("overDeadline",missed)
            .put("lostReports",lost).put("scope","PLAYER_WINDOW_SAMPLED_DURING_EDIT")
        if (frames > 0) result.put("worstNs",worst)
            .put("p50Ms",percentile(50)).put("p95Ms",percentile(95)).put("p99Ms",percentile(99))
            .put("stalls100Ms",stalls).put("over500Ms",durations.last()).put("layoutNs",layout).put("drawNs",draw)
            .put("syncNs",sync).put("commandNs",command).put("swapNs",swap)
        if (updates>0) {
            result.put("textureUpdates",updates).put("firstUpdateFromTraceNs",firstUpdate-startedNs)
                .put("physicalPresentation","UNVERIFIED")
            if (updates>1) result.put("maxUpdateGapNs",longestGap)
            if (commit>0) result.put("windowCommitCallbackFromTraceNs",commit-startedNs)
        }
        return result
    }

    companion object {
        private val current = AtomicReference<CameraWindowTiming?>()
        fun active() = current.get()
    }
}
