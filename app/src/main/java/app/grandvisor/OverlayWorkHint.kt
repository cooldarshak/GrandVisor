package app.grandvisor

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process
import android.util.Log

/** Optional ADPF session owned exclusively by the overlay GL worker. Work
 * duration excludes swap wait, and cannot affect decoder or UI scheduling. */
internal class OverlayWorkHint(context: Context, requested:Boolean?=null) : AutoCloseable {
    private val enabled = requested ?: context.getSharedPreferences("f1mv", Context.MODE_PRIVATE)
        .getBoolean("overlayPerformanceHints", false)
    private val controller = HudHintSession(enabled, { Process.myTid().toLong() }, {
        val manager = context.getSystemService(PerformanceHintManager::class.java)
        val tid=Process.myTid()
        val session = manager?.createHintSession(intArrayOf(tid), TARGET_NS)
        Log.i("PitwallOverlayPerf", "OVERLAY_ADPF tid=$tid targetNs=$TARGET_NS enabled=true available=" + (session != null))
        session?.let { platform ->
            object : HudHintSession.Session {
                override fun report(workNs: Long) = platform.reportActualWorkDuration(workNs)
                override fun close() = platform.close()
            }
        }
    }, { failure ->
        Log.w("PitwallOverlayPerf", "OVERLAY_ADPF_DISABLED " + failure.javaClass.simpleName)
    })
    val requested get()=enabled
    val active get() = controller.active
    fun report(workNs: Long) = controller.report(workNs)
    override fun close() = controller.close()

    companion object {
        const val TARGET_NS = 16_666_667L
    }
}
