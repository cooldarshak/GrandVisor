package app.grandvisor

import android.os.Build
import android.content.Context
import android.os.PowerManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window

/** Summarizes window render times independently of the video decoder counters. */
internal class WindowFrameDiagnostics(private val window: Window, private val role: String = "player") : AutoCloseable {
    private val thread = HandlerThread("PitwallFrameMetrics").apply { start() }
    private val power = window.context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    // Sampled on the playback looper. No player or Compose reads on the metrics thread.
    @Volatile private var playback = "samplePhase=UNKNOWN"
    fun playbackSample(feeds: Int, playing: Boolean, rendered: Boolean, map: Boolean, tower: Boolean?) {
        val phase = when {
            feeds == 0 -> "IDLE"
            !playing -> "PAUSED"
            !rendered -> "WAITING_FOR_FRAME"
            feeds == 1 -> "PROGRAMME"
            else -> "MULTIVIEW"
        }
        playback = "samplePhase=$phase sampleFeeds=$feeds sampleMap=$map sampleTower=$tower sampleAtMs=${SystemClock.elapsedRealtime()}"
    }

    private var started = 0L
    private var windowId:String?=null
    private var missingDurations = 0
    private var slow = 0
    private var frozen = 0
    private var firstDraws = 0
    private var missedReports = 0
    private var minRefreshHz = Float.POSITIVE_INFINITY
    private var maxRefreshHz = 0f
    // The refresh mode may change during a session. A deadline fixed at
    // construction misclassifies UI frames after phone/TV mode transitions.
    private val frameDurations = TimingBuckets()
    private val layoutDurations = TimingBuckets()
    private val inputDurations = TimingBuckets()
    private val animationDurations = TimingBuckets()
    private val drawDurations = TimingBuckets()
    private val syncDurations = TimingBuckets()
    private val commandDurations = TimingBuckets()
    private val swapDurations = TimingBuckets()
    private val gpuDurations = TimingBuckets()
    private val windowVsyncIntervals = TimingBuckets()
    private var previousWindowVsyncNs = 0L
    private var lastFrameTimelineVsyncId = -1L
    private var frameTimelineIdGaps = 0
    private var deadlineMissNs = 0L
    private var longestDeadlineMissNs = 0L

