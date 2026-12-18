package app.grandvisor

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Admission stays observable even when the campaign logger is off. */
internal object PlanA22Launch {
    val processSession: String = UUID.randomUUID().toString()
    enum class Phase { CHECKING, STARTING, RUNNING, BLOCKED, FINISHED }
    enum class Action { COMPLETE, REMAINING, QUICK, EXTENDED, QUALIFICATION, QUALIFICATION_REMAINING }

    class Attempt(context: Context, val action: Action) {
        val context: Context = context.applicationContext
        val id: String = UUID.randomUUID().toString()
        val tapMs: Long = SystemClock.elapsedRealtime()
        val startingSaved = CompletableDeferred<Boolean>()
        private var loggingOwner: Settings? = null
        fun startLogging(settings: Settings) {
            if (terminal || settings.diagnosticLogging) return
            loggingOwner = settings
            settings.updateDiagnosticLogging(true)
        }
        fun restoreLogging() {
            val owner = loggingOwner ?: return
            loggingOwner = null
            if (owner.diagnosticLogging) owner.updateDiagnosticLogging(false)
        }
        var terminal = false
            private set

        fun accept(phase: Phase): Boolean {
            if (terminal) return false
            terminal = phase == Phase.BLOCKED || phase == Phase.FINISHED
            return true
        }
    }

    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    var message by mutableStateOf<String?>(null)
        private set

    fun record(attempt: Attempt, phase: Phase, reason: String, visible: Boolean = true) {
        if (!attempt.accept(phase)) return
        if (attempt.terminal) attempt.restoreLogging()
        val row = JSONObject().put("processSession", processSession).put("request", attempt.id).put("action", attempt.action.name)
            .put("tapElapsedMs", attempt.tapMs).put("eventElapsedMs", SystemClock.elapsedRealtime())
            .put("phase", phase.name).put("reason", reason)
        Log.i("PitwallPlanR", "PLAN_A22_ADMISSION $row")
        writer.launch {
            val saved = runCatching { PlanA22Zip.recordLaunch(attempt.context, row) }.onFailure {
                Log.w("PitwallPlanR", "PLAN_A22_ADMISSION_SAVE_FAILED request=${attempt.id} type=${it.javaClass.simpleName}")
            }.isSuccess
            if (phase == Phase.STARTING) attempt.startingSaved.complete(saved)
        }
        // A checkpoint read can finish on a worker. Persist independently of
        // the main looper and never let toast delivery cancel the admission.
        if (!visible) return
        message = reason
        if (phase != Phase.BLOCKED) return
        val show = Runnable {
            if (message != reason) return@Runnable
            try {
                android.widget.Toast.makeText(attempt.context, reason, android.widget.Toast.LENGTH_LONG).show()
            } catch (error: RuntimeException) {
                Log.w("PitwallPlanR", "PLAN_A22_TOAST_FAILED request=${attempt.id}", error)
            }
        }
        val main = android.os.Looper.getMainLooper()
        if (android.os.Looper.myLooper() === main) show.run()
        else if (!android.os.Handler(main).post(show)) {
            Log.w("PitwallPlanR", "PLAN_A22_TOAST_UNDELIVERED request=${attempt.id}")
        }
    }
}
