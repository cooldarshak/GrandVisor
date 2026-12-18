package app.grandvisor

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The ordinary viewer observes this small gate. Only the diagnostic UI installs an executor. */
internal object PlanJBenchmarkRequest {
    var request by mutableLongStateOf(0L)
        private set
    var running by mutableStateOf(false)
        private set
    private var pending: (suspend (AppState, View) -> Unit)? = null

    fun start(executor: suspend (AppState, View) -> Unit) {
        check(!running)
        pending = executor
        running = true
        request++
    }

    suspend fun executeIfRequested(app: AppState, view: View) {
        val executor = pending ?: return
        pending = null
        try {
            executor(app, view)
        } finally {
            running = false
        }
    }
}