    // API36 added FRAME_TIMELINE_VSYNC_ID; lint's older IntDef list omits it.
    @androidx.annotation.RequiresApi(36)
    @android.annotation.SuppressLint("WrongConstant")
    private fun frameTimelineId(metrics: FrameMetrics): Long =
        metrics.getMetric(FrameMetrics.FRAME_TIMELINE_VSYNC_ID)

    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        if (!DiagnosticLogs.recording) {
            if (started != 0L) reset(0L)
            return@OnFrameMetricsAvailableListener
        }
        val now = SystemClock.elapsedRealtime()
        val capture=DiagnosticLogs.activePlanJWindowId
        if(capture!=windowId){reset(now);windowId=capture}
        if (started == 0L) started = now
        val observedHz = window.decorView.display?.refreshRate ?: 0f
        if (observedHz.isFinite() && observedHz > 0f) {
            minRefreshHz = minOf(minRefreshHz, observedHz)
            maxRefreshHz = maxOf(maxRefreshHz, observedHz)
        }
        val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        val frameVsyncNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        if (previousWindowVsyncNs > 0L && frameVsyncNs > previousWindowVsyncNs) {
            windowVsyncIntervals.record(frameVsyncNs - previousWindowVsyncNs)
        }
        if (frameVsyncNs > 0L) previousWindowVsyncNs = frameVsyncNs
        if (Build.VERSION.SDK_INT >= 36) {
            // API 36 declares the canonical metric. This measures the app
            // window, not the independent SurfaceView video layer.
            val id = frameTimelineId(metrics)
            if (id > 0L) {
                if (lastFrameTimelineVsyncId > 0L && id > lastFrameTimelineVsyncId + 1) frameTimelineIdGaps++
                lastFrameTimelineVsyncId = id
            }
        }
        val deadline = metrics.getMetric(FrameMetrics.DEADLINE)
        val drawNs = metrics.getMetric(FrameMetrics.DRAW_DURATION)
        val gpuNs = metrics.getMetric(FrameMetrics.GPU_DURATION)
        val firstDraw = metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L
        val budget = deadline.takeIf { it > 0L } ?: FrameDeadlinePolicy.durationNs(observedHz)
        PlanROverlayEvidence.recordWindow(this,role,frameVsyncNs,duration,
            gpuNs, drawNs, budget, firstDraw, dropped)
        if (duration < 0L) missingDurations++
        frameDurations.record(duration)
        val layoutNs=metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
        val syncNs=metrics.getMetric(FrameMetrics.SYNC_DURATION)
        val commandNs=metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
        val swapNs=metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)
        if (role == "player" && !firstDraw) CameraWindowTiming.active()?.record(frameVsyncNs,duration,
            budget,dropped,layoutNs,drawNs,syncNs,commandNs,swapNs)
        layoutDurations.record(layoutNs)
        inputDurations.record(metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION))
        animationDurations.record(metrics.getMetric(FrameMetrics.ANIMATION_DURATION))
        drawDurations.record(drawNs)
        syncDurations.record(syncNs)
        commandDurations.record(commandNs)
        swapDurations.record(swapNs)
        gpuDurations.record(gpuNs)
        if (firstDraw && duration >= 0L) firstDraws++
        else if (duration >= 0L) {
            if (duration > budget) {
                slow++
                deadlineMissNs += duration - budget
                longestDeadlineMissNs = maxOf(longestDeadlineMissNs, duration - budget)
            }
            if (duration >= 700_000_000L) {
                frozen++
                // One detailed event per existing 2s aggregate window.
                // All subsequent long frames still increment frozen and max.
                if(frozen==1)Log.w("PitwallFrames","LONG_APP_WINDOW_FRAME role=$role " +
                    "$playback observedElapsedMs=$now intendedVsyncNs=$frameVsyncNs firstDraw=$firstDraw heapUsed=${Runtime.getRuntime().let { it.totalMemory()-it.freeMemory() }} " +
                    "frameTimelineVsyncId=$lastFrameTimelineVsyncId " +
                    "totalNs=$duration layoutNs=${metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)} " +
                    "inputNs=${metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)} animationNs=${metrics.getMetric(FrameMetrics.ANIMATION_DURATION)} " +
                    "drawNs=${metrics.getMetric(FrameMetrics.DRAW_DURATION)} syncNs=${metrics.getMetric(FrameMetrics.SYNC_DURATION)} " +
                    "swapNs=${metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)} droppedMetricReports=$dropped " +
                    "scope=APP_WINDOW_NOT_VIDEO_DROPS " + (windowId?.let{"planJCaptureId=$it"}?:""))
            }
        }
        missedReports += dropped
        if (now - started >= 2_000) {
            val total = frameDurations.snapshotAndReset()
            val layout = layoutDurations.snapshotAndReset()
            val input = inputDurations.snapshotAndReset()
            val animation = animationDurations.snapshotAndReset()
            val draw = drawDurations.snapshotAndReset()
            val sync = syncDurations.snapshotAndReset()
            val command = commandDurations.snapshotAndReset()
            val swap = swapDurations.snapshotAndReset()
            val gpu = gpuDurations.snapshotAndReset()
            val windowVsync = windowVsyncIntervals.snapshotAndReset()
            // Capture low-overhead heap snapshots on the same 2-second cadence as UI
            // jank. Correlation is not causation; SurfaceView decoder drops are separate.
            val runtime = Runtime.getRuntime()
            val heapUsedMiB = (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576L
            val heapCommittedMiB = runtime.totalMemory() / 1_048_576L
            val heapMaxMiB = runtime.maxMemory() / 1_048_576L
            val nativeHeapMiB = android.os.Debug.getNativeHeapAllocatedSize() / 1_048_576L
            // Cumulative process ART counters, not per-video allocations or a causal claim.
            val gcCount = runCatching { android.os.Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() }.getOrNull() ?: -1L
            val gcTimeMs = runCatching { android.os.Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull() }.getOrNull() ?: -1L
            Log.i("PitwallFrames", "role=$role uptimeMs=$now intervalMs=${now - started} frames=${total.count} missingDurations=$missingDurations " +
                (windowId?.let{"planJCaptureId=$it "}?:"") +
                "$playback slow=$slow frozen700ms=$frozen firstDraws=$firstDraws missedReports=$missedReports " +
                "refreshRate=$observedHz refreshMinHz=${minRefreshHz.takeIf { it.isFinite() } ?: 0f} refreshMaxHz=$maxRefreshHz " +
                "${total.frameSummary()} frameBinsMs13_19_23_30_45_100=${total.compact()} " +
                "windowIntendedVsyncBins13_19_23_30_45_100=${windowVsync.compact()} " +
                "lastFrameTimelineVsyncId=$lastFrameTimelineVsyncId frameTimelineIdGaps=$frameTimelineIdGaps " +
                "deadlineMissTotalMs=${deadlineMissNs / 1_000_000} deadlineMissMaxMs=${longestDeadlineMissNs / 1_000_000} " +
                "layoutTotalMs=${layout.totalMs.toInt()} layoutMaxMs=${layout.maxMs.toInt()} layoutP95UpperMs=${layout.percentileUpperMs(95)} " +
                "inputTotalMs=${input.totalMs.toInt()} inputP95UpperMs=${input.percentileUpperMs(95)} " +
                "animationTotalMs=${animation.totalMs.toInt()} animationP95UpperMs=${animation.percentileUpperMs(95)} " +
                "drawTotalMs=${draw.totalMs.toInt()} drawMaxMs=${draw.maxMs.toInt()} drawP95UpperMs=${draw.percentileUpperMs(95)} " +
                "syncTotalMs=${sync.totalMs.toInt()} syncMaxMs=${sync.maxMs.toInt()} syncP95UpperMs=${sync.percentileUpperMs(95)} " +
                "commandTotalMs=${command.totalMs.toInt()} commandMaxMs=${command.maxMs.toInt()} commandP95UpperMs=${command.percentileUpperMs(95)} " +
                "swapTotalMs=${swap.totalMs.toInt()} swapMaxMs=${swap.maxMs.toInt()} swapP95UpperMs=${swap.percentileUpperMs(95)} " +
                "gpuTotalMs=${gpu.totalMs.toInt()} gpuMaxMs=${gpu.maxMs.toInt()} gpuP95UpperMs=${gpu.percentileUpperMs(95)} " +
                "gpuMetricApiAvailable=true " +
                "jvmHeapUsedMiB=$heapUsedMiB jvmHeapCommittedMiB=$heapCommittedMiB " +
                "jvmHeapMaxMiB=$heapMaxMiB nativeHeapAllocatedMiB=$nativeHeapMiB " +
                "processGcCount=$gcCount processGcTimeMs=$gcTimeMs " +
                // Raw system thermal classification; -1 means unsupported,
                // not an inferred cause of decoder or RenderThread stalls.
                "thermalStatus=${runCatching { power?.currentThermalStatus }.getOrNull() ?: -1}")
            reset(now, bucketsDrained = true)
        }
    }

    private val metricsHandler = Handler(thread.looper)
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var pendingAt = 0L
    private var sampledAt = 0L
    private val acknowledge = Runnable { pendingAt = 0L }

    // FrameMetrics arrives after the blocked work is already over. Keep one
    // outstanding heartbeat and sample only a late UI thread, off that thread.
    // Stack symbols only, never arguments, source text or user content.
    private val heartbeat = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.uptimeMillis()
            val pending = pendingAt
            if (DiagnosticLogs.recording) {
                if (pending == 0L) {
                    pendingAt = now
                    mainHandler.post(acknowledge)
                } else if (now - pending >= 200 && sampledAt != pending) {
                    sampledAt = pending
                    val stack = mainHandler.looper.thread.stackTrace
                    if (pendingAt == pending && !closed && DiagnosticLogs.recording) {
                        val relevant = (stack.take(6) + stack.filter { it.className.startsWith("app.grandvisor.") }
                            .take(4)).distinct().joinToString("|") { "${it.className}.${it.methodName}@${it.lineNumber}" }
                        Log.w("PitwallFrames","MAIN_THREAD_STALL role=$role pendingMs=${now-pending} stack=$relevant")
                    }
                }
            }
            if (!closed) metricsHandler.postDelayed(this, if (DiagnosticLogs.recording) 200L else 2_000L)
        }
    }

    init {
        window.addOnFrameMetricsAvailableListener(listener, metricsHandler)
        metricsHandler.post(heartbeat)
    }

    private fun reset(now: Long, bucketsDrained: Boolean = false) {
        started = now
        missingDurations = 0
        slow = 0
        frozen = 0
        firstDraws = 0
        missedReports = 0
        minRefreshHz = Float.POSITIVE_INFINITY
        maxRefreshHz = 0f
        deadlineMissNs = 0L
        longestDeadlineMissNs = 0L
        // Also discard a partial interval when recording is toggled off.
        if (!bucketsDrained) {
            frameDurations.clear()
            layoutDurations.clear()
            inputDurations.clear()
            animationDurations.clear()
            drawDurations.clear()
            syncDurations.clear()
            commandDurations.clear()
            swapDurations.clear()
            gpuDurations.clear()
            windowVsyncIntervals.clear()
        }
        // The first frame of the next summary closes the last interval
        // of this one. Only a capture boundary breaks continuity.
        if (!bucketsDrained) {
            previousWindowVsyncNs = 0L
            lastFrameTimelineVsyncId = -1L
        }
        frameTimelineIdGaps = 0
    }

    override fun close() {
        closed = true
        metricsHandler.removeCallbacks(heartbeat)
        mainHandler.removeCallbacks(acknowledge)
        window.removeOnFrameMetricsAvailableListener(listener)
        thread.quitSafely()
    }
}
