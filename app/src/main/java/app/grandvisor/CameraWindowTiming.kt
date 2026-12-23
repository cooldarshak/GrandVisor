package app.grandvisor

import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Only app-window frames with a vsync inside this edit. Android may deliver
 * FrameMetrics late. Never infer a video drop from a missed UI deadline. */
internal class CameraWindowTiming(private val startedNs: Long) {
    private var lastNs = 0L
    private var frames = 0
    private var missed = 0
    private var lost = 0
    private var worst = 0L
    private var layout = 0L
    private var draw = 0L
    private var sync = 0L
    private var command = 0L
    private var swap = 0L
    private var closed = false

    fun start() { current.set(this) }
    @Synchronized fun stop() {
        closed = true
        current.compareAndSet(this, null)
    }

    @Synchronized fun record(vsyncNs: Long, totalNs: Long, budget: Long, dropped: Int,
                             layoutNs: Long, drawNs: Long, syncNs: Long, commandNs: Long, swapNs: Long) {
        if (closed || vsyncNs < startedNs || vsyncNs <= lastNs || totalNs < 0 || budget <= 0) return
        lastNs = vsyncNs
        frames++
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
        if (frames > 0) result.put("worstNs",worst).put("layoutNs",layout).put("drawNs",draw)
            .put("syncNs",sync).put("commandNs",command).put("swapNs",swap)
        return result
    }

    companion object {
        private val current = AtomicReference<CameraWindowTiming?>()
        fun active() = current.get()
    }
}
