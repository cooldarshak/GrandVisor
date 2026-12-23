package app.grandvisor

import android.net.TrafficStats
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Endpoints run in FIFO order away from UI. These are whole-process/UID deltas
 * over an edit, not attribution of the entire delta to background video. */
internal class CameraRetentionCost(private val scope: CoroutineScope) {
    private val lane = Dispatchers.IO.limitedParallelism(1)
    private data class Sample(val time: Long, val cpu: Long, val rx: Long, val heap: Long, val native: Long)
    private fun sample(): Sample {
        val runtime = Runtime.getRuntime()
        return Sample(SystemClock.elapsedRealtime(), Process.getElapsedCpuTime(),
            runCatching { TrafficStats.getUidRxBytes(Process.myUid()) }.getOrDefault(-1L),
            runtime.totalMemory() - runtime.freeMemory(), Debug.getNativeHeapAllocatedSize())
    }
    private var first: Sample? = null
    private var firstRequest = 0L
    private var measuring = false

    fun transition(generation: Long, hidden: Int, nextHidden: Int, end: String) {
        val start = nextHidden > 0 && DiagnosticLogs.recording
        if (!measuring && !start) return
        measuring = start
        val requested = SystemClock.elapsedRealtime()
        scope.launch(lane) {
            val now = sample()
            first?.let { old ->
                val rx = if (old.rx >= 0 && now.rx >= old.rx) now.rx - old.rx else -1L
                Log.i("PitwallPlayback", "CAMERA_RETENTION_COST generation=$generation hidden=$hidden " +
                    "elapsedMs=${now.time-old.time} cpuMs=${now.cpu-old.cpu} uidRxBytes=$rx " +
                    "heapDeltaBytes=${now.heap-old.heap} nativeDeltaBytes=${now.native-old.native} " +
                    "startLagMs=${old.time-firstRequest} endLagMs=${now.time-requested} " +
                    "end=$end scope=PROCESS_AND_UID_WINDOW")
            }
            first = now.takeIf { start }
            firstRequest = requested
        }
    }
}
